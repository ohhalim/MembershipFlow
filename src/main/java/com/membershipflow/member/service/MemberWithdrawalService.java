package com.membershipflow.member.service;

import com.membershipflow.attendance.repository.AttendanceRepository;
import com.membershipflow.attendance.repository.CouponRepository;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.subscription.entity.BillingAttemptStatus;
import com.membershipflow.subscription.entity.PaddleCheckoutAttemptStatus;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.BillingAttemptRepository;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import com.membershipflow.watchlist.repository.AlertLogRepository;
import com.membershipflow.watchlist.repository.WatchlistRepository;
import java.time.LocalDateTime;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class MemberWithdrawalService {

    private final MemberRepository memberRepository;
    private final RefreshTokenService refreshTokenService;
    private final SubscriptionRepository subscriptionRepository;
    private final PaddleCheckoutAttemptRepository paddleCheckoutAttemptRepository;
    private final BillingAttemptRepository billingAttemptRepository;
    private final AlertLogRepository alertLogRepository;
    private final WatchlistRepository watchlistRepository;
    private final CouponRepository couponRepository;
    private final AttendanceRepository attendanceRepository;

    @Transactional
    public void withdraw(Long memberId) {
        Member member = memberRepository.findByIdForUpdate(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        LocalDateTime now = LocalDateTime.now();
        requireNoPaymentInProgress(memberId, now);
        subscriptionRepository.findByMemberIdForUpdate(memberId).ifPresent(this::close);

        refreshTokenService.deleteByMemberId(memberId);
        alertLogRepository.deleteByMemberId(memberId);
        watchlistRepository.deleteByMemberId(memberId);
        billingAttemptRepository.deleteByMemberId(memberId);
        paddleCheckoutAttemptRepository.deleteByMemberIdAndStatusNot(
                memberId, PaddleCheckoutAttemptStatus.COMPLETED);
        couponRepository.deleteUnpaidByMemberId(memberId);
        attendanceRepository.deleteWithoutCouponByMemberId(memberId);
        member.withdraw(now);
        log.info("회원 탈퇴 완료: memberId={}", memberId);
    }

    private void requireNoPaymentInProgress(Long memberId, LocalDateTime now) {
        boolean paddleInProgress = paddleCheckoutAttemptRepository
                .findFirstByMemberIdAndStatusAndExpiresAtAfterOrderByCreatedAtDesc(
                        memberId, PaddleCheckoutAttemptStatus.PENDING, now)
                .isPresent();
        boolean cardInProgress = !billingAttemptRepository
                .findAllByMemberIdAndStatusInOrderByIdAsc(
                        memberId, Set.of(BillingAttemptStatus.PROCESSING))
                .isEmpty();
        if (paddleInProgress || cardInProgress) {
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }
    }

    private void close(Subscription subscription) {
        if (subscription.getStatus() == SubscriptionStatus.ACTIVE
                || subscription.isUnsettledPaddleSubscription()) {
            throw new BusinessException(ErrorCode.WITHDRAWAL_SUBSCRIPTION_ACTIVE);
        }
        subscription.closeForWithdrawal();
    }
}
