package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.support.AlertApp;
import com.membershipflow.watchlist.support.AlertFixture;
import com.membershipflow.watchlist.support.FakeSmtpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class AlertMailDeliveryMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    static AlertFixture fixture;

    @TempDir
    Path tempDir;

    private final FakeSmtpServer smtp = new FakeSmtpServer();
    private ConfigurableApplicationContext app;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        fixture = new AlertFixture(new JdbcTemplate(dataSource));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (app != null) {
            app.close();
        }
        fixture.clear();
        smtp.close();
    }

    @Test
    @DisplayName("SMTP가 처음 거절한 메일은 다시 보내 한 번 도착한다 (#536)")
    void rejectedMailIsDeliveredByRetry() {
        fixture.seedReachedTargets(1);
        smtp.replyToData((recipient, attempt) -> attempt == 1 ? "451 4.3.0 try again later" : null);
        app = AlertApp.run(arguments());

        app.getBean(AlertService.class).checkAndNotify();
        await(Duration.ofSeconds(10), () -> smtp.attemptsFor(AlertFixture.email(0)) >= 1);
        app.getBean(AlertService.class).checkAndNotify();
        await(Duration.ofSeconds(10), () -> smtp.acceptedCount() == 1);

        assertThat(fixture.alertLogCount()).isEqualTo(1);
        assertThat(smtp.deliveredTo(AlertFixture.email(0))).isEqualTo(1);
    }

    @Test
    @DisplayName("발송 도중 서버가 강제 종료돼도 다시 뜨면 남은 메일이 모두 도착한다 (#536)")
    void remainingMailsAreDeliveredAfterKill() throws Exception {
        int count = 30;
        fixture.seedReachedTargets(count);
        smtp.acceptOnly(5);
        Process killed = AlertApp.forkWithCheckOnStart(tempDir.resolve("killed-app.txt"), arguments());
        try {
            await(Duration.ofSeconds(60), () -> smtp.acceptedCount() == 5);
        } finally {
            killed.destroyForcibly().waitFor();
        }
        assertThat(fixture.alertLogCount()).isEqualTo(count);
        assertThat(smtp.distinctRecipients()).isEqualTo(5);

        smtp.acceptAll();
        app = AlertApp.run(arguments());
        app.getBean(AlertService.class).checkAndNotify();
        await(Duration.ofSeconds(15), () -> smtp.distinctRecipients() == count);

        assertThat(fixture.alertLogCount()).isEqualTo(count);
        assertThat(smtp.distinctRecipients()).isEqualTo(count);
    }

    @Test
    @DisplayName("메일이 꺼진 동안의 알림은 쌓이지 않아 나중에 켜도 몰아서 보내지 않는다 (#536)")
    void alertsWhileDisabledAreNotSentAfterEnabling() {
        fixture.seedReachedTargets(1);
        app = AlertApp.run(arguments("--app.alert.mail.enabled=false"));
        app.getBean(AlertService.class).checkAndNotify();
        app.close();
        assertThat(fixture.alertLogCount()).isEqualTo(1);
        assertThat(fixture.outboxCount()).isZero();

        app = AlertApp.run(arguments());
        app.getBean(PriceAlertMailWorker.class).sendDueMails();

        assertThat(smtp.acceptedCount()).isZero();
    }

    private String[] arguments(String... extra) {
        List<String> arguments = new ArrayList<>(List.of(
                "--app.alert.mail.batch-size=100",
                "--app.alert.mail.retry-delays=1s,1s",
                "--app.alert.mail.lease=3s"));
        arguments.addAll(List.of(extra));
        return AlertApp.arguments(MYSQL, smtp, arguments.toArray(String[]::new));
    }

    private static void await(Duration timeout, BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean() && Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
