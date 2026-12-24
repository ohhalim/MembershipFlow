package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.service.MemberWithdrawalService;
import com.membershipflow.subscription.client.PaddlePaymentsClient;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import com.membershipflow.subscription.scheduler.PaddleCancellationScheduler;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = "paddle.monthly-price-id=pri_monthly")
@Testcontainers(disabledWithoutDocker = true)
class PaddleRefundCancellationMySqlTest {

    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @MockitoBean
    PaddleWebhookVerifier verifier;
    @MockitoBean
    PaddlePaymentsClient paymentsClient;
    @Autowired
    PaddleWebhookHandler handler;
    @Autowired
    PaddleCancellationScheduler scheduler;
    @Autowired
    MemberWithdrawalService withdrawalService;
    @Autowired
    SubscriptionRepository subscriptionRepository;
    @Autowired
    PaddleCheckoutAttemptRepository attemptRepository;
    @Autowired
    TransactionTemplate transaction;
    @Autowired
    JdbcTemplate jdbc;

    private final LocalDateTime now = LocalDateTime.now(SERVICE_ZONE).truncatedTo(ChronoUnit.SECONDS);
    private long memberId;
    private long planId;
    private int price;

    @BeforeEach
    void setUp() {
        for (String table : new String[]{"paddle_adjustment", "paddle_cancellation_request",
                "paddle_refused_payment", "payment_webhook_event", "payment_history",
                "paddle_checkout_attempt", "subscription", "member"}) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("INSERT INTO member (email, provider, provider_id, created_at, updated_at) "
                + "VALUES ('buyer@example.com', 'GOOGLE', 'google-refund', NOW(), NOW())");
        memberId = jdbc.queryForObject("SELECT id FROM member", Long.class);
        planId = jdbc.queryForObject("SELECT id FROM subscription_plan "
                + "WHERE billing_cycle = 'MONTHLY' AND active = 1", Long.class);
        price = jdbc.queryForObject("SELECT price FROM subscription_plan WHERE id = ?",
                Integer.class, planId);
    }

    @Test
    @DisplayName("해지에 실패한 구독은 웹훅이 다시 오지 않아도 성공할 때까지 해지를 재시도한다 (#607)")
    void failedCancellation_isRetriedUntilItSucceeds() {
        refundWithFailedCancellation();
        assertThat(cancellationRequests()).containsExactly("sub_1");

        scheduler.retryRequestedCancellations();
        assertThat(cancellationRequests()).containsExactly("sub_1");

        willDoNothing().given(paymentsClient).ensureSubscriptionCanceled("sub_1");
        scheduler.retryRequestedCancellations();
        assertThat(cancellationRequests()).isEmpty();

        clearInvocations(paymentsClient);
        scheduler.retryRequestedCancellations();
        then(paymentsClient).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("해지에 실패한 채 갱신 결제가 끝나면 낸 기간은 유지하고 다음 결제만 멈춘다 (#607)")
    void renewalAfterFailedCancellation_keepsPaidPeriodAndStopsNextPayment(CapturedOutput output) {
        refundWithFailedCancellation();
        LocalDateTime paidUntil = now.plusMonths(1);

        handle("evt_renewal", now.plusSeconds(1), renewal("txn_2", paidUntil));

        assertThat(hasAccess()).isTrue();
        assertThat(nextBillingAt()).isEqualTo(paidUntil);
        assertThat(output.getOut()).contains("ERROR").contains("환불한 Paddle 구독의 갱신 결제 완료");
        clearInvocations(paymentsClient);

        scheduler.retryRequestedCancellations();

        then(paymentsClient).should().ensureRenewalStopped("sub_1");
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());
        assertThat(cancellationRequests()).isEmpty();
        assertThat(hasAccess()).isTrue();
        assertThat(subscriptionStatus()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("갱신 결제가 끝난 뒤 환불 웹훅이 다시 와도 다음 결제를 멈춘다 (#607)")
    void redeliveredRefundAfterRenewal_stopsNextPayment() {
        String refund = refundWithFailedCancellation();
        handle("evt_renewal", now.plusSeconds(1), renewal("txn_2", now.plusMonths(1)));
        handle("evt_updated", now.plusSeconds(2), subscriptionEvent("active", now.plusMonths(1), null));
        assertThat(subscriptionStatus()).isEqualTo("ACTIVE");
        clearInvocations(paymentsClient);

        handle("evt_refund", now, refund);

        then(paymentsClient).should().ensureRenewalStopped("sub_1");
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());
        assertThat(processed("evt_refund")).isTrue();
        assertThat(cancellationRequests()).isEmpty();
        assertThat(hasAccess()).isTrue();
        assertThat(subscriptionStatus()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("환불과 해지를 마친 뒤 늦게 온 갱신 결제도 낸 기간의 이용을 연다 (#607)")
    void renewalDeliveredAfterCancellation_opensPaidPeriod() {
        insertSubscription();
        handle("evt_refund", now, refund("txn_1", "sub_1"));
        handle("evt_canceled", now, subscriptionEvent("canceled", null, null));
        assertThat(hasAccess()).isFalse();

        handle("evt_renewal", now.minusSeconds(10), renewal("txn_2", now.plusMonths(1)));

        assertThat(hasAccess()).isTrue();
        assertThat(subscriptionStatus()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("해지 요청 중인 구독의 해지 이벤트는 낸 기간을 줄이지 않고 요청을 지운다 (#607)")
    void canceledEventWhileRequested_keepsPaidPeriod() {
        refundWithFailedCancellation();
        handle("evt_renewal", now.plusSeconds(1), renewal("txn_2", now.plusMonths(1)));

        handle("evt_canceled", now.plusSeconds(2), subscriptionEvent("canceled", null, null));

        assertThat(hasAccess()).isTrue();
        assertThat(cancellationRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("해지 예약 이벤트는 요청 뒤에 생긴 것만 해지 요청을 지운다 (#607)")
    void scheduledCancelEvent_clearsOnlyEarlierRequest(boolean afterRequest) {
        refundWithFailedCancellation();
        LocalDateTime occurredAt = afterRequest ? now.plusMinutes(5) : now.minusMinutes(5);

        handle("evt_updated", occurredAt, subscriptionEvent("active", null, now.plusDays(20)));

        assertThat(cancellationRequests()).hasSize(afterRequest ? 0 : 1);
        assertThat(hasAccess()).isFalse();
    }

    @Test
    @DisplayName("탈퇴한 회원의 구독은 갱신 결제나 구독 변경 이벤트로 되살아나지 않고 바로 해지한다 (#607)")
    void withdrawnMember_isNotRevivedByRenewal(CapturedOutput output) {
        refundWithFailedCancellation();
        withdrawalService.withdraw(memberId);

        handle("evt_renewal", now.plusSeconds(1), renewal("txn_2", now.plusMonths(1)));
        handle("evt_updated", now.plusSeconds(2), subscriptionEvent("active", now.plusMonths(1), null));

        assertThat(subscriptionStatus()).isEqualTo("CANCELLED");
        assertThat(hasAccess()).isFalse();
        assertThat(paymentStatus("txn_2")).isEqualTo("SUCCESS");
        assertThat(output.getOut()).contains("탈퇴한 회원의 Paddle 갱신 결제 완료");

        clearInvocations(paymentsClient);
        willDoNothing().given(paymentsClient).ensureSubscriptionCanceled("sub_1");
        scheduler.retryRequestedCancellations();

        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
        assertThat(cancellationRequests()).isEmpty();
    }

    @Test
    @DisplayName("이중 결제로 거절한 결제를 환불하면 그 구독만 해지하고 쓰던 구독은 유지한다 (#607)")
    void refundOfRefusedPayment_cancelsItsSubscription(CapturedOutput output) {
        refuseSecondPayment();

        handle("evt_refund", now, refund("txn_2", "sub_2"));

        then(paymentsClient).should().ensureSubscriptionCanceled("sub_2");
        then(paymentsClient).should(never()).ensureSubscriptionCanceled("sub_1");
        assertThat(processed("evt_refund")).isTrue();
        assertThat(cancellationRequests()).isEmpty();
        assertThat(hasAccess()).isTrue();
        assertThat(output.getOut()).contains("Paddle 반영하지 않은 결제의 전액 환불, 구독 해지");
    }

    @Test
    @DisplayName("거절한 결제를 나눠 환불하면 합계가 결제액에 이를 때 구독을 해지한다 (#607)")
    void partialRefundsOfRefusedPayment_cancelWhenSumReachesWholeAmount() {
        refuseSecondPayment();

        handle("evt_1", now, adjustment("adj_1", "partial", price - 1000, "txn_2", "sub_2"));
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());

        handle("evt_2", now, adjustment("adj_2", "partial", 1000, "txn_2", "sub_2"));
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_2");
    }

    @Test
    @DisplayName("거절했다가 전액 환불한 결제가 다시 와도 이용을 열지 않는다 (#607)")
    void redeliveredRefusedPaymentAfterRefund_doesNotOpenAccess() {
        String second = refuseSecondPayment();
        handle("evt_refund", now, refund("txn_2", "sub_2"));
        jdbc.update("UPDATE subscription SET status = 'CANCELLED', next_billing_at = ?", now.minusDays(1));

        handle("evt_second", now, second);

        assertThat(hasAccess()).isFalse();
        assertThat(processed("evt_second")).isTrue();
        assertThat(jdbc.queryForObject("SELECT external_subscription_id FROM subscription", String.class))
                .isEqualTo("sub_1");
        assertThat(payments()).containsExactly("txn_1");
    }

    @Test
    @DisplayName("탈퇴 뒤 완료돼 거절한 결제를 환불하면 그 구독을 해지한다 (#607)")
    void refundOfPaymentRefusedAfterWithdrawal_cancelsItsSubscription() {
        insertAttempt("attempt_1", "txn_1", now.minusDays(1));
        withdrawalService.withdraw(memberId);
        assertThatThrownBy(() -> handle("evt_late", now, firstPayment("txn_1", "sub_1", "attempt_1")))
                .isInstanceOf(BusinessException.class);

        handle("evt_refund", now, refund("txn_1", "sub_1"));

        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
        assertThat(processed("evt_refund")).isTrue();
    }

    @Test
    @DisplayName("거절 기록이 없으면 한 시간 동안은 늦은 결제를 기다리고, 지나면 구독을 해지한다 (#607)")
    void refundWithoutPaymentOrRefusal_waitsForPaymentThenCancels() {
        insertAttempt("attempt_1", "txn_1", now);
        String refund = refund("txn_1", "sub_1");
        assertThatThrownBy(() -> handle("evt_refund", now.minusMinutes(50), refund))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED));
        then(paymentsClient).shouldHaveNoInteractions();

        handle("evt_refund", now.minusMinutes(61), refund);
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");

        handle("evt_late", now, firstPayment("txn_1", "sub_1", "attempt_1"));
        assertThat(subscriptionRepository.count()).isZero();
        assertThat(payments()).isEmpty();
        assertThat(processed("evt_late")).isTrue();
    }

    @Test
    @DisplayName("기다리는 동안 결제가 늦게 오면 이용을 열었다가 환불 재전송에서 끝낸다 (#607)")
    void paymentArrivingWithinWait_isRecordedThenRefunded() {
        insertAttempt("attempt_1", "txn_1", now);
        String refund = refund("txn_1", "sub_1");
        assertThatThrownBy(() -> handle("evt_refund", now, refund)).isInstanceOf(BusinessException.class);

        handle("evt_late", now.minusSeconds(5), firstPayment("txn_1", "sub_1", "attempt_1"));
        assertThat(hasAccess()).isTrue();
        handle("evt_refund", now, refund);

        assertThat(hasAccess()).isFalse();
        assertThat(paymentStatus("txn_1")).isEqualTo("CANCELLED");
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
    }

    @Test
    @DisplayName("거절했던 결제가 다시 와 반영되는 중에 환불이 겹쳐도 이용이 남지 않는다 (#607)")
    void refundOverlappingAcceptedRedelivery_endsAccess() throws Exception {
        String second = refuseSecondPayment();
        jdbc.update("UPDATE subscription SET status = 'CANCELLED', next_billing_at = ?", now.minusDays(1));
        String refund = refund("txn_2", "sub_2");

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> overlapping = transaction.execute(status -> {
                attemptRepository.findByIdForUpdate("attempt_2");
                Future<?> waiting = executor.submit(() -> handle("evt_refund", now, refund));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(TimeoutException.class);
                handle("evt_second", now, second);
                return waiting;
            });
            assertThatThrownBy(() -> overlapping.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
        } finally {
            executor.shutdownNow();
        }
        assertThat(hasAccess()).isTrue();

        handle("evt_refund", now, refund);

        assertThat(hasAccess()).isFalse();
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_2");
    }

    private String refundWithFailedCancellation() {
        insertSubscription();
        willThrow(new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED))
                .given(paymentsClient).ensureSubscriptionCanceled("sub_1");
        String refund = refund("txn_1", "sub_1");
        assertThatThrownBy(() -> handle("evt_refund", now, refund)).isInstanceOf(BusinessException.class);
        assertThat(hasAccess()).isFalse();
        return refund;
    }

    private String refuseSecondPayment() {
        insertSubscription();
        insertAttempt("attempt_2", "txn_2", now);
        String second = firstPayment("txn_2", "sub_2", "attempt_2");
        assertThatThrownBy(() -> handle("evt_second", now, second))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.SUBSCRIPTION_ALREADY_EXISTS));
        assertThat(processed("evt_second")).isFalse();
        return second;
    }

    private void handle(String eventId, LocalDateTime occurredAt, String event) {
        handler.handle(event.replaceFirst("\\{", "{\"event_id\":\"" + eventId + "\",\"occurred_at\":\""
                + offset(occurredAt) + "\","), "signed");
    }

    private String refund(String transactionId, String subscriptionId) {
        return adjustment("adj_" + transactionId, "full", price, transactionId, subscriptionId);
    }

    private String adjustment(String id, String type, int total, String transactionId, String subscriptionId) {
        return """
                {"event_type":"adjustment.updated","data":{"id":"%s","action":"refund","status":"approved",
                 "type":"%s","transaction_id":"%s","subscription_id":"%s","currency_code":"KRW",
                 "totals":{"total":"%d"}}}""".formatted(id, type, transactionId, subscriptionId, total);
    }

    private String renewal(String transactionId, LocalDateTime endsAt) {
        return """
                {"event_type":"transaction.completed","data":{"id":"%s","status":"completed",
                 "subscription_id":"sub_1","collection_mode":"automatic","currency_code":"KRW",
                 "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                 "billing_period":{"ends_at":"%s"},
                 "details":{"totals":{"grand_total":"%d"}}}}""".formatted(transactionId, offset(endsAt), price);
    }

    private String firstPayment(String transactionId, String subscriptionId, String attemptId) {
        return """
                {"event_type":"transaction.completed","data":{"id":"%s","status":"completed",
                 "customer_id":"ctm_1","subscription_id":"%s","collection_mode":"automatic",
                 "currency_code":"KRW","custom_data":{"checkout_attempt_id":"%s","member_id":%d,"plan_id":%d},
                 "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                 "details":{"totals":{"grand_total":"%d"}}}}"""
                .formatted(transactionId, subscriptionId, attemptId, memberId, planId, price);
    }

    private String subscriptionEvent(String status, LocalDateTime nextBilledAt, LocalDateTime cancelAt) {
        return """
                {"event_type":"subscription.updated","data":{"id":"sub_1","status":"%s",
                 "collection_mode":"automatic","currency_code":"KRW","next_billed_at":%s,
                 "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],"scheduled_change":%s}}""".formatted(
                status, nextBilledAt == null ? null : "\"" + offset(nextBilledAt) + "\"",
                cancelAt == null ? null
                        : "{\"action\":\"cancel\",\"effective_at\":\"" + offset(cancelAt) + "\"}");
    }

    private String offset(LocalDateTime at) {
        return at.atZone(SERVICE_ZONE).toOffsetDateTime().toString();
    }

    private void insertSubscription() {
        jdbc.update("INSERT INTO subscription (member_id, plan_id, status, payment_provider, "
                        + "external_customer_id, external_subscription_id, external_updated_at, fail_count, "
                        + "started_at, next_billing_at, created_at, updated_at) "
                        + "VALUES (?, ?, 'ACTIVE', 'PADDLE', 'ctm_1', 'sub_1', ?, 0, ?, ?, NOW(), NOW())",
                memberId, planId, now.minusDays(30), now.minusDays(30), now.plusMinutes(20));
        jdbc.update("INSERT INTO payment_history (member_id, subscription_id, payment_provider, "
                        + "external_transaction_id, amount, status, billed_at) "
                        + "SELECT member_id, id, 'PADDLE', 'txn_1', ?, 'SUCCESS', ? FROM subscription",
                price, now.minusDays(30));
    }

    private void insertAttempt(String id, String transactionId, LocalDateTime createdAt) {
        jdbc.update("INSERT INTO paddle_checkout_attempt (id, member_id, plan_id, external_transaction_id, "
                        + "status, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?)",
                id, memberId, planId, transactionId, createdAt.plusMinutes(30), createdAt, createdAt);
    }

    private boolean hasAccess() {
        return subscriptionRepository.findByMemberId(memberId).orElseThrow()
                .isActiveAt(LocalDateTime.now(SERVICE_ZONE));
    }

    private String subscriptionStatus() {
        return jdbc.queryForObject("SELECT status FROM subscription", String.class);
    }

    private LocalDateTime nextBillingAt() {
        return subscriptionRepository.findByMemberId(memberId).orElseThrow().getNextBillingAt();
    }

    private List<String> cancellationRequests() {
        return jdbc.queryForList(
                "SELECT external_subscription_id FROM paddle_cancellation_request", String.class);
    }

    private List<String> payments() {
        return jdbc.queryForList("SELECT external_transaction_id FROM payment_history", String.class);
    }

    private String paymentStatus(String transactionId) {
        return jdbc.queryForObject("SELECT status FROM payment_history "
                + "WHERE external_transaction_id = ?", String.class, transactionId);
    }

    private boolean processed(String eventId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM payment_webhook_event "
                + "WHERE external_event_id = ?", Integer.class, eventId) == 1;
    }
}
