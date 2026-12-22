package com.membershipflow.collect.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CourseSourceMapping;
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
    @DisplayName("한 출처의 여러 행이 같은 코스로 연결되면 최저가 한 건만 저장하고 제외 건수를 경고로 남긴다")
    void rowsOfSameCourse_keepsLowestPrice(CapturedOutput output) {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse benest = course(303L, "안성베네스트", MembershipType.PREFERRED);
        MembershipCourse solmoro = course(37L, "솔모로", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "안성베네스트", CourseType.GOLF, MembershipType.PREFERRED)).willReturn(Optional.of(benest));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "솔모로", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(solmoro));

        service.saveCollectedPrices(source, run, List.of(
                price("안성베네스트", null, MembershipType.PREFERRED, 203_000_000L),
                price("솔모로", null, MembershipType.REGULAR, 88_500_000L),
                price("안성베네스트", null, MembershipType.PREFERRED, 253_000_000L)));

        assertThat(savedHistories())
                .extracting(h -> h.getCourse().getId(), PriceHistory::getPrice)
                .containsExactly(tuple(303L, 203_000_000L), tuple(37L, 88_500_000L));
        assertThat(benest.getLatestPrice()).isEqualTo(203_000_000L);
        assertThat(run.getSuccessCount()).isEqualTo(2);
        assertThat(run.getFailCount()).isZero();
        assertThat(output.getOut())
                .contains("[시세닷컴] 같은 코스 중복 행 저장 제외: 1건 [안성베네스트 courseId=303 price=253000000원]")
                .contains("중복 행 제외=1");
    }

    @Test
    @DisplayName("같은 코스의 최저가 행이 이상치면 이상치를 뺀 나머지 중 최저가를 저장한다")
    void rowsOfSameCourse_outlierIsExcludedBeforeKeepingLowest() {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse hwasan = course(85L, "화산", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "화산", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(hwasan));
        given(priceHistoryRepository.findLatestPerSourceByCourseIds(List.of(85L))).willReturn(List.of(
                row(85L, "동부회원권", 1_160_000_000L),
                row(85L, "동아골프", 1_270_000_000L)));

        service.saveCollectedPrices(source, run, List.of(
                price("화산", null, MembershipType.REGULAR, 120_000_000L),
                price("화산", null, MembershipType.REGULAR, 1_300_000_000L),
                price("화산", null, MembershipType.REGULAR, 1_200_000_000L)));

        assertThat(savedHistories()).extracting(PriceHistory::getPrice).containsExactly(1_200_000_000L);
        assertThat(run.getSuccessCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 코스의 중복 행은 최저가 행의 링크 코드만 코스에 연결한다")
    void rowsOfSameCourse_mapsLowestRowSourceKey() {
        CrawlSource ace = keyMatchingSource();
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse benest = course(303L, "안성베네스트", MembershipType.REGULAR);
        CourseSourceMapping existing = mapping(benest, ace, "b05:b05_p01");
        given(courseSourceMappingRepository.findActiveCourseMappingsBySource(ace)).willReturn(List.of(existing));
        given(courseSourceMappingRepository.findByCourseAndSource(benest, ace)).willReturn(Optional.of(existing));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "안성베네스트", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(benest));

        service.saveCollectedPrices(ace, run, List.of(
                keyedPrice(ace, "안성베네스트", "b05:b05_p01", 203_000_000L),
                keyedPrice(ace, "안성베네스트", "b05:b05_p02", 253_000_000L)));

        assertThat(savedHistories()).extracting(PriceHistory::getPrice).containsExactly(203_000_000L);
        assertThat(existing.getSourceKey()).isEqualTo("b05:b05_p01");
    }

    @Test
    @DisplayName("0 이하 가격은 코스를 등록하지도 저장하지도 않고 경고를 남긴다")
    void nonPositivePrice_isExcluded(CapturedOutput output) {
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse solmoro = course(37L, "솔모로", MembershipType.REGULAR);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "솔모로", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(solmoro));

        service.saveCollectedPrices(source, run, List.of(
                price("화산", null, MembershipType.REGULAR, 0L),
                price("그랜드", null, MembershipType.REGULAR, -10_000L),
                price("솔모로", null, MembershipType.REGULAR, 88_500_000L)));

        assertThat(savedHistories())
                .extracting(h -> h.getCourse().getId(), PriceHistory::getPrice)
                .containsExactly(tuple(37L, 88_500_000L));
        verify(membershipCourseRepository, never()).save(any());
        assertThat(run.getSuccessCount()).isEqualTo(1);
        assertThat(run.getFailCount()).isZero();
        assertThat(output.getOut())
                .contains("[시세닷컴] 0 이하 가격 저장 제외: 화산 price=0원")
                .contains("[시세닷컴] 0 이하 가격 저장 제외: 그랜드 price=-10000원")
                .contains("0 이하 가격 제외=2");
    }

    @Test
    @DisplayName("저장할 코스가 없으면 다른 출처 가격을 조회하지 않는다")
    void noMatchedCourse_skipsReferenceLookup() {
        given(courseAliasRepository.findAll()).willReturn(List.of());

        service.saveCollectedPrices(source, run, List.of());

        verify(priceHistoryRepository, never()).findLatestPerSourceByCourseIds(anyList());
    }

    @Test
    @DisplayName("링크 코드 매칭을 켠 출처는 링크 코드에 연결된 활성 코스 하나에 이름과 무관하게 저장한다")
    void sourceKeyMatch_usesMappedCourse() {
        CrawlSource ace = keyMatchingSource();
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse lexfield = course(352L, "렉스필드63000", MembershipType.REGULAR);
        given(courseSourceMappingRepository.findActiveCourseMappingsBySource(ace))
                .willReturn(List.of(mapping(lexfield, ace, "e73:e73_p01")));

        service.saveCollectedPrices(ace, run, List.of(
                keyedPrice(ace, "렉스필드", "e73:e73_p01", 1_120_000_000L)));

        assertThat(savedHistories()).extracting(h -> h.getCourse().getId()).containsExactly(352L);
        verify(membershipCourseRepository, never())
                .findByNameAndCourseTypeAndMembershipType(anyString(), any(), any());
    }

    @Test
    @DisplayName("같은 링크 코드에 활성 코스가 여럿이면 이름으로 코스를 찾는다")
    void sourceKeyShared_fallsBackToName() {
        CrawlSource ace = keyMatchingSource();
        given(courseAliasRepository.findAll()).willReturn(List.of());
        MembershipCourse busan = course(165L, "부산", MembershipType.FEMALE);
        MembershipCourse duplicate = course(541L, "부산여자회원권", MembershipType.REGULAR);
        given(courseSourceMappingRepository.findActiveCourseMappingsBySource(ace)).willReturn(List.of(
                mapping(busan, ace, "b01:b01_p02"),
                mapping(duplicate, ace, "b01:b01_p02")));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "부산", CourseType.GOLF, MembershipType.FEMALE)).willReturn(Optional.of(busan));

        service.saveCollectedPrices(ace, run, List.of(
                keyedPrice(ace, "부산 여자", "b01:b01_p02", 410_000_000L)));

        assertThat(savedHistories()).extracting(h -> h.getCourse().getId()).containsExactly(165L);
    }

    @Test
    @DisplayName("링크 코드 매칭을 켜지 않은 출처는 링크 코드로 코스를 찾지 않는다")
    void sourceKeyMatchDisabled_skipsMappingLookup() {
        given(courseAliasRepository.findAll()).willReturn(List.of());

        service.saveCollectedPrices(source, run, List.of());

        verify(courseSourceMappingRepository, never()).findActiveCourseMappingsBySource(any());
    }

    @Test
    @DisplayName("원본 이름에 별칭이 없으면 정규화한 이름으로 별칭을 찾고 구분은 정규화 결과를 쓴다")
    void aliasByNormalizedName_keepsExtractedType() {
        given(courseAliasRepository.findAll()).willReturn(List.of(
                CourseAlias.builder().aliasName("중부").canonicalName("더시에나서울").build()));
        MembershipCourse siena = course(123L, "더시에나서울", MembershipType.REGULAR);
        MembershipCourse sienaFemale = course(900L, "더시에나서울", MembershipType.FEMALE);
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "더시에나서울", CourseType.GOLF, MembershipType.REGULAR)).willReturn(Optional.of(siena));
        given(membershipCourseRepository.findByNameAndCourseTypeAndMembershipType(
                "더시에나서울", CourseType.GOLF, MembershipType.FEMALE)).willReturn(Optional.of(sienaFemale));

        service.saveCollectedPrices(source, run, List.of(
                price("중부 CC", null, MembershipType.REGULAR, 159_000_000L),
                price("중부 여자", null, null, 120_000_000L)));

        assertThat(savedHistories()).extracting(h -> h.getCourse().getId()).containsExactly(123L, 900L);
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

    private static CrawlSource keyMatchingSource() {
        CrawlSource ace = CrawlSource.builder()
                .name("에이스회원권")
                .baseUrl("https://www.acegolf.com")
                .crawlType(CrawlType.JSOUP)
                .active(true)
                .matchBySourceKey(true)
                .build();
        ReflectionTestUtils.setField(ace, "id", 4L);
        return ace;
    }

    private static CourseSourceMapping mapping(MembershipCourse course, CrawlSource crawlSource, String key) {
        return CourseSourceMapping.builder().course(course).source(crawlSource).sourceKey(key).build();
    }

    private static CollectedPrice keyedPrice(CrawlSource crawlSource, String name, String key, long price) {
        return new CollectedPrice(name, null, CourseType.GOLF, null, null, price, crawlSource.getName(), key);
    }

    private static Object[] row(Long courseId, String sourceName, long price) {
        return new Object[]{courseId, sourceName, price, null};
    }
}
