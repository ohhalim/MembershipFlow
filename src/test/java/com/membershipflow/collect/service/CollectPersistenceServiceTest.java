package com.membershipflow.collect.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.entity.CrawlType;
import com.membershipflow.collect.repository.CollectRunRepository;
import com.membershipflow.collect.repository.CourseAliasRepository;
import com.membershipflow.collect.repository.CourseSourceMappingRepository;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.repository.PriceHistoryRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class CollectPersistenceServiceTest {

    @Mock CourseAliasRepository courseAliasRepository;
    @Mock CollectRunRepository collectRunRepository;
    @Mock MembershipCourseRepository membershipCourseRepository;
    @Mock CourseInfoRepository courseInfoRepository;
    @Mock PriceHistoryRepository priceHistoryRepository;
    @Mock CourseSourceMappingRepository courseSourceMappingRepository;

    private CollectPersistenceService service;
    private CrawlSource source;
    private CollectRun run;

    @BeforeEach
    void setUp() {
        service = new CollectPersistenceService(courseAliasRepository, collectRunRepository,
                membershipCourseRepository, courseInfoRepository, priceHistoryRepository,
                courseSourceMappingRepository);
        source = CrawlSource.builder()
                .name("시세닷컴")
                .baseUrl("http://www.m-sise.com")
                .crawlType(CrawlType.JSOUP)
                .active(true)
                .build();
        run = CollectRun.builder().source(source).parserVersion("1.0").build();
        given(collectRunRepository.save(run)).willReturn(run);
    }

    @Test
    @DisplayName("구분 칸의 상품명은 정규화한 코스명 뒤에 붙여 다른 출처와 같은 코스로 저장한다")
    void productName_isAppendedAfterNormalization() {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse regular = course(29L, "레이크우드", MembershipType.REGULAR);
        MembershipCourse privilege = course(139L, "레이크우드프리빌리지", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크우드", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(regular));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "레이크우드프리빌리지", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(privilege));

        service.saveCollectedPrices(source, run, List.of(
                price("레이크우드CC", null, MembershipType.REGULAR, 135_000_000L),
                price("레이크우드CC", "프리빌리지", MembershipType.REGULAR, 245_000_000L)));

        assertThat(savedHistories())
                .extracting(h -> h.getCourse().getId(), PriceHistory::getPrice)
                .containsExactly(
                        tuple(29L, 135_000_000L),
                        tuple(139L, 245_000_000L));
    }

    @Test
    @DisplayName("별칭으로 바꾼 코스명에도 상품명을 붙인다")
    void productName_isAppendedAfterAlias() {
        given(courseAliasRepository.findAll()).willReturn(List.of(
                CourseAlias.builder().aliasName("한림광릉(광릉포레스트)").canonicalName("한림광릉").build()));
        MembershipCourse family = course(700L, "한림광릉주중가족", MembershipType.WEEKDAY);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "한림광릉주중가족", CourseType.GOLF, MembershipType.WEEKDAY)).willReturn(Optional.of(family));

        service.saveCollectedPrices(source, run, List.of(
                price("한림광릉(광릉포레스트)", "주중가족", MembershipType.WEEKDAY, 23_000_000L)));

        assertThat(savedHistories()).extracting(h -> h.getCourse().getId()).containsExactly(700L);
    }

    @Test
    @DisplayName("다른 출처 중앙값의 절반 이하나 두 배 이상인 가격은 저장하지 않고 경고를 남긴다")
    void outlierAgainstOtherSources_isExcluded(CapturedOutput output) {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse hwasan = course(85L, "화산", MembershipType.REGULAR);
        MembershipCourse grand = course(9L, "그랜드", MembershipType.REGULAR);
        MembershipCourse solmoro = course(37L, "솔모로", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "화산", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(hwasan));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "그랜드", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(grand));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "솔모로", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(solmoro));
        given(priceHistoryRepository.findLatestPerSourceByCourseIds(List.of(85L, 9L, 37L))).willReturn(List.of(
                row(85L, "시세닷컴", 120_000_000L),
                row(85L, "동부회원권", 1_160_000_000L),
                row(85L, "동아골프", 1_270_000_000L),
                row(85L, "회원권SEARCH", 1_310_000_000L),
                row(9L, "동아골프", 38_000_000L),
                row(9L, "회원권SEARCH", 46_000_000L),
                row(37L, "동아골프", 84_000_000L),
                row(37L, "회원권SEARCH", 83_000_000L)));

        service.saveCollectedPrices(source, run, List.of(
                price("화산", null, MembershipType.REGULAR, 120_000_000L),
                price("그랜드", null, MembershipType.REGULAR, 171_500_000L),
                price("솔모로", null, MembershipType.REGULAR, 88_500_000L)));

        assertThat(savedHistories()).extracting(h -> h.getCourse().getId()).containsExactly(37L);
        assertThat(hwasan.getLatestPrice()).isNull();
        assertThat(run.getSuccessCount()).isEqualTo(1);
        assertThat(run.getFailCount()).isZero();
        assertThat(output.getOut())
                .contains("가격 이상치 저장 제외: source=시세닷컴 courseId=85 courseName=화산 price=120000000원 다른출처중앙값=1270000000원")
                .contains("가격 이상치 저장 제외: source=시세닷컴 courseId=9 courseName=그랜드 price=171500000원 다른출처중앙값=42000000원")
                .contains("이상치 제외=2");
    }

    @Test
    @DisplayName("다른 출처가 한 곳뿐이면 어느 쪽이 틀렸는지 알 수 없어 그대로 저장한다")
    void singleOtherSource_isNotJudged() {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse hwasan = course(85L, "화산", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "화산", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(hwasan));
        given(priceHistoryRepository.findLatestPerSourceByCourseIds(List.of(85L))).willReturn(List.<Object[]>of(
                row(85L, "동부회원권", 1_160_000_000L)));

        service.saveCollectedPrices(source, run, List.of(
                price("화산", null, MembershipType.REGULAR, 120_000_000L)));

        assertThat(savedHistories()).extracting(PriceHistory::getPrice).containsExactly(120_000_000L);
    }

    @Test
    @DisplayName("저장할 코스가 없으면 다른 출처 가격을 조회하지 않는다")
    void noMatchedCourse_skipsReferenceLookup() {
        given(courseAliasRepository.findAll()).willReturn(List.of());

        service.saveCollectedPrices(source, run, List.of());

        verify(priceHistoryRepository, never()).findLatestPerSourceByCourseIds(anyList());
    }

    private List<PriceHistory> savedHistories() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PriceHistory>> captor = ArgumentCaptor.forClass(List.class);
        verify(priceHistoryRepository).saveAll(captor.capture());
        return captor.getValue();
    }

    private static MembershipCourse course(Long id, String name, MembershipType type) {
        MembershipCourse course = MembershipCourse.builder()
                .name(name)
                .courseType(CourseType.GOLF)
                .membershipType(type)
                .build();
        ReflectionTestUtils.setField(course, "id", id);
        return course;
    }

    private CollectedPrice price(String name, String product, MembershipType type, long price) {
        return new CollectedPrice(name, null, CourseType.GOLF, type, 36, price, source.getName(), null, product);
    }

    private static Object[] row(Long courseId, String sourceName, long price) {
        return new Object[]{courseId, sourceName, price, null};
    }
}
