package com.membershipflow.collect.service;

import java.util.List;
import java.util.OptionalDouble;

final class PriceOutlierRule {

    static final int MIN_REFERENCE_SOURCES = 2;
    static final double MAX_RATIO = 2.0;

    private PriceOutlierRule() {}

    static OptionalDouble referenceMedian(List<Long> otherSourcePrices) {
        if (otherSourcePrices.size() < MIN_REFERENCE_SOURCES) {
            return OptionalDouble.empty();
        }
        List<Long> sorted = otherSourcePrices.stream().sorted().toList();
        int mid = sorted.size() / 2;
        if (sorted.size() % 2 == 1) {
            return OptionalDouble.of(sorted.get(mid));
        }
        return OptionalDouble.of((sorted.get(mid - 1) + sorted.get(mid)) / 2.0);
    }

    static boolean isOutlier(long price, double referenceMedian) {
        if (referenceMedian <= 0) {
            return false;
        }
        return price <= referenceMedian / MAX_RATIO || price >= referenceMedian * MAX_RATIO;
    }
}
