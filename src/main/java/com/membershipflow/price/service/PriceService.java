package com.membershipflow.price.service;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.dto.LatestSourcePriceResponse;
import com.membershipflow.price.dto.PriceChange;
import com.membershipflow.price.dto.PriceChartResponse;
import com.membershipflow.price.dto.PricePointDto;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.policy.IsolatedLowPrice;
import com.membershipflow.price.repository.PriceHistoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PriceService {

    private static final long MIN_BASE_SEARCH_DAYS = 7;
    private static final long FREE_CHART_DAYS = 7;
    private static final PriceChartResponse.Summary EMPTY_SUMMARY =
            new PriceChartResponse.Summary(null, null, null, null, null, null);

    private final MembershipCourseRepository courseRepository;
    private final PriceHistoryRepository priceHistoryRepository;
    private final SourceUrlResolver sourceUrlResolver;

    public List<LatestSourcePriceResponse> getLatestBySource(Long courseId) {
        MembershipCourse course = courseRepository.findById(courseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.COURSE_NOT_FOUND));
        // 코스 상세 단건 조회 - 소스 개수가 4개뿐이라 소스별 매핑 조회 N+1은 문제되지 않는다
        List<PriceHistory> sourcePrices = priceHistoryRepository.findLatestBySource(courseId);
        List<Long> prices = sourcePrices.stream().map(PriceHistory::getPrice).toList();
        return sourcePrices.stream()
                .map(ph -> new LatestSourcePriceResponse(
                        ph.getSource().getName(),
                        sourceUrlResolver.resolve(course, ph.getSource()),
                        ph.getPrice(),
                        ph.getCollectedAt(),
                        true,
                        IsolatedLowPrice.matches(ph.getPrice(), prices)))
                .toList();
    }

    public PriceChartResponse getChart(Long courseId, LocalDate from, LocalDate to,
                                       String interval, boolean isSubscriber) {
        MembershipCourse course = courseRepository.findById(courseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.COURSE_NOT_FOUND));

        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
        }

        LocalDate today         = LocalDate.now();
        LocalDate effectiveTo   = to   != null ? to   : today;
        LocalDate requestedFrom = from != null ? from : effectiveTo.minusDays(30);

        boolean subscriptionRequired = false;
        LocalDate effectiveFrom = requestedFrom;
        LocalDate freeFrom = today.minusDays(FREE_CHART_DAYS);
        if (!isSubscriber && requestedFrom.isBefore(freeFrom)) {
            if (effectiveTo.isBefore(freeFrom)) {
                return new PriceChartResponse(
                        courseId, course.getName(),
                        resolveChartInterval(interval, requestedFrom, effectiveTo),
                        requestedFrom, effectiveTo,
                        List.of(), EMPTY_SUMMARY, true);
            }
            subscriptionRequired = true;
            effectiveFrom = freeFrom;
        }

        LocalDateTime fromDt = effectiveFrom.atStartOfDay();
        LocalDateTime toDt   = effectiveTo.atTime(LocalTime.MAX);
        String effectiveInterval = resolveChartInterval(interval, effectiveFrom, effectiveTo);

        List<Object[]> rows = switch (effectiveInterval) {
            case "WEEK"  -> priceHistoryRepository.findChartByWeek(courseId, fromDt, toDt);
            case "MONTH" -> priceHistoryRepository.findChartByMonth(courseId, fromDt, toDt);
            default      -> priceHistoryRepository.findChartByDay(courseId, fromDt, toDt);
        };

        List<PricePointDto> points = rows.stream()
                .map(this::toPoint)
                .toList();

        PriceChartResponse.Summary summary = buildSummary(points, courseId, fromDt, toDt);

        return new PriceChartResponse(
                courseId, course.getName(),
                effectiveInterval,
                effectiveFrom, effectiveTo,
                points, summary, subscriptionRequired);
    }

    private String resolveChartInterval(String requestedInterval,
                                        LocalDate effectiveFrom,
                                        LocalDate effectiveTo) {
        String normalized = requestedInterval.toUpperCase();
        long effectiveDays = ChronoUnit.DAYS.between(effectiveFrom, effectiveTo);

        if (effectiveDays <= 7 && (normalized.equals("WEEK") || normalized.equals("MONTH"))) {
            return "DAY";
        }
        return normalized;
    }

    // 배치 조회: 목록용 latestPrice + priceChangeRate
    public Map<Long, PriceHistory> getLatestPriceBatch(List<Long> courseIds) {
        return priceHistoryRepository.findLatestByCourseIds(courseIds).stream()
                .collect(Collectors.toMap(ph -> ph.getCourse().getId(), ph -> ph));
    }

    // (courseId, sourceName, price) 행 목록 — 목록 거래소별 가격 표시용
    public List<Object[]> getLatestPerSourceRows(List<Long> courseIds) {
        return priceHistoryRepository.findLatestPerSourceByCourseIds(courseIds);
    }

    public long countCoursesUpdatedSince(LocalDateTime since) {
        return priceHistoryRepository.countCoursesUpdatedSince(since);
    }

    public Map<Long, PriceChange> getPriceChanges(List<Long> courseIds, Duration period) {
        if (courseIds.isEmpty()) return Map.of();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime baseTime = now.minus(period);
        LocalDateTime baseFrom = baseTime.minusDays(Math.max(MIN_BASE_SEARCH_DAYS, period.toDays()));
        return priceHistoryRepository.findCommonSourcePricesBetween(
                        courseIds, baseTime, baseFrom,
                        now.minus(PriceHistoryRepository.CURRENT_PRICE_WINDOW), now)
                .stream()
                .map(PriceService::toPriceChange)
                .collect(Collectors.toMap(PriceChange::courseId, change -> change));
    }

    private static PriceChange toPriceChange(Object[] row) {
        return new PriceChange(
                ((Number) row[0]).longValue(),
                ((Number) row[1]).longValue(),
                ((Number) row[2]).longValue(),
                row[3] == null ? null : new BigDecimal(row[3].toString()));
    }

    private PricePointDto toPoint(Object[] row) {
        LocalDate date     = ((java.sql.Date) row[0]).toLocalDate();
        long avgPrice      = ((BigDecimal) row[1]).longValue();
        long minPrice      = ((Number) row[2]).longValue();
        long maxPrice      = ((Number) row[3]).longValue();
        long count         = ((Number) row[4]).longValue();
        return new PricePointDto(date, avgPrice, minPrice, maxPrice, count);
    }

    private PriceChartResponse.Summary buildSummary(List<PricePointDto> points,
                                                     Long courseId,
                                                     LocalDateTime fromDt,
                                                     LocalDateTime toDt) {
        if (points.isEmpty()) {
            return EMPTY_SUMMARY;
        }

        long currentPrice = points.get(points.size() - 1).avgPrice();
        long basePrice    = points.get(0).avgPrice();
        long minPrice     = points.stream().mapToLong(PricePointDto::minPrice).min().orElse(0);
        long maxPrice     = points.stream().mapToLong(PricePointDto::maxPrice).max().orElse(0);
        long changeAmount = currentPrice - basePrice;
        double changeRate = basePrice == 0 ? 0
                : Math.round((double) changeAmount / basePrice * 10000d) / 100d;

        return new PriceChartResponse.Summary(
                currentPrice, basePrice, changeAmount, changeRate, minPrice, maxPrice);
    }
}
