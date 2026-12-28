package com.membershipflow.watchlist.service;

import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.entity.CrawlType;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.member.entity.Member;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.repository.PriceHistoryRepository;
import com.membershipflow.subscription.service.SubscriptionService;
import com.membershipflow.watchlist.entity.AlertLog;
import com.membershipflow.watchlist.entity.Watchlist;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import com.membershipflow.watchlist.repository.AlertLogRepository;
import com.membershipflow.watchlist.repository.WatchlistRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class AlertServiceTest {

    private static final long SUBSCRIBER_MEMBER_ID     = 1L;
    private static final long NON_SUBSCRIBER_MEMBER_ID = 2L;
    private static final long COURSE_ID = 10L;

    @Mock WatchlistRepository    watchlistRepository;
    @Mock AlertLogRepository     alertLogRepository;
    @Mock PriceHistoryRepository priceHistoryRepository;
    @Mock SimpMessagingTemplate  messagingTemplate;
    @Mock SubscriptionService    subscriptionService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock PlatformTransactionManager transactionManager;

    @InjectMocks AlertService alertService;

    MembershipCourse course;
    CrawlSource source;
    CrawlSource anotherSource;
    CrawlSource thirdSource;

    @BeforeEach
    void setUp() {
        course = MembershipCourse.builder()
                .name("레이크사이드CC")
                .courseType(CourseType.GOLF).membershipType(MembershipType.REGULAR)
                .build();
        ReflectionTestUtils.setField(course, "id", COURSE_ID);

        source = CrawlSource.builder()
                .name("동부회원권").baseUrl("http://dbm-market.co.kr")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        anotherSource = CrawlSource.builder()
                .name("동아골프").baseUrl("https://example.com")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
        thirdSource = CrawlSource.builder()
                .name("쿨거래").baseUrl("https://example.org")
                .crawlType(CrawlType.JSOUP).active(true)
                .build();
    }

    private Watchlist watchlistOf(long memberId, long targetPrice) {
        Member member = Member.builder().id(memberId).email("m" + memberId + "@test.com").build();
        return Watchlist.builder()
                .member(member).course(course)
                .targetPrice(targetPrice).alertYn(true)
                .build();
    }

    private PriceHistory priceHistoryOf(long price) {
        return priceHistoryOf(source, price);
    }

    private PriceHistory priceHistoryOf(CrawlSource crawlSource, long price) {
        return PriceHistory.builder()
                .course(course).source(crawlSource)
                .price(price).collectedAt(LocalDateTime.now())
                .build();
    }

    @Test
    @DisplayName("비구독자의 관심종목은 목표가에 도달해도 알림을 발송하지 않는다 (#174)")
    void checkAndNotify_nonSubscriber_targetReached_doesNotNotify() {
        // given
        Watchlist watchlist = watchlistOf(NON_SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(NON_SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of());

        // when
        alertService.checkAndNotify();

        // then
        then(priceHistoryRepository).should(never())
                .findLatestPerSourceEntitiesByCourseIds(any());
        then(alertLogRepository).should(never()).save(any());
        then(messagingTemplate).should(never())
                .convertAndSendToUser(any(), any(), any());
    }

    @Test
    @DisplayName("구독자의 관심종목이 목표가에 도달하면 알림을 발송한다")
    void checkAndNotify_subscriber_targetReached_notifies() {
        // given
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(380_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L)), any()))
                .willReturn(List.of());
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        // when
        alertService.checkAndNotify();

        // then
        then(alertLogRepository).should().save(any());
        then(messagingTemplate).should()
                .convertAndSendToUser(eq(String.valueOf(SUBSCRIBER_MEMBER_ID)), any(), any());
    }

    @Test
    @DisplayName("한 거래소만 크게 낮은 가격으로는 목표가 알림을 발송하지 않는다 (#633)")
    void checkAndNotify_isolatedLowPrice_doesNotNotify() {
        givenSubscriberWatches(400_000_000L,
                priceHistoryOf(source, 490_000_000L),
                priceHistoryOf(anotherSource, 300_000_000L),
                priceHistoryOf(thirdSource, 525_000_000L));

        alertService.checkAndNotify();

        then(alertLogRepository).should(never()).save(any());
        then(messagingTemplate).should(never())
                .convertAndSendToUser(any(), any(), any());
    }

    @Test
    @DisplayName("크게 낮은 가격을 빼고 남은 최저가가 목표가에 도달하면 그 가격으로 알림을 발송한다 (#633)")
    void checkAndNotify_isolatedLowPrice_usesNextLowestPrice() {
        givenSubscriberWatches(500_000_000L,
                priceHistoryOf(source, 490_000_000L),
                priceHistoryOf(anotherSource, 300_000_000L),
                priceHistoryOf(thirdSource, 525_000_000L));
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        alertService.checkAndNotify();

        ArgumentCaptor<AlertLog> saved = ArgumentCaptor.forClass(AlertLog.class);
        then(alertLogRepository).should().save(saved.capture());
        assertThat(saved.getValue().getTriggeredPrice()).isEqualTo(490_000_000L);
        assertThat(saved.getValue().getSource()).isEqualTo(source);
    }

    private void givenSubscriberWatches(long targetPrice, PriceHistory... prices) {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, targetPrice);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(prices));
    }

    @Test
    @DisplayName("다음 날 수집이 전날보다 조금 일찍 끝나도 알림을 보내도록 23시간 안의 이력만 중복으로 본다")
    void checkAndNotify_looksBackLessThanOneDay() {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(380_000_000L)));
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        LocalDateTime before = LocalDateTime.now();

        alertService.checkAndNotify();

        ArgumentCaptor<LocalDateTime> after = ArgumentCaptor.forClass(LocalDateTime.class);
        then(alertLogRepository).should().findWatchlistIdsSentAfter(eq(List.of(101L)), after.capture());
        assertThat(after.getValue()).isBetween(before.minusHours(23), LocalDateTime.now().minusHours(23));
    }

    @Test
    @DisplayName("여러 관심종목의 구독 여부와 중복 알림 이력을 각각 한 번에 조회한다")
    void checkAndNotify_multipleTargets_usesBatchQueries() {
        // given
        Watchlist recentlyNotified = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        Watchlist notificationTarget = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(recentlyNotified, "id", 101L);
        ReflectionTestUtils.setField(notificationTarget, "id", 102L);

        given(watchlistRepository.findAllAlertEnabled())
                .willReturn(List.of(recentlyNotified, notificationTarget));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(380_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(
                eq(List.of(101L, 102L)), any()))
                .willReturn(List.of(101L));
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        // when
        alertService.checkAndNotify();

        // then
        then(subscriptionService).should()
                .getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID));
        then(alertLogRepository).should()
                .findWatchlistIdsSentAfter(eq(List.of(101L, 102L)), any());
        then(alertLogRepository).should().save(any());
        then(messagingTemplate).should()
                .convertAndSendToUser(eq(String.valueOf(SUBSCRIBER_MEMBER_ID)), any(), any());
    }

    @Test
    @DisplayName("최근 수집 거래소 가격이 높아도 다른 거래소 최신가가 목표가 이하면 알림을 발송한다")
    void checkAndNotify_otherSourceLowestPriceReached_notifies() {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 440_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(
                        priceHistoryOf(source, 450_000_000L),
                        priceHistoryOf(anotherSource, 438_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L)), any()))
                .willReturn(List.of());
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        alertService.checkAndNotify();

        ArgumentCaptor<com.membershipflow.watchlist.entity.AlertLog> captor =
                ArgumentCaptor.forClass(com.membershipflow.watchlist.entity.AlertLog.class);
        then(alertLogRepository).should().save(captor.capture());
        assertThat(captor.getValue().getTriggeredPrice()).isEqualTo(438_000_000L);
        assertThat(captor.getValue().getSource()).isSameAs(anotherSource);
        then(messagingTemplate).should()
                .convertAndSendToUser(eq(String.valueOf(SUBSCRIBER_MEMBER_ID)), any(), any());
    }

    @Test
    @DisplayName("모든 거래소 최신가가 목표가를 초과하면 알림을 발송하지 않는다")
    void checkAndNotify_allSourcePricesAboveTarget_doesNotNotify() {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 440_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(
                        priceHistoryOf(source, 450_000_000L),
                        priceHistoryOf(anotherSource, 445_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L)), any()))
                .willReturn(List.of());

        alertService.checkAndNotify();

        then(alertLogRepository).should(never()).save(any());
        then(messagingTemplate).should(never())
                .convertAndSendToUser(any(), any(), any());
    }

    @Test
    @DisplayName("목표가에 도달하면 메일 발송용 알림 이벤트를 회원 이메일과 가격 정보로 발행한다 (#527)")
    void checkAndNotify_targetReached_publishesMailEvent() {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(380_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L)), any()))
                .willReturn(List.of());
        given(alertLogRepository.save(any())).willAnswer(inv -> {
            com.membershipflow.watchlist.entity.AlertLog saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 501L);
            return saved;
        });

        alertService.checkAndNotify();

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        then(eventPublisher).should().publishEvent(captor.capture());
        assertThat(captor.getValue()).isEqualTo(new PriceAlertTriggeredEvent(
                501L, "m1@test.com", COURSE_ID, "레이크사이드CC",
                380_000_000L, 400_000_000L, "동부회원권"));
    }

    @Test
    @DisplayName("목표가에 도달하지 않으면 메일 발송용 알림 이벤트를 발행하지 않는다 (#527)")
    void checkAndNotify_targetNotReached_doesNotPublishMailEvent() {
        Watchlist watchlist = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        ReflectionTestUtils.setField(watchlist, "id", 101L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(watchlist));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(420_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L)), any()))
                .willReturn(List.of());

        alertService.checkAndNotify();

        then(eventPublisher).should(never()).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("한 회원에게 실시간 전달이 실패해도 다음 회원에게 전달한다 (#606)")
    void checkAndNotify_deliveryFails_notifiesNextMember() {
        long nextMemberId = 3L;
        Watchlist failing = watchlistOf(SUBSCRIBER_MEMBER_ID, 400_000_000L);
        Watchlist next = watchlistOf(nextMemberId, 400_000_000L);
        ReflectionTestUtils.setField(failing, "id", 101L);
        ReflectionTestUtils.setField(next, "id", 102L);
        given(watchlistRepository.findAllAlertEnabled()).willReturn(List.of(failing, next));
        given(subscriptionService.getSubscriberMemberIds(List.of(SUBSCRIBER_MEMBER_ID, nextMemberId)))
                .willReturn(Set.of(SUBSCRIBER_MEMBER_ID, nextMemberId));
        given(priceHistoryRepository.findLatestPerSourceEntitiesByCourseIds(List.of(COURSE_ID)))
                .willReturn(List.of(priceHistoryOf(380_000_000L)));
        given(alertLogRepository.findWatchlistIdsSentAfter(eq(List.of(101L, 102L)), any()))
                .willReturn(List.of());
        given(alertLogRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        willThrow(new MessageDeliveryException("closed")).given(messagingTemplate)
                .convertAndSendToUser(eq(String.valueOf(SUBSCRIBER_MEMBER_ID)), any(), any());

        alertService.checkAndNotify();

        then(messagingTemplate).should()
                .convertAndSendToUser(eq(String.valueOf(nextMemberId)), any(), any());
    }
}
