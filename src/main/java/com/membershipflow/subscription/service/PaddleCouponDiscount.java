package com.membershipflow.subscription.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PaddleCouponDiscount {

    private final String discountId;

    public PaddleCouponDiscount(@Value("${paddle.coupon-discount-id:}") String discountId) {
        this.discountId = discountId == null || discountId.isBlank() ? null : discountId.trim();
    }

    public boolean enabled() {
        return discountId != null;
    }

    public String discountId() {
        return discountId;
    }
}
