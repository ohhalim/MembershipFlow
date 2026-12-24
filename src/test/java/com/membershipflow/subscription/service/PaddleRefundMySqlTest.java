package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.subscription.client.PaddlePaymentsClient;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "paddle.monthly-price-id=pri_monthly")
@Testcontainers(disabledWithoutDocker = true)
class PaddleRefundMySqlTest {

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
    SubscriptionRepository subscriptionRepository;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate transaction;

    private final LocalDateTime now = LocalDateTime.now(SERVICE_ZONE).truncatedTo(ChronoUnit.SECONDS);
    private long memberId;
    private long planId;
    private int price;
    private long subscriptionId;

    @BeforeEach
    void setUp() {
        for (String table : new String[]{"paddle_adjustment", "paddle_cancellation_request",
                "payment_webhook_event", "payment_history",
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
        jdbc.update("INSERT INTO subscription (member_id, plan_id, status, payment_provider, "
                        + "external_customer_id, external_subscription_id, external_updated_at, fail_count, "
                        + "started_at, next_billing_at, created_at, updated_at) "
                        + "VALUES (?, ?, 'ACTIVE', 'PADDLE', 'ctm_1', 'sub_1', ?, 0, ?, ?, NOW(), NOW())",
                memberId, planId, now.minusDays(3), now.minusDays(3), now.plusDays(27));
        subscriptionId = jdbc.queryForObject("SELECT id FROM subscription", Long.class);
        insertPayment("txn_1", now.minusDays(3));
    }

    @ParameterizedTest
    @CsvSource({"refund", "chargeback", "chargeback_warning"})
    @DisplayName("마지막 결제를 모두 돌려주면 이용을 바로 끝내고 Paddle 구독을 해지한다")
    void fullRefund_endsAccess_andCancelsRenewal(String action) {
        handle("evt_1", adjustment("adjustment.created", action, "approved", "full", price, "txn_1"));

        assertThat(hasAccess()).isFalse();
        assertThat(paymentStatus("txn_1")).isEqualTo("CANCELLED");
        assertThat(processed("evt_1")).isTrue();
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
    }

    @Test
    @DisplayName("승인을 기다리는 동안은 이용을 유지하고 승인되면 끝낸다")
    void pendingRefund_keepsAccessUntilApproved() {
        handle("evt_1", adjustment("adjustment.created", "refund", "pending_approval", "full", price, "txn_1"));
        assertThat(hasAccess()).isTrue();
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());

        handle("evt_2", adjustment("adjustment.updated", "refund", "approved", "full", price, "txn_1"));
        assertThat(hasAccess()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"refund, rejected", "credit, approved", "chargeback_reverse, approved"})
    @DisplayName("거절된 환불, 크레딧, 지급 거절 취소는 이용에 영향을 주지 않는다")
    void otherAdjustments_keepAccess(String action, String status) {
        handle("evt_1", adjustment("adjustment.updated", action, status, "full", price, "txn_1"));

        assertThat(hasAccess()).isTrue();
        assertThat(paymentStatus("txn_1")).isEqualTo("SUCCESS");
        assertThat(processed("evt_1")).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"1, true", "0, false"})
    @DisplayName("일부 환불은 이용을 유지하고, 항목별 환불이라도 전액이면 끝낸다")
    void partialRefund_endsAccessOnlyWhenWholeAmountIsReturned(int kept, boolean access) {
        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "partial", price - kept, "txn_1"));

        assertThat(hasAccess()).isEqualTo(access);
        assertThat(paymentStatus("txn_1")).isEqualTo(access ? "SUCCESS" : "CANCELLED");
    }

    @Test
    @DisplayName("나눠 환불한 금액이 결제액에 이르면 이용을 끝내고 구독을 해지한다 (#607)")
    void partialRefunds_endAccessWhenSumReachesWholeAmount() {
        handle("evt_1", partialRefund("adj_1", "approved", price - 1000, "KRW"));
        assertThat(hasAccess()).isTrue();

        handle("evt_2", partialRefund("adj_2", "approved", 1000, "KRW"));

        assertThat(hasAccess()).isFalse();
        assertThat(paymentStatus("txn_1")).isEqualTo("CANCELLED");
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
    }

    @Test
    @DisplayName("같은 조정이 상태만 바뀌어 다시 와도 금액을 두 번 더하지 않는다 (#607)")
    void sameAdjustmentTwice_isCountedOnce() {
        int half = price / 2 + 1;
        handle("evt_1", partialRefund("adj_1", "pending_approval", half, "KRW"));
        handle("evt_2", partialRefund("adj_1", "approved", half, "KRW"));
        handle("evt_3", partialRefund("adj_1", "approved", half, "KRW"));

        assertThat(hasAccess()).isTrue();
        assertThat(paymentStatus("txn_1")).isEqualTo("SUCCESS");
    }

    @ParameterizedTest
    @CsvSource({"rejected, KRW", "reversed, KRW", "approved, USD"})
    @DisplayName("거절되거나 취소된 조정과 통화가 다른 조정은 환불액에 더하지 않는다 (#607)")
    void excludedAdjustments_areNotCounted(String status, String currency) {
        handle("evt_1", partialRefund("adj_1", "approved", price - 1000, currency));
        handle("evt_2", partialRefund("adj_1", status, price - 1000, currency));

        handle("evt_3", partialRefund("adj_2", "approved", 1000, "KRW"));

        assertThat(hasAccess()).isTrue();
        assertThat(paymentStatus("txn_1")).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("취소된 조정의 승인 이벤트가 늦게 다시 와도 환불액에 더하지 않는다 (#607)")
    void staleApproval_doesNotReviveReversedAdjustment() {
        String approved = partialRefund("adj_1", "approved", price - 1000, "KRW");
        handle("evt_1", now.minusMinutes(1), partialRefund("adj_1", "reversed", price - 1000, "KRW"));
        handle("evt_2", now.minusMinutes(2), approved);

        handle("evt_3", partialRefund("adj_2", "approved", 1000, "KRW"));

        assertThat(hasAccess()).isTrue();
    }

    @Test
    @DisplayName("같은 분쟁의 지급 거절 경고와 지급 거절은 한 번만 더한다 (#607)")
    void chargebackAfterWarning_isCountedOnce() {
        int half = price / 2 + 1;
        handle("evt_1", partialAdjustment("adj_1", "chargeback_warning", "approved", half, "KRW"));
        handle("evt_2", partialAdjustment("adj_2", "chargeback", "approved", half, "KRW"));
        assertThat(hasAccess()).isTrue();

        handle("evt_3", partialAdjustment("adj_3", "refund", "approved", half, "KRW"));
        assertThat(hasAccess()).isFalse();
    }

    @Test
    @DisplayName("일부 환불 두 건이 동시에 와도 합계가 결제액이면 이용을 끝낸다 (#607)")
    void simultaneousPartialRefunds_endAccess() throws Exception {
        int half = price / 2;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> second = transaction.execute(status -> {
                handle("evt_1", partialRefund("adj_1", "approved", half, "KRW"));
                Future<?> waiting = executor.submit(() ->
                        handle("evt_2", partialRefund("adj_2", "approved", price - half, "KRW")));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(TimeoutException.class);
                return waiting;
            });
            second.get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertThat(hasAccess()).isFalse();
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
    }

    @Test
    @DisplayName("지난 달 결제만 환불하면 이번 달 이용은 유지한다")
    void refundOfEarlierPayment_keepsAccess() {
        insertPayment("txn_2", now.minusDays(1));

        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        assertThat(hasAccess()).isTrue();
        assertThat(paymentStatus("txn_1")).isEqualTo("CANCELLED");
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());
    }

    @Test
    @DisplayName("Paddle 해지가 실패해도 이용은 끝나고, 다시 온 웹훅에서 해지를 마친다")
    void failedCancellation_isRetriedOnRedelivery() {
        String event = adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1");
        willThrow(new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED))
                .given(paymentsClient).ensureSubscriptionCanceled("sub_1");
        assertThatThrownBy(() -> handle("evt_1", event)).isInstanceOf(BusinessException.class);
        assertThat(hasAccess()).isFalse();
        assertThat(processed("evt_1")).isFalse();

        willDoNothing().given(paymentsClient).ensureSubscriptionCanceled("sub_1");
        handle("evt_1", event);
        handle("evt_1", event);

        assertThat(processed("evt_1")).isTrue();
        then(paymentsClient).should(times(2)).ensureSubscriptionCanceled("sub_1");
    }

    @Test
    @DisplayName("해지를 예약한 구독은 남은 기간만 끝내고 Paddle에 다시 요청하지 않는다")
    void scheduledCancellation_endsWithoutAnotherRequest() {
        jdbc.update("UPDATE subscription SET status = 'CANCELLED', cancelled_at = ?", now.minusDays(1));
        assertThat(hasAccess()).isTrue();

        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        assertThat(hasAccess()).isFalse();
        then(paymentsClient).should(never()).ensureSubscriptionCanceled(any());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    @DisplayName("환불로 끝난 이용은 뒤이어 온 구독 변경 이벤트로 되살아나지 않는다 (#607)")
    void subscriptionUpdatedAfterRefund_doesNotRestoreAccess(boolean cancelScheduled) {
        if (cancelScheduled) {
            jdbc.update("UPDATE subscription SET status = 'CANCELLED', cancelled_at = ?", now.minusDays(1));
        }
        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        handle("evt_2", subscriptionUpdated(cancelScheduled));

        assertThat(hasAccess()).isFalse();
        assertThat(processed("evt_2")).isTrue();
    }

    @Test
    @DisplayName("지난 결제만 환불한 구독은 구독 변경 이벤트를 그대로 반영한다 (#607)")
    void subscriptionUpdatedAfterEarlierRefund_isApplied() {
        insertPayment("txn_2", now.minusDays(1));
        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        handle("evt_2", subscriptionUpdated(true));

        assertThat(hasAccess()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM subscription", String.class)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("다시 구독한 뒤 예전 결제의 환불이 와도 새 구독은 유지하고 예전 구독만 해지한다")
    void refundOfPreviousSubscription_keepsNewSubscription() {
        jdbc.update("UPDATE subscription SET external_subscription_id = 'sub_2'");
        insertPayment("txn_2", now.minusDays(1));

        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        assertThat(hasAccess()).isTrue();
        then(paymentsClient).should().ensureSubscriptionCanceled("sub_1");
        then(paymentsClient).should(never()).ensureSubscriptionCanceled("sub_2");
    }

    @Test
    @DisplayName("더 늦은 구독 이벤트를 먼저 처리했어도 환불을 반영한다")
    void newerSubscriptionEvent_doesNotHideRefund() {
        jdbc.update("UPDATE subscription SET external_updated_at = ?", now.plusSeconds(5));

        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        assertThat(hasAccess()).isFalse();
    }

    @Test
    @DisplayName("환불한 결제의 완료 이벤트가 다시 와도 이용을 되살리지 않는다")
    void redeliveredCompletion_doesNotRestoreAccess() {
        handle("evt_1", adjustment("adjustment.created", "refund", "approved", "full", price, "txn_1"));

        handle("evt_2", """
                {"event_type":"transaction.completed","data":{"id":"txn_1","subscription_id":"sub_1"}}""");

        assertThat(hasAccess()).isFalse();
        assertThat(paymentStatus("txn_1")).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("결제 기록보다 환불이 먼저 오면 기록하지 않고 재전송을 요청한다")
    void refundBeforePayment_requestsRetry() {
        assertThatThrownBy(() -> handle("evt_1", adjustment(
                "adjustment.created", "refund", "approved", "full", price, "txn_unknown")))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED));

        assertThat(hasAccess()).isTrue();
        assertThat(processed("evt_1")).isFalse();
    }

    private void handle(String eventId, String event) {
        handle(eventId, now, event);
    }

    private void handle(String eventId, LocalDateTime occurredAt, String event) {
        handler.handle(event.replaceFirst("\\{", "{\"event_id\":\"" + eventId + "\",\"occurred_at\":\""
                + occurredAt.atZone(SERVICE_ZONE).toOffsetDateTime() + "\","), "signed");
    }

    private String subscriptionUpdated(boolean cancelScheduled) {
        String periodEnd = now.plusDays(27).atZone(SERVICE_ZONE).toOffsetDateTime().toString();
        return """
                {"event_type":"subscription.updated","data":{"id":"sub_1","status":"active",
                 "collection_mode":"automatic","currency_code":"KRW","next_billed_at":%s,
                 "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],"scheduled_change":%s}}""".formatted(
                cancelScheduled ? null : "\"" + periodEnd + "\"",
                cancelScheduled ? "{\"action\":\"cancel\",\"effective_at\":\"" + periodEnd + "\"}" : null);
    }

    private String partialRefund(String adjustmentId, String status, int total, String currency) {
        return partialAdjustment(adjustmentId, "refund", status, total, currency);
    }

    private String partialAdjustment(String adjustmentId, String action, String status,
                                     int total, String currency) {
        return """
                {"event_type":"adjustment.updated","data":{"id":"%s","action":"%s","status":"%s",
                 "type":"partial","transaction_id":"txn_1","subscription_id":"sub_1",
                 "currency_code":"%s","totals":{"total":"%d"}}}""".formatted(
                adjustmentId, action, status, currency, total);
    }

    private String adjustment(String eventType, String action, String status, String type,
                              int total, String transactionId) {
        return """
                {"event_type":"%s","data":{"id":"adj_1","action":"%s","status":"%s","type":"%s",
                 "transaction_id":"%s","subscription_id":"sub_1","currency_code":"KRW",
                 "totals":{"total":"%d"}}}""".formatted(
                eventType, action, status, type, transactionId, total);
    }

    private void insertPayment(String transactionId, LocalDateTime billedAt) {
        jdbc.update("INSERT INTO payment_history (member_id, subscription_id, payment_provider, "
                        + "external_transaction_id, amount, status, billed_at) "
                        + "VALUES (?, ?, 'PADDLE', ?, ?, 'SUCCESS', ?)",
                memberId, subscriptionId, transactionId, price, billedAt);
    }

    private boolean hasAccess() {
        return subscriptionRepository.findByMemberId(memberId).orElseThrow()
                .isActiveAt(LocalDateTime.now(SERVICE_ZONE));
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
