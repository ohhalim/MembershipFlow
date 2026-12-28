package com.membershipflow.price.repository;

import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.entity.CrawlType;
import com.membershipflow.collect.repository.CrawlSourceRepository;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.dto.LatestSourcePriceResponse;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.service.PriceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class IsolatedLowPriceMySqlTest {

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Autowired
    PriceHistoryRepository priceHistoryRepository;
    @Autowired
    MembershipCourseRepository courseRepository;
    @Autowired
    CrawlSourceRepository crawlSourceRepository;
    @Autowired
    PriceService priceService;
    @Autowired
    PlatformTransactionManager transactionManager;

    final List<MembershipCourse> courses = new ArrayList<>();
    final List<CrawlSource> sources = new ArrayList<>();

    @BeforeEach
    void setUp() {
        for (int i = 1; i <= 4; i++) {
            sources.add(crawlSourceRepository.save(CrawlSource.builder()
                    .name("저가테스트거래소" + i)
                    .baseUrl("https://example.com/" + i)
                    .crawlType(CrawlType.JSOUP)
                    .active(true)
                    .build()));
        }
    }

    @AfterEach
    void tearDown() {
        priceHistoryRepository.deleteAll();
        courseRepository.deleteAll(courses);
        crawlSourceRepository.deleteAll(sources);
    }

    @Test
    @DisplayName("가격순 목록과 대표 가격 조회가 같은 규칙으로 크게 낮은 한 곳을 뺀다")
    void sortAndRepresentativeUseTheSameRule() {
        MembershipCourse isolated = course("저가테스트A", 300, 490, 510, 520);
        MembershipCourse boundary = course("저가테스트B", 350, 500, 520);
        MembershipCourse sharedLow = course("저가테스트C", 200, 210, 600, 610);
        MembershipCourse twoSources = course("저가테스트D", 100, 400);
        MembershipCourse single = course("저가테스트E", 450);
        MembershipCourse tiedLow = course("저가테스트F", 50, 50, 400);
        course("저가테스트G");

        assertThat(sorted("price_asc"))
                .extracting(MembershipCourse::getName, MembershipCourse::getLatestPrice)
                .containsExactly(
                        tuple("저가테스트F", 50L),
                        tuple("저가테스트D", 100L),
                        tuple("저가테스트C", 200L),
                        tuple("저가테스트B", 350L),
                        tuple("저가테스트E", 450L),
                        tuple("저가테스트A", 490L),
                        tuple("저가테스트G", null));
        assertThat(sorted("price_desc").get(0).getLatestPriceSource()).isEqualTo("저가테스트거래소2");

        List<Long> ids = List.of(isolated.getId(), boundary.getId(), sharedLow.getId(),
                twoSources.getId(), single.getId(), tiedLow.getId());
        assertThat(priceHistoryRepository.findLatestByCourseIds(ids))
                .extracting(ph -> ph.getCourse().getId(), PriceHistory::getPrice)
                .containsExactlyInAnyOrder(
                        tuple(isolated.getId(), 490L),
                        tuple(boundary.getId(), 350L),
                        tuple(sharedLow.getId(), 200L),
                        tuple(twoSources.getId(), 100L),
                        tuple(single.getId(), 450L),
                        tuple(tiedLow.getId(), 50L));
    }

    @Test
    @DisplayName("거래소별 최신가는 모두 내려 주고 크게 낮은 한 곳에만 확인 필요를 표시한다")
    void latestBySourceKeepsAllPrices() {
        MembershipCourse isolated = course("저가테스트A", 300, 490, 510, 520);

        List<LatestSourcePriceResponse> latest = new TransactionTemplate(transactionManager).execute(
                status -> priceService.getLatestBySource(isolated.getId()));

        assertThat(latest)
                .hasSize(4)
                .filteredOn(LatestSourcePriceResponse::needsCheck)
                .singleElement()
                .satisfies(price -> assertThat(price.price()).isEqualTo(300L));
    }

    private List<MembershipCourse> sorted(String sort) {
        return courseRepository.searchWithPriceSort("저가테스트", null, null, null, sort, 20, 0);
    }

    private MembershipCourse course(String name, long... prices) {
        MembershipCourse course = courseRepository.save(MembershipCourse.builder()
                .name(name)
                .courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build());
        courses.add(course);
        for (int i = 0; i < prices.length; i++) {
            priceHistoryRepository.save(PriceHistory.builder()
                    .course(course)
                    .source(sources.get(i))
                    .price(prices[i])
                    .collectedAt(LocalDateTime.now().minusMinutes(1))
                    .build());
        }
        return course;
    }
}
