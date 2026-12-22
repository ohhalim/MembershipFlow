package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.OAuth2Provider;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.subscription.entity.BillingCycle;
import com.membershipflow.subscription.entity.PaddleCheckoutAttempt;
import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionPlan;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.PaymentHistoryRepository;
import com.membershipflow.subscription.repository.PaymentWebhookEventRepository;
import com.membershipflow.subscription.repository.SubscriptionPlanRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "paddle.monthly-price-id=pri_monthly")
@Testcontainers(disabledWithoutDocker = true)
class PaddleCompletionConcurrencyTest {

    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @MockitoBean
    PaddleWebhookVerifier verifier;
    @Autowired
    PaddleWebhookService webhookService;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    MemberRepository memberRepository;
    @Autowired
    SubscriptionPlanRepository planRepository;
    @Autowired
    SubscriptionRepository subscriptionRepository;
    @Autowired
    PaddleCheckoutAttemptRepository attemptRepository;
    @Autowired
    PaymentHistoryRepository paymentHistoryRepository;
    @Autowired
    PaymentWebhookEventRepository webhookEventRepository;

    @AfterEach
    void tearDown() {
        webhookEventRepository.deleteAll();
        paymentHistoryRepository.deleteAll();
        attemptRepository.deleteAll();
        subscriptionRepository.deleteAll();
        memberRepository.deleteAll();
    }

    @Test
    @DisplayName("먼저 처리 중인 결제 완료가 끝난 뒤 활성 구독을 확인하고 두 번째 결제 완료를 거절한다")
    void secondCompletion_waitsForFirstAndIsRefused() throws Exception {
        Member member = saveMember();
        SubscriptionPlan plan = monthlyPlan();
        LocalDateTime endedAt = LocalDateTime.now().minusDays(1).withNano(0);
        Subscription ended = Subscription.paddle(
                member, plan, "ctm_old", "sub_old", endedAt.minusMonths(1), endedAt);
        ended.syncPaddleCanceled(endedAt, endedAt);
        subscriptionRepository.save(ended);
        String first = completedEvent("1", member, plan, saveAttempt(
                member, plan, "txn_1", LocalDateTime.now().minusHours(1)));
        String second = completedEvent("2", member, plan, saveAttempt(
                member, plan, "txn_2", LocalDateTime.now()));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> secondResult = transactionTemplate.execute(status -> {
                webhookService.handle(first, "signature");
                subscriptionRepository.flush();
                Future<Boolean> waiting = executor.submit(() -> isApplied(second));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(TimeoutException.class);
                return waiting;
            });

            assertThat(secondResult.get(30, TimeUnit.SECONDS)).isFalse();
        } finally {
            executor.shutdownNow();
        }

        Subscription subscription = subscriptionRepository.findByMemberId(member.getId()).orElseThrow();
        assertThat(subscription.getExternalSubscriptionId()).isEqualTo("sub_1");
        assertThat(paymentHistoryRepository.findAll())
                .extracting(PaymentHistory::getExternalTransactionId)
                .containsExactly("txn_1");
    }

    @RepeatedTest(3)
    @DisplayName("첫 구독 회원의 결제 완료 두 건이 동시에 와도 한 건만 구독에 반영한다")
    void simultaneousCompletions_withoutSubscription_applyOnlyOne() throws Exception {
        Member member = saveMember();
        SubscriptionPlan plan = monthlyPlan();
        List<String> events = List.of(
                completedEvent("1", member, plan, saveAttempt(
                        member, plan, "txn_1", LocalDateTime.now().minusHours(1))),
                completedEvent("2", member, plan, saveAttempt(
                        member, plan, "txn_2", LocalDateTime.now())));

        List<Boolean> applied = handleTogether(events);

        assertThat(applied).containsExactlyInAnyOrder(true, false);
        assertThat(subscriptionRepository.count()).isEqualTo(1);
        assertThat(paymentHistoryRepository.count()).isEqualTo(1);

        String refused = events.get(applied.indexOf(false));
        assertThatThrownBy(() -> webhookService.handle(refused, "signature"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.SUBSCRIPTION_ALREADY_EXISTS));
    }

    @Test
    @DisplayName("재사용 시간이 지난 결제 시도도 결제 완료 이벤트를 구독과 결제 내역에 저장한다")
    void completionAfterReuseWindow_isPersisted() {
        Member member = saveMember();
        SubscriptionPlan plan = monthlyPlan();
        String event = completedEvent("1", member, plan,
                saveAttempt(member, plan, "txn_1", LocalDateTime.now().minusHours(2)));

        webhookService.handle(event, "signature");

        Subscription subscription = subscriptionRepository.findByMemberId(member.getId()).orElseThrow();
        assertThat(subscription.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(paymentHistoryRepository.findByExternalTransactionId("txn_1")).isPresent();
    }

    private List<Boolean> handleTogether(List<String> events) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(events.size());
        CountDownLatch ready = new CountDownLatch(events.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (String event : events) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return isApplied(event);
                }));
            }
            ready.await();
            start.countDown();
            List<Boolean> results = new ArrayList<>();
            for (Future<Boolean> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private boolean isApplied(String event) {
        try {
            webhookService.handle(event, "signature");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Member saveMember() {
        return memberRepository.save(Member.builder()
                .email("paddle-race@test.com")
                .provider(OAuth2Provider.GOOGLE)
                .providerId("paddle-race")
                .build());
    }

    private SubscriptionPlan monthlyPlan() {
        return planRepository.findAllByActiveTrueOrderById().stream()
                .filter(plan -> plan.getBillingCycle() == BillingCycle.MONTHLY)
                .findFirst()
                .orElseThrow();
    }

    private PaddleCheckoutAttempt saveAttempt(Member member, SubscriptionPlan plan,
                                              String transactionId, LocalDateTime createdAt) {
        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(member, plan, createdAt);
        attempt.attachTransaction(transactionId);
        return attemptRepository.save(attempt);
    }

    private String completedEvent(String suffix, Member member, SubscriptionPlan plan,
                                  PaddleCheckoutAttempt attempt) {
        return """
                {
                  "event_id":"evt_%1$s",
                  "event_type":"transaction.completed",
                  "occurred_at":"%2$s",
                  "data":{
                    "id":"txn_%1$s",
                    "status":"completed",
                    "customer_id":"ctm_%1$s",
                    "subscription_id":"sub_%1$s",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "custom_data":{
                      "checkout_attempt_id":"%3$s",
                      "member_id":%4$d,
                      "plan_id":%5$d
                    },
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "details":{"totals":{"grand_total":"%6$d"}}
                  }
                }
                """.formatted(suffix, LocalDateTime.now().atZone(SERVICE_ZONE).toOffsetDateTime(),
                attempt.getId(), member.getId(), plan.getId(), plan.getPrice());
    }
}
