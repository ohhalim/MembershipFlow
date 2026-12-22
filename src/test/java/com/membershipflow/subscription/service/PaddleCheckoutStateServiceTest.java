package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.membershipflow.attendance.entity.Coupon;
import com.membershipflow.attendance.repository.CouponRepository;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.subscription.entity.PaddleCheckoutAttempt;
import com.membershipflow.subscription.entity.PaddleCheckoutAttemptStatus;
import com.membershipflow.subscription.entity.BillingCycle;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionPlan;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaddleCheckoutAttemptRepository;
import com.membershipflow.subscription.repository.SubscriptionPlanRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class PaddleCheckoutStateServiceTest {

    @Mock
    private MemberRepository memberRepository;
    @Mock
    private SubscriptionPlanRepository planRepository;
    @Mock
    private SubscriptionRepository subscriptionRepository;
    @Mock
    private PaddleCheckoutAttemptRepository attemptRepository;
    @Mock
    private CouponRepository couponRepository;

    private PaddleCheckoutStateService stateService;

    @BeforeEach
    void setUp() {
        stateService = new PaddleCheckoutStateService(
                memberRepository, planRepository, subscriptionRepository, attemptRepository,
                couponRepository, new PaddleCouponDiscount("dsc_attendance"));
    }

    @Test
    void create_appliesOldestUsableCouponToNewAttempt() {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        Coupon coupon = Coupon.builder().member(member).discountRate(10).eventCode("EVENT").build();
        stubNewAttempt(member, plan);
        when(couponRepository
                .findFirstByMemberIdAndUsedAtIsNullAndExpiresAtAfterOrderByCreatedAtAscIdAsc(
                        eq(10L), any(LocalDateTime.class)))
                .thenReturn(Optional.of(coupon));

        PaddleCheckoutStateService.CheckoutContext context = stateService.create(10L, 20L);

        assertThat(context.discountId()).isEqualTo("dsc_attendance");
        assertThat(context.discountRate()).isEqualTo(10);
        ArgumentCaptor<PaddleCheckoutAttempt> saved =
                ArgumentCaptor.forClass(PaddleCheckoutAttempt.class);
        verify(attemptRepository).save(saved.capture());
        assertThat(saved.getValue().getCoupon()).isSameAs(coupon);
    }

    @Test
    void create_leavesAttemptWithoutDiscountWhenNoCouponIsUsable() {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        stubNewAttempt(member, plan);
        when(couponRepository
                .findFirstByMemberIdAndUsedAtIsNullAndExpiresAtAfterOrderByCreatedAtAscIdAsc(
                        eq(10L), any(LocalDateTime.class)))
                .thenReturn(Optional.empty());

        PaddleCheckoutStateService.CheckoutContext context = stateService.create(10L, 20L);

        assertThat(context.discountId()).isNull();
        assertThat(context.discountRate()).isNull();
    }

    @Test
    void create_ignoresCouponWhenPaddleDiscountIsNotConfigured() {
        stateService = new PaddleCheckoutStateService(
                memberRepository, planRepository, subscriptionRepository, attemptRepository,
                couponRepository, new PaddleCouponDiscount(""));
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        stubNewAttempt(member, plan);

        PaddleCheckoutStateService.CheckoutContext context = stateService.create(10L, 20L);

        assertThat(context.discountId()).isNull();
        assertThat(context.discountRate()).isNull();
        verifyNoInteractions(couponRepository);
    }

    private void stubNewAttempt(Member member, SubscriptionPlan plan) {
        when(memberRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(member));
        when(planRepository.findByIdAndActiveTrue(20L)).thenReturn(Optional.of(plan));
        when(attemptRepository.findFirstByMemberIdAndStatusAndExpiresAtAfterOrderByCreatedAtDesc(
                eq(10L), eq(PaddleCheckoutAttemptStatus.PENDING), any(LocalDateTime.class)))
                .thenReturn(Optional.empty());
    }

    @Test
    void failUnattachedAttempt_marksUnattachedPendingAttemptFailed() {
        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(
                mock(Member.class), mock(SubscriptionPlan.class), LocalDateTime.now());
        when(attemptRepository.findByIdForUpdate(attempt.getId()))
                .thenReturn(Optional.of(attempt));

        stateService.failUnattachedAttempt(attempt.getId());

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.FAILED);
        assertThat(attempt.getCompletedAt()).isNotNull();
    }

    @Test
    void failUnattachedAttempt_keepsAttemptWhenTransactionIsAlreadyAttached() {
        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(
                mock(Member.class), mock(SubscriptionPlan.class), LocalDateTime.now());
        attempt.attachTransaction("txn_test");
        when(attemptRepository.findByIdForUpdate(attempt.getId()))
                .thenReturn(Optional.of(attempt));

        stateService.failUnattachedAttempt(attempt.getId());

        assertThat(attempt.getStatus()).isEqualTo(PaddleCheckoutAttemptStatus.PENDING);
        assertThat(attempt.getCompletedAt()).isNull();
    }

    @Test
    void create_returnsExistingTransactionForSamePlan() {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getId()).thenReturn(20L);
        when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(
                member, plan, LocalDateTime.now());
        attempt.attachTransaction("txn_existing");

        when(memberRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(member));
        when(planRepository.findByIdAndActiveTrue(20L)).thenReturn(Optional.of(plan));
        when(attemptRepository.findFirstByMemberIdAndStatusAndExpiresAtAfterOrderByCreatedAtDesc(
                eq(10L), eq(PaddleCheckoutAttemptStatus.PENDING), any(LocalDateTime.class)))
                .thenReturn(Optional.of(attempt));

        PaddleCheckoutStateService.CheckoutContext context = stateService.create(10L, 20L);

        assertThat(context.attemptId()).isEqualTo(attempt.getId());
        assertThat(context.existingTransactionId()).isEqualTo("txn_existing");
        verify(attemptRepository, never()).save(any(PaddleCheckoutAttempt.class));
    }

    @Test
    void create_blocksPendingAttemptWithoutAttachedTransaction() {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getId()).thenReturn(20L);
        PaddleCheckoutAttempt attempt = new PaddleCheckoutAttempt(
                member, plan, LocalDateTime.now());

        when(memberRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(member));
        when(planRepository.findByIdAndActiveTrue(20L)).thenReturn(Optional.of(plan));
        when(attemptRepository.findFirstByMemberIdAndStatusAndExpiresAtAfterOrderByCreatedAtDesc(
                eq(10L), eq(PaddleCheckoutAttemptStatus.PENDING), any(LocalDateTime.class)))
                .thenReturn(Optional.of(attempt));

        assertThatThrownBy(() -> stateService.create(10L, 20L))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @EnumSource(value = SubscriptionStatus.class, names = {"PAYMENT_FAILED", "SUSPENDED"})
    void create_refusesNewCheckoutWhilePaddleSubscriptionIsUnpaid(SubscriptionStatus status) {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        Subscription subscription = Subscription.paddle(
                member, plan, "ctm_test", "sub_test",
                LocalDateTime.now().minusMonths(1), LocalDateTime.now().minusHours(1));
        ReflectionTestUtils.setField(subscription, "status", status);
        when(memberRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(member));
        when(planRepository.findByIdAndActiveTrue(20L)).thenReturn(Optional.of(plan));
        when(subscriptionRepository.findByMemberId(10L)).thenReturn(Optional.of(subscription));

        assertThatThrownBy(() -> stateService.create(10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.SUBSCRIPTION_CANCEL_REQUIRED));

        verify(attemptRepository, never()).save(any(PaddleCheckoutAttempt.class));
    }

    @Test
    void create_allowsNewCheckoutAfterPaddleSubscriptionEnded() {
        Member member = mock(Member.class);
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        when(plan.getBillingCycle()).thenReturn(BillingCycle.MONTHLY);
        stubNewAttempt(member, plan);
        LocalDateTime endedAt = LocalDateTime.now().minusMinutes(1);
        Subscription subscription = Subscription.paddle(
                member, plan, "ctm_test", "sub_test", endedAt.minusMonths(1), endedAt);
        subscription.syncPaddleCanceled(endedAt, endedAt);
        when(subscriptionRepository.findByMemberId(10L)).thenReturn(Optional.of(subscription));

        stateService.create(10L, 20L);

        verify(attemptRepository).save(any(PaddleCheckoutAttempt.class));
    }
}
