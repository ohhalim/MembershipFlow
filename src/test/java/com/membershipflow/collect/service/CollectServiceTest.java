package com.membershipflow.collect.service;

import com.membershipflow.collect.collector.CollectException;
import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.collector.CollectorRegistry;
import com.membershipflow.collect.collector.DongaHistoryCollector;
import com.membershipflow.collect.collector.DongaInfoCollector;
import com.membershipflow.collect.collector.PriceCollector;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CollectStatus;
import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CourseSourceMapping;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.entity.CrawlType;
import com.membershipflow.collect.repository.CollectRunRepository;
import com.membershipflow.collect.repository.CourseAliasRepository;
import com.membershipflow.collect.repository.CourseSourceMappingRepository;
import com.membershipflow.collect.repository.CrawlSourceRepository;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.monitoring.BatchHeartbeatService;
import com.membershipflow.course.entity.CourseInfo;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.repository.PriceHistoryRepository;
import com.membershipflow.watchlist.service.AlertService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class CollectServiceTest {

    @Mock CrawlSourceRepository      crawlSourceRepository;
    @Mock CourseAliasRepository       courseAliasRepository;
    @Mock CollectRunRepository        collectRunRepository;
    @Mock MembershipCourseRepository  membershipCourseRepository;
    @Mock CourseInfoRepository        courseInfoRepository;
    @Mock PriceHistoryRepository      priceHistoryRepository;
    @Mock CourseSourceMappingRepository courseSourceMappingRepository;
    @Mock CollectorRegistry           collectorRegistry;
    @Mock PriceCollector              collector;
    @Mock AlertService                alertService;
    @Mock AnomalyDetectionService     anomalyDetectionService;
    @Mock DongaHistoryCollector       dongaHistoryCollector;
    @Mock DongaInfoCollector          dongaInfoCollector;
    @Mock BatchHeartbeatService       batchHeartbeatService;
    @Mock org.springframework.context.ApplicationEventPublisher eventPublisher;

    CollectPersistenceService persistenceService;
    RecordingRetryPolicy retryPolicy;
    CollectService collectService;
    io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry;

    CrawlSource source;
    CollectRun  run;
    Throwable   secondRunFailure;

    @BeforeEach
    void setUp() {
        persistenceService = new CollectPersistenceService(
                courseAliasRepository,
                collectRunRepository,
                membershipCourseRepository,
                courseInfoRepository,
                priceHistoryRepository,
                courseSourceMappingRepository);
        meterRegistry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        retryPolicy = new RecordingRetryPolicy(List.of(Duration.ofMinutes(1), Duration.ofMinutes(5)), true);
        collectService = newCollectService(retryPolicy, meterRegistry);
        collectService.registerMetrics();

        source = CrawlSource.builder()
                .name("동부회원권").baseUrl("http://dbm-market.co.kr")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();

        run = CollectRun.builder().source(source).parserVersion("1.0").build();
    }

    @Test
    @DisplayName("수집 성공 시 price_history가 저장되고 collect_run이 SUCCESS로 업데이트된다")
    void collectOne_success_savesHistoryAndCompletesRun() {
        // given
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동부회원권");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        // 끝의 CC가 제거된 정규명으로 조회된다
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then
        ArgumentCaptor<List<PriceHistory>> captor = ArgumentCaptor.captor();
        then(priceHistoryRepository).should().saveAll(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0).getPrice()).isEqualTo(438_000_000L);

        InOrder order = inOrder(collector, priceHistoryRepository);
        order.verify(collector).collect();
        order.verify(priceHistoryRepository).saveAll(any());
    }

    @Test
    @DisplayName("수집 시 코스의 latest_price가 갱신된다 (#100)")
    void collectOne_success_updatesCourseLatestPrice() {
        // given — 아직 latest_price가 없는 신규 코스
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동부회원권");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then — 저장된 PriceHistory의 collectedAt/price로 코스의 latest_price가 채워진다
        ArgumentCaptor<List<PriceHistory>> captor = ArgumentCaptor.captor();
        then(priceHistoryRepository).should().saveAll(captor.capture());
        PriceHistory saved = captor.getValue().get(0);

        assertThat(course.getLatestPrice()).isEqualTo(438_000_000L);
        assertThat(course.getLatestPriceSource()).isEqualTo("동부회원권");
        assertThat(course.getLatestPriceAt()).isEqualTo(saved.getCollectedAt());
    }

    @Test
    @DisplayName("코스에 이미 더 최근에 수집된 latest_price가 있으면 이번 수집으로 덮어쓰지 않는다")
    void collectOne_courseAlreadyHasNewerLatestPrice_doesNotOverwrite() {
        // given — 코스에 미래 시점(아직 도래하지 않은) collectedAt 기준 최신가가 이미 있다고 가정
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동부회원권");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();
        java.time.LocalDateTime future = java.time.LocalDateTime.now().plusDays(1);
        course.updateLatestPrice(999_000_000L, "동아골프", future);

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then — 이번 수집(now())은 future보다 과거이므로 무시된다
        assertThat(course.getLatestPrice()).isEqualTo(999_000_000L);
        assertThat(course.getLatestPriceSource()).isEqualTo("동아골프");
        assertThat(course.getLatestPriceAt()).isEqualTo(future);
    }

    @Test
    @DisplayName("sourceKey가 없으면 course_source_mapping을 건드리지 않는다")
    void collectOne_noSourceKey_doesNotTouchMapping() {
        // given
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동부회원권");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then
        then(courseSourceMappingRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("sourceKey가 있고 매핑이 없으면 course_source_mapping을 신규 저장한다")
    void collectOne_withSourceKey_noExistingMapping_savesNewMapping() {
        // given — 동아골프, source_key="custid:code"
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동아골프", "10130:1103");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));
        given(courseSourceMappingRepository.findByCourseAndSource(course, source))
                .willReturn(Optional.empty());

        // when
        collectService.collectOne(source, collector);

        // then
        ArgumentCaptor<CourseSourceMapping> captor = ArgumentCaptor.captor();
        then(courseSourceMappingRepository).should().save(captor.capture());
        assertThat(captor.getValue().getSourceKey()).isEqualTo("10130:1103");
        assertThat(captor.getValue().getCourse()).isEqualTo(course);
        assertThat(captor.getValue().getSource()).isEqualTo(source);
    }

    @Test
    @DisplayName("sourceKey가 있고 매핑이 이미 있으면 기존 매핑의 sourceKey를 갱신한다")
    void collectOne_withSourceKey_existingMapping_updatesSourceKey() {
        // given
        CollectedPrice cp = new CollectedPrice(
                "레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동아골프", "10130:9999");

        MembershipCourse course = MembershipCourse.builder()
                .name("레이크사이드").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();
        CourseSourceMapping existing = CourseSourceMapping.builder()
                .course(course).source(source).sourceKey("10130:1103")
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크사이드", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));
        given(courseSourceMappingRepository.findByCourseAndSource(course, source))
                .willReturn(Optional.of(existing));

        // when
        collectService.collectOne(source, collector);

        // then — 새로 저장하지 않고 기존 엔티티를 갱신 (dirty checking)
        then(courseSourceMappingRepository).should(never()).save(any());
        assertThat(existing.getSourceKey()).isEqualTo("10130:9999");
    }

    @Test
    @DisplayName("신규 종목이면 membership_course에 자동 등록된다")
    void collectOne_newCourse_registersAutomatically() {
        // given
        CollectedPrice cp = new CollectedPrice(
                "신규골프장", "강원", CourseType.GOLF, MembershipType.REGULAR,
                18, 100_000_000L, "동부회원권");

        MembershipCourse newCourse = MembershipCourse.builder()
                .name("신규골프장").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).holes(18)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "신규골프장", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.empty());
        given(membershipCourseRepository.save(any())).willReturn(newCourse);

        // when
        collectService.collectOne(source, collector);

        // then
        then(membershipCourseRepository).should().save(any(MembershipCourse.class));
    }

    @Test
    @DisplayName("별칭(course_alias)에 등록된 원본명은 정식명·구분으로 치환되어 조회된다")
    void collectOne_aliasedName_resolvesToCanonical() {
        // given — 동아 원본 "88(팔팔)" → 정식명 88, REGULAR
        CollectedPrice cp = new CollectedPrice(
                "88(팔팔)", null, CourseType.GOLF, null,
                null, 438_000_000L, "동아골프");

        MembershipCourse course = MembershipCourse.builder()
                .name("88").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();

        given(courseAliasRepository.findAll()).willReturn(List.of(
                CourseAlias.builder()
                        .aliasName("88(팔팔)").canonicalName("88")
                        .membershipType(MembershipType.REGULAR)
                        .build()));
        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "88", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then — 새 코스를 만들지 않고 기존 정식 코스로 저장
        then(membershipCourseRepository).should(never()).save(any(MembershipCourse.class));
        ArgumentCaptor<List<PriceHistory>> captor = ArgumentCaptor.captor();
        then(priceHistoryRepository).should().saveAll(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0).getCourse().getName()).isEqualTo("88");
    }

    @Test
    @DisplayName("별칭에 회원권 종류가 지정되면 이름에서 추정한 종류보다 우선한다")
    void collectOne_aliasType_overridesCollectedType() {
        CollectedPrice cp = new CollectedPrice(
                "표기상개인", null, CourseType.GOLF, MembershipType.INDIVIDUAL,
                null, 100_000_000L, "테스트거래소");
        MembershipCourse course = MembershipCourse.builder()
                .name("정식회원권").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();

        given(courseAliasRepository.findAll()).willReturn(List.of(
                CourseAlias.builder()
                        .aliasName("표기상개인")
                        .canonicalName("정식회원권")
                        .membershipType(MembershipType.REGULAR)
                        .build()));
        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "정식회원권", CourseType.GOLF, MembershipType.REGULAR))
                .willReturn(Optional.of(course));

        collectService.collectOne(source, collector);

        then(membershipCourseRepository).should().findByNameAndCourseTypeAndMembershipType(
                "정식회원권", CourseType.GOLF, MembershipType.REGULAR);
        then(membershipCourseRepository).should(never()).save(any(MembershipCourse.class));
    }

    @Test
    @DisplayName("구분이 코스명 끝에 붙은 동아 원본명은 정규화되어 조회된다")
    void collectOne_trailingTypeToken_isNormalized() {
        // given — "경주신라주주" → (경주신라, SHAREHOLDER)
        CollectedPrice cp = new CollectedPrice(
                "경주신라주주", null, CourseType.GOLF, null,
                null, 100_000_000L, "동아골프");

        MembershipCourse course = MembershipCourse.builder()
                .name("경주신라").courseType(CourseType.GOLF)
                .membershipType(MembershipType.SHAREHOLDER)
                .build();

        given(collector.collect()).willReturn(List.of(cp));
        given(collectRunRepository.save(any())).willReturn(run);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "경주신라", CourseType.GOLF, MembershipType.SHAREHOLDER))
                .willReturn(Optional.of(course));

        // when
        collectService.collectOne(source, collector);

        // then
        then(membershipCourseRepository).should(never()).save(any(MembershipCourse.class));
    }

    @Test
    @DisplayName("수집기가 CollectException을 던지면 collect_run이 FAIL로 저장되고 price_history는 저장하지 않는다")
    void collectOne_collectorThrows_savesFailRun() {
        // given
        given(collector.collect()).willThrow(new CollectException("연결 실패"));
        given(collectRunRepository.save(any())).willReturn(run);

        // when
        collectService.collectOne(source, collector);

        // then
        then(priceHistoryRepository).should(never()).saveAll(any());

        ArgumentCaptor<CollectRun> runCaptor = ArgumentCaptor.captor();
        then(collectRunRepository).should(org.mockito.Mockito.times(2)).save(runCaptor.capture());
        CollectRun savedRun = runCaptor.getValue();
        assertThat(savedRun.getStatus()).isEqualTo(CollectStatus.FAIL);
        then(alertService).should(never()).checkAndNotify();
        then(eventPublisher).should(never()).publishEvent(any());
    }

    @Test
    @DisplayName("파싱 결과가 0건이면 collect_run을 FAIL로 기록하고 저장, 이벤트, 알림을 호출하지 않는다")
    void collectOne_emptyResult_savesFailRun(CapturedOutput output) {
        given(collector.collect()).willReturn(List.of());
        given(collectRunRepository.save(any())).willReturn(run);

        collectService.collectOne(source, collector);

        assertThat(run.getStatus()).isEqualTo(CollectStatus.FAIL);
        assertThat(run.getErrorMessage()).isEqualTo("수집 결과 없음: 가격 행 0건");
        then(priceHistoryRepository).should(never()).saveAll(any());
        then(eventPublisher).should(never()).publishEvent(any());
        then(alertService).should(never()).checkAndNotify();
        assertThat(output).contains("ERROR").contains("[동부회원권] 수집 실패: 수집 결과 없음: 가격 행 0건");
    }

    @Test
    @DisplayName("파싱 결과가 0건인 실패는 네트워크 오류가 아니므로 다시 시도하지 않는다")
    void collectAllWithRetry_emptyResult_doesNotRetry() {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willReturn(List.of());
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAllWithRetry();

        then(collector).should().collect();
        assertThat(retryPolicy.waited).isEmpty();
        assertThat(savedRunStatuses()).containsExactly(CollectStatus.FAIL);
    }

    @Test
    @DisplayName("수집 결과 저장이 실패하면 collect_run을 FAIL로 기록하고 알림을 호출하지 않는다")
    void collectOne_persistenceThrows_savesFailRunWithoutAlert() {
        // given
        given(collector.collect()).willReturn(List.of(samplePrice()));
        given(collectRunRepository.save(any())).willReturn(run);
        given(priceHistoryRepository.saveAll(any())).willThrow(new RuntimeException("DB 저장 실패"));

        // when
        collectService.collectOne(source, collector);

        // then
        assertThat(run.getStatus()).isEqualTo(CollectStatus.FAIL);
        then(alertService).should(never()).checkAndNotify();
        then(eventPublisher).should(never()).publishEvent(any());
    }

    @Test
    @DisplayName("출처 수집 결과 저장이 끝나면 가격 갱신 이벤트를 발행한다")
    void collectOne_saved_publishesPriceDataUpdatedEvent() {
        given(collector.collect()).willReturn(List.of(samplePrice()));
        given(collectRunRepository.save(any())).willReturn(run);

        collectService.collectOne(source, collector);

        then(eventPublisher).should().publishEvent(
                new com.membershipflow.price.event.PriceDataUpdatedEvent("동부회원권"));
    }

    @Test
    @DisplayName("동아 과거 시세 저장이 끝나면 가격 갱신 이벤트를 발행한다")
    void collectHistory_saved_publishesPriceDataUpdatedEvent() {
        CrawlSource donga = CrawlSource.builder()
                .name("동아골프").baseUrl("https://www.dongagolf.co.kr")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        given(crawlSourceRepository.findByName("동아골프")).willReturn(Optional.of(donga));
        given(dongaHistoryCollector.collectAll()).willReturn(List.of());

        collectService.collectHistory();

        then(eventPublisher).should().publishEvent(
                new com.membershipflow.price.event.PriceDataUpdatedEvent("동아골프"));
    }

    @Test
    @DisplayName("동아 과거 시세는 같은 코스의 날짜별 가격을 모두 저장한다")
    void collectHistory_sameCourseManyDays_savesAll() {
        CrawlSource donga = CrawlSource.builder()
                .name("동아골프").baseUrl("https://www.dongagolf.co.kr")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        MembershipCourse course = MembershipCourse.builder()
                .name("가야").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();
        java.time.LocalDateTime day = java.time.LocalDateTime.of(2026, 12, 1, 7, 0);
        given(crawlSourceRepository.findByName("동아골프")).willReturn(Optional.of(donga));
        given(dongaHistoryCollector.collectAll()).willReturn(List.of(
                new DongaHistoryCollector.HistoricalPrice("가야", CourseType.GOLF, null, 88_000_000L, day),
                new DongaHistoryCollector.HistoricalPrice("가야", CourseType.GOLF, null, 89_000_000L, day.plusDays(1))));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "가야", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(course));

        assertThat(collectService.collectHistory()).isEqualTo(2);
    }

    @Test
    @DisplayName("동아 과거 시세의 0 이하 가격은 저장하지 않고 건수를 경고로 남긴다")
    void collectHistory_nonPositivePrice_isNotSaved(CapturedOutput output) {
        CrawlSource donga = CrawlSource.builder()
                .name("동아골프").baseUrl("https://www.dongagolf.co.kr")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        MembershipCourse course = MembershipCourse.builder()
                .name("가야").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();
        java.time.LocalDateTime day = java.time.LocalDateTime.of(2026, 12, 1, 7, 0);
        given(crawlSourceRepository.findByName("동아골프")).willReturn(Optional.of(donga));
        given(dongaHistoryCollector.collectAll()).willReturn(List.of(
                new DongaHistoryCollector.HistoricalPrice("가야", CourseType.GOLF, null, 0L, day),
                new DongaHistoryCollector.HistoricalPrice("가야", CourseType.GOLF, null, 89_000_000L, day.plusDays(1))));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "가야", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(course));

        int saved = collectService.collectHistory();

        assertThat(saved).isEqualTo(1);
        ArgumentCaptor<List<PriceHistory>> captor = ArgumentCaptor.captor();
        then(priceHistoryRepository).should().saveAll(captor.capture());
        assertThat(captor.getValue()).extracting(PriceHistory::getPrice).containsExactly(89_000_000L);
        assertThat(output).contains("[동아히스토리] 0 이하 가격 저장 제외: 1건");
    }

    @Test
    @DisplayName("정기 수집에서 DNS 조회 실패로 실패한 출처는 1분 뒤 다시 수집하고, 성공하면 ERROR를 남기지 않는다")
    void collectAllWithRetry_networkFailureThenSuccess_retriesWithoutError(CapturedOutput output) {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect())
                .willThrow(dnsFailure())
                .willReturn(List.of(samplePrice()));
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAllWithRetry();

        then(collector).should(org.mockito.Mockito.times(2)).collect();
        assertThat(retryPolicy.waited).containsExactly(Duration.ofMinutes(1));
        assertThat(savedRunStatuses()).containsExactly(CollectStatus.FAIL, CollectStatus.SUCCESS);
        then(alertService).should().checkAndNotify();
        then(anomalyDetectionService).should().checkPriceOutliers();
        assertThat(output).contains("네트워크 오류로 다시 시도 예정", "UnknownHostException: www.dbm-market.co.kr");
        assertThat(output).doesNotContain("수집 실패: ");
    }

    @Test
    @DisplayName("재시도까지 모두 네트워크 오류면 마지막 실패만 ERROR로 남기고 이상치 탐지는 재시도 뒤에 한 번 실행한다")
    void collectAllWithRetry_networkFailureEveryTime_logsErrorOnlyOnLastAttempt(CapturedOutput output) {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willThrow(dnsFailure());
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAllWithRetry();

        then(collector).should(org.mockito.Mockito.times(3)).collect();
        assertThat(retryPolicy.waited).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(5));
        assertThat(savedRunStatuses()).containsExactly(CollectStatus.FAIL, CollectStatus.FAIL, CollectStatus.FAIL);
        assertThat(output.getOut().split("수집 실패: ", -1)).hasSize(2);
        InOrder order = inOrder(collector, anomalyDetectionService);
        order.verify(collector, org.mockito.Mockito.times(3)).collect();
        order.verify(anomalyDetectionService).checkPriceOutliers();
    }

    @Test
    @DisplayName("네트워크 오류가 아닌 수집 실패는 다시 시도하지 않고 바로 ERROR로 남긴다")
    void collectAllWithRetry_parseFailure_doesNotRetry(CapturedOutput output) {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willThrow(new CollectException("동부회원권 파싱 실패: 행 없음"));
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAllWithRetry();

        then(collector).should().collect();
        assertThat(retryPolicy.waited).isEmpty();
        assertThat(output).contains("수집 실패: 동부회원권 파싱 실패: 행 없음");
    }

    @Test
    @DisplayName("수동 수집은 네트워크 오류여도 다시 시도하지 않고 바로 ERROR로 남긴다")
    void collectAll_networkFailure_doesNotRetry(CapturedOutput output) {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willThrow(dnsFailure());
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAll();

        then(collector).should().collect();
        assertThat(retryPolicy.waited).isEmpty();
        assertThat(output).contains("수집 실패: 동부회원권 HTML 요청 실패");
    }

    @Test
    @DisplayName("재시도 대기가 중단되면 남은 출처를 ERROR로 남기고 더 시도하지 않는다")
    void collectAllWithRetry_waitInterrupted_logsRemainingSources(CapturedOutput output) {
        RecordingRetryPolicy interrupted = new RecordingRetryPolicy(List.of(Duration.ofMinutes(1)), false);
        CollectService service = newCollectService(interrupted, meterRegistry);
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willThrow(dnsFailure());
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        service.collectAllWithRetry();

        then(collector).should().collect();
        assertThat(output).contains("수집 재시도 대기 중단으로 미수집 출처 남음: [동부회원권]");
    }

    private DongaInfoCollector.CollectedCourseInfo sampleInfo(String courseName, String address) {
        return new DongaInfoCollector.CollectedCourseInfo(
                courseName, address,
                "회원권 소개", "코스 소개", "시세 흐름 및 향후 전망",
                List.of(new DongaInfoCollector.GreenFee("정회원", 68_000L, 73_000L)),
                "1캐디 4백 - 150,000 (1팀당)", "100,000(1대당)");
    }

    @Test
    @DisplayName("부가정보 수집 시 정규명이 일치하는 모든 코스에 CourseInfo가 upsert되고 region이 채워진다")
    void collectCourseInfo_upsertsAllMatchedCoursesAndFillsRegion() {
        // given — 가야일반 링크 하나가 가야(REGULAR/PREFERRED) 두 코스에 매칭
        MembershipCourse regular = MembershipCourse.builder()
                .name("가야").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();
        MembershipCourse preferred = MembershipCourse.builder()
                .name("가야").courseType(CourseType.GOLF)
                .membershipType(MembershipType.PREFERRED).build();

        given(dongaInfoCollector.collectAll())
                .willReturn(List.of(sampleInfo("가야일반", "경상남도 김해시 삼안로 148")));
        given(membershipCourseRepository.findAllByNameAndCourseType("가야", CourseType.GOLF))
                .willReturn(List.of(regular, preferred));
        given(courseInfoRepository.findByCourseId(any())).willReturn(Optional.empty());

        // when
        int upserted = collectService.collectCourseInfo();

        // then
        assertThat(upserted).isEqualTo(2);
        assertThat(regular.getRegion()).isEqualTo("경남");
        assertThat(preferred.getRegion()).isEqualTo("경남");

        ArgumentCaptor<CourseInfo> captor = ArgumentCaptor.captor();
        then(courseInfoRepository).should(org.mockito.Mockito.times(2)).save(captor.capture());
        CourseInfo saved = captor.getValue();
        assertThat(saved.getAddress()).isEqualTo("경상남도 김해시 삼안로 148");
        assertThat(saved.getGreenFees()).contains("\"grade\":\"정회원\"").contains("68000").contains("73000");
        assertThat(saved.getCaddieFee()).isEqualTo("1캐디 4백 - 150,000 (1팀당)");
    }

    @Test
    @DisplayName("기존 region이 있는 코스는 덮어쓰지 않는다")
    void collectCourseInfo_existingRegion_isPreserved() {
        // given — 이미 region이 "서울"인 코스
        MembershipCourse course = MembershipCourse.builder()
                .name("가야").region("서울").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();

        given(dongaInfoCollector.collectAll())
                .willReturn(List.of(sampleInfo("가야일반", "경상남도 김해시 삼안로 148")));
        given(membershipCourseRepository.findAllByNameAndCourseType("가야", CourseType.GOLF))
                .willReturn(List.of(course));
        given(courseInfoRepository.findByCourseId(any())).willReturn(Optional.empty());

        // when
        collectService.collectCourseInfo();

        // then
        assertThat(course.getRegion()).isEqualTo("서울");
    }

    @Test
    @DisplayName("이미 CourseInfo가 있으면 새로 만들지 않고 갱신한다")
    void collectCourseInfo_existingInfo_isUpdatedNotDuplicated() {
        // given
        MembershipCourse course = MembershipCourse.builder()
                .name("가야").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();
        CourseInfo existing = CourseInfo.builder()
                .courseId(course.getId()).address("옛 주소").build();

        given(dongaInfoCollector.collectAll())
                .willReturn(List.of(sampleInfo("가야일반", "경상남도 김해시 삼안로 148")));
        given(membershipCourseRepository.findAllByNameAndCourseType("가야", CourseType.GOLF))
                .willReturn(List.of(course));
        given(courseInfoRepository.findByCourseId(any())).willReturn(Optional.of(existing));

        // when
        int upserted = collectService.collectCourseInfo();

        // then — save 없이 기존 엔티티 필드만 갱신 (dirty checking)
        assertThat(upserted).isEqualTo(1);
        then(courseInfoRepository).should(never()).save(any());
        assertThat(existing.getAddress()).isEqualTo("경상남도 김해시 삼안로 148");
        assertThat(existing.getMembershipIntro()).isEqualTo("회원권 소개");
    }

    @Test
    @DisplayName("매칭되는 코스가 없으면 신규 코스를 등록하지 않고 건너뛴다")
    void collectCourseInfo_noMatchedCourse_registersNothing() {
        // given
        given(dongaInfoCollector.collectAll())
                .willReturn(List.of(sampleInfo("미등록골프장", "경기도 광주시 어딘가 1")));
        given(membershipCourseRepository.findAllByNameAndCourseType("미등록골프장", CourseType.GOLF))
                .willReturn(List.of());

        // when
        int upserted = collectService.collectCourseInfo();

        // then — 정보 수집이 코스를 만들면 안 됨
        assertThat(upserted).isZero();
        then(membershipCourseRepository).should(never()).save(any(MembershipCourse.class));
        then(courseInfoRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("부가정보 코스 매칭도 alias 경로로 정규화된다")
    void collectCourseInfo_aliasedName_resolvesToCanonical() {
        // given — "88(팔팔)" → alias → "88"
        MembershipCourse course = MembershipCourse.builder()
                .name("88").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR).build();

        given(courseAliasRepository.findAll()).willReturn(List.of(
                CourseAlias.builder()
                        .aliasName("88(팔팔)").canonicalName("88")
                        .membershipType(MembershipType.REGULAR)
                        .build()));
        given(dongaInfoCollector.collectAll())
                .willReturn(List.of(sampleInfo("88(팔팔)", "경기도 용인시 기흥구 석성로521번길 169")));
        given(membershipCourseRepository.findAllByNameAndCourseType("88", CourseType.GOLF))
                .willReturn(List.of(course));
        given(courseInfoRepository.findByCourseId(any())).willReturn(Optional.empty());

        // when
        int upserted = collectService.collectCourseInfo();

        // then
        assertThat(upserted).isEqualTo(1);
        assertThat(course.getRegion()).isEqualTo("경기");
        then(courseInfoRepository).should().save(any(CourseInfo.class));
    }

    @Test
    @DisplayName("collectAll은 active=true 소스만 수집한다")
    void collectAll_onlyActiveSourcesAreCollected() {
        // given
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(samplePrice());
        });
        given(collectRunRepository.save(any())).willReturn(run);

        // when
        collectService.collectAll();

        // then
        then(collector).should().collect();
        then(alertService).should().checkAndNotify();
    }

    @Test
    @DisplayName("목표가 알림은 재시도까지 모든 출처를 저장한 뒤 한 번만 확인한다")
    void collectAllWithRetry_checksAlertsOnceAfterEverySource() {
        PriceCollector retried = givenTwoSources();
        given(collector.collect()).willReturn(List.of(samplePrice()));
        given(retried.collect()).willThrow(dnsFailure()).willReturn(List.of(samplePrice()));

        collectService.collectAllWithRetry();

        InOrder order = inOrder(collector, retried, priceHistoryRepository, alertService);
        order.verify(collector).collect();
        order.verify(retried, org.mockito.Mockito.times(2)).collect();
        order.verify(priceHistoryRepository).saveAll(any());
        order.verify(alertService).checkAndNotify();
        then(alertService).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("저장에 성공한 출처가 없으면 지난 시세로 목표가 알림을 확인하지 않는다")
    void collectAll_nothingSaved_doesNotCheckAlerts() {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willThrow(new CollectException("동부회원권 파싱 실패: 행 없음"));
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

        collectService.collectAll();

        then(alertService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("수집기가 예상하지 못한 예외를 던져도 나머지 출처를 수집한다")
    void collectAll_unexpectedCollectorError_collectsRemainingSources(CapturedOutput output) {
        PriceCollector next = givenTwoSources();
        given(collector.collect()).willThrow(new IllegalStateException("예상 밖 응답"));
        given(next.collect()).willReturn(List.of(samplePrice()));

        collectService.collectAll();

        assertThat(savedRunStatuses()).containsExactly(CollectStatus.FAIL, CollectStatus.SUCCESS);
        assertThat(output).contains("수집 실패: 예상 밖 응답");
        then(alertService).should().checkAndNotify();
    }

    @Test
    @DisplayName("알림 확인이나 급감 확인이 실패해도 나머지 수집과 마무리를 진행한다")
    void collectAll_followUpFailure_finishesRun(CapturedOutput output) {
        PriceCollector next = givenTwoSources();
        given(collector.collect()).willReturn(List.of(samplePrice()));
        given(next.collect()).willReturn(List.of(samplePrice()));
        org.mockito.BDDMockito.willThrow(new IllegalStateException("급감 조회 실패"))
                .given(anomalyDetectionService).checkCollectDrop(any(), any());
        org.mockito.BDDMockito.willThrow(new IllegalStateException("알림 저장 실패"))
                .given(alertService).checkAndNotify();

        collectService.collectAll();

        then(next).should().collect();
        then(anomalyDetectionService).should().checkPriceOutliers();
        then(batchHeartbeatService).should().recordSuccess(
                org.mockito.ArgumentMatchers.eq(BatchHeartbeatService.COLLECT_BATCH),
                org.mockito.ArgumentMatchers.anyLong());
        assertThat(output).contains("수집량 급감 확인 실패", "목표가 알림 확인 실패");
    }

    private PriceCollector givenTwoSources() {
        CrawlSource second = CrawlSource.builder()
                .name("동아골프").baseUrl("https://example.com")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        PriceCollector secondCollector = org.mockito.Mockito.mock(PriceCollector.class);
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source, second));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collectorRegistry.find("동아골프")).willReturn(Optional.of(secondCollector));
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));
        return secondCollector;
    }

    @Test
    @DisplayName("수집이 진행 중일 때 들어온 수동 수집은 거절하고 알림을 한 번만 보낸다")
    void collectAll_whileRunning_isRejected() {
        givenSecondRunDuringFirst(collectService::collectAll);

        collectService.collectAllWithRetry();

        assertThat(secondRunFailure).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode().getCode()).isEqualTo("COLLECT_IN_PROGRESS"));
        then(collector).should().collect();
        then(alertService).should().checkAndNotify();
    }

    @Test
    @DisplayName("수집이 진행 중일 때 들어온 정기 수집은 예외 없이 경고를 남기고 건너뛴다")
    void collectAllWithRetry_whileRunning_isSkippedWithWarning(CapturedOutput output) {
        givenSecondRunDuringFirst(collectService::collectAllWithRetry);

        collectService.collectAll();

        assertThat(secondRunFailure).isNull();
        assertThat(output).contains("진행 중인 수집이 있어 정기 수집 건너뜀");
        then(collector).should().collect();
        then(alertService).should().checkAndNotify();
    }

    @Test
    @DisplayName("수집이 예외로 끝나도 다음 수집을 실행한다")
    void collectAll_afterFailure_runsAgain() {
        given(crawlSourceRepository.findAllByActiveTrue())
                .willThrow(new IllegalStateException("DB 연결 실패"))
                .willReturn(List.of());

        assertThat(catchThrowable(collectService::collectAll)).hasMessage("DB 연결 실패");
        collectService.collectAll();

        then(anomalyDetectionService).should().checkPriceOutliers();
    }

    @Test
    @DisplayName("collectAll() 완료 시 하트비트 게이지가 현재 시각으로 갱신된다 (#188)")
    void collectAll_completes_updatesHeartbeatGauge() {
        // given
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collector.collect()).willReturn(List.of(samplePrice()));
        given(collectRunRepository.save(any())).willReturn(run);

        long before = java.time.Instant.now().getEpochSecond();

        // when
        collectService.collectAll();

        // then
        double gaugeValue = meterRegistry.get("collect_last_run_timestamp_seconds").gauge().value();
        assertThat(gaugeValue).isGreaterThanOrEqualTo(before);
        then(batchHeartbeatService).should().recordSuccess(
                org.mockito.ArgumentMatchers.eq(BatchHeartbeatService.COLLECT_BATCH),
                org.mockito.ArgumentMatchers.longThat(value -> value >= before));
    }

    @Test
    @DisplayName("시작 시 저장된 수집 성공 시각을 하트비트 게이지에 복원한다 (#303)")
    void registerMetrics_restoresPersistedHeartbeat() {
        // given
        long persisted = 1_786_744_815L;
        io.micrometer.core.instrument.simple.SimpleMeterRegistry restoredRegistry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        given(batchHeartbeatService.lastSuccessEpochSeconds(
                BatchHeartbeatService.COLLECT_BATCH)).willReturn(persisted);
        CollectService restored = newCollectService(retryPolicy, restoredRegistry);

        // when
        restored.registerMetrics();

        // then
        assertThat(restoredRegistry.get("collect_last_run_timestamp_seconds").gauge().value())
                .isEqualTo(persisted);
    }

    private CollectService newCollectService(CollectRetryPolicy policy,
                                             io.micrometer.core.instrument.MeterRegistry registry) {
        return new CollectService(
                crawlSourceRepository,
                collectorRegistry,
                alertService,
                anomalyDetectionService,
                dongaHistoryCollector,
                dongaInfoCollector,
                persistenceService,
                registry,
                batchHeartbeatService,
                policy,
                eventPublisher);
    }

    private void givenSecondRunDuringFirst(Runnable secondRun) {
        given(crawlSourceRepository.findAllByActiveTrue()).willReturn(List.of(source));
        given(collectorRegistry.find("동부회원권")).willReturn(Optional.of(collector));
        given(collectRunRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));
        given(collector.collect())
                .willAnswer(invocation -> {
                    secondRunFailure = CompletableFuture.supplyAsync(() -> catchThrowable(secondRun::run))
                            .get(5, TimeUnit.SECONDS);
                    return List.of(samplePrice());
                })
                .willReturn(List.of(samplePrice()));
    }

    private static CollectedPrice samplePrice() {
        return new CollectedPrice("레이크사이드CC", "경기", CourseType.GOLF, MembershipType.REGULAR,
                18, 438_000_000L, "동부회원권");
    }

    private static CollectException dnsFailure() {
        return new CollectException("동부회원권 HTML 요청 실패",
                new UnknownHostException("www.dbm-market.co.kr"));
    }

    private List<CollectStatus> savedRunStatuses() {
        ArgumentCaptor<CollectRun> captor = ArgumentCaptor.captor();
        then(collectRunRepository).should(org.mockito.Mockito.atLeastOnce()).save(captor.capture());
        List<CollectRun> distinct = new ArrayList<>();
        for (CollectRun saved : captor.getAllValues()) {
            if (distinct.stream().noneMatch(existing -> existing == saved)) {
                distinct.add(saved);
            }
        }
        return distinct.stream().map(CollectRun::getStatus).toList();
    }

    static class RecordingRetryPolicy extends CollectRetryPolicy {

        final List<Duration> waited = new ArrayList<>();
        private final boolean completes;

        RecordingRetryPolicy(List<Duration> delays, boolean completes) {
            super(delays);
            this.completes = completes;
        }

        @Override
        public boolean await(Duration delay) {
            waited.add(delay);
            return completes;
        }
    }
}
