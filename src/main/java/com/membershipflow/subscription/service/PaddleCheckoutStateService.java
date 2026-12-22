package com.membershipflow.subscription.service;

import com.membershipflow.attendance.repository.CouponRepository;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.subscription.entity.PaddleCheckoutAttempt;
import com.membershipflow.subscription.entity.PaddleCheckoutAttemptStatus;
import com.membershipflow.subscription.entity.SubscriptionPlan;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.SubscriptionPlanRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaddleCheckoutStateService {

    private final MemberRepository memberRepository;
    private final SubscriptionPlanRepository planRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final PaddleCheckoutAttemptRepository attemptRepository;
    private final CouponRepository couponRepository;
    private final PaddleCouponDiscount couponDiscount;

    @Transactional
    public CheckoutContext create(Long memberId, Long planId) {
        Member member = memberRepository.findByIdForUpdate(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        SubscriptionPlan plan = planRepository.findByIdAndActiveTrue(planId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SUBSCRIPTION_NOT_FOUND));
        subscriptionRepository.findByMemberId(memberId)
                .ifPresent(subscription -> {
                    if (subscription.isActive()) {
                        throw new BusinessException(ErrorCode.SUBSCRIPTION_ALREADY_EXISTS);
                    }
                    if (subscription.isUnsettledPaddleSubscription()) {
                        throw new BusinessException(ErrorCode.SUBSCRIPTION_CANCEL_REQUIRED);
                    }
                });

        LocalDateTime now = LocalDateTime.now();
        var pendingAttempt = attemptRepository
                .findFirstByMemberIdAndStatusAndExpiresAtAfterOrderByCreatedAtDesc(
                        memberId, PaddleCheckoutAttemptStatus.PENDING, now);
        if (pendingAttempt.isPresent()) {
            PaddleCheckoutAttempt attempt = pendingAttempt.get();
            if (attempt.getPlan().getId().equals(planId)
                    && attempt.getExternalTransactionId() != null) {
                return context(attempt, memberId, planId, plan, attempt.getExternalTransactionId());
            }
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }

        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(member, plan, now);
        if (couponDiscount.enabled()) {
            couponRepository
                    .findFirstByMemberIdAndUsedAtIsNullAndExpiresAtAfterOrderByCreatedAtAscIdAsc(
                            memberId, now)
                    .ifPresent(attempt::applyCoupon);
        }
        attemptRepository.save(attempt);
        return context(attempt, memberId, planId, plan, null);
    }

    private CheckoutContext context(PaddleCheckoutAttempt attempt, Long memberId, Long planId,
                                    SubscriptionPlan plan, String existingTransactionId) {
        Integer discountRate = attempt.couponDiscountRate();
        return new CheckoutContext(
                attempt.getId(), memberId, planId, plan.getBillingCycle(), existingTransactionId,
                discountRate == null ? null : couponDiscount.discountId(), discountRate);
    }

    @Transactional
    public void attachTransaction(String attemptId, String transactionId) {
        PaddleCheckoutAttempt attempt = attemptRepository.findByIdForUpdate(attemptId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SUBSCRIPTION_NOT_FOUND));
        if (!attempt.isProcessable(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }
        attempt.attachTransaction(transactionId);
    }

    @Transactional
    public void failUnattachedAttempt(String attemptId) {
        PaddleCheckoutAttempt attempt = attemptRepository.findByIdForUpdate(attemptId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SUBSCRIPTION_NOT_FOUND));
        if (attempt.getStatus() == PaddleCheckoutAttemptStatus.PENDING
                && attempt.getExternalTransactionId() == null) {
            attempt.fail(LocalDateTime.now());
        }
    }

    public record CheckoutContext(
            String attemptId,
            Long memberId,
            Long planId,
            com.membershipflow.subscription.entity.BillingCycle billingCycle,
            String existingTransactionId,
            String discountId,
            Integer discountRate) {}
}
