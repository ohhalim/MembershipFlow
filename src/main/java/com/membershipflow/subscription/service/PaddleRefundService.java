package com.membershipflow.subscription.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.subscription.entity.PaddleAdjustment;
import com.membershipflow.subscription.entity.PaddleRefusedPayment;
import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.PaymentStatus;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaddleAdjustmentRepository;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.PaddleRefusedPaymentRepository;
import com.membershipflow.subscription.repository.PaymentHistoryRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaddleRefundService {

    private static final String REFUND = "refund";
    private static final String CHARGEBACK = "chargeback";
    private static final String CHARGEBACK_WARNING = "chargeback_warning";
    private static final Set<String> MONEY_RETURNED = Set.of(REFUND, CHARGEBACK, CHARGEBACK_WARNING);
    private static final String PAYMENT_CURRENCY = "KRW";
    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");
    private static final Duration PAYMENT_ARRIVAL_WAIT = Duration.ofHours(1);

    private final PaymentHistoryRepository paymentHistoryRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final PaddleCheckoutAttemptRepository attemptRepository;
    private final PaddleAdjustmentRepository adjustmentRepository;
    private final PaddleRefusedPaymentRepository refusedPaymentRepository;
    private final PaddleCancellationStateService cancellationState;

    @Transactional
    public Optional<String> apply(JsonNode data, LocalDateTime occurredAt) {
        String transactionId = data.path("transaction_id").asText();
        String action = data.path("action").asText();
        if (!MONEY_RETURNED.contains(action)) {
            log.info("Paddle 이용 종료 대상이 아닌 조정: transactionId={}, action={}, status={}",
                    transactionId, action, data.path("status").asText());
            return Optional.empty();
        }
        String subscriptionId = data.path("subscription_id").asText(null);
        Subscription subscription = subscriptionRepository
                .findByExternalSubscriptionIdForUpdate(subscriptionId)
                .orElse(null);
        PaymentHistory payment = paymentHistoryRepository
                .findByExternalTransactionIdForUpdate(transactionId)
                .orElse(null);
        PaddleAdjustment adjustment = saveAdjustment(data, occurredAt);
        if (!adjustment.isApproved()) {
            log.info("Paddle 이용 종료 대상이 아닌 조정: transactionId={}, action={}, status={}",
                    transactionId, action, adjustment.getStatus());
            return Optional.empty();
        }
        if (payment == null) {
            return refundUnrecordedPayment(transactionId, subscriptionId, subscription, occurredAt);
        }
        if (!isWholeAmountReturned(transactionId, payment.getAmount())) {
            log.info("Paddle 일부 환불, 이용 유지: transactionId={}", transactionId);
            return Optional.empty();
        }

        boolean firstNotice = payment.getStatus() != PaymentStatus.CANCELLED;
        payment.refund();

        if (subscription == null) {
            log.info("Paddle 이전 구독 환불, 현재 이용 유지: transactionId={}, subscriptionId={}",
                    transactionId, subscriptionId);
            return requestCancellation(subscriptionId);
        }
        if (paymentHistoryRepository.existsBySubscriptionIdAndStatusAndBilledAtAfter(
                subscription.getId(), PaymentStatus.SUCCESS, payment.getBilledAt())) {
            log.info("Paddle 지난 결제 환불, 이용 유지: transactionId={}", transactionId);
            return cancellationState.isRequested(subscriptionId)
                    ? Optional.of(subscriptionId) : Optional.empty();
        }

        boolean renewalStopped = subscription.getStatus() == SubscriptionStatus.CANCELLED;
        subscription.endByRefund(occurredAt);
        log.info("Paddle 환불로 이용 종료: transactionId={}, subscriptionId={}, action={}",
                transactionId, subscriptionId, action);
        if (firstNotice && renewalStopped && !cancellationState.isRequested(subscriptionId)) {
            return Optional.empty();
        }
        return requestCancellation(subscriptionId);
    }

    @Transactional
    public void recordRefusedPayment(PaddlePaymentRefusedException refused) {
        if (refusedPaymentRepository.findByExternalTransactionId(refused.getTransactionId()).isPresent()) {
            return;
        }
        refusedPaymentRepository.save(new PaddleRefusedPayment(
                refused.getTransactionId(), refused.getSubscriptionId(), refused.getAmount(),
                refused.getCheck(), refused.getOccurredAt()));
    }

    public boolean isEndedByRefund(Subscription subscription) {
        return paymentHistoryRepository
                .findFirstBySubscriptionIdAndStatusNotOrderByBilledAtDescIdDesc(
                        subscription.getId(), PaymentStatus.FAIL)
                .filter(latest -> latest.getStatus() == PaymentStatus.CANCELLED)
                .isPresent();
    }

    public boolean isWholeAmountReturned(String transactionId, int paidAmount) {
        List<PaddleAdjustment> approved = adjustmentRepository.findByExternalTransactionIdAndStatus(
                transactionId, PaddleAdjustment.APPROVED);
        if (approved.stream().anyMatch(PaddleAdjustment::isFull)) {
            return true;
        }
        long returned = sumOf(approved, REFUND)
                + Math.max(sumOf(approved, CHARGEBACK), sumOf(approved, CHARGEBACK_WARNING));
        return returned >= paidAmount;
    }

    private Optional<String> refundUnrecordedPayment(String transactionId, String subscriptionId,
                                                     Subscription subscription, LocalDateTime occurredAt) {
        attemptRepository.findByExternalTransactionIdForUpdate(transactionId);
        PaddleRefusedPayment refused = refusedPaymentRepository
                .findByExternalTransactionId(transactionId)
                .orElse(null);
        boolean mayArriveLater = refused == null
                && LocalDateTime.now(SERVICE_ZONE).isBefore(occurredAt.plus(PAYMENT_ARRIVAL_WAIT));
        if (subscription != null || subscriptionId == null || mayArriveLater
                || paymentHistoryRepository.findByExternalTransactionId(transactionId).isPresent()) {
            log.warn("Paddle 결제 기록이 없는 환불, 재전송 요청: transactionId={}", transactionId);
            throw new BusinessException(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED);
        }
        int paidAmount = refused == null || refused.getAmount() == null
                ? Integer.MAX_VALUE : refused.getAmount();
        if (!isWholeAmountReturned(transactionId, paidAmount)) {
            log.warn("Paddle 반영하지 않은 결제의 일부 환불, 구독 유지: transactionId={}, subscriptionId={}",
                    transactionId, subscriptionId);
            return Optional.empty();
        }
        log.error("Paddle 반영하지 않은 결제의 전액 환불, 구독 해지: "
                        + "transactionId={}, subscriptionId={}, refusedCheck={}",
                transactionId, subscriptionId, refused == null ? null : refused.getReason());
        return requestCancellation(subscriptionId);
    }

    private Optional<String> requestCancellation(String subscriptionId) {
        if (subscriptionId == null) return Optional.empty();
        cancellationState.request(subscriptionId);
        return Optional.of(subscriptionId);
    }

    private PaddleAdjustment saveAdjustment(JsonNode data, LocalDateTime occurredAt) {
        String adjustmentId = data.path("id").asText(null);
        if (adjustmentId == null) {
            throw new BusinessException(ErrorCode.PAYMENT_DATA_MISMATCH);
        }
        PaddleAdjustment adjustment = adjustmentRepository.findByExternalAdjustmentId(adjustmentId)
                .orElseGet(() -> new PaddleAdjustment(adjustmentId,
                        data.path("transaction_id").asText(), data.path("action").asText()));
        adjustment.sync(data.path("status").asText(), data.path("type").asText(),
                data.path("currency_code").asText(), data.path("totals").path("total").asInt(),
                occurredAt);
        return adjustmentRepository.save(adjustment);
    }

    private long sumOf(List<PaddleAdjustment> adjustments, String action) {
        return adjustments.stream()
                .filter(adjustment -> action.equals(adjustment.getAction()))
                .filter(adjustment -> PAYMENT_CURRENCY.equals(adjustment.getCurrencyCode()))
                .mapToLong(PaddleAdjustment::getAmount)
                .sum();
    }
}
