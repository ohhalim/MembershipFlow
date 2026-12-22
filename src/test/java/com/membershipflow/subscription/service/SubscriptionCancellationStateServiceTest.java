package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.subscription.entity.PaymentProvider;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionPlan;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class SubscriptionCancellationStateServiceTest {

    @Mock SubscriptionRepository subscriptionRepository;
    @InjectMocks SubscriptionCancellationStateService service;

    @Test
    void completePaddle_preservesAccessUntilPaddleEffectiveDate() {
        Member member = Member.builder().id(10L).email("buyer@test.com").build();
        SubscriptionPlan plan = mock(SubscriptionPlan.class);
        LocalDateTime startedAt = LocalDateTime.of(2026, 8, 24, 10, 0);
        LocalDateTime serviceEndsAt = LocalDateTime.of(2026, 9, 24, 10, 0);
        Subscription subscription = Subscription.paddle(
                member, plan, "ctm_test", "sub_test", startedAt, serviceEndsAt);
        given(subscriptionRepository.findByMemberIdForUpdate(member.getId()))
                .willReturn(Optional.of(subscription));

        var response = service.completePaddle(member.getId(), serviceEndsAt);

        assertThat(response.status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(response.serviceEndsAt()).isEqualTo(serviceEndsAt);
        assertThat(subscription.getPaymentProvider()).isEqualTo(PaymentProvider.PADDLE);
        assertThat(subscription.isActiveAt(serviceEndsAt.minusSeconds(1))).isTrue();
        assertThat(subscription.isActiveAt(serviceEndsAt)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = SubscriptionStatus.class, names = {"PAYMENT_FAILED", "SUSPENDED"})
    void prepare_unpaidPaddleSubscription_requestsImmediateCancellation(SubscriptionStatus status) {
        Subscription subscription = paddleSubscription(status);
        given(subscriptionRepository.findByMemberId(10L)).willReturn(Optional.of(subscription));

        var context = service.prepare(10L);

        assertThat(context.paymentProvider()).isEqualTo(PaymentProvider.PADDLE);
        assertThat(context.externalSubscriptionId()).isEqualTo("sub_test");
        assertThat(context.immediate()).isTrue();
    }

    @Test
    void prepare_activePaddleSubscription_requestsCancellationAtPeriodEnd() {
        Subscription subscription = paddleSubscription(SubscriptionStatus.ACTIVE);
        given(subscriptionRepository.findByMemberId(10L)).willReturn(Optional.of(subscription));

        assertThat(service.prepare(10L).immediate()).isFalse();
    }

    @Test
    void prepare_endedPaddleSubscription_isNotFound() {
        Subscription subscription = paddleSubscription(SubscriptionStatus.CANCELLED);
        given(subscriptionRepository.findByMemberId(10L)).willReturn(Optional.of(subscription));

        assertThatThrownBy(() -> service.prepare(10L))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.SUBSCRIPTION_NOT_FOUND));
    }

    @ParameterizedTest
    @EnumSource(value = SubscriptionStatus.class, names = {"PAYMENT_FAILED", "SUSPENDED", "CANCELLED"})
    void completePaddleImmediately_endsSubscriptionAtCanceledTime(SubscriptionStatus status) {
        Subscription subscription = paddleSubscription(status);
        LocalDateTime canceledAt = LocalDateTime.of(2026, 9, 25, 10, 0);
        given(subscriptionRepository.findByMemberIdForUpdate(10L))
                .willReturn(Optional.of(subscription));

        var response = service.completePaddleImmediately(10L, "sub_test", canceledAt);

        assertThat(response.status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(response.serviceEndsAt()).isEqualTo(canceledAt);
        assertThat(subscription.isActiveAt(canceledAt)).isFalse();
    }

    @Test
    void completePaddleImmediately_keepsOtherSubscriptionUnchanged() {
        Subscription subscription = paddleSubscription(SubscriptionStatus.ACTIVE);
        given(subscriptionRepository.findByMemberIdForUpdate(10L))
                .willReturn(Optional.of(subscription));

        assertThatThrownBy(() -> service.completePaddleImmediately(
                10L, "sub_previous", LocalDateTime.of(2026, 9, 25, 10, 0)))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));

        assertThat(subscription.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    private Subscription paddleSubscription(SubscriptionStatus status) {
        Member member = Member.builder().id(10L).email("buyer@test.com").build();
        Subscription subscription = Subscription.paddle(
                member, mock(SubscriptionPlan.class), "ctm_test", "sub_test",
                LocalDateTime.of(2026, 8, 24, 10, 0), LocalDateTime.of(2026, 9, 24, 10, 0));
        ReflectionTestUtils.setField(subscription, "status", status);
        return subscription;
    }
}
