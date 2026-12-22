package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.dto.ClaimedAlertMail;
import com.membershipflow.watchlist.support.AlertFixture;
import com.membershipflow.watchlist.support.FakeSmtpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

@SpringBootTest(properties = {
        "spring.mail.host=127.0.0.1",
        "spring.mail.properties.mail.smtp.auth=false",
        "spring.mail.properties.mail.smtp.starttls.enable=false",
        "spring.mail.properties.mail.smtp.starttls.required=false",
        "app.alert.mail.enabled=true",
        "app.alert.mail.from=alert@example.test",
        "app.alert.mail.poll-interval=1h"
})
@Testcontainers(disabledWithoutDocker = true)
class AlertMailOutboxMySqlTest {

    private static final int DEFAULT_BATCH_SIZE = 10;
    private static final List<Duration> DEFAULT_DELAYS = List.of(
            Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30),
            Duration.ofHours(2), Duration.ofHours(6));
    private static final String EMAIL = AlertFixture.email(0);

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow")
            .withCommand("--default-time-zone=-09:00");

    static final FakeSmtpServer SMTP = new FakeSmtpServer();

    @DynamicPropertySource
    static void mailPort(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.port", SMTP::port);
    }

    @Autowired
    AlertService alertService;
    @Autowired
    AlertMailOutboxService outboxService;
    @Autowired
    PriceAlertMailWorker worker;
    @Autowired
    AutowireCapableBeanFactory beanFactory;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate transaction;

    @AfterEach
    void tearDown() {
        new AlertFixture(jdbc).clear();
        SMTP.reset();
    }

    @AfterAll
    static void closeSmtp() throws Exception {
        SMTP.close();
    }

    @Test
    @DisplayName("알림이 저장되면 발송 대기 행이 함께 저장되고, 발송 작업이 보낸 뒤 SENT로 남긴다")
    void alertIsStoredWithPendingMailThenSent() {
        trigger(1);
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempt_count", 0);
        assertThat(SMTP.acceptedCount()).isZero();

        worker.sendDueMails();
        worker.sendDueMails();

        assertThat(SMTP.deliveredTo(EMAIL)).isEqualTo(1);
        assertThat(row()).containsEntry("status", "SENT").containsEntry("attempt_count", 1)
                .containsEntry("next_attempt_at", null).containsEntry("last_error", null);
        assertThat(row().get("sent_at")).isNotNull();
    }

    @Test
    @DisplayName("알림 저장이 롤백되면 발송 대기 행도 남지 않는다")
    void rollbackRemovesPendingMail() {
        new AlertFixture(jdbc).seedReachedTargets(1);

        transaction.executeWithoutResult(status -> {
            alertService.checkAndNotify();
            status.setRollbackOnly();
        });
        worker.sendDueMails();

        assertThat(count("alert_log")).isZero();
        assertThat(count("alert_mail_outbox")).isZero();
        assertThat(SMTP.acceptedCount()).isZero();
    }

    @Test
    @DisplayName("일시 거절은 간격을 늘려 다시 시도하고 한도를 넘으면 FAILED로 남긴다")
    void temporaryRejectionBacksOffThenFails() {
        SMTP.replyToData((recipient, attempt) -> "451 4.3.0 try again later");
        trigger(1);

        for (Duration delay : DEFAULT_DELAYS) {
            LocalDateTime before = LocalDateTime.now();
            worker.sendDueMails();
            assertThat(row()).containsEntry("status", "PENDING")
                    .containsEntry("last_error", "SMTPSendFailedException 451 4.3.0");
            assertThat((LocalDateTime) row().get("next_attempt_at"))
                    .isCloseTo(before.plus(delay), within(Duration.ofSeconds(5)));
            worker.sendDueMails();
            makeDue();
        }
        worker.sendDueMails();
        makeDue();
        worker.sendDueMails();

        assertThat(row()).containsEntry("status", "FAILED").containsEntry("next_attempt_at", null);
        assertThat(SMTP.attemptsFor(EMAIL)).isEqualTo(DEFAULT_DELAYS.size() + 1);
    }

    @Test
    @DisplayName("없는 주소라는 응답은 한 번만 시도하고 주소 없이 사유를 남긴다")
    void unknownAddressFailsAtOnce() {
        SMTP.replyToRecipient((recipient, attempt) -> "550 5.1.1 <" + recipient + "> does not exist");
        trigger(1);

        worker.sendDueMails();

        assertThat(row()).containsEntry("status", "FAILED").containsEntry("attempt_count", 1)
                .containsEntry("last_error", "SMTPAddressFailedException 550 5.1.1");
    }

    @Test
    @DisplayName("메일 서버가 연결을 받지 않는 응답을 주면 실행마다 한 건만 시도한다")
    void unavailableServerCostsOneAttemptPerRun() {
        SMTP.replyToRecipient((recipient, attempt) -> "421 4.7.28 unusual rate");
        trigger(3);

        worker.sendDueMails();

        assertThat(jdbc.queryForObject("SELECT SUM(attempt_count) FROM alert_mail_outbox", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("발송 도중 죽은 작업의 행은 점유 시간이 지나야 다시 보낸다")
    void deadWorkerRowIsSentAfterLease() {
        trigger(1);
        outboxService.claimNext();

        worker.sendDueMails();
        assertThat(SMTP.acceptedCount()).isZero();

        makeDue();
        worker.sendDueMails();
        assertThat(SMTP.deliveredTo(EMAIL)).isEqualTo(1);
        assertThat(row()).containsEntry("status", "SENT").containsEntry("attempt_count", 2);
    }

    @Test
    @DisplayName("점유를 잃은 작업이 늦게 남긴 결과는 새 점유를 덮어쓰지 않는다")
    void lateResultDoesNotOverwriteNewClaim() {
        trigger(1);
        ClaimedAlertMail first = outboxService.claimNext().orElseThrow();
        makeDue();
        ClaimedAlertMail second = outboxService.claimNext().orElseThrow();

        outboxService.markFailed(first, new AlertMailFailure("late", true, false));
        assertThat(row()).containsEntry("status", "SENDING").containsEntry("attempt_count", 2);

        outboxService.markSent(second);
        assertThat(row()).containsEntry("status", "SENT");
    }

    @Test
    @DisplayName("마지막 시도 중에 작업이 죽으면 더 보내지 않고 FAILED로 남긴다")
    void deadWorkerOnLastAttemptFails() {
        trigger(1);
        jdbc.update("UPDATE alert_mail_outbox SET status = 'SENDING', attempt_count = ?",
                DEFAULT_DELAYS.size() + 1);
        makeDue();

        worker.sendDueMails();

        assertThat(SMTP.acceptedCount()).isZero();
        assertThat(row()).containsEntry("status", "FAILED")
                .containsEntry("last_error", AlertMailOutboxService.NO_RESULT);
    }

    @Test
    @DisplayName("24시간이 지난 메일은 보내지 않고 FAILED로 남긴다")
    void expiredMailIsNotSent() {
        trigger(1);
        jdbc.update("UPDATE alert_mail_outbox SET created_at = ?", LocalDateTime.now().minusHours(25));

        worker.sendDueMails();

        assertThat(SMTP.acceptedCount()).isZero();
        assertThat(row()).containsEntry("status", "FAILED")
                .containsEntry("last_error", AlertMailOutboxService.EXPIRED);
    }

    @Test
    @DisplayName("SMTP가 받은 뒤 응답 전에 연결이 끊기면 같은 메일이 두 번 갈 수 있다")
    void lostAcknowledgementDuplicatesMail() {
        SMTP.replyToData((recipient, attempt) -> attempt == 1 ? FakeSmtpServer.DROP_AFTER_ACCEPT : null);
        trigger(1);

        worker.sendDueMails();
        makeDue();
        worker.sendDueMails();

        assertThat(SMTP.deliveredTo(EMAIL)).isEqualTo(2);
        assertThat(row()).containsEntry("status", "SENT").containsEntry("attempt_count", 2);
    }

    @Test
    @DisplayName("한 번 실행에 설정한 건수까지만 보낸다")
    void runSendsUpToBatchSize() {
        trigger(DEFAULT_BATCH_SIZE + 2);

        worker.sendDueMails();
        assertThat(SMTP.acceptedCount()).isEqualTo(DEFAULT_BATCH_SIZE);

        worker.sendDueMails();
        assertThat(SMTP.acceptedCount()).isEqualTo(DEFAULT_BATCH_SIZE + 2);
    }

    @Test
    @DisplayName("작업 여러 개가 동시에 꺼내도 같은 메일을 두 번 꺼내지 않는다")
    void concurrentWorkersClaimEachMailOnce() throws Exception {
        int workers = 4;
        int mails = 400;
        trigger(mails);
        Callable<List<Long>> claimAll = () -> {
            List<Long> claimed = new ArrayList<>();
            Optional<ClaimedAlertMail> mail;
            while ((mail = outboxService.claimNext()).isPresent()) {
                claimed.add(mail.get().outboxId());
            }
            return claimed;
        };

        List<Long> claimed = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(workers)) {
            for (Future<List<Long>> future : executor.invokeAll(
                    Collections.nCopies(workers, claimAll))) {
                claimed.addAll(future.get());
            }
        }

        assertThat(claimed).hasSize(mails).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("알림 저장이 아직 커밋되지 않았으면 발송 작업은 기다리지 않고 건너뛴다")
    void uncommittedAlertDoesNotBlockWorker() {
        new AlertFixture(jdbc).seedReachedTargets(1);

        transaction.executeWithoutResult(status -> {
            alertService.checkAndNotify();
            assertThat(CompletableFuture.runAsync(worker::sendDueMails))
                    .succeedsWithin(5, TimeUnit.SECONDS);
            assertThat(SMTP.acceptedCount()).isZero();
        });
        worker.sendDueMails();

        assertThat(SMTP.acceptedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("알림 하나에 발송 행은 하나만 저장된다")
    void oneMailPerAlert() {
        trigger(1);

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO alert_mail_outbox (alert_log_id, target_price, status, attempt_count, created_at)
                SELECT alert_log_id, target_price, 'PENDING', 0, created_at FROM alert_mail_outbox
                """)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("보내는 중에 알림 이력이 지워지면 발송 행도 지워지고 작업은 예외 없이 다음 메일을 보낸다")
    void deletedAlertRemovesClaimedMailWithoutStoppingWorker() {
        trigger(3);
        SMTP.replyToData((recipient, attempt) -> {
            if (recipient.equals(AlertFixture.email(2))) {
                return null;
            }
            assertThat(row(recipient)).containsEntry("status", "SENDING");
            jdbc.update("""
                    DELETE a FROM alert_log a
                    JOIN watchlist w ON w.id = a.watchlist_id
                    JOIN member m ON m.id = w.member_id
                    WHERE m.email = ?
                    """, recipient);
            return recipient.equals(EMAIL) ? null : "451 4.3.0 try again later";
        });

        worker.sendDueMails();

        assertThat(count("alert_log")).isEqualTo(1);
        assertThat(count("alert_mail_outbox")).isEqualTo(1);
        assertThat(row(AlertFixture.email(2))).containsEntry("status", "SENT");
        assertThat(SMTP.attemptsFor(EMAIL)).isEqualTo(1);
        assertThat(SMTP.attemptsFor(AlertFixture.email(1))).isEqualTo(1);
    }

    @Test
    @DisplayName("메일 전용 스케줄러를 추가해도 다른 예약 작업은 기존 스케줄러를 쓴다")
    void mailSchedulerDoesNotReplaceDefaultScheduler() {
        assertThat(beanFactory.containsBean(AlertMailSchedulerConfig.SCHEDULER)).isTrue();
        assertThat(beanFactory.resolveNamedBean(TaskScheduler.class).getBeanName())
                .isEqualTo("messageBrokerTaskScheduler");
    }

    private void trigger(int count) {
        new AlertFixture(jdbc).seedReachedTargets(count);
        alertService.checkAndNotify();
    }

    private void makeDue() {
        jdbc.update("UPDATE alert_mail_outbox SET next_attempt_at = ? WHERE next_attempt_at IS NOT NULL",
                LocalDateTime.now().minusSeconds(1));
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM alert_mail_outbox");
    }

    private Map<String, Object> row(String email) {
        return jdbc.queryForMap("""
                SELECT o.* FROM alert_mail_outbox o
                JOIN alert_log a ON a.id = o.alert_log_id
                JOIN watchlist w ON w.id = a.watchlist_id
                JOIN member m ON m.id = w.member_id
                WHERE m.email = ?
                """, email);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
