package com.membershipflow.price.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IsolatedLowPriceTest {

    @Test
    @DisplayName("한 거래소만 두 번째로 낮은 가격보다 30% 넘게 낮으면 그 가격만 제외 대상이다")
    void loneLowPriceIsIsolated() {
        List<Long> prices = List.of(490_000_000L, 300_000_000L, 510_000_000L, 520_000_000L, 525_000_000L);

        assertThat(prices.stream().filter(price -> IsolatedLowPrice.matches(price, prices)))
                .containsExactly(300_000_000L);
    }

    @Test
    @DisplayName("정확히 30% 낮은 가격은 제외하지 않는다")
    void exactlyThirtyPercentLowerIsKept() {
        assertThat(IsolatedLowPrice.matches(70L, List.of(70L, 100L, 110L))).isFalse();
        assertThat(IsolatedLowPrice.matches(69L, List.of(69L, 100L, 110L))).isTrue();
    }

    @Test
    @DisplayName("낮은 가격이 두 곳 이상이면 어느 쪽도 제외하지 않는다")
    void lowPriceSharedByTwoSourcesIsKept() {
        List<Long> prices = List.of(80_000_000L, 82_000_000L, 240_000_000L, 245_000_000L);

        assertThat(prices).noneMatch(price -> IsolatedLowPrice.matches(price, prices));
        assertThat(IsolatedLowPrice.matches(80L, List.of(80L, 80L, 240L))).isFalse();
    }

    @Test
    @DisplayName("비교할 거래소가 세 곳보다 적으면 제외하지 않는다")
    void fewerThanThreeSourcesIsKept() {
        assertThat(IsolatedLowPrice.matches(50L, List.of(50L, 100L))).isFalse();
        assertThat(IsolatedLowPrice.matches(50L, List.of(50L))).isFalse();
        assertThat(IsolatedLowPrice.matches(50L, List.of())).isFalse();
    }
}
