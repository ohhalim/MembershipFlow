package com.membershipflow.collect.service;

import com.membershipflow.collect.collector.CollectException;
import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.collector.CollectorRegistry;
import com.membershipflow.collect.collector.DongaHistoryCollector;
import com.membershipflow.collect.collector.DongaInfoCollector;
import com.membershipflow.collect.collector.PriceCollector;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.repository.CrawlSourceRepository;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.common.monitoring.BatchHeartbeatService;
import com.membershipflow.price.event.PriceDataUpdatedEvent;
import com.membershipflow.watchlist.service.AlertService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class CollectService {

    private final CrawlSourceRepository crawlSourceRepository;
    private final CollectorRegistry collectorRegistry;
    private final AlertService alertService;
    private final AnomalyDetectionService anomalyDetectionService;
    private final DongaHistoryCollector dongaHistoryCollector;
    private final DongaInfoCollector dongaInfoCollector;
    private final CollectPersistenceService persistenceService;
    private final MeterRegistry meterRegistry;
    private final BatchHeartbeatService batchHeartbeatService;
    private final CollectRetryPolicy retryPolicy;
    private final ApplicationEventPublisher eventPublisher;
    private final AtomicBoolean collecting = new AtomicBoolean();

    // 배치 하트비트 (#188): collectAll()이 끝까지 실행 완료된 시각(epoch seconds).
    // Grafana에서 이 값이 오래되면(스케줄러가 안 돌았거나 도중에 죽었으면) 알림
    private final AtomicLong collectLastRunTimestamp = new AtomicLong(0);

    @PostConstruct
    void registerMetrics() {
        collectLastRunTimestamp.set(batchHeartbeatService.lastSuccessEpochSeconds(
                BatchHeartbeatService.COLLECT_BATCH));
        Gauge.builder("collect_last_run_timestamp_seconds", collectLastRunTimestamp, AtomicLong::get)
                .description("마지막으로 collectAll()이 끝까지 실행 완료된 시각(epoch seconds)")
                .register(meterRegistry);
    }

    public void collectAll() {
        if (!collectAllExclusively(List.of())) {
            throw new BusinessException(ErrorCode.COLLECT_IN_PROGRESS);
        }
    }

    public void collectAllWithRetry() {
        if (!collectAllExclusively(retryPolicy.delays())) {
            log.warn("진행 중인 수집이 있어 정기 수집 건너뜀");
        }
    }

    private boolean collectAllExclusively(List<Duration> retryDelays) {
        if (!collecting.compareAndSet(false, true)) {
            return false;
        }
        try {
            collectAll(retryDelays);
            return true;
        } finally {
            collecting.set(false);
        }
    }

    private void collectAll(List<Duration> retryDelays) {
        List<CrawlSource> sources = crawlSourceRepository.findAllByActiveTrue();
        boolean retryPlanned = !retryDelays.isEmpty();
        List<RetryTarget> retryTargets = new ArrayList<>();
        boolean pricesSaved = false;
        for (CrawlSource source : sources) {
            Optional<PriceCollector> collector = collectorRegistry.find(source.getName());
            if (collector.isEmpty()) {
                log.warn("수집기 없음: {}", source.getName());
                continue;
            }
            CollectOutcome outcome = collectOne(source, collector.get(), retryPlanned);
            pricesSaved |= outcome == CollectOutcome.SUCCESS;
            if (outcome == CollectOutcome.NETWORK_FAILURE) {
                retryTargets.add(new RetryTarget(source, collector.get()));
            }
        }
        pricesSaved |= retryNetworkFailures(retryTargets, retryDelays);
        if (pricesSaved) {
            runSafely("목표가 알림 확인", alertService::checkAndNotify);
        }
        // 전체 소스 수집 완료 후 거래소간 가격 이상치 탐지 (#159)
        anomalyDetectionService.checkPriceOutliers();
        long completedAt = Instant.now().getEpochSecond();
        batchHeartbeatService.recordSuccess(BatchHeartbeatService.COLLECT_BATCH, completedAt);
        collectLastRunTimestamp.set(completedAt);
    }

    private boolean retryNetworkFailures(List<RetryTarget> targets, List<Duration> delays) {
        boolean pricesSaved = false;
        List<RetryTarget> pending = targets;
        for (int i = 0; i < delays.size() && !pending.isEmpty(); i++) {
            if (!retryPolicy.await(delays.get(i))) {
                log.error("수집 재시도 대기 중단으로 미수집 출처 남음: {}", sourceNames(pending));
                return pricesSaved;
            }
            boolean retryRemains = i < delays.size() - 1;
            List<RetryTarget> stillFailing = new ArrayList<>();
            for (RetryTarget target : pending) {
                log.info("[{}] 수집 재시도 {}회차", target.source().getName(), i + 1);
                CollectOutcome outcome = collectOne(target.source(), target.collector(), retryRemains);
                pricesSaved |= outcome == CollectOutcome.SUCCESS;
                if (outcome == CollectOutcome.NETWORK_FAILURE) {
                    stillFailing.add(target);
                }
            }
            pending = stillFailing;
        }
        return pricesSaved;
    }

    private void runSafely(String step, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.error("{} 실패, 수집은 계속 진행: {}", step, e.getMessage(), e);
        }
    }

    private static List<String> sourceNames(List<RetryTarget> targets) {
        return targets.stream().map(target -> target.source().getName()).toList();
    }

    public void collectOne(CrawlSource source, PriceCollector collector) {
        collectOne(source, collector, false);
    }

    CollectOutcome collectOne(CrawlSource source, PriceCollector collector, boolean retryPlanned) {
        CollectRun run = persistenceService.startRun(source);

        List<CollectedPrice> prices;
        try {
            // 외부 사이트 네트워크 I/O — DB 트랜잭션 밖에서 실행
            prices = collector.collect();
            if (prices.isEmpty()) {
                throw new CollectException("수집 결과 없음: 가격 행 0건");
            }
        } catch (RuntimeException e) {
            Optional<Throwable> networkCause = CollectRetryPolicy.networkCause(e);
            if (networkCause.isPresent() && retryPlanned) {
                log.warn("[{}] 수집 실패, 네트워크 오류로 다시 시도 예정: {} ({})",
                        source.getName(), e.getMessage(), networkCause.get().toString());
            } else {
                log.error("[{}] 수집 실패: {}", source.getName(), e.getMessage(), e);
            }
            persistenceService.failRun(run, e.getMessage());
            return networkCause.isPresent() ? CollectOutcome.NETWORK_FAILURE : CollectOutcome.FAILURE;
        }

        CollectRun completedRun;
        try {
            completedRun = persistenceService.saveCollectedPrices(source, run, prices);
        } catch (RuntimeException e) {
            log.error("[{}] 저장 실패: {}", source.getName(), e.getMessage(), e);
            persistenceService.failRun(run, e.getMessage());
            return CollectOutcome.FAILURE;
        }

        // saveCollectedPrices 반환 시점에는 저장 트랜잭션 커밋 완료
        eventPublisher.publishEvent(new PriceDataUpdatedEvent(source.getName()));
        runSafely("수집량 급감 확인", () -> anomalyDetectionService.checkCollectDrop(source, completedRun));
        return CollectOutcome.SUCCESS;
    }

    public int collectHistory() {
        CrawlSource source = crawlSourceRepository.findByName("동아골프")
                .orElseThrow(() -> new IllegalStateException("동아골프 소스 없음"));

        // 외부 chart API 호출 — DB 트랜잭션 밖에서 실행
        List<DongaHistoryCollector.HistoricalPrice> histories = dongaHistoryCollector.collectAll();
        int saved = persistenceService.saveHistory(source, histories);
        eventPublisher.publishEvent(new PriceDataUpdatedEvent(source.getName()));
        return saved;
    }

    public int collectCourseInfo() {
        // 외부 상세 페이지 수집 — DB 트랜잭션 밖에서 실행
        List<DongaInfoCollector.CollectedCourseInfo> infos = dongaInfoCollector.collectAll();
        return persistenceService.saveCourseInfo(infos);
    }

    enum CollectOutcome {
        SUCCESS,
        FAILURE,
        NETWORK_FAILURE
    }

    private record RetryTarget(CrawlSource source, PriceCollector collector) {
    }
}
