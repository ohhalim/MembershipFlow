package com.membershipflow.collect.repository;

import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.collector.CourseNameNormalizer;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CourseSourceMapping;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.collect.service.CollectPersistenceService;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.repository.PriceHistoryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class CourseSourceMappingMySqlTest {

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Autowired
    CourseSourceMappingRepository mappingRepository;
    @Autowired
    CrawlSourceRepository crawlSourceRepository;
    @Autowired
    CourseAliasRepository courseAliasRepository;
    @Autowired
    MembershipCourseRepository courseRepository;
    @Autowired
    CollectPersistenceService persistenceService;
    @Autowired
    PriceHistoryRepository priceHistoryRepository;

    private final List<MembershipCourse> savedCourses = new ArrayList<>();
    private final List<CourseSourceMapping> savedMappings = new ArrayList<>();

    @AfterEach
    void tearDown() {
        mappingRepository.deleteAll(savedMappings);
        courseRepository.deleteAll(savedCourses);
    }

    @Test
    @DisplayName("에이스회원권만 링크 코드 매칭을 켜고 중부 별칭을 더시에나서울로 등록한다")
    void migrationEnablesAceAndAddsAlias() {
        assertThat(crawlSourceRepository.findAll())
                .filteredOn(CrawlSource::isMatchBySourceKey)
                .extracting(CrawlSource::getName)
                .containsExactly("에이스회원권");
        assertThat(courseAliasRepository.findAll())
                .filteredOn(alias -> alias.getAliasName().equals("중부"))
                .extracting(CourseAlias::getCanonicalName, CourseAlias::getMembershipType)
                .containsExactly(tuple("더시에나서울", null));
    }

    @Test
    @DisplayName("안성베네스트 별칭은 나다 상품을 안성베네스트로, 회원권SEARCH 일반을 우대(13000)로 연결한다")
    void migrationMapsAnseongBenestAliases() {
        assertThat(courseAliasRepository.findAll())
                .filteredOn(alias -> alias.getAliasName().startsWith("안성베네스트"))
                .extracting(CourseAlias::getAliasName, CourseAlias::getCanonicalName,
                        CourseAlias::getMembershipType)
                .containsExactlyInAnyOrder(
                        tuple("안성베네스트(구.나다)", "안성베네스트", null),
                        tuple("안성베네스트- 나다CC 지분", "안성베네스트", MembershipType.REGULAR),
                        tuple("안성베네스트- 일반", "안성베네스트우대(13000)", MembershipType.PREFERRED));
    }

    @Test
    @Transactional
    @DisplayName("안성베네스트 나다 상품은 출처 표기가 달라도 한 코스에 저장하고 회원권SEARCH 일반은 우대(13000)에 저장한다")
    void collectsAnseongBenestProductsIntoMatchingCourses() {
        MembershipCourse nada = saveCourse("안성베네스트", MembershipType.REGULAR, true);
        MembershipCourse preferred = saveCourse("안성베네스트우대(13000)", MembershipType.PREFERRED, true);

        collect("회원권SEARCH", price("안성베네스트- 나다CC 지분", 120_000_000L, "회원권SEARCH"),
                price("안성베네스트- 일반", 205_000_000L, "회원권SEARCH"));
        collect("동아골프", price("안성베네스트(구.나다)", 124_000_000L, "동아골프"));

        assertThat(priceHistoryRepository.findAll())
                .filteredOn(history -> List.of(nada.getId(), preferred.getId())
                        .contains(history.getCourse().getId()))
                .extracting(history -> history.getCourse().getId(), history -> history.getPrice())
                .containsExactlyInAnyOrder(
                        tuple(nada.getId(), 120_000_000L),
                        tuple(preferred.getId(), 205_000_000L),
                        tuple(nada.getId(), 124_000_000L));
    }

    @Test
    @Transactional
    @DisplayName("합친 종목의 옛 표기로 들어온 시세는 남긴 코스에 저장하고 새 코스를 만들지 않는다")
    void collectsOldNamesOfMergedCoursesIntoKeptCourses() {
        List<MergedCourse> merged = List.of(
                new MergedCourse("포천아도니스(일반-18000)", MembershipType.REGULAR, "포천아도니스(18000)",
                        MembershipType.REGULAR, List.of("포천아도니스(18000)", "포천아도니스-일반(분1.8억)")),
                new MergedCourse("여주주식(有)", MembershipType.REGULAR, "여주주식",
                        MembershipType.REGULAR, List.of("여주 주식", "YJC GC(구,여주CC)-주식")),
                new MergedCourse("아난티중앙가족(舊.에머슨)", MembershipType.FAMILY, "아난티중앙가족(舊에머슨)",
                        MembershipType.FAMILY,
                        List.of("아난티중앙-가족(舊에머슨)", "아난티중앙-가족분담금(구, 진천에머슨)")),
                new MergedCourse("아난티중앙개인(舊.에머슨)", MembershipType.INDIVIDUAL, "아난티중앙개인(舊에머슨)",
                        MembershipType.INDIVIDUAL,
                        List.of("아난티중앙-개인(舊에머슨)", "아난티중앙-개인분담금(구, 진천에머슨)")),
                new MergedCourse("프리스틴주중가족(6500)", MembershipType.WEEKDAY, "프리스틴밸리주중가족(6500)",
                        MembershipType.WEEKDAY, List.of("프리스틴밸리 주중가족(6500)", "프리스틴밸리-주중가족")),
                new MergedCourse("샌드파인(12000)", MembershipType.REGULAR, "샌드파인12000",
                        MembershipType.REGULAR, List.of("샌드파인12000")),
                new MergedCourse("수원주식(有)", MembershipType.REGULAR, "수원주식",
                        MembershipType.REGULAR, List.of("수원주식")),
                new MergedCourse("오펠(14000)", MembershipType.REGULAR, "오펠(14,000)",
                        MembershipType.REGULAR, List.of("오펠(14,000)")),
                new MergedCourse("청평마이다스(14000)", MembershipType.REGULAR, "청평마이다스(14,000)",
                        MembershipType.REGULAR, List.of("청평마이다스(14,000)")),
                new MergedCourse("포라이즌(舊.승주)", MembershipType.REGULAR, "포라이즌(舊승주)",
                        MembershipType.REGULAR, List.of("포라이즌(舊승주)")),
                new MergedCourse("김포", MembershipType.REGULAR, "김포시사이드",
                        MembershipType.REGULAR, List.of("김포시사이드")),
                new MergedCourse("김포", MembershipType.FEMALE, "김포시사이드",
                        MembershipType.FEMALE, List.of("김포시사이드 여자")),
                new MergedCourse("캐슬렉스서울", MembershipType.REGULAR, "캐슬렉스",
                        MembershipType.REGULAR, List.of("캐슬렉스 일반")),
                new MergedCourse("캐슬렉스서울개인분담금", MembershipType.INDIVIDUAL, "캐슬렉스개인분담금",
                        MembershipType.INDIVIDUAL, List.of("캐슬렉스 개인분담금")));

        for (MergedCourse course : merged) {
            MembershipCourse kept = saveCourse(course.keptName(), course.keptType(), true);
            saveCourse(course.oldName(), course.oldType(), false);
            long courseCount = courseRepository.count();

            for (String rawName : course.rawNames()) {
                long historyCount = priceHistoryRepository.count();
                collect("에이스회원권", price(rawName, 100_000_000L, "에이스회원권"));

                assertThat(priceHistoryRepository.count()).as(rawName).isEqualTo(historyCount + 1);
                assertThat(priceHistoryRepository.findAll()).as(rawName)
                        .extracting(history -> history.getCourse().getId())
                        .endsWith(kept.getId());
            }
            assertThat(courseRepository.count()).as(course.keptName()).isEqualTo(courseCount);
        }
    }

    @Test
    @Transactional
    @DisplayName("링크 코드와 이름으로 같은 코스에 연결된 두 행은 최저가 한 건만 저장한다")
    void keepsLowestPriceWhenKeyAndNameMatchSameCourse() {
        MembershipCourse course = saveCourse("중복행확인", MembershipType.REGULAR, true);
        CrawlSource ace = crawlSourceRepository.findByName("에이스회원권").orElseThrow();
        saveMapping(course, ace, "t02:t02_p01");

        collect("에이스회원권",
                new CollectedPrice("다른표기", null, CourseType.GOLF, null, null,
                        253_000_000L, "에이스회원권", "t02:t02_p01"),
                new CollectedPrice("중복행확인", null, CourseType.GOLF, null, null,
                        203_000_000L, "에이스회원권", "t02:t02_p02"));

        assertThat(priceHistoryRepository.findAll())
                .filteredOn(history -> history.getCourse().getId().equals(course.getId()))
                .extracting(history -> history.getPrice())
                .containsExactly(203_000_000L);
    }

    @Test
    @DisplayName("출처의 링크 코드 연결 중 활성 코스만 코스와 함께 읽는다")
    void findsMappingsOfActiveCoursesWithCourse() {
        CrawlSource ace = crawlSourceRepository.findByName("에이스회원권").orElseThrow();
        MembershipCourse active = saveCourse("링크코드활성CC", true);
        MembershipCourse inactive = saveCourse("링크코드비활성CC", false);
        saveMapping(active, ace, "t01:t01_p01");
        saveMapping(inactive, ace, "t01:t01_p01");

        List<CourseSourceMapping> mappings = mappingRepository.findActiveCourseMappingsBySource(ace);

        assertThat(mappings)
                .extracting(CourseSourceMapping::getSourceKey, mapping -> mapping.getCourse().getName())
                .containsExactly(tuple("t01:t01_p01", "링크코드활성CC"));
    }

    private MembershipCourse saveCourse(String name, boolean active) {
        return saveCourse(name, MembershipType.REGULAR, active);
    }

    private MembershipCourse saveCourse(String name, MembershipType membershipType, boolean active) {
        MembershipCourse course = MembershipCourse.builder()
                .name(name)
                .courseType(CourseType.GOLF)
                .membershipType(membershipType)
                .build();
        ReflectionTestUtils.setField(course, "active", active);
        MembershipCourse saved = courseRepository.save(course);
        savedCourses.add(saved);
        return saved;
    }

    private void collect(String sourceName, CollectedPrice... prices) {
        CrawlSource source = crawlSourceRepository.findByName(sourceName).orElseThrow();
        CollectRun run = persistenceService.startRun(source);
        persistenceService.saveCollectedPrices(source, run, Arrays.asList(prices));
    }

    private CollectedPrice price(String courseName, long price, String sourceName) {
        return new CollectedPrice(courseName, null, CourseType.GOLF,
                CourseNameNormalizer.extractEmbeddedType(courseName), null, price, sourceName);
    }

    private void saveMapping(MembershipCourse course, CrawlSource source, String key) {
        savedMappings.add(mappingRepository.save(CourseSourceMapping.builder()
                .course(course)
                .source(source)
                .sourceKey(key)
                .build()));
    }

    private record MergedCourse(String keptName, MembershipType keptType,
                                String oldName, MembershipType oldType, List<String> rawNames) {}
}
