package com.membershipflow.collect.repository;

import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CourseSourceMapping;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.MembershipCourseRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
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
        MembershipCourse course = MembershipCourse.builder()
                .name(name)
                .courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build();
        ReflectionTestUtils.setField(course, "active", active);
        MembershipCourse saved = courseRepository.save(course);
        savedCourses.add(saved);
        return saved;
    }

    private void saveMapping(MembershipCourse course, CrawlSource source, String key) {
        savedMappings.add(mappingRepository.save(CourseSourceMapping.builder()
                .course(course)
                .source(source)
                .sourceKey(key)
                .build()));
    }
}
