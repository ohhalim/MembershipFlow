package com.membershipflow.course.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

import com.membershipflow.common.config.CacheConfig;
import com.membershipflow.course.dto.SourceComparisonItem;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.event.PriceDataUpdatedEvent;
import com.membershipflow.price.service.PriceService;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(MockitoExtension.class)
class CourseServiceCacheTest {

    @Mock MembershipCourseRepository courseRepository;
    @Mock CourseInfoRepository courseInfoRepository;
    @Mock PriceService priceService;
    @Mock PlatformTransactionManager transactionManager;

    CourseService courseService;

    @BeforeEach
    void setUp() {
        courseService = new CourseService(
                courseRepository, courseInfoRepository, priceService, new CacheConfig().cacheManager(),
                transactionManager);
    }

    @Test
    @DisplayName("요약은 한 번 계산한 결과를 재사용하고 가격 갱신 이벤트 뒤에 다시 계산한다")
    void summary_isCachedUntilPriceDataUpdated() {
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course(1L)));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of());

        courseService.getSummary();
        courseService.getSummary();
        then(courseRepository).should(times(1)).findAllByActiveTrue();

        courseService.evictMarketCaches(new PriceDataUpdatedEvent("동부회원권"));
        courseService.getSummary();
        then(courseRepository).should(times(2)).findAllByActiveTrue();
    }

    @Test
    @DisplayName("캐시에서 응답하면 트랜잭션을 열지 않고, 계산할 때만 읽기 전용 트랜잭션을 연다")
    void cacheHit_doesNotOpenTransaction() {
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course(1L)));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of());

        courseService.getSummary();
        courseService.getSummary();
        courseService.getSummary();

        org.mockito.ArgumentCaptor<org.springframework.transaction.TransactionDefinition> definition =
                org.mockito.ArgumentCaptor.forClass(org.springframework.transaction.TransactionDefinition.class);
        then(transactionManager).should(times(1)).getTransaction(definition.capture());
        assertThat(definition.getValue().isReadOnly()).isTrue();
    }

    @Test
    @DisplayName("랭킹은 기간, 방향, 종류가 같으면 페이지가 달라도 한 번만 조회한다")
    void ranking_sharesOneQueryAcrossPages() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), eq(null), eq("GAIN"), eq(Integer.MAX_VALUE), eq(0L)))
                .willReturn(rows(3));

        assertThat(courseService.getRanking("7d", "GAIN", null, 0, 2).content()).hasSize(2);
        assertThat(courseService.getRanking("7D", "gain", null, 1, 2).content())
                .singleElement()
                .satisfies(item -> assertThat(item.rank()).isEqualTo(3));

        then(courseRepository).should(times(1)).findRankingPage(
                any(), any(), any(), eq(null), eq("GAIN"), eq(Integer.MAX_VALUE), eq(0L));
    }

    @Test
    @DisplayName("랭킹은 방향과 종류가 다르면 따로 조회한다")
    void ranking_separatesSortAndCourseType() {
        given(courseRepository.findRankingPage(
                any(), any(), any(), any(), any(), eq(Integer.MAX_VALUE), eq(0L)))
                .willReturn(rows(1));

        courseService.getRanking("7d", "GAIN", null, 0, 20);
        courseService.getRanking("7d", "LOSS", null, 0, 20);
        courseService.getRanking("7d", "GAIN", CourseType.GOLF, 0, 20);
        courseService.getRanking("30d", "GAIN", null, 0, 20);

        then(courseRepository).should(times(4)).findRankingPage(
                any(), any(), any(), any(), any(), eq(Integer.MAX_VALUE), eq(0L));
    }

    @Test
    @DisplayName("출처 비교는 전체 목록을 한 번 계산하고 limit만큼 잘라 반환한다")
    void sourceComparison_sharesOneCalculationAcrossLimits() {
        given(courseRepository.findAllByActiveTrue()).willReturn(List.of(course(1L), course(2L)));
        given(priceService.getLatestPerSourceRows(anyList())).willReturn(List.of(
                new Object[]{1L, "동아골프", 100L},
                new Object[]{1L, "시세닷컴", 150L},
                new Object[]{2L, "동아골프", 100L},
                new Object[]{2L, "시세닷컴", 110L}));

        List<SourceComparisonItem> top1 = courseService.getSourceComparison(1);
        List<SourceComparisonItem> top5 = courseService.getSourceComparison(5);

        assertThat(top1).extracting(SourceComparisonItem::courseId).containsExactly(1L);
        assertThat(top5).extracting(SourceComparisonItem::courseId).containsExactly(1L, 2L);
        then(priceService).should(times(1)).getLatestPerSourceRows(anyList());
    }

    @Test
    @DisplayName("검색어와 지역 조건이 없는 기본 목록은 캐시하고, 검색어가 있으면 매번 조회한다")
    void list_cachesDefaultViewOnly() {
        org.springframework.data.domain.PageRequest pageable =
                org.springframework.data.domain.PageRequest.of(0, 20);
        given(courseRepository.search(any(), any(), any(), any(), any()))
                .willReturn(org.springframework.data.domain.Page.empty(pageable));

        courseService.search(null, CourseType.GOLF, null, null, "name", pageable);
        courseService.search(null, CourseType.GOLF, null, null, "unknown-sort", pageable);
        then(courseRepository).should(times(1)).search(any(), any(), any(), any(), any());

        courseService.search("88", CourseType.GOLF, null, null, "name", pageable);
        courseService.search("88", CourseType.GOLF, null, null, "name", pageable);
        then(courseRepository).should(times(3)).search(any(), any(), any(), any(), any());

        courseService.evictMarketCaches(new PriceDataUpdatedEvent("동부회원권"));
        courseService.search(null, CourseType.GOLF, null, null, "name", pageable);
        then(courseRepository).should(times(4)).search(any(), any(), any(), any(), any());
    }

    private static MembershipCourse course(Long id) {
        MembershipCourse course = MembershipCourse.builder()
                .name("코스" + id).region("경기").courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();
        ReflectionTestUtils.setField(course, "id", id);
        return course;
    }

    private static List<Object[]> rows(int count) {
        return java.util.stream.IntStream.rangeClosed(1, count)
                .mapToObj(id -> new Object[]{(long) id, "코스" + id, "경기", "GOLF", "REGULAR",
                        110L, 100L, new BigDecimal("10.00"), 10L})
                .toList();
    }
}
