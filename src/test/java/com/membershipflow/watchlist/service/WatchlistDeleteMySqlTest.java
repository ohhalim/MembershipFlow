package com.membershipflow.watchlist.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.membershipflow.collect.repository.CrawlSourceRepository;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.OAuth2Provider;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.watchlist.entity.AlertLog;
import com.membershipflow.watchlist.entity.Watchlist;
import com.membershipflow.watchlist.repository.AlertLogRepository;
import com.membershipflow.watchlist.repository.WatchlistRepository;
import org.junit.jupiter.api.AfterEach;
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
class WatchlistDeleteMySqlTest {

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Autowired
    WatchlistService watchlistService;
    @Autowired
    WatchlistRepository watchlistRepository;
    @Autowired
    AlertLogRepository alertLogRepository;
    @Autowired
    CrawlSourceRepository crawlSourceRepository;
    @Autowired
    MemberRepository memberRepository;
    @Autowired
    MembershipCourseRepository courseRepository;

    @AfterEach
    void tearDown() {
        alertLogRepository.deleteAll();
        watchlistRepository.deleteAll();
        memberRepository.deleteAll();
        courseRepository.deleteAll();
    }

    @Test
    @DisplayName("알림이 발생한 관심 종목을 삭제하면 그 종목의 알림 기록만 함께 지운다")
    void deletesWatchlistWithItsAlertLogs() {
        Member member = memberRepository.save(Member.builder()
                .email("delete@test.com")
                .provider(OAuth2Provider.GOOGLE)
                .providerId("delete")
                .build());
        Watchlist target = saveWatchlist(member, "삭제CC");
        Watchlist other = saveWatchlist(member, "유지CC");
        saveAlert(target);
        saveAlert(target);
        AlertLog kept = saveAlert(other);

        watchlistService.delete(target.getId(), member.getId());

        assertThat(watchlistRepository.findAll()).extracting(Watchlist::getId)
                .containsExactly(other.getId());
        assertThat(alertLogRepository.findAll()).extracting(AlertLog::getId)
                .containsExactly(kept.getId());
    }

    private Watchlist saveWatchlist(Member member, String courseName) {
        MembershipCourse course = courseRepository.save(MembershipCourse.builder()
                .name(courseName)
                .courseType(CourseType.GOLF)
                .membershipType(MembershipType.REGULAR)
                .build());
        return watchlistRepository.save(Watchlist.builder()
                .member(member)
                .course(course)
                .targetPrice(100_000_000L)
                .alertYn(true)
                .build());
    }

    private AlertLog saveAlert(Watchlist watchlist) {
        return alertLogRepository.save(AlertLog.builder()
                .watchlist(watchlist)
                .triggeredPrice(90_000_000L)
                .source(crawlSourceRepository.findAll().get(0))
                .build());
    }
}
