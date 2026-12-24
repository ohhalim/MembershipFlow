package com.membershipflow.subscription.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.subscription.entity.PaddleCheckoutAttempt;
import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.PaymentProvider;
import com.membershipflow.subscription.entity.PaymentStatus;
import com.membershipflow.subscription.entity.PaymentWebhookEvent;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.PaymentHistoryRepository;
import com.membershipflow.subscription.repository.PaymentWebhookEventRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaddleWebhookService {

    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");
    private static final String TRANSACTION_COMPLETED = "transaction.completed";
    private static final String TRANSACTION_PAYMENT_FAILED = "transaction.payment_failed";
    private static final String SUBSCRIPTION_CREATED = "subscription.created";
    private static final String SUBSCRIPTION_UPDATED = "subscription.updated";
    private static final String SUBSCRIPTION_CANCELED = "subscription.canceled";
    private static final String SUBSCRIPTION_PAST_DUE = "subscription.past_due";
    private static final String SUBSCRIPTION_PAUSED = "subscription.paused";
    private static final String SUBSCRIPTION_RESUMED = "subscription.resumed";
    private static final String ADJUSTMENT_CREATED = "adjustment.created";
    private static final String ADJUSTMENT_UPDATED = "adjustment.updated";

    private final ObjectMapper objectMapper;
    private final PaddleWebhookVerifier verifier;
    private final PaddlePriceResolver priceResolver;
    private final PaddleCheckoutAttemptRepository attemptRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final PaymentHistoryRepository paymentHistoryRepository;
    private final PaymentWebhookEventRepository webhookEventRepository;
    private final PaddleCouponDiscount couponDiscount;
    private final PaddleRefundService refundService;
    private final PaddleCancellationStateService cancellationState;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<RefundedSubscription> handle(String rawBody, String signatureHeader) {
        verifier.verify(rawBody, signatureHeader);
        JsonNode event = parse(rawBody);
        return process(event);
    }

    @Transactional
    public void record(RefundedSubscription refunded) {
        if (webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, refunded.eventId())) {
            return;
        }
        webhookEventRepository.save(new PaymentWebhookEvent(PaymentProvider.PADDLE,
                refunded.eventId(), refunded.eventType(), refunded.occurredAt()));
    }

    private Optional<RefundedSubscription> process(JsonNode event) {
        String eventId = requiredText(event, "event_id");
        String eventType = requiredText(event, "event_type");
        LocalDateTime occurredAt = OffsetDateTime.parse(requiredText(event, "occurred_at"))
                .atZoneSameInstant(SERVICE_ZONE)
                .toLocalDateTime();

        if (webhookEventRepository.existsByPaymentProviderAndExternalEventId(
                PaymentProvider.PADDLE, eventId)) {
            return Optional.empty();
        }

        JsonNode data = event.path("data");
        switch (eventType) {
            case TRANSACTION_COMPLETED -> completeOrReportRefusal(eventId, data, occurredAt);
            case TRANSACTION_PAYMENT_FAILED -> failTransaction(data, occurredAt);
            case SUBSCRIPTION_CREATED, SUBSCRIPTION_UPDATED, SUBSCRIPTION_CANCELED,
                 SUBSCRIPTION_PAST_DUE, SUBSCRIPTION_PAUSED, SUBSCRIPTION_RESUMED ->
                    syncSubscription(data, occurredAt);
            case ADJUSTMENT_CREATED, ADJUSTMENT_UPDATED -> {
                Optional<String> refundedSubscriptionId = refundService.apply(data, occurredAt);
                if (refundedSubscriptionId.isPresent()) {
                    return refundedSubscriptionId.map(id ->
                            new RefundedSubscription(eventId, eventType, occurredAt, id));
                }
            }
            default -> log.info("Paddle 처리 대상 외 이벤트 수신: eventType={}", eventType);
        }
        webhookEventRepository.save(new PaymentWebhookEvent(
                PaymentProvider.PADDLE, eventId, eventType, occurredAt));
        return Optional.empty();
    }

    private void completeOrReportRefusal(String eventId, JsonNode data, LocalDateTime occurredAt) {
        try {
            completeTransaction(data, occurredAt);
        } catch (PaddleEventRefusedException e) {
            log.error("Paddle 결제 완료 이벤트 반영 거절, 결제 내역 대조 필요: "
                            + "eventId={}, transactionId={}, check={}, code={}",
                    eventId, data.path("id").asText(), e.getCheck(), e.getErrorCode());
            String transactionId = data.path("id").asText(null);
            if (transactionId == null) throw e;
            int amount = data.path("details").path("totals").path("grand_total").asInt(-1);
            throw new PaddlePaymentRefusedException(e, transactionId,
                    data.path("subscription_id").asText(null),
                    amount < 0 ? null : amount, occurredAt);
        }
    }

    private void completeTransaction(JsonNode data, LocalDateTime occurredAt) {
        String transactionId = requiredText(data, "id");
        PaymentHistory existingHistory = paymentHistoryRepository
                .findByExternalTransactionId(transactionId)
                .orElse(null);
        if (existingHistory != null && existingHistory.getStatus() != PaymentStatus.FAIL) {
            return;
        }
        String subscriptionId = requiredText(data, "subscription_id");
        Subscription recurringSubscription = subscriptionRepository
                .findByExternalSubscriptionIdForUpdate(subscriptionId)
                .orElse(null);
        if (recurringSubscription != null) {
            completeRenewal(data, recurringSubscription, transactionId,
                    existingHistory, occurredAt);
            return;
        }

        JsonNode customData = data.path("custom_data");
        String attemptId = requiredText(customData, "checkout_attempt_id");
        PaddleCheckoutAttempt attempt = attemptRepository.findByIdForUpdate(attemptId)
                .orElseThrow(() -> new PaddleEventRefusedException(
                        ErrorCode.PAYMENT_DATA_MISMATCH, "checkout_attempt"));

        validateTransaction(data, customData, attempt, transactionId);
        if (refundService.isWholeAmountReturned(transactionId, attempt.expectedAmount())) {
            log.warn("Paddle 전액 환불한 결제의 완료 이벤트, 이용을 열지 않음: transactionId={}", transactionId);
            attempt.fail(occurredAt);
            return;
        }

        String customerId = requiredText(data, "customer_id");
        Subscription subscription = subscriptionRepository
                .findByMemberIdForUpdate(attempt.getMember().getId())
                .orElse(null);
        LocalDateTime nextBillingAt = attempt.getPlan().getBillingCycle().nextBillingAt(occurredAt);
        if (subscription == null) {
            subscription = subscriptionRepository.save(Subscription.paddle(
                    attempt.getMember(), attempt.getPlan(), customerId, subscriptionId,
                    occurredAt, nextBillingAt));
        } else if (!subscription.isActive()) {
            subscription.resubscribeWithPaddle(
                    attempt.getPlan(), customerId, subscriptionId, occurredAt, nextBillingAt);
        } else {
            throw new PaddleEventRefusedException(
                    ErrorCode.SUBSCRIPTION_ALREADY_EXISTS, "active_subscription_exists");
        }

        paymentHistoryRepository.save(PaymentHistory.builder()
                .member(attempt.getMember())
                .subscription(subscription)
                .paymentProvider(PaymentProvider.PADDLE)
                .externalTransactionId(transactionId)
                .amount(attempt.expectedAmount())
                .status(PaymentStatus.SUCCESS)
                .billedAt(occurredAt)
                .build());
        attempt.complete(occurredAt);
    }

    private void completeRenewal(JsonNode data, Subscription subscription,
                                 String transactionId, PaymentHistory existingHistory,
                                 LocalDateTime occurredAt) {
        require("completed".equals(data.path("status").asText()), "transaction_status");
        validateRecurringTransaction(data, subscription);
        LocalDateTime nextBillingAt = parseDateTime(
                requiredText(data.path("billing_period"), "ends_at"));
        applyRenewal(subscription, transactionId, nextBillingAt, occurredAt);
        if (existingHistory == null) {
            paymentHistoryRepository.save(PaymentHistory.builder()
                    .member(subscription.getMember())
                    .subscription(subscription)
                    .paymentProvider(PaymentProvider.PADDLE)
                    .externalTransactionId(transactionId)
                    .amount(subscription.getPlan().getPrice())
                    .status(PaymentStatus.SUCCESS)
                    .billedAt(occurredAt)
                    .build());
        } else {
            existingHistory.completePaddle(occurredAt);
        }
    }

    private void applyRenewal(Subscription subscription, String transactionId,
                              LocalDateTime nextBillingAt, LocalDateTime occurredAt) {
        String subscriptionId = subscription.getExternalSubscriptionId();
        if (subscription.getMember().isWithdrawn()) {
            cancellationState.request(subscriptionId);
            log.error("탈퇴한 회원의 Paddle 갱신 결제 완료, 해지와 환불 확인 필요: "
                    + "transactionId={}, subscriptionId={}", transactionId, subscriptionId);
            return;
        }
        if (cancellationState.isRequested(subscriptionId)
                || refundService.isEndedByRefund(subscription)) {
            subscription.keepPaidPeriod(nextBillingAt, occurredAt);
            cancellationState.request(subscriptionId);
            log.error("환불한 Paddle 구독의 갱신 결제 완료, 낸 기간은 이용 유지하고 다음 결제 해지 재시도: "
                    + "transactionId={}, subscriptionId={}", transactionId, subscriptionId);
            return;
        }
        subscription.syncPaddleActive(nextBillingAt, occurredAt);
    }

    private void failTransaction(JsonNode data, LocalDateTime occurredAt) {
        String transactionId = requiredText(data, "id");
        if (paymentHistoryRepository.findByExternalTransactionId(transactionId).isPresent()) {
            return;
        }
        String subscriptionId = data.path("subscription_id").asText(null);
        if (subscriptionId == null || subscriptionId.isBlank()) {
            log.info("Paddle 최초 결제 실패 수신, 결제 시도 유지: transactionId={}", transactionId);
            return;
        }
        Subscription subscription = subscriptionRepository
                .findByExternalSubscriptionIdForUpdate(subscriptionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_DATA_MISMATCH));
        validateRecurringTransaction(data, subscription);
        String errorCode = latestPaymentError(data.path("payments"));
        subscription.syncPaddlePaymentFailed(occurredAt);
        paymentHistoryRepository.save(PaymentHistory.builder()
                .member(subscription.getMember())
                .subscription(subscription)
                .paymentProvider(PaymentProvider.PADDLE)
                .externalTransactionId(transactionId)
                .amount(subscription.getPlan().getPrice())
                .status(PaymentStatus.FAIL)
                .failReason(errorCode)
                .billedAt(occurredAt)
                .build());
    }

    private void syncSubscription(JsonNode data, LocalDateTime occurredAt) {
        String subscriptionId = requiredText(data, "id");
        Subscription subscription = subscriptionRepository
                .findByExternalSubscriptionIdForUpdate(subscriptionId)
                .orElse(null);
        if (subscription == null) {
            log.warn("Paddle 최초 결제 확정 전 구독 이벤트 재시도 요청: subscriptionId={}",
                    subscriptionId);
            throw new BusinessException(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED);
        }
        validateSubscription(data, subscription);

        String status = requiredText(data, "status");
        switch (status) {
            case "active", "trialing" -> syncActiveSubscription(data, subscription, occurredAt);
            case "past_due" -> subscription.syncPaddlePastDue(occurredAt);
            case "paused" -> subscription.syncPaddleSuspended(occurredAt);
            case "canceled" -> syncCanceledSubscription(data, subscription, occurredAt);
            default -> throw new BusinessException(ErrorCode.PAYMENT_DATA_MISMATCH);
        }
    }

    private void syncCanceledSubscription(JsonNode data, Subscription subscription,
                                          LocalDateTime occurredAt) {
        String subscriptionId = subscription.getExternalSubscriptionId();
        if (cancellationState.isRequested(subscriptionId)
                && subscription.isActiveAt(LocalDateTime.now(SERVICE_ZONE))) {
            subscription.cancel();
        } else {
            LocalDateTime canceledAt = optionalDateTime(data, "canceled_at");
            subscription.syncPaddleCanceled(canceledAt == null ? occurredAt : canceledAt, occurredAt);
        }
        cancellationState.confirmCanceled(subscriptionId);
    }

    private void syncActiveSubscription(JsonNode data, Subscription subscription,
                                        LocalDateTime occurredAt) {
        JsonNode scheduledChange = data.path("scheduled_change");
        boolean cancelScheduled = "cancel".equals(scheduledChange.path("action").asText());
        if (cancelScheduled) {
            cancellationState.confirmScheduled(subscription.getExternalSubscriptionId(), occurredAt);
        }
        if (subscription.getMember().isWithdrawn() || refundService.isEndedByRefund(subscription)) {
            log.info("Paddle 탈퇴하거나 환불로 끝난 이용, 구독 변경 이벤트로 되살리지 않음: subscriptionId={}",
                    subscription.getExternalSubscriptionId());
            return;
        }
        if (cancelScheduled) {
            subscription.schedulePaddleCancellation(
                    parseDateTime(requiredText(scheduledChange, "effective_at")), occurredAt);
            return;
        }
        subscription.syncPaddleActive(optionalDateTime(data, "next_billed_at"), occurredAt);
    }

    private void validateTransaction(JsonNode data, JsonNode customData,
                                     PaddleCheckoutAttempt attempt, String transactionId) {
        require(!attempt.isCompleted(), "attempt_already_completed");
        require(transactionId.equals(attempt.getExternalTransactionId()), "transaction_id");
        require("completed".equals(data.path("status").asText()), "transaction_status");
        require("automatic".equals(data.path("collection_mode").asText()), "collection_mode");
        require("KRW".equals(data.path("currency_code").asText()), "currency_code");
        require(attempt.getMember().getId().equals(customData.path("member_id").asLong()),
                "member_id");
        require(attempt.getPlan().getId().equals(customData.path("plan_id").asLong()), "plan_id");
        require(attempt.expectedAmount()
                == data.path("details").path("totals").path("grand_total").asInt(-1), "grand_total");
        require(containsExpectedDiscount(data, attempt), "discount_id");
        require(containsExpectedPrice(data.path("items"), attempt), "price_id");
    }

    private boolean containsExpectedDiscount(JsonNode data, PaddleCheckoutAttempt attempt) {
        if (attempt.getCoupon() == null || !couponDiscount.enabled()) {
            return true;
        }
        return couponDiscount.discountId().equals(data.path("discount_id").asText(null));
    }

    private boolean containsExpectedPrice(JsonNode items, PaddleCheckoutAttempt attempt) {
        if (!items.isArray() || items.size() != 1) return false;
        JsonNode item = items.get(0);
        return item.path("quantity").asInt() == 1
                && priceResolver.resolve(attempt.getPlan().getBillingCycle())
                .equals(item.path("price").path("id").asText());
    }

    private void validateRecurringTransaction(JsonNode data, Subscription subscription) {
        require(subscription.getPaymentProvider() == PaymentProvider.PADDLE, "payment_provider");
        require("automatic".equals(data.path("collection_mode").asText()), "collection_mode");
        require("KRW".equals(data.path("currency_code").asText()), "currency_code");
        require(subscription.getPlan().getPrice()
                == data.path("details").path("totals").path("grand_total").asInt(-1), "grand_total");
        require(containsExpectedPrice(data.path("items"), subscription), "price_id");
    }

    private void validateSubscription(JsonNode data, Subscription subscription) {
        boolean valid = subscription.getPaymentProvider() == PaymentProvider.PADDLE
                && "automatic".equals(data.path("collection_mode").asText())
                && "KRW".equals(data.path("currency_code").asText())
                && ("canceled".equals(data.path("status").asText())
                    || containsExpectedPrice(data.path("items"), subscription));
        if (!valid) {
            throw new BusinessException(ErrorCode.PAYMENT_DATA_MISMATCH);
        }
    }

    private boolean containsExpectedPrice(JsonNode items, Subscription subscription) {
        if (!items.isArray() || items.size() != 1) return false;
        JsonNode item = items.get(0);
        return item.path("quantity").asInt() == 1
                && priceResolver.resolve(subscription.getPlan().getBillingCycle())
                .equals(item.path("price").path("id").asText());
    }

    private String latestPaymentError(JsonNode payments) {
        if (!payments.isArray() || payments.isEmpty()) return "PADDLE_PAYMENT_FAILED";
        String errorCode = payments.get(payments.size() - 1).path("error_code").asText();
        return errorCode.isBlank() ? "PADDLE_PAYMENT_FAILED" : errorCode;
    }

    private LocalDateTime optionalDateTime(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : parseDateTime(value);
    }

    private LocalDateTime parseDateTime(String value) {
        return OffsetDateTime.parse(value)
                .atZoneSameInstant(SERVICE_ZONE)
                .toLocalDateTime();
    }

    private JsonNode parse(String rawBody) {
        try {
            return objectMapper.readTree(rawBody);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }

    private String requiredText(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        require(value != null && !value.isBlank(), field + "_missing");
        return value;
    }

    private void require(boolean satisfied, String check) {
        if (!satisfied) {
            throw new PaddleEventRefusedException(ErrorCode.PAYMENT_DATA_MISMATCH, check);
        }
    }

    public record RefundedSubscription(
            String eventId, String eventType, LocalDateTime occurredAt,
            String externalSubscriptionId) {}
}
