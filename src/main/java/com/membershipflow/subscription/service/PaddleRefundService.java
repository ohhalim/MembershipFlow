package com.membershipflow.subscription.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.PaymentStatus;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaymentHistoryRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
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

    private static final Set<String> MONEY_RETURNED =
            Set.of("refund", "chargeback", "chargeback_warning");

    private final PaymentHistoryRepository paymentHistoryRepository;
    private final SubscriptionRepository subscriptionRepository;

    @Transactional
    public Optional<String> apply(JsonNode data, LocalDateTime occurredAt) {
        String transactionId = data.path("transaction_id").asText();
        String action = data.path("action").asText();
        String status = data.path("status").asText();
        if (!MONEY_RETURNED.contains(action) || !"approved".equals(status)) {
            log.info("Paddle 이용 종료 대상이 아닌 조정: transactionId={}, action={}, status={}",
                    transactionId, action, status);
            return Optional.empty();
        }
        PaymentHistory payment = paymentHistoryRepository.findByExternalTransactionId(transactionId)
                .orElseThrow(() -> {
                    log.warn("Paddle 결제 기록이 없는 환불, 재전송 요청: transactionId={}", transactionId);
                    return new BusinessException(ErrorCode.PAYMENT_WEBHOOK_RETRY_REQUIRED);
                });
        if (!returnsWholePayment(data, payment)) {
            log.info("Paddle 일부 환불, 이용 유지: transactionId={}", transactionId);
            return Optional.empty();
        }

        String subscriptionId = data.path("subscription_id").asText(null);
        Subscription subscription = subscriptionRepository
                .findByExternalSubscriptionIdForUpdate(subscriptionId)
                .orElse(null);
        boolean firstNotice = payment.getStatus() != PaymentStatus.CANCELLED;
        payment.refund();

        if (subscription == null) {
            log.info("Paddle 이전 구독 환불, 현재 이용 유지: transactionId={}, subscriptionId={}",
                    transactionId, subscriptionId);
            return Optional.ofNullable(subscriptionId);
        }
        if (paymentHistoryRepository.existsBySubscriptionIdAndStatusAndBilledAtAfter(
                subscription.getId(), PaymentStatus.SUCCESS, payment.getBilledAt())) {
            log.info("Paddle 지난 결제 환불, 이용 유지: transactionId={}", transactionId);
            return Optional.empty();
        }

        boolean renewalStopped = subscription.getStatus() == SubscriptionStatus.CANCELLED;
        subscription.endByRefund(occurredAt);
        log.info("Paddle 환불로 이용 종료: transactionId={}, subscriptionId={}, action={}",
                transactionId, subscriptionId, action);
        return firstNotice && renewalStopped ? Optional.empty() : Optional.of(subscriptionId);
    }

    public boolean isEndedByRefund(Subscription subscription) {
        return paymentHistoryRepository
                .findFirstBySubscriptionIdAndStatusNotOrderByBilledAtDescIdDesc(
                        subscription.getId(), PaymentStatus.FAIL)
                .filter(latest -> latest.getStatus() == PaymentStatus.CANCELLED)
                .isPresent();
    }

    private boolean returnsWholePayment(JsonNode data, PaymentHistory payment) {
        return "full".equals(data.path("type").asText())
                || ("KRW".equals(data.path("currency_code").asText())
                && data.path("totals").path("total").asInt(-1) >= payment.getAmount());
    }
}
