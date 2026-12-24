package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.lenient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.membershipflow.attendance.entity.Coupon;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.subscription.entity.BillingCycle;
import com.membershipflow.subscription.entity.PaddleCheckoutAttempt;
import com.membershipflow.subscription.entity.PaddleCheckoutAttemptStatus;
import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.PaymentProvider;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionPlan;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaddleAdjustmentRepository;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.PaddleRefusedPaymentRepository;
import com.membershipflow.subscription.repository.PaymentHistoryRepository;
import com.membershipflow.subscription.repository.PaymentWebhookEventRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class PaddleWebhookServiceTest {

    @Mock PaddleWebhookVerifier verifier;
    @Mock PaddlePriceResolver priceResolver;
    @Mock PaddleCheckoutAttemptRepository attemptRepository;
    @Mock SubscriptionRepository subscriptionRepository;
    @Mock PaymentHistoryRepository paymentHistoryRepository;
    @Mock PaymentWebhookEventRepository webhookEventRepository;
    @Mock PaddleAdjustmentRepository adjustmentRepository;
    @Mock PaddleRefusedPaymentRepository refusedPaymentRepository;
    @Mock PaddleCancellationStateService cancellationState;

    private PaddleWebhookService service;
    private PaddleCheckoutAttempt attempt;
    private Subscription paddleSubscription;

    @BeforeEach
    void setUp() {
        service = new PaddleWebhookService(
                new ObjectMapper(), verifier, priceResolver, attemptRepository,
                subscriptionRepository, paymentHistoryRepository, webhookEventRepository,
                new PaddleCouponDiscount("dsc_attendance"),
                new PaddleRefundService(paymentHistoryRepository, subscriptionRepository,
                        attemptRepository, adjustmentRepository, refusedPaymentRepository,
                        cancellationState),
                cancellationState);

        Member member = Member.builder().id(10L).email("buyer@test.com").build();
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        lenient().when(plan.getId()).thenReturn(20L);
        lenient().when(plan.getPrice()).thenReturn(10_000);
        lenient().when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        attempt = new PaddleCheckoutAttempt(member, plan, LocalDateTime.of(2026, 8, 24, 9, 50));
        org.springframework.test.util.ReflectionTestUtils.setField(attempt, "id", "attempt-id");
        attempt.attachTransaction("txn_test");
        paddleSubscription = Subscription.paddle(
                member, plan, "ctm_test", "sub_test",
                LocalDateTime.of(2026, 8, 24, 10, 0),
                LocalDateTime.of(2026, 9, 24, 10, 0));
    }

    @Test
    void completedTransaction_activatesSubscriptionAfterCrossValidation() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_test")).willReturn(false);
        given(attemptRepository.findByIdForUpdate("attempt-id")).willReturn(Optional.of(attempt));
        given(paymentHistoryRepository.findByExternalTransactionId("txn_test"))
                .willReturn(Optional.empty());
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_monthly");
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.empty());
        given(subscriptionRepository.save(any(Subscription.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        service.handle(completedEvent(), "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.COMPLETED);
        ArgumentCaptor<PaymentHistory> history = ArgumentCaptor.forClass(PaymentHistory.class);
        then(paymentHistoryRepository).should().save(history.capture());
        assertThat(history.getValue().getPaymentProvider()).isEqualTo(PaymentProvider.PADDLE);
        assertThat(history.getValue().getExternalTransactionId()).isEqualTo("txn_test");
        then(verifier).should().verify(completedEvent(), "signed-header");
    }

    @Test
    void completedTransactionWithCoupon_acceptsDiscountedTotalAndMarksCouponUsed() {
        Coupon coupon = applyCoupon();
        stubInitialCompletion();
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.empty());
        given(subscriptionRepository.save(any(Subscription.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        service.handle(discountedCompletedEvent("9000", "dsc_attendance"), "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.COMPLETED);
        assertThat(coupon.getUsedAt()).isEqualTo(LocalDateTime.of(2026, 8, 24, 10, 0));
        ArgumentCaptor<PaymentHistory> history = ArgumentCaptor.forClass(PaymentHistory.class);
        then(paymentHistoryRepository).should().save(history.capture());
        assertThat(history.getValue().getAmount()).isEqualTo(9_000);
    }

    @Test
    void completedTransactionWithCoupon_rejectsFullPriceTotal() {
        Coupon coupon = applyCoupon();
        stubInitialCompletion();

        assertThatThrownBy(() -> service.handle(
                discountedCompletedEvent("10000", "dsc_attendance"), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));
        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.PENDING);
        assertThat(coupon.getUsedAt()).isNull();
    }

    @Test
    void completedTransactionWithCoupon_rejectsOtherDiscount() {
        Coupon coupon = applyCoupon();
        stubInitialCompletion();

        assertThatThrownBy(() -> service.handle(
                discountedCompletedEvent("9000", "dsc_other"), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));
        assertThat(coupon.getUsedAt()).isNull();
    }

    @Test
    void declinedInitialPayment_keepsAttemptPendingUntilSameTransactionCompletes() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_declined")).willReturn(false);
        stubInitialCompletion();
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.empty());
        given(subscriptionRepository.save(any(Subscription.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        service.handle(declinedInitialEvent(), "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.PENDING);
        assertThat(attempt.getCompletedAt()).isNull();
        then(subscriptionRepository).should(never()).save(any());

        service.handle(completedEvent(), "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.COMPLETED);
        then(subscriptionRepository).should().save(any(Subscription.class));
        then(paymentHistoryRepository).should().save(any(PaymentHistory.class));
    }

    @Test
    void completedTransaction_afterReuseWindow_activatesSubscription() {
        stubInitialCompletion();
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.empty());
        given(subscriptionRepository.save(any(Subscription.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        service.handle(completedEvent().replace("2026-08-24T01:00:00Z", "2026-08-24T03:00:00Z"),
                "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.COMPLETED);
        ArgumentCaptor<Subscription> saved = ArgumentCaptor.forClass(Subscription.class);
        then(subscriptionRepository).should().save(saved.capture());
        assertThat(saved.getValue().getStartedAt()).isEqualTo(LocalDateTime.of(2026, 8, 24, 12, 0));
        assertThat(saved.getValue().getNextBillingAt()).isEqualTo(LocalDateTime.of(2026, 9, 24, 12, 0));
    }

    @Test
    void completedTransaction_forFailedAttempt_activatesSubscription() {
        attempt.fail(LocalDateTime.of(2026, 8, 24, 9, 55));
        stubInitialCompletion();
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.empty());
        given(subscriptionRepository.save(any(Subscription.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        service.handle(completedEvent(), "signed-header");

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.COMPLETED);
        then(subscriptionRepository).should().save(any(Subscription.class));
    }

    @Test
    void completedTransaction_forCompletedAttempt_isRefusedAndReported(CapturedOutput output) {
        attempt.complete(LocalDateTime.of(2026, 8, 24, 9, 55));
        stubInitialCompletion();

        assertThatThrownBy(() -> service.handle(completedEvent(), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));

        assertThat(output.getOut()).contains("check=attempt_already_completed");
        then(subscriptionRepository).should(never()).save(any());
    }

    @Test
    void completedTransaction_withOtherTransactionId_isRefusedForFailedAttempt() {
        attempt.fail(LocalDateTime.of(2026, 8, 24, 9, 55));
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_test")).willReturn(false);
        given(attemptRepository.findByIdForUpdate("attempt-id")).willReturn(Optional.of(attempt));

        assertThatThrownBy(() -> service.handle(
                completedEvent().replace("txn_test", "txn_other"), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.FAILED);
        then(subscriptionRepository).should(never()).save(any());
    }

    @Test
    void refusedCompletedTransaction_reportsEventTransactionAndFailedCheck(CapturedOutput output) {
        stubInitialCompletion();

        assertThatThrownBy(() -> service.handle(
                completedEvent().replace("\"grand_total\":\"10000\"", "\"grand_total\":\"12000\""),
                "signed-header"))
                .isInstanceOf(BusinessException.class);

        assertThat(output.getOut()).contains("ERROR")
                .contains("Paddle 결제 완료 이벤트 반영 거절")
                .contains("eventId=evt_test")
                .contains("transactionId=txn_test")
                .contains("check=grand_total")
                .doesNotContain("buyer@test.com")
                .doesNotContain("ctm_test")
                .doesNotContain("signed-header");
    }

    @Test
    void refusedCompletedTransaction_reportsActiveSubscription(CapturedOutput output) {
        stubInitialCompletion();
        Subscription active = Subscription.paddle(
                attempt.getMember(), attempt.getPlan(), "ctm_test", "sub_other",
                LocalDateTime.now(), LocalDateTime.now().plusMonths(1));
        given(subscriptionRepository.findByMemberIdForUpdate(10L)).willReturn(Optional.of(active));

        assertThatThrownBy(() -> service.handle(completedEvent(), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.SUBSCRIPTION_ALREADY_EXISTS));

        assertThat(active.getExternalSubscriptionId()).isEqualTo("sub_other");
        assertThat(output.getOut()).contains("ERROR")
                .contains("eventId=evt_test")
                .contains("transactionId=txn_test")
                .contains("check=active_subscription_exists");
    }

    @Test
    void refusedRenewal_reportsEventTransactionAndFailedCheck(CapturedOutput output) {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_renewal")).willReturn(false);
        given(paymentHistoryRepository.findByExternalTransactionId("txn_renewal"))
                .willReturn(Optional.empty());
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_changed");

        assertThatThrownBy(() -> service.handle(renewalCompletedEvent(), "signed-header"))
                .isInstanceOf(BusinessException.class);

        assertThat(output.getOut()).contains("ERROR")
                .contains("eventId=evt_renewal")
                .contains("transactionId=txn_renewal")
                .contains("check=price_id");
    }

    @Test
    void completedTransaction_withoutSubscriptionId_reportsMissingField(CapturedOutput output) {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_test")).willReturn(false);
        given(paymentHistoryRepository.findByExternalTransactionId("txn_test"))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> service.handle(
                completedEvent().replace("\"subscription_id\":\"sub_test\",", ""), "signed-header"))
                .isInstanceOf(BusinessException.class);

        assertThat(output.getOut()).contains("ERROR")
                .contains("transactionId=txn_test")
                .contains("check=subscription_id_missing");
    }

    @Test
    void completedRenewal_updatesNextBillingDateAndPaymentHistory() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_renewal")).willReturn(false);
        given(paymentHistoryRepository.findByExternalTransactionId("txn_renewal"))
                .willReturn(Optional.empty());
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_monthly");

        service.handle(renewalCompletedEvent(), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(paddleSubscription.getNextBillingAt())
                .isEqualTo(LocalDateTime.of(2026, 10, 24, 10, 0));
        then(paymentHistoryRepository).should().save(any(PaymentHistory.class));
    }

    @Test
    void failedRenewal_marksPaymentFailureAndRecordsFailure() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_failed")).willReturn(false);
        given(paymentHistoryRepository.findByExternalTransactionId("txn_failed"))
                .willReturn(Optional.empty());
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_monthly");

        service.handle(paymentFailedEvent(), "signed-header");

        assertThat(paddleSubscription.getStatus())
                .isEqualTo(SubscriptionStatus.PAYMENT_FAILED);
        ArgumentCaptor<PaymentHistory> history = ArgumentCaptor.forClass(PaymentHistory.class);
        then(paymentHistoryRepository).should().save(history.capture());
        assertThat(history.getValue().getFailReason()).isEqualTo("card_declined");
    }

    @Test
    void updatedSubscription_synchronizesScheduledCancellation() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_subscription_updated")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_monthly");

        service.handle(subscriptionUpdatedEvent(), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(paddleSubscription.getNextBillingAt())
                .isEqualTo(LocalDateTime.of(2026, 9, 24, 10, 0));
    }

    @ParameterizedTest
    @CsvSource({
            "past_due, PAYMENT_FAILED",
            "paused, SUSPENDED"
    })
    void scheduledCancellation_keepsUnpaidOrPausedStatus(
            String paddleStatus, SubscriptionStatus expected) {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_subscription_updated")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_monthly");

        service.handle(subscriptionUpdatedEvent().replace(
                "\"status\":\"active\"", "\"status\":\"" + paddleStatus + "\""), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(expected);
        assertThat(paddleSubscription.isActive()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "subscription.paused, paused, SUSPENDED",
            "subscription.past_due, past_due, PAYMENT_FAILED"
    })
    void dedicatedStatusEvent_synchronizesSubscriptionStatus(
            String eventType, String paddleStatus, SubscriptionStatus expected) {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_status")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        lenient().when(priceResolver.resolve(BillingCycle.MONTHLY)).thenReturn("pri_monthly");

        service.handle(subscriptionStatusEvent(eventType, paddleStatus), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(expected);
        assertThat(paddleSubscription.isActive()).isFalse();
        then(webhookEventRepository).should().save(any());
    }

    @Test
    void resumedSubscription_restoresActiveStatus() {
        paddleSubscription.syncPaddleSuspended(LocalDateTime.of(2026, 9, 1, 10, 0));
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_status")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        lenient().when(priceResolver.resolve(BillingCycle.MONTHLY)).thenReturn("pri_monthly");

        service.handle(subscriptionStatusEvent("subscription.resumed", "active"), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void canceledSubscription_isSynchronizedAfterConfiguredPriceChanged() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_status")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        lenient().when(priceResolver.resolve(BillingCycle.MONTHLY)).thenReturn("pri_changed");

        service.handle(subscriptionStatusEvent("subscription.canceled", "canceled"), "signed-header");

        assertThat(paddleSubscription.getStatus()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(paddleSubscription.getNextBillingAt())
                .isEqualTo(LocalDateTime.of(2026, 9, 10, 10, 0));
    }

    @Test
    void activeSubscriptionEvent_withOtherPrice_isRefused() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_status")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.of(paddleSubscription));
        given(priceResolver.resolve(BillingCycle.MONTHLY)).willReturn("pri_changed");

        assertThatThrownBy(() -> service.handle(
                subscriptionStatusEvent("subscription.updated", "active"), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));
    }

    @Test
    void subscriptionEventBeforeInitialPayment_requestsRetryWithoutRecordingEvent() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_subscription_updated")).willReturn(false);
        given(subscriptionRepository.findByExternalSubscriptionIdForUpdate("sub_test"))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> service.handle(subscriptionUpdatedEvent(), "signed-header"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED));
        then(webhookEventRepository).should(never()).save(any());
    }

    private Coupon applyCoupon() {
        Coupon coupon = Coupon.builder()
                .member(attempt.getMember())
                .discountRate(10)
                .eventCode("ATTENDANCE_2026_FALL")
                .build();
        attempt.applyCoupon(coupon);
        return coupon;
    }

    private void stubInitialCompletion() {
        given(webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, "evt_test")).willReturn(false);
        given(attemptRepository.findByIdForUpdate("attempt-id")).willReturn(Optional.of(attempt));
        given(paymentHistoryRepository.findByExternalTransactionId("txn_test"))
                .willReturn(Optional.empty());
        lenient().when(priceResolver.resolve(BillingCycle.MONTHLY)).thenReturn("pri_monthly");
    }

    private String discountedCompletedEvent(String grandTotal, String discountId) {
        return completedEvent()
                .replace("\"grand_total\":\"10000\"", "\"grand_total\":\"" + grandTotal + "\"")
                .replace("\"collection_mode\":\"automatic\",",
                        "\"collection_mode\":\"automatic\",\"discount_id\":\"" + discountId + "\",");
    }

    private String completedEvent() {
        return """
                {
                  "event_id":"evt_test",
                  "event_type":"transaction.completed",
                  "occurred_at":"2026-08-24T01:00:00Z",
                  "data":{
                    "id":"txn_test",
                    "status":"completed",
                    "customer_id":"ctm_test",
                    "subscription_id":"sub_test",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "custom_data":{
                      "checkout_attempt_id":"attempt-id",
                      "member_id":10,
                      "plan_id":20
                    },
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "details":{"totals":{"grand_total":"10000"}}
                  }
                }
                """;
    }

    private String renewalCompletedEvent() {
        return """
                {
                  "event_id":"evt_renewal",
                  "event_type":"transaction.completed",
                  "occurred_at":"2026-09-24T01:00:00Z",
                  "data":{
                    "id":"txn_renewal",
                    "status":"completed",
                    "subscription_id":"sub_test",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "billing_period":{"ends_at":"2026-10-24T01:00:00Z"},
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "details":{"totals":{"grand_total":"10000"}}
                  }
                }
                """;
    }

    private String paymentFailedEvent() {
        return """
                {
                  "event_id":"evt_failed",
                  "event_type":"transaction.payment_failed",
                  "occurred_at":"2026-09-24T01:00:00Z",
                  "data":{
                    "id":"txn_failed",
                    "subscription_id":"sub_test",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "details":{"totals":{"grand_total":"10000"}},
                    "payments":[{"error_code":"card_declined"}]
                  }
                }
                """;
    }

    private String declinedInitialEvent() {
        return """
                {
                  "event_id":"evt_declined",
                  "event_type":"transaction.payment_failed",
                  "occurred_at":"2026-08-24T00:55:00Z",
                  "data":{
                    "id":"txn_test",
                    "status":"ready",
                    "subscription_id":null,
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "custom_data":{
                      "checkout_attempt_id":"attempt-id",
                      "member_id":10,
                      "plan_id":20
                    },
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "details":{"totals":{"grand_total":"10000"}},
                    "payments":[{"error_code":"declined"}]
                  }
                }
                """;
    }

    private String subscriptionStatusEvent(String eventType, String status) {
        return """
                {
                  "event_id":"evt_status",
                  "event_type":"%s",
                  "occurred_at":"2026-09-10T01:00:00Z",
                  "data":{
                    "id":"sub_test",
                    "status":"%s",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "scheduled_change":null
                  }
                }
                """.formatted(eventType, status);
    }

    private String subscriptionUpdatedEvent() {
        return """
                {
                  "event_id":"evt_subscription_updated",
                  "event_type":"subscription.updated",
                  "occurred_at":"2026-08-25T01:00:00Z",
                  "data":{
                    "id":"sub_test",
                    "status":"active",
                    "collection_mode":"automatic",
                    "currency_code":"KRW",
                    "items":[{"quantity":1,"price":{"id":"pri_monthly"}}],
                    "scheduled_change":{
                      "action":"cancel",
                      "effective_at":"2026-09-24T01:00:00Z"
                    }
                  }
                }
                """;
    }
}
