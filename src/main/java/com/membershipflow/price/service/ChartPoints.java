package com.membershipflow.price.service;

import com.membershipflow.price.dto.PricePointDto;
import com.membershipflow.price.policy.IsolatedLowPrice;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;

final class ChartPoints {

    record DailySourcePrice(LocalDate date, long minPrice, long maxPrice, BigDecimal priceSum, long count) {
    }

    private ChartPoints() {
    }

    static List<PricePointDto> aggregate(List<DailySourcePrice> prices, String interval) {
        return prices.stream()
                .collect(Collectors.groupingBy(
                        price -> bucketStart(price.date(), interval), TreeMap::new, Collectors.toList()))
                .values().stream()
                .map(ChartPoints::toPoint)
                .toList();
    }

    private static LocalDate bucketStart(LocalDate date, String interval) {
        return switch (interval) {
            case "WEEK"  -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "MONTH" -> date.withDayOfMonth(1);
            default      -> date;
        };
    }

    private static PricePointDto toPoint(List<DailySourcePrice> bucket) {
        LocalDate firstDate = bucket.stream().map(DailySourcePrice::date).min(LocalDate::compareTo).orElseThrow();
        BigDecimal priceSum = bucket.stream().map(DailySourcePrice::priceSum).reduce(BigDecimal.ZERO, BigDecimal::add);
        long count = bucket.stream().mapToLong(DailySourcePrice::count).sum();
        long avgPrice = priceSum.divide(BigDecimal.valueOf(count), 0, RoundingMode.HALF_UP).longValueExact();
        long maxPrice = bucket.stream().mapToLong(DailySourcePrice::maxPrice).max().orElseThrow();
        return new PricePointDto(firstDate, avgPrice, lowestTrusted(bucket), maxPrice, count);
    }

    private static long lowestTrusted(List<DailySourcePrice> bucket) {
        return bucket.stream()
                .collect(Collectors.groupingBy(DailySourcePrice::date))
                .values().stream()
                .map(day -> IsolatedLowPrice.exclude(day, DailySourcePrice::minPrice))
                .flatMap(Collection::stream)
                .mapToLong(DailySourcePrice::minPrice)
                .min()
                .orElseThrow();
    }
}
