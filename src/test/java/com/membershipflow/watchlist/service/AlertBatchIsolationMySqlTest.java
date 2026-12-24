package com.membershipflow.watchlist.service;

import com.membershipflow.member.service.MemberWithdrawalService;
import com.membershipflow.subscription.service.SubscriptionService;
import com.membershipflow.watchlist.support.AlertFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

@SpringBootTest(properties = {
        "app.alert.mail.enabled=true",
        "app.alert.mail.from=alert@example.test",
        "app.alert.mail.poll-interval=1h"
})
@Testcontainers(disabledWithoutDocker = true)
class AlertBatchIsolationMySqlTest {

    private static final int TARGETS = 250;

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @MockitoSpyBean
    SubscriptionService subscriptionService;
    @MockitoSpyBean
    SimpMessagingTemplate messagingTemplate;
    @Autowired
    AlertService alertService;
    @Autowired
    WatchlistService watchlistService;
    @Autowired
    MemberWithdrawalService withdrawalService;
    @Autowired
    JdbcTemplate jdbc;

    private long leaverId;

    @BeforeEach
    void setUp() {
        new AlertFixture(jdbc).seedReachedTargets(TARGETS);
        leaverId = jdbc.queryForObject("SELECT id FROM member WHERE email = ?",
                Long.class, AlertFixture.email(120));
    }

    @AfterEach
    void tearDown() {
        new AlertFixture(jdbc).clear();
    }

    @Test
    @DisplayName("알림 대상을 고른 뒤 한 회원이 관심 종목을 지워도 나머지 회원의 알림과 메일은 저장한다")
    void deletedWatchlist_doesNotCancelOtherAlerts() {
        Long watchlistId = jdbc.queryForObject(
                "SELECT id FROM watchlist WHERE member_id = ?", Long.class, leaverId);
        afterTargetsAreRead(() -> watchlistService.delete(watchlistId, leaverId));

        alertService.checkAndNotify();

        assertOthersAreSaved();
    }

    @Test
    @DisplayName("알림 대상을 고른 뒤 한 회원이 탈퇴해도 나머지 회원의 알림과 메일은 저장한다")
    void withdrawnMember_doesNotCancelOtherAlerts() {
        afterTargetsAreRead(() -> {
            jdbc.update("UPDATE subscription SET status = 'CANCELLED' WHERE member_id = ?", leaverId);
            withdrawalService.withdraw(leaverId);
        });

        alertService.checkAndNotify();

        assertOthersAreSaved();
    }

    private void afterTargetsAreRead(Runnable change) {
        doAnswer(invocation -> {
            Object subscribers = invocation.callRealMethod();
            CompletableFuture.runAsync(change).get(10, TimeUnit.SECONDS);
            return subscribers;
        }).when(subscriptionService).getSubscriberMemberIds(anyList());
    }

    private void assertOthersAreSaved() {
        assertThat(count("SELECT COUNT(*) FROM alert_log")).isEqualTo(TARGETS - 1);
        assertThat(count("SELECT COUNT(DISTINCT watchlist_id) FROM alert_log")).isEqualTo(TARGETS - 1);
        assertThat(count("SELECT COUNT(*) FROM alert_mail_outbox")).isEqualTo(TARGETS - 1);
        then(messagingTemplate).should(times(TARGETS - 1))
                .convertAndSendToUser(anyString(), eq("/queue/alert"), any());
        then(messagingTemplate).should(never())
                .convertAndSendToUser(eq(String.valueOf(leaverId)), anyString(), any());
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
