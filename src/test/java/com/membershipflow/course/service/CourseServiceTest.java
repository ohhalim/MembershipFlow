package com.membershipflow.course.service;

import com.membershipflow.course.dto.CourseDetailResponse;
import com.membershipflow.course.dto.CourseListItemResponse;
import com.membershipflow.course.dto.MarketSummaryResponse;
import com.membershipflow.course.dto.RankingPageResponse;
import com.membershipflow.course.dto.SourceComparisonItem;
import com.membershipflow.course.entity.CourseInfo;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.service.PriceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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
                        LocalDateTime.of(2026, 7, 7, 6, 0), false),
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
    @DisplayName("상세의 changeRate는 latestPrice와 7일 기준가를 비교한 값이다 (#168)")
    void getDetail_changeRate_comparesLatestPriceWithBasePrice() {
        // given — 거래소 최저가 438,000,000 vs 7일 전 기준가 400,000,000 → +9.5%
        given(courseRepository.findById(COURSE_ID)).willReturn(Optional.of(course));
        given(priceService.getLatestBySource(COURSE_ID)).willReturn(List.of(
                new com.membershipflow.price.dto.LatestSourcePriceResponse(
                        "동부회원권", "http://dbm-market.co.kr", 438_000_000L,
                        LocalDateTime.of(2026, 7, 7, 7, 0))));
        given(courseInfoRepository.findByCourseId(COURSE_ID)).willReturn(Optional.empty());
        PriceHistory base = PriceHistory.builder()
                .price(400_000_000L)
                .collectedAt(LocalDateTime.of(2026, 6, 30, 7, 0))
                .build();
        given(priceService.get7dBasePriceBatch(List.of(COURSE_ID)))
                .willReturn(Map.of(COURSE_ID, base));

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
    @DisplayName("changeRate는 대표 최저가와 7일 대표 기준가를 비교한다 (#262)")
    void search_changeRate_usesRepresentativePrice() {
        // given — 대표 최신가 438,000,000 / 7일 전 기준가 400,000,000 → +9.5%
        PriceHistory base = PriceHistory.builder()
                .price(400_000_000L)
                .collectedAt(LocalDateTime.of(2026, 6, 30, 7, 0))
                .build();
        stubSearch(List.of(
                new Object[]{COURSE_ID, "동아골프", 450_000_000L},
                new Object[]{COURSE_ID, "동부회원권", 438_000_000L}));
        given(priceService.get7dBasePriceBatch(anyList()))
                .willReturn(Map.of(COURSE_ID, base));

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, null, pageable);

        // then — 대표 가격과 등락률 모두 거래소별 대표 최저가 기준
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
        given(priceService.get7dBasePriceBatch(anyList())).willReturn(Map.of());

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
        given(priceService.get7dBasePriceBatch(anyList())).willReturn(Map.of());

        // when
        Page<CourseListItemResponse> result =
                courseService.search(null, null, null, null, "price_asc", pageable);

        // then
        CourseListItemResponse item = result.getContent().get(0);
        assertThat(item.latestPrice()).isNull();
        assertThat(item.updatedAt()).isNull();
    }

    @Test
    @DisplayName("랭킹은 DB에서 정렬·페이지 처리된 행을 응답으로 변환한다")
    void getRanking_usesDatabasePagination() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), org.mockito.ArgumentMatchers.isNull(),
                eq("GAIN"), eq(2), eq(0L)))
                .willReturn(List.<Object[]>of(
                        new Object[]{1L, "88", "경기", "GOLF", "REGULAR",
                                450_000_000L, 400_000_000L, new BigDecimal("12.50"), 50_000_000L, 3L},
                        new Object[]{2L, "남서울", "경기", "GOLF", "REGULAR",
                                210_000_000L, 200_000_000L, new BigDecimal("5.00"), 10_000_000L, 3L}));

        RankingPageResponse result = courseService.getRanking("7D", "GAIN", null, 0, 2);

        assertThat(result.content()).hasSize(2);
        assertThat(result.content().get(0).rank()).isEqualTo(1);
        assertThat(result.content().get(0).changeRate()).isEqualTo(12.5);
        assertThat(result.totalElements()).isEqualTo(3);
        assertThat(result.hasNext()).isTrue();
        then(courseRepository).should(never()).findAllByActiveTrue();
        then(courseRepository).should(never()).countRanking(any(), any(), any(), any(), any());
        then(priceService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("두 번째 랭킹 페이지의 순위는 DB offset 다음 번호부터 시작한다")
    void getRanking_secondPage_assignsOffsetRank() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), eq("GOLF"), eq("LOSS"), eq(2), eq(2L)))
                .willReturn(List.<Object[]>of(
                        new Object[]{3L, "가평", "경기", "GOLF", "REGULAR",
                                180_000_000L, 200_000_000L, new BigDecimal("-10.00"), -20_000_000L, 3L}));

        RankingPageResponse result = courseService.getRanking("1M", "LOSS", CourseType.GOLF, 1, 2);

        assertThat(result.content()).singleElement()
                .satisfies(item -> assertThat(item.rank()).isEqualTo(3));
        assertThat(result.totalElements()).isEqualTo(3);
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    @DisplayName("첫 랭킹 페이지가 비어 있으면 개수 쿼리 없이 전체 개수 0을 반환한다")
    void getRanking_emptyFirstPage_returnsZeroWithoutCountQuery() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), org.mockito.ArgumentMatchers.isNull(),
                eq("GAIN"), eq(20), eq(0L)))
                .willReturn(List.of());

        RankingPageResponse result = courseService.getRanking("7d", "GAIN", null, 0, 20);

        assertThat(result.content()).isEmpty();
        assertThat(result.totalElements()).isZero();
        assertThat(result.hasNext()).isFalse();
        then(courseRepository).should(never()).countRanking(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("범위를 넘은 랭킹 페이지는 개수 쿼리로 전체 개수를 채운다")
    void getRanking_pageBeyondRange_usesCountQuery() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), org.mockito.ArgumentMatchers.isNull(),
                eq("GAIN"), eq(20), eq(19_980L)))
                .willReturn(List.of());
        given(courseRepository.countRanking(
                any(), any(), any(), org.mockito.ArgumentMatchers.isNull(), eq("GAIN")))
                .willReturn(22L);

        RankingPageResponse result = courseService.getRanking("7d", "GAIN", null, 999, 20);

        assertThat(result.content()).isEmpty();
        assertThat(result.totalElements()).isEqualTo(22);
        assertThat(result.hasNext()).isFalse();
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
    @DisplayName("getSummary는 출처별 최신가 중 최저가를 현재가로 써서 1일 기준가와 비교해 상승·하락 종목을 센다")
    void getSummary_countsRisersAndFallersFromLowestSourcePrice() {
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
        given(priceService.getBasePriceBatch(anyList(), any())).willReturn(Map.of(
                1L, PriceHistory.builder().price(420_000_000L).build(),
                3L, PriceHistory.builder().price(205_000_000L).build(),
                4L, PriceHistory.builder().price(100_000_000L).build()));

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
