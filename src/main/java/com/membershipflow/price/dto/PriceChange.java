package com.membershipflow.price.dto;

import java.math.BigDecimal;

public record PriceChange(
        Long courseId,
        long currentPrice,
        long basePrice,
        BigDecimal changeRate
) {

    public long changeAmount() {
        return currentPrice - basePrice;
    }
}
