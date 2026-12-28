package com.membershipflow.price.policy;

import java.util.Collection;

public final class IsolatedLowPrice {

    public static final int MIN_SOURCES = 3;
    public static final int MIN_PERCENT_OF_NEXT_PRICE = 70;

    private IsolatedLowPrice() {
    }

    public static boolean matches(long price, Collection<Long> sourcePrices) {
        if (sourcePrices.size() < MIN_SOURCES) return false;
        long[] sorted = sourcePrices.stream().mapToLong(Long::longValue).sorted().toArray();
        return price == sorted[0] && sorted[0] * 100 < sorted[1] * MIN_PERCENT_OF_NEXT_PRICE;
    }
}
