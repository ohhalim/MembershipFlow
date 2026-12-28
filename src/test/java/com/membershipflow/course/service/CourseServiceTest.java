package com.membershipflow.course.service;

import com.membershipflow.course.dto.CourseDetailResponse;
import com.membershipflow.course.dto.CourseListItemResponse;
import com.membershipflow.course.dto.MarketSummaryResponse;
import com.membershipflow.course.dto.RankingItemResponse;
import com.membershipflow.course.dto.RankingPageResponse;
import com.membershipflow.course.dto.SourceComparisonItem;
import com.membershipflow.course.entity.CourseInfo;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.dto.PriceChange;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.service.PriceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class CourseServiceTest {

    @Mock MembershipCourseRepository courseRepository;
    @Mock CourseInfoRepository courseInfoRepository;
    @Mock PriceService priceService;
    @Mock org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Spy org.springframework.cache.CacheManager cacheManager =
            new org.springframework.cache.support.NoOpCacheManager();

    @InjectMocks CourseService courseService;

    private static final long COURSE_ID = 1L;
    private final Pageable pageable = PageRequest.of(0, 20);

    private MembershipCourse course;
    private PriceHistory latest;

    @BeforeEach
    void setUp() {
        course = MembershipCourse.builder()
                .name("88").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();
        ReflectionTestUtils.setField(course, "id", COURSE_ID);

        // 소스 무관 최신가: 동아 450,000,000 (가장 최근 수집)
        latest = PriceHistory.builder()
                .price(450_000_000L)
                .collectedAt(LocalDateTime.of(2026, 7, 7, 7, 0))
                .build();
    }

    private void stubSearch(List<Object[]> sourceRows) {
        given(courseRepository.search(any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of(course), pageable, 1));
        given(priceService.getLatestPriceBatch(anyList()))
                .willReturn(Map.of(COURSE_ID, latest));
        given(priceService.getLatestPerSourceRows(anyList()))
                .willReturn(sourceRows);
    }

    private MembershipCourse buildCourse(Long id, String name, String region) {
        MembershipCourse c = MembershipCourse.builder()
                .name(name).region(region).courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();
        ReflectionTestUtils.setField(c, "id", id);
        return c;
    }

    @Test
    @DisplayName("상세 조회 시 CourseInfo가 있으면 greenFees JSON이 역직렬화되어 info로 매핑된다")
    void getDetail_withCourseInfo_mapsInfoAndDeserializesGreenFees() {
        // given
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of());
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.of(
                CourseInfo.builder()
                        .courseId(COURSE_ID)
                        .address("경기도 용인시 기흥구 석성로521번길 169")
                        .membershipIntro("회원권 소개")
                        .greenFees("[{\"grade\":\"정회원\",\"weekday\":68000,\"weekend\":73000}]")
                        .caddieFee("1캐디 4백 - 150,000 (1팀당)")
                        .build()));

        // when
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then
        assertThat(detail.info()).isNotNull();
        assertThat(detail.info().address()).isEqualTo("경기도 용인시 기흥구 석성로521번길 169");
        assertThat(detail.info().greenFees()).hasSize(1);
        assertThat(detail.info().greenFees().get(0).grade()).isEqualTo("정회원");
        assertThat(detail.info().greenFees().get(0).weekday()).isEqualTo(68_000L);
        assertThat(detail.info().greenFees().get(0).weekend()).isEqualTo(73_000L);
    }

    @Test
    @DisplayName("상세 조회 시 CourseInfo가 없으면 info=null이다")
    void getDetail_withoutCourseInfo_returnsNullInfo() {
        // given
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of());
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());

        // when
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then
        assertThat(detail.info()).isNull();
    }

    @Test
    @DisplayName("상세의 latestPrice는 거래소별 최신가 중 최저가다 (#168, 목록과 동일 규칙)")
    void getDetail_latestPrice_isMinOfSourcePrices() {
        // given — 동아 450,000,000 / 동부 438,000,000
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of(
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "비활성거래소", "http://disabled.example", 100_000_000L,
                        LocalDateTime.of(2026, 7, 7, 6, 0), false, false),
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동아골프", "http://donga.com", 450_000_000L,
                        LocalDateTime.of(2026, 7, 7, 7, 0)),
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동부회원권", "http://dbm-market.co.kr", 438_000_000L,
                        LocalDateTime.of(2026, 7, 6, 9, 0))));
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());

        // when
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then — 최신 수집가(450M)가 아니라 거래소 최저가(438M)가 latestPrice, updatedAt도 최저가 소스 기준
        assertThat(detail.latestPrice()).isEqualTo(438_000_000L);
        assertThat(detail.updatedAt()).isEqualTo("2026-07-06T09:00");
        assertThat(detail.latestPriceSource()).isEqualTo("동부회원권");
        assertThat(detail.sources()).noneMatch(source -> source.sourceName().equals("비활성거래소"));
    }

    @Test
    @DisplayName("상세에서 유효한 거래소별 가격이 없으면 오래된 비정규화 가격을 사용하지 않는다 (#262)")
    void getDetail_noFreshSourcePrices_returnsNull() {
        // given
        course.updateLatestPrice(420_000_000L, "동부회원권", LocalDateTime.of(2026, 7, 5, 8, 0));
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of());
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());

        // when
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then
        assertThat(detail.latestPrice()).isNull();
        assertThat(detail.updatedAt()).isNull();
    }

    @Test
    @DisplayName("상세의 changeRate는 공통 출처의 7일 등락률이다 (#498)")
    void getDetail_changeRate_usesCommonSourceChange() {
        // given — 거래소 최저가 438,000,000 vs 7일 전 기준가 400,000,000 → +9.5%
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of(
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동부회원권", "http://dbm-market.co.kr", 438_000_000L,
                        LocalDateTime.of(2026, 7, 7, 7, 0))));
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());
        given(priceService.getPriceChanges(List.of(COURSE_ID), Duration.ofDays(7)))
                .willReturn(Map.of(COURSE_ID, change(COURSE_ID, 438_000_000L, 400_000_000L, "9.50")));

        // when
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then
        assertThat(detail.latestPrice()).isEqualTo(438_000_000L);
        assertThat(detail.changeRate()).isEqualTo(9.5);
    }

    @Test
    @DisplayName("같은 종목이면 목록의 대표 가격과 상세의 latestPrice가 같다 (#168 일관성 요구사항)")
    void getDetail_latestPrice_matchesListRepresentativePrice() {
        // given — 목록/상세 모두 동아 450M, 동부 438M 중 최저가(438M)를 대표 가격으로 사용해야 한다
        stubSearch(List.of(
                new Object[]{COURSE_ID, "동아골프", 450_000_000L},
                new Object[]{COURSE_ID, "동부회원권", 438_000_000L}));
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of(
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동아골프", "http://donga.com", 450_000_000L,
                        LocalDateTime.of(2026, 7, 7, 7, 0)),
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동부회원권", "http://dbm-market.co.kr", 438_000_000L,
                        LocalDateTime.of(2026, 7, 6, 9, 0))));
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());

        // when
        CourseListItemResponse listItem = courseService.search(null, null, null, null, null, pageable)
                .getContent().get(0);
        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        // then
        assertThat(detail.latestPrice()).isEqualTo(listItem.latestPrice());
    }

    @Test
    @DisplayName("목록은 한 거래소만 크게 낮은 가격을 대표 가격에서 빼고 확인 필요로 표시한다 (#635)")
    void search_isolatedLowPrice_isFlaggedAndNotRepresentative() {
        stubSearch(List.of(
                new Object[]{COURSE_ID, "동아골프", 520_000_000L},
                new Object[]{COURSE_ID, "동부회원권", 490_000_000L},
                new Object[]{COURSE_ID, "프리미엄회원권", 300_000_000L}));

        CourseListItemResponse item = courseService.search(null, null, null, null, null, pageable)
                .getContent().get(0);

        assertThat(item.latestPrice()).isEqualTo(490_000_000L);
        assertThat(item.latestPriceSource()).isEqualTo("동부회원권");
        assertThat(item.sourcePrices()).hasSize(3)
                .filteredOn(CourseListItemResponse.SourcePriceItem::needsCheck)
                .extracting(CourseListItemResponse.SourcePriceItem::source)
                .containsExactly("프리미엄회원권");
    }

    @Test
    @DisplayName("상세는 확인 필요 가격을 목록에 남기고 최저가 표시는 다음 가격에 붙인다 (#635)")
    void getDetail_isolatedLowPrice_marksNextPriceAsLowest() {
        LocalDateTime collectedAt = LocalDateTime.of(2026, 12, 28, 7, 0);
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of(
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동부회원권", null, 490_000_000L, collectedAt, true, false),
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "프리미엄회원권", null, 300_000_000L, collectedAt, true, true)));
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());

        CourseDetailResponse detail = courseService.getDetail(COURSE_ID);

        assertThat(detail.latestPrice()).isEqualTo(490_000_000L);
        assertThat(detail.latestPriceSource()).isEqualTo("동부회원권");
        assertThat(detail.sources()).extracting(
                        CourseDetailResponse.SourcePrice::sourceName,
                        CourseDetailResponse.SourcePrice::isLowest,
                        CourseDetailResponse.SourcePrice::needsCheck)
                .containsExactly(tuple("동부회원권", true, false), tuple("프리미엄회원권", false, true));
    }

    @Test
    @DisplayName("대표 가격은 거래소별 최신가 중 최저가다 (매수자 관점)")
    void search_listPrice_isMinOfSourcePrices() {
        // given — 동아 450,000,000 / 동부 438,000,000
        stubSearch(List.of(
                new Object[]{COURSE_ID, "동아골프", 450_000_000L,
                        java.sql.Timestamp.valueOf("2026-07-07 07:00:00")},
                new Object[]{COURSE_ID, "동부회원권", 438_000_000L,
                        java.sql.Timestamp.valueOf("2026-07-06 09:00:00")}));

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, null, pageable);

        // then — 최신 수집가(450M)가 아니라 거래소 최저가(438M)가 대표 가격
        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isEqualTo(438_000_000L);
        assertThat(item.sourcePrices()).hasSize(2);
        // updatedAt은 기존 로직(소스 무관 최신 수집 시각) 유지
        assertThat(item.updatedAt()).isEqualTo("2026-07-06T09:00");
        assertThat(item.latestPriceSource()).isEqualTo("동부회원권");
        assertThat(item.sourcePrices().get(1).collectedAt()).isEqualTo("2026-07-06T09:00");
        assertThat(item.sourcePrices().get(1).fresh()).isTrue();
    }

    @Test
    @DisplayName("거래소별 가격이 없으면 소스 무관 최신가로 폴백한다")
    void search_noSourcePrices_fallsBackToLatest() {
        // given
        stubSearch(List.of());

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, null, pageable);

        // then
        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isEqualTo(450_000_000L);
        assertThat(item.sourcePrices()).isEmpty();
    }

    @Test
    @DisplayName("목록 changeRate는 공통 출처의 7일 등락률이다 (#498)")
    void search_changeRate_usesCommonSourceChange() {
        stubSearch(List.of(
                new Object[]{COURSE_ID, "동아골프", 450_000_000L},
                new Object[]{COURSE_ID, "동부회원권", 438_000_000L}));
        given(priceService.getPriceChanges(anyList(), eq(Duration.ofDays(7))))
                .willReturn(Map.of(COURSE_ID, change(COURSE_ID, 438_000_000L, 400_000_000L, "9.50")));

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, null, pageable);

        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isEqualTo(438_000_000L);
        assertThat(item.changeRate()).isEqualTo(9.5);
    }

    @Test
    @DisplayName("price_asc/price_desc/latest 정렬은 price_history 재조회 없이 비정규화 컬럼으로 대표가/갱신시각을 채운다 (#100)")
    void searchWithPriceSort_usesDenormalizedColumns_withoutExtraPriceHistoryQuery() {
        // given — searchWithPriceSort 네이티브 쿼리가 이미 latest_price(_at)까지 채워서 반환한다고 가정
        course.updateLatestPrice(438_000_000L, "동부회원권", LocalDateTime.of(2026, 7, 7, 7, 0));
        given(courseRepository.searchWithPriceSort(
                any(), any(), any(), any(), eq("price_asc"), anyInt(), anyLong()))
                .willReturn(List.of(course));
        given(courseRepository.countSearch(any(), any(), any(), any())).willReturn(1L);
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of());

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, "price_asc", pageable);

        // then — 비정규화 컬럼에서 바로 채워지고, price_history 배치 재조회(getLatestPriceBatch)는 호출되지 않는다
        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isEqualTo(438_000_000L);
        assertThat(item.updatedAt()).isEqualTo("2026-07-07T07:00");
        then(priceService).should(never()).getLatestPriceBatch(anyList());
    }

    @Test
    @DisplayName("price_asc 정렬 대상 코스에 latest_price가 없으면 대표가/갱신시각이 null이다")
    void searchWithPriceSort_noLatestPrice_returnsNulls() {
        // given
        given(courseRepository.searchWithPriceSort(
                any(), any(), any(), any(), eq("price_asc"), anyInt(), anyLong()))
                .willReturn(List.of(course));
        given(courseRepository.countSearch(any(), any(), any(), any())).willReturn(1L);
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of());

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, "price_asc", pageable);

        // then
        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isNull();
        assertThat(item.updatedAt()).isNull();
    }

    @Test
    @DisplayName("랭킹은 등락률 내림차순 전체 순위를 만들어 요청한 페이지만큼 잘라 반환한다")
    void getRanking_slicesFullRanking() {
        stubRanking(Duration.ofDays(7));

        RankingPageResponse result = courseService.getRanking("7D", "GAIN", null, 0, 2);

        assertThat(result.content()).extracting(RankingItemResponse::courseId).containsExactly(1L, 2L);
        assertThat(result.content().get(0).rank()).isEqualTo(1);
        assertThat(result.content().get(0).changeRate()).isEqualTo(12.5);
        assertThat(result.content().get(0).changeAmount()).isEqualTo(50_000_000L);
        assertThat(result.totalElements()).isEqualTo(3);
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    @DisplayName("상승 랭킹은 등락률이 같으면 코스 ID 오름차순이고 하락, 보합, 기준가 0인 코스는 빠진다")
    void getRanking_gainOrdersByRateThenId() {
        stubRanking(Duration.ofDays(7));

        RankingPageResponse result = courseService.getRanking("7d", "GAIN", null, 0, 20);

        assertThat(result.content()).extracting(RankingItemResponse::courseId).containsExactly(1L, 2L, 5L);
    }

    @Test
    @DisplayName("하락 랭킹은 등락률 오름차순이고 순위는 페이지를 넘어 이어진다")
    void getRanking_lossOrdersAscendingAndContinuesRank() {
        stubRanking(Duration.ofDays(30));

        RankingPageResponse result = courseService.getRanking("30d", "LOSS", null, 1, 1);

        assertThat(result.content()).singleElement().satisfies(item -> {
            assertThat(item.courseId()).isEqualTo(6L);
            assertThat(item.rank()).isEqualTo(2);
        });
        assertThat(result.totalElements()).isEqualTo(2);
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    @DisplayName("랭킹은 요청한 종류의 코스만 등락률을 계산한다")
    void getRanking_filtersCourseType() {
        MembershipCourse golf = buildCourse(1L, "88", "경기");
        MembershipCourse condo = MembershipCourse.builder()
                .name("콘도").courseType(CourseType.CONDO).membershipType(MembershipType.REGULAR).build();
        ReflectionTestUtils.setField(condo, "id", 9L);
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(golf, condo));
        given(priceService.getPriceChanges(List.of(1L), Duration.ofDays(1)))
                .willReturn(Map.of(1L, change(1L, 110L, 100L, "10.00")));

        RankingPageResponse result = courseService.getRanking("1d", "GAIN", CourseType.GOLF, 0, 20);

        assertThat(result.content()).extracting(RankingItemResponse::courseId).containsExactly(1L);
    }

    @Test
    @DisplayName("랭킹 대상이 없으면 빈 페이지와 전체 개수 0을 반환한다")
    void getRanking_noRows_returnsEmptyPage() {
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of());

        RankingPageResponse result = courseService.getRanking("7d", "GAIN", null, 0, 20);

        assertThat(result.content()).isEmpty();
        assertThat(result.totalElements()).isZero();
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    @DisplayName("범위를 넘은 랭킹 페이지는 비어 있고 전체 개수는 유지한다")
    void getRanking_pageBeyondRange_keepsTotal() {
        stubRanking(Duration.ofDays(7));

        RankingPageResponse result = courseService.getRanking("7d", "GAIN", null, 999, 20);

        assertThat(result.content()).isEmpty();
        assertThat(result.totalElements()).isEqualTo(3);
        assertThat(result.hasNext()).isFalse();
    }

    private void stubRanking(Duration period) {
        List<MembershipCourse> courses = java.util.stream.LongStream.rangeClosed(1, 7)
                .mapToObj(id -> buildCourse(id, "코스" + id, "경기"))
                .toList();
        given(courseRepository.findAllByActiveTrue()).willReturn(courses);
        given(priceService.getPriceChanges(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L), period)).willReturn(Map.of(
                1L, change(1L, 450_000_000L, 400_000_000L, "12.50"),
                2L, change(2L, 210_000_000L, 200_000_000L, "5.00"),
                3L, change(3L, 180_000_000L, 200_000_000L, "-10.00"),
                4L, change(4L, 100_000_000L, 100_000_000L, "0.00"),
                5L, change(5L, 105_000_000L, 100_000_000L, "5.00"),
                6L, change(6L, 90_000_000L, 100_000_000L, "-10.00"),
                7L, change(7L, 100_000_000L, 0L, null)));
    }

    private static PriceChange change(long courseId, long current, long base, String rate) {
        return new PriceChange(courseId, current, base, rate == null ? null : new BigDecimal(rate));
    }

    @Test
    @DisplayName("소스가 4개인 코스는 min/max/diffAmount/diffRate가 N-way로 계산된다")
    void getSourceComparison_calculatesMinMaxDiff_forMultiSourceCourse() {
        // given — 88 코스: 동아 450M / 동부 438M / 시세닷컴 430M / 에이스 460M
        MembershipCourse course88 = buildCourse(1L, "88", "경기");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course88));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 450_000_000L},
                new Object[]{1L, "동부회원권", 438_000_000L},
                new Object[]{1L, "시세닷컴", 430_000_000L},
                new Object[]{1L, "에이스회원권", 460_000_000L}));

        // when
        List<SourceComparisonItem> result = courseService.getSourceComparison(10);

        // then — min 430M / max 460M / diff 30M / diffRate 6.98%
        assertThat(result).hasSize(1);
        SourceComparisonItem item = result.get(0);
        assertThat(item.courseId()).isEqualTo(1L);
        assertThat(item.name()).isEqualTo("88");
        assertThat(item.prices()).hasSize(4)
                .extracting(SourceComparisonItem.SourcePricePoint::sourceName)
                .containsExactlyInAnyOrder("동아골프", "동부회원권", "시세닷컴", "에이스회원권");
        assertThat(item.minPrice()).isEqualTo(430_000_000L);
        assertThat(item.maxPrice()).isEqualTo(460_000_000L);
        assertThat(item.diffAmount()).isEqualTo(30_000_000L);
        assertThat(item.diffRate()).isEqualTo(6.98);
    }

    @Test
    @DisplayName("거래소 간 가격 차이와 최대 차이율은 한 거래소만 크게 낮은 가격을 빼고 계산한다 (#635)")
    void sourceComparisonAndSummary_ignoreIsolatedLowPrice() {
        MembershipCourse newKorea = buildCourse(1L, "뉴코리아", "경기");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(newKorea));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 520_000_000L},
                new Object[]{1L, "동부회원권", 490_000_000L},
                new Object[]{1L, "프리미엄회원권", 300_000_000L}));

        SourceComparisonItem item = courseService.getSourceComparison(10).get(0);

        assertThat(item.prices()).extracting(SourceComparisonItem.SourcePricePoint::sourceName)
                .containsExactly("동아골프", "동부회원권");
        assertThat(item.minPrice()).isEqualTo(490_000_000L);
        assertThat(item.diffRate()).isEqualTo(6.12);
        assertThat(courseService.getSummary().maxSpreadRate()).isEqualTo(6.12);
        assertThat(courseService.getSummary().comparedCourses()).isEqualTo(1);
    }

    @Test
    @DisplayName("소스가 1개뿐인 코스는 비교 불가하므로 결과에서 제외된다")
    void getSourceComparison_excludesSingleSourceCourse() {
        // given
        MembershipCourse lonely = buildCourse(2L, "외톨이CC", "강원");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(lonely));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.<Object[]>of(
                new Object[]{2L, "동아골프", 100_000_000L}));

        // when
        List<SourceComparisonItem> result = courseService.getSourceComparison(10);

        // then
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("비활성 코스는 findAllByActiveTrue()로 DB 레벨에서 이미 제외되어 비교 대상에 없다 (#100)")
    void getSourceComparison_excludesInactiveCourse() {
        // given — 비활성 코스는 findAllByActiveTrue()가 애초에 반환하지 않는다
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of());

        // when
        List<SourceComparisonItem> result = courseService.getSourceComparison(10);

        // then
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("diffRate 절대값 내림차순으로 정렬하고 limit을 적용한다")
    void getSourceComparison_sortsByDiffRateDesc_andAppliesLimit() {
        // given — 88 코스 diffRate 6.98% (430M~460M), Small 코스 diffRate 5.0% (200M~210M)
        MembershipCourse course88 = buildCourse(1L, "88", "경기");
        MembershipCourse courseSmall = buildCourse(3L, "Small", "서울");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course88, courseSmall));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 450_000_000L},
                new Object[]{1L, "동부회원권", 438_000_000L},
                new Object[]{1L, "시세닷컴", 430_000_000L},
                new Object[]{1L, "에이스회원권", 460_000_000L},
                new Object[]{3L, "동부회원권", 200_000_000L},
                new Object[]{3L, "시세닷컴", 210_000_000L}));

        // when — limit=1이므로 diffRate가 더 큰 88 코스만 반환
        List<SourceComparisonItem> result = courseService.getSourceComparison(1);

        // then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).courseId()).isEqualTo(1L);
        assertThat(result.get(0).diffRate()).isEqualTo(6.98);
    }

    @Test
    @DisplayName("getSummary는 소스 2개 이상 종목 수(comparedCourses)와 최대 스프레드율(maxSpreadRate)을 계산한다")
    void getSummary_calculatesSpreadMetrics() {
        // given — 88(4소스 430M~460M → 6.98%), Small(2소스 200M/210M → 5.0%), 외톨이(1소스, 제외)
        MembershipCourse course88 = buildCourse(1L, "88", "경기");
        MembershipCourse courseSmall = buildCourse(3L, "Small", "서울");
        MembershipCourse lonely = buildCourse(2L, "외톨이CC", "강원");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course88, courseSmall, lonely));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 450_000_000L},
                new Object[]{1L, "동부회원권", 438_000_000L},
                new Object[]{1L, "시세닷컴", 430_000_000L},
                new Object[]{1L, "에이스회원권", 460_000_000L},
                new Object[]{3L, "동부회원권", 200_000_000L},
                new Object[]{3L, "시세닷컴", 210_000_000L},
                new Object[]{2L, "동아골프", 100_000_000L}));

        // when
        MarketSummaryResponse summary = courseService.getSummary();

        // then — 소스 1개인 외톨이는 제외, 최대 스프레드는 88 코스의 6.98%
        assertThat(summary.comparedCourses()).isEqualTo(2);
        assertThat(summary.maxSpreadRate()).isEqualTo(6.98);
    }

    @Test
    @DisplayName("getSummary는 공통 출처의 1일 등락으로 상승, 하락 종목을 센다 (#498)")
    void getSummary_countsRisersAndFallersFromCommonSourceChange() {
        MembershipCourse course88 = buildCourse(1L, "88", "경기");
        MembershipCourse courseSmall = buildCourse(3L, "Small", "서울");
        MembershipCourse flat = buildCourse(4L, "보합", "충청");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course88, courseSmall, flat));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 450_000_000L},
                new Object[]{1L, "시세닷컴", 430_000_000L},
                new Object[]{3L, "동부회원권", 200_000_000L},
                new Object[]{3L, "시세닷컴", 210_000_000L},
                new Object[]{4L, "동아골프", 100_000_000L}));
        given(priceService.getPriceChanges(anyList(), eq(Duration.ofDays(1)))).willReturn(Map.of(
                1L, change(1L, 430_000_000L, 420_000_000L, "2.38"),
                3L, change(3L, 200_000_000L, 205_000_000L, "-2.44"),
                4L, change(4L, 100_000_000L, 100_000_000L, "0.00")));

        MarketSummaryResponse summary = courseService.getSummary();

        assertThat(summary.risers()).isEqualTo(1);
        assertThat(summary.fallers()).isEqualTo(1);
    }

    @Test
    @DisplayName("getSummary는 소스가 1개뿐인 종목을 comparedCourses에서 제외한다")
    void getSummary_excludesSingleSourceCourse() {
        // given
        MembershipCourse lonely = buildCourse(2L, "외톨이CC", "강원");
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(lonely));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.<Object[]>of(
                new Object[]{2L, "동아골프", 100_000_000L}));

        // when
        MarketSummaryResponse summary = courseService.getSummary();

        // then
        assertThat(summary.comparedCourses()).isEqualTo(0);
        assertThat(summary.maxSpreadRate()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("getSummary는 활성 종목이 없으면 모든 지표가 0이다")
    void getSummary_noCourses_returnsZeros() {
        // given
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of());

        // when
        MarketSummaryResponse summary = courseService.getSummary();

        // then
        assertThat(summary.updatedToday()).isEqualTo(0);
        assertThat(summary.risers()).isEqualTo(0);
        assertThat(summary.fallers()).isEqualTo(0);
        assertThat(summary.comparedCourses()).isEqualTo(0);
        assertThat(summary.maxSpreadRate()).isEqualTo(0.0);
    }
}
