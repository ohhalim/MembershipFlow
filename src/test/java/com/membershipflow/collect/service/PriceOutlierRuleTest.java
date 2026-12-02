package com.membershipflow.collect.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PriceOutlierRuleTest {

    @Test
    @DisplayName("다른 출처가 두 곳 이상일 때만 중앙값을 계산한다")
    void referenceMedian_requiresTwoOtherSources() {
        assertThat(PriceOutlierRule.referenceMedian(List.of())).isEmpty();
        assertThat(PriceOutlierRule.referenceMedian(List.of(100L))).isEmpty();
        assertThat(PriceOutlierRule.referenceMedian(List.of(100L, 300L))).hasValue(200.0);
        assertThat(PriceOutlierRule.referenceMedian(List.of(300L, 100L, 200L))).hasValue(200.0);
    }

    @Test
    @DisplayName("중앙값의 절반 이하와 두 배 이상은 이상치이고 그 사이는 정상이다")
    void isOutlier_usesHalfAndDoubleInclusive() {
        assertThat(PriceOutlierRule.isOutlier(50, 100.0)).isTrue();
        assertThat(PriceOutlierRule.isOutlier(51, 100.0)).isFalse();
        assertThat(PriceOutlierRule.isOutlier(199, 100.0)).isFalse();
        assertThat(PriceOutlierRule.isOutlier(200, 100.0)).isTrue();
        assertThat(PriceOutlierRule.isOutlier(100, 0.0)).isFalse();
    }
}
