package com.membershipflow.attendance.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.membershipflow.attendance.dto.CouponResponse;
import com.membershipflow.attendance.entity.Coupon;
import com.membershipflow.attendance.entity.CouponStatus;
import com.membershipflow.attendance.repository.CouponRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CouponServiceTest {

    @Mock
    private CouponRepository couponRepository;

    @InjectMocks
    private CouponService couponService;

    @Test
    void myCoupons_answersStatusAtGivenTime() {
        Coupon available = coupon();
        Coupon used = coupon();
        LocalDateTime now = available.getExpiresAt().minusDays(1);
        used.use(now.minusHours(1));
        when(couponRepository.findByMemberIdOrderByCreatedAtDescIdDesc(10L))
                .thenReturn(List.of(available, used));

        List<CouponResponse> coupons = couponService.myCoupons(10L, now);

        assertThat(coupons).extracting(CouponResponse::status)
                .containsExactly(CouponStatus.AVAILABLE, CouponStatus.USED);
        assertThat(coupons).extracting(CouponResponse::discountRate).containsOnly(10);
    }

    @Test
    void myCoupons_marksPassedExpiryAsExpired() {
        Coupon coupon = coupon();
        when(couponRepository.findByMemberIdOrderByCreatedAtDescIdDesc(10L))
                .thenReturn(List.of(coupon));

        List<CouponResponse> coupons = couponService.myCoupons(10L, coupon.getExpiresAt());

        assertThat(coupons).extracting(CouponResponse::status)
                .containsExactly(CouponStatus.EXPIRED);
    }

    private Coupon coupon() {
        return Coupon.builder()
                .discountRate(10)
                .eventCode("ATTENDANCE_2026_FALL")
                .build();
    }
}
