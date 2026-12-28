package com.membershipflow.watchlist.service;

import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.policy.IsolatedLowPrice;
import com.membershipflow.price.repository.PriceHistoryRepository;
import com.membershipflow.subscription.service.SubscriptionService;
import com.membershipflow.watchlist.dto.AlertResponse;
import com.membershipflow.watchlist.entity.AlertLog;
import com.membershipflow.watchlist.entity.Watchlist;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import com.membershipflow.watchlist.repository.AlertLogRepository;
import com.membershipflow.watchlist.repository.WatchlistRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Hibernate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AlertService {

    private static final Duration RESEND_INTERVAL = Duration.ofHours(23);
    private static final int SAVE_SIZE = 100;

    private final WatchlistRepository    watchlistRepository;
    private final AlertLogRepository     alertLogRepository;
    private final PriceHistoryRepository priceHistoryRepository;
    private final SimpMessagingTemplate  messagingTemplate;
    private final SubscriptionService    subscriptionService;
    private final ApplicationEventPublisher eventPublisher;
    private final PlatformTransactionManager transactionManager;

    /**
     * 수집 완료 후 호출 — 목표가 이하 종목에 대해 WebSocket 알림 발송.
     * 활성 구독자에게만 발송하며(#174), 23시간 내 동일 watchlist에 중복 발송하지 않아 하루 한 번만 보낸다.
     */
    public void checkAndNotify() {
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        List<ReachedTarget> reachedTargets = readOnly.execute(status -> findReachedTargets());

        for (int from = 0; from < reachedTargets.size(); from += SAVE_SIZE) {
            int to = Math.min(from + SAVE_SIZE, reachedTargets.size());
            save(reachedTargets.subList(from, to)).forEach(this::sendWebSocketAlert);
        }
    }

    private List<ReachedTarget> findReachedTargets() {
        List<Watchlist> alertEnabled = watchlistRepository.findAllAlertEnabled();
        if (alertEnabled.isEmpty()) return List.of();

        List<Long> memberIds = alertEnabled.stream()
                .map(w -> w.getMember().getId())
                .distinct()
                .toList();
        Set<Long> subscriberMemberIds = subscriptionService.getSubscriberMemberIds(memberIds);

        List<Watchlist> targets = alertEnabled.stream()
                .filter(w -> subscriberMemberIds.contains(w.getMember().getId()))
                .toList();
        if (targets.isEmpty()) return List.of();

        List<Long> courseIds = targets.stream()
                .map(w -> w.getCourse().getId())
                .distinct()
                .toList();

        Map<Long, PriceHistory> lowestPhByCourse = priceHistoryRepository
                .findLatestPerSourceEntitiesByCourseIds(courseIds)
                .stream()
                .collect(Collectors.groupingBy(
                        ph -> ph.getCourse().getId(),
                        Collectors.collectingAndThen(Collectors.toList(), AlertService::lowestTrusted)));
        lowestPhByCourse.values().forEach(ph -> Hibernate.initialize(ph.getSource()));

        LocalDateTime cutoff = LocalDateTime.now().minus(RESEND_INTERVAL);
        List<Long> watchlistIds = targets.stream()
                .map(Watchlist::getId)
                .toList();
        Set<Long> recentlyNotifiedWatchlistIds = Set.copyOf(
                alertLogRepository.findWatchlistIdsSentAfter(watchlistIds, cutoff));

        List<ReachedTarget> reachedTargets = new ArrayList<>();
        for (Watchlist watchlist : targets) {
            PriceHistory triggerPh = lowestPhByCourse.get(watchlist.getCourse().getId());
            if (triggerPh == null) continue;
            if (triggerPh.getPrice() > watchlist.getTargetPrice()) continue;
            if (recentlyNotifiedWatchlistIds.contains(watchlist.getId())) continue;
            reachedTargets.add(new ReachedTarget(watchlist, triggerPh));
        }
        return reachedTargets;
    }

    private static PriceHistory lowestTrusted(List<PriceHistory> sourcePrices) {
        List<Long> prices = sourcePrices.stream().map(PriceHistory::getPrice).toList();
        return sourcePrices.stream()
                .filter(ph -> !IsolatedLowPrice.matches(ph.getPrice(), prices))
                .min(Comparator.comparing(PriceHistory::getPrice))
                .orElseThrow();
    }

    private List<AlertLog> save(List<ReachedTarget> reachedTargets) {
        try {
            return new TransactionTemplate(transactionManager).execute(
                    status -> reachedTargets.stream().map(this::store).toList());
        } catch (DataAccessException e) {
            if (reachedTargets.size() > 1) {
                log.info("[알림] {}건 묶음 저장 실패로 한 건씩 다시 저장: {}",
                        reachedTargets.size(), e.getClass().getSimpleName());
                return reachedTargets.stream()
                        .flatMap(target -> save(List.of(target)).stream())
                        .toList();
            }
            log.warn("[알림] 저장 실패로 건너뜀: watchlistId={}, reason={}",
                    reachedTargets.get(0).watchlist().getId(), e.getClass().getSimpleName());
            return List.of();
        }
    }

    private AlertLog store(ReachedTarget target) {
        Watchlist watchlist = target.watchlist();
        PriceHistory triggerPh = target.price();
        AlertLog alertLog = alertLogRepository.save(
                AlertLog.builder()
                        .watchlist(watchlist)
                        .triggeredPrice(triggerPh.getPrice())
                        .source(triggerPh.getSource())
                        .build());
        eventPublisher.publishEvent(new PriceAlertTriggeredEvent(
                alertLog.getId(),
                watchlist.getMember().getEmail(),
                watchlist.getCourse().getId(),
                watchlist.getCourse().getName(),
                triggerPh.getPrice(),
                watchlist.getTargetPrice(),
                triggerPh.getSource().getName()));
        return alertLog;
    }

    @Transactional(readOnly = true)
    public List<AlertResponse> getAlerts(Long memberId) {
        return alertLogRepository.findByMemberIdOrderBySentAtDesc(memberId)
                .stream()
                .map(AlertResponse::from)
                .toList();
    }

    @Transactional
    public void markRead(Long alertId, Long memberId) {
        AlertLog log = alertLogRepository.findById(alertId)
                .filter(a -> a.getWatchlist().getMember().getId().equals(memberId))
                .orElseThrow(() -> new com.membershipflow.common.exception.BusinessException(
                        com.membershipflow.common.exception.ErrorCode.WATCHLIST_NOT_FOUND));
        log.markRead();
    }

    private void sendWebSocketAlert(AlertLog alertLog) {
        Watchlist watchlist = alertLog.getWatchlist();
        Long memberId = watchlist.getMember().getId();
        try {
            messagingTemplate.convertAndSendToUser(
                    memberId.toString(),
                    "/queue/alert",
                    AlertResponse.from(alertLog));
        } catch (MessagingException e) {
            log.warn("[알림] 실시간 전달 실패: memberId={} alertLogId={}", memberId, alertLog.getId(), e);
            return;
        }
        log.info("[알림] memberId={} courseId={} price={}",
                memberId, watchlist.getCourse().getId(), alertLog.getTriggeredPrice());
    }

    private record ReachedTarget(Watchlist watchlist, PriceHistory price) {
    }
}
