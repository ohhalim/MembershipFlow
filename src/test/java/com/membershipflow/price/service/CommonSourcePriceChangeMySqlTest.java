package com.membershipflow.price.service;

import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.entity.CrawlType;
import com.membershipflow.collect.repository.CrawlSourceRepository;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.dto.PriceChange;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.repository.PriceHistoryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class CommonSourcePriceChangeMySqlTest {

    private static final Duration WEEK = Duration.ofDays(7);

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow")
            .withCommand("--default-time-zone=-09:00");

    @Autowired
    PriceService priceService;
    @Autowired
    PriceHistoryRepository priceHistoryRepository;
    @Autowired
    MembershipCourseRepository courseRepository;
    @Autowired
    CrawlSourceRepository crawlSourceRepository;

    MembershipCourse course;
    CrawlSource sourceA;
    CrawlSource sourceB;
    CrawlSource sourceC;
    CrawlSource inactiveSource;
    LocalDateTime now;
    LocalDateTime baseTime;

    @BeforeEach
    void setUp() {
        course = courseRepository.save(MembershipCourse.builder()
                .name("공통출처CC")
                .courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build());
        sourceA = saveSource("출처A", true);
        sourceB = saveSource("출처B", true);
        sourceC = saveSource("출처C", true);
        inactiveSource = saveSource("비활성출처", false);
        now = LocalDateTime.now();
        baseTime = now.minus(WEEK);
    }

    @AfterEach
    void tearDown() {
        priceHistoryRepository.deleteAll();
        courseRepository.delete(course);
        crawlSourceRepository.deleteAll(List.of(sourceA, sourceB, sourceC, inactiveSource));
    }

    @Test
    @DisplayName("기준 시점에만 있는 출처는 등락 계산에서 빠진다")
    void sourceOnlyAtBaseIsIgnored() {
        save(sourceA, baseTime.minusHours(1), 80_000_000L);
        save(sourceB, baseTime.minusHours(1), 100_000_000L);
        save(sourceB, now.minusMinutes(1), 95_000_000L);

        assertThat(change()).isEqualTo(expected(95_000_000L, 100_000_000L, "-5.00"));
    }

    @Test
    @DisplayName("현재 시점에만 있는 출처는 등락 계산에서 빠진다")
    void sourceOnlyNowIsIgnored() {
        save(sourceB, baseTime.minusHours(1), 100_000_000L);
        save(sourceB, now.minusMinutes(1), 102_000_000L);
        save(sourceC, now.minusMinutes(1), 70_000_000L);

        assertThat(change()).isEqualTo(expected(102_000_000L, 100_000_000L, "2.00"));
    }

    @Test
    @DisplayName("두 시점에 모두 값이 있는 출처가 없으면 등락을 계산하지 않는다")
    void noCommonSourceHasNoChange() {
        save(sourceA, baseTime.minusHours(1), 100_000_000L);
        save(sourceB, now.minusMinutes(1), 110_000_000L);

        assertThat(priceService.getPriceChanges(List.of(course.getId()), WEEK)).isEmpty();
    }

    @Test
    @DisplayName("공통 출처가 여럿이면 각 시점의 공통 출처 최저가끼리 비교한다")
    void commonSourcesCompareLowestPrices() {
        save(sourceA, baseTime.minusHours(1), 100_000_000L);
        save(sourceA, now.minusMinutes(1), 120_000_000L);
        save(sourceB, baseTime.minusHours(1), 110_000_000L);
        save(sourceB, now.minusMinutes(1), 105_000_000L);

        assertThat(change()).isEqualTo(expected(105_000_000L, 100_000_000L, "5.00"));
    }

    @Test
    @DisplayName("기준 시각 이후 값, 48시간 지난 현재값, 비활성 출처는 쓰지 않는다")
    void excludesAfterBaseStaleAndInactive() {
        save(sourceB, baseTime.minusHours(1), 100_000_000L);
        save(sourceB, baseTime.plusHours(1), 200_000_000L);
        save(sourceB, now.minusMinutes(1), 110_000_000L);
        save(sourceC, baseTime.minusHours(1), 50_000_000L);
        save(sourceC, now.minusHours(49), 60_000_000L);
        save(inactiveSource, baseTime.minusHours(1), 10_000_000L);
        save(inactiveSource, now.minusMinutes(1), 10_000_000L);

        assertThat(change()).isEqualTo(expected(110_000_000L, 100_000_000L, "10.00"));
    }

    private PriceChange change() {
        Map<Long, PriceChange> changes = priceService.getPriceChanges(List.of(course.getId()), WEEK);
        assertThat(changes).containsOnlyKeys(course.getId());
        return changes.get(course.getId());
    }

    private PriceChange expected(long current, long base, String rate) {
        return new PriceChange(course.getId(), current, base, new BigDecimal(rate));
    }

    private CrawlSource saveSource(String name, boolean active) {
        return crawlSourceRepository.save(CrawlSource.builder()
                .name(name)
                .baseUrl("https://example.com")
                .crawlType(CrawlType.JSOUP)
                .active(active)
                .build());
    }

    private void save(CrawlSource source, LocalDateTime collectedAt, long price) {
        priceHistoryRepository.save(PriceHistory.builder()
                .course(course)
                .source(source)
                .price(price)
                .collectedAt(collectedAt)
                .build());
    }
}
