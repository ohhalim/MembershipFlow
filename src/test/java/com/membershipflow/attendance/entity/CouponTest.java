package com.membershipflow.attendance.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class CouponTest {

    @Test
    void newCoupon_expiresAtStartOfThirtiethDayAfterIssue() {
        Coupon coupon = coupon();

        assertThat(coupon.getExpiresAt())
                .isEqualTo(coupon.getCreatedAt().toLocalDate().plusDays(30).atStartOfDay());
    }

    @Test
    void status_isAvailableBeforeExpiryAndExpiredFromExpiry() {
        Coupon coupon = coupon();
        LocalDateTime expiresAt = coupon.getExpiresAt();

        assertThat(coupon.status(expiresAt.minusSeconds(1))).isEqualTo(CouponStatus.AVAILABLE);
        assertThat(coupon.status(expiresAt)).isEqualTo(CouponStatus.EXPIRED);
    }

    @Test
    void use_keepsFirstUsageTime() {
        Coupon coupon = coupon();
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 10, 0);

        coupon.use(first);
        coupon.use(first.plusDays(1));

        assertThat(coupon.getUsedAt()).isEqualTo(first);
        assertThat(coupon.status(first)).isEqualTo(CouponStatus.USED);
    }

    @Test
    void discountAmount_appliesRateToPlanPrice() {
        Coupon coupon = coupon();

        assertThat(coupon.discountAmount(10_000)).isEqualTo(1_000);
        assertThat(coupon.discountAmount(90_000)).isEqualTo(9_000);
    }

    private Coupon coupon() {
        return Coupon.builder()
                .discountRate(10)
                .eventCode("ATTENDANCE_2026_FALL")
                .build();
    }
}
