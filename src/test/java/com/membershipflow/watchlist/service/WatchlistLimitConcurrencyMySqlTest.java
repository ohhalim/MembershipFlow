package com.membershipflow.watchlist.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.OAuth2Provider;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.watchlist.dto.WatchlistAddRequest;
import com.membershipflow.watchlist.repository.WatchlistRepository;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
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

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class WatchlistLimitConcurrencyMySqlTest {

    private static final int REQUESTS = 10;
    private static final int FREE_TIER_LIMIT = 5;

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Autowired
    WatchlistService watchlistService;
    @Autowired
    WatchlistRepository watchlistRepository;
    @Autowired
    MemberRepository memberRepository;
    @Autowired
    MembershipCourseRepository courseRepository;

    private Long memberId;

    @BeforeEach
    void setUp() {
        memberId = memberRepository.save(Member.builder()
                .email("limit@test.com")
                .provider(OAuth2Provider.GOOGLE)
                .providerId("limit")
                .build()).getId();
    }

    @AfterEach
    void tearDown() {
        watchlistRepository.deleteAll();
        memberRepository.deleteAll();
        courseRepository.deleteAll();
    }

    @Test
    @DisplayName("비구독자가 서로 다른 종목을 동시에 등록해도 5개까지만 저장된다")
    void concurrentAddsKeepFreeTierLimit() throws Exception {
        List<Long> courseIds = IntStream.range(0, REQUESTS)
                .mapToObj(i -> saveCourse("동시" + i + "CC"))
                .toList();

        List<Throwable> errors = addConcurrently(courseIds);

        assertThat(watchlistRepository.countByMemberId(memberId)).isEqualTo(FREE_TIER_LIMIT);
        assertThat(errors).hasSize(REQUESTS - FREE_TIER_LIMIT)
                .allSatisfy(error -> assertErrorCode(error, ErrorCode.WATCHLIST_LIMIT_EXCEEDED));
    }

    @Test
    @DisplayName("같은 종목을 동시에 등록하면 하나만 저장하고 나머지는 중복으로 응답한다")
    void concurrentAddsOfSameCourseReportDuplicate() throws Exception {
        Long courseId = saveCourse("중복CC");

        List<Throwable> errors = addConcurrently(
                IntStream.range(0, REQUESTS).mapToObj(i -> courseId).toList());

        assertThat(watchlistRepository.countByMemberId(memberId)).isEqualTo(1);
        assertThat(errors).hasSize(REQUESTS - 1)
                .allSatisfy(error -> assertErrorCode(error, ErrorCode.WATCHLIST_ALREADY_EXISTS));
    }

    private List<Throwable> addConcurrently(List<Long> courseIds) throws Exception {
        CountDownLatch ready = new CountDownLatch(courseIds.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(courseIds.size())) {
            List<Future<?>> futures = courseIds.stream()
                    .<Future<?>>map(courseId -> executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            watchlistService.add(memberId,
                                    new WatchlistAddRequest(courseId, 100_000_000L, true));
                        } catch (Exception e) {
                            errors.add(e);
                        }
                        return null;
                    }))
                    .toList();
            ready.await();
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        return errors;
    }

    private void assertErrorCode(Throwable error, ErrorCode expected) {
        assertThat(error).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) error).getErrorCode()).isEqualTo(expected);
    }

    private Long saveCourse(String name) {
        return courseRepository.save(MembershipCourse.builder()
                .name(name)
                .courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build()).getId();
    }
}
