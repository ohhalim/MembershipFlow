package com.membershipflow.attendance.dto;

import com.membershipflow.attendance.entity.Coupon;
import com.membershipflow.attendance.entity.CouponStatus;
import java.time.LocalDateTime;

public record CouponResponse(
        Long id,
        int discountRate,
        CouponStatus status,
        LocalDateTime expiresAt,
        LocalDateTime usedAt,
        LocalDateTime createdAt) {

    public static CouponResponse of(Coupon coupon, LocalDateTime now) {
        return new CouponResponse(
                coupon.getId(),
                coupon.getDiscountRate(),
                coupon.status(now),
                coupon.getExpiresAt(),
                coupon.getUsedAt(),
                coupon.getCreatedAt());
    }
}
