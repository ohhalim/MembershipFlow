package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.support.AlertApp;
import com.membershipflow.watchlist.support.AlertFixture;
import com.membershipflow.watchlist.support.FakeSmtpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@EnabledIfEnvironmentVariable(named = "ALERT_MAIL_BENCH", matches = "true")
@Testcontainers
class AlertMailBenchTest {

    private static final int COUNT = env("ALERT_MAIL_BENCH_COUNT", 10_000);
    private static final int DELAY_MS = env("ALERT_MAIL_BENCH_DELAY_MS", 2);
    private static final int CHECK_ROUNDS = 6;
    private static final Duration QUIET = Duration.ofSeconds(12);
    private static final Path RESULT_DIR = Path.of("build", "alert-mail-bench");
    private static final Pattern FAILURE_CAUSE = Pattern.compile("발송 실패.*?(\\w+Exception)");

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    static JdbcTemplate jdbc;
    static AlertFixture fixture;

    private FakeSmtpServer smtp;
    private Path result;

    @BeforeAll
    static void migrate() throws IOException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        fixture = new AlertFixture(jdbc);
        Files.createDirectories(RESULT_DIR);
    }

    @BeforeEach
    void setUp(TestInfo info) throws IOException {
        smtp = new FakeSmtpServer();
        smtp.delay(Duration.ofMillis(DELAY_MS));
        smtp.keepMessages(false);
        fixture.seedReachedTargets(COUNT);
        result = RESULT_DIR.resolve(info.getTestMethod().orElseThrow().getName() + ".txt");
        Files.deleteIfExists(result);
        write("알림 %d건, 가짜 SMTP 메일당 지연 %dms".formatted(COUNT, DELAY_MS));
    }

    @AfterEach
    void tearDown() throws IOException {
        fixture.clear();
        smtp.close();
    }

    @Test
    @DisplayName("checkAndNotify 시간과 SQL 수, 메일 꺼짐")
    void checkTimeWithMailDisabled() throws Exception {
        measureCheck("--app.alert.mail.enabled=false");
    }

    @Test
    @DisplayName("checkAndNotify 시간과 SQL 수, 메일 켜짐")
    void checkTimeWithMailEnabled() throws Exception {
        measureCheck("--app.alert.mail.poll-interval=1h");
    }

    @Test
    @DisplayName("SMTP가 모두 받는 경우")
    void deliverAll() throws Exception {
        measureDelivery();
    }

    @Test
    @DisplayName("SMTP가 회원 10%의 첫 시도를 거절하는 경우")
    void rejectTenPercentOnFirstTry() throws Exception {
        smtp.replyToData((recipient, attempt) ->
                attempt == 1 && recipient.contains("0@") ? "451 4.3.0 try again later" : null);
        measureDelivery();
    }

    @Test
    @DisplayName("절반을 보낸 시점에 프로세스를 강제 종료하고 다시 띄우는 경우")
    void killHalfway() throws Exception {
        Path log = RESULT_DIR.resolve("kill-first-app.txt");
        Process first = AlertApp.forkWithCheckOnStart(log, arguments());
        try {
            while (smtp.acceptedCount() < COUNT / 2 && first.isAlive()) {
                Thread.sleep(1);
            }
        } finally {
            first.destroyForcibly().waitFor();
        }
        Thread.sleep(500);
        write("강제 종료 시점 SMTP가 받은 메일 " + smtp.acceptedCount());
        writeOutbox("강제 종료 직후 outbox");
        long restartedAt = System.nanoTime();
        Process second = AlertApp.fork(RESULT_DIR.resolve("kill-second-app.txt"), arguments());
        try {
            settle(second);
            write("재시작부터 마지막 메일까지 ms " + (lastProgressAt - restartedAt) / 1_000_000);
        } finally {
            second.destroyForcibly().waitFor();
        }
        writeDelivery(log);
    }

    private void measureCheck(String option) throws Exception {
        ConfigurableApplicationContext app = AlertApp.run(arguments(option));
        try {
            AlertService alertService = app.getBean(AlertService.class);
            for (int round = 0; round < CHECK_ROUNDS; round++) {
                fixture.clearAlerts();
                smtp.reset();
                smtp.keepMessages(false);
                smtp.delay(Duration.ofMillis(DELAY_MS));
                Map<String, Long> before = statementCounts();
                long startedAt = System.nanoTime();
                alertService.checkAndNotify();
                long elapsed = (System.nanoTime() - startedAt) / 1_000_000;
                Map<String, Long> after = statementCounts();
                after.replaceAll((name, value) -> value - before.get(name));
                write("%d회차%s checkAndNotify ms=%d alert_log=%d %s".formatted(
                        round, round == 0 ? "(예열, 집계 제외)" : "", elapsed, fixture.alertLogCount(), after));
                settle(null);
            }
        } finally {
            app.close();
        }
    }

    private void measureDelivery() throws Exception {
        Path log = RESULT_DIR.resolve(result.getFileName().toString().replace(".txt", "-app.txt"));
        Process process = AlertApp.forkWithCheckOnStart(log, arguments());
        try {
            while (smtp.acceptedCount() == 0 && process.isAlive()) {
                Thread.sleep(1);
            }
            long firstAt = System.nanoTime();
            settle(process);
            write("첫 메일부터 마지막 메일까지 ms " + (lastProgressAt - firstAt) / 1_000_000);
        } finally {
            process.destroyForcibly().waitFor();
        }
        writeDelivery(log);
    }

    private long lastProgressAt;

    private void settle(Process process) throws InterruptedException {
        lastProgressAt = System.nanoTime();
        int accepted = smtp.acceptedCount();
        Duration quiet = process == null ? Duration.ofSeconds(1) : QUIET;
        while (System.nanoTime() - lastProgressAt < quiet.toNanos()
                && !(process != null && smtp.distinctRecipients() == COUNT && outboxIsIdle())) {
            Thread.sleep(20);
            if (smtp.acceptedCount() != accepted) {
                accepted = smtp.acceptedCount();
                lastProgressAt = System.nanoTime();
            }
        }
    }

    private boolean outboxIsIdle() {
        return !fixture.hasOutbox() || jdbc.queryForObject(
                "SELECT COUNT(*) FROM alert_mail_outbox WHERE status IN ('PENDING', 'SENDING')",
                Integer.class) == 0;
    }

    private void writeDelivery(Path log) throws IOException {
        write("alert_log " + fixture.alertLogCount());
        write("도착한 회원 " + smtp.distinctRecipients());
        write("유실 " + (COUNT - smtp.distinctRecipients()));
        write("중복 " + smtp.duplicateCount());
        write("SMTP 동시 연결 최대 " + smtp.maxConnections());
        writeOutbox("최종 outbox");
        List<String> lines = Files.readAllLines(log);
        Map<String, Integer> failures = new TreeMap<>();
        for (String line : lines) {
            Matcher failure = FAILURE_CAUSE.matcher(line);
            if (failure.find()) {
                failures.merge(failure.group(1), 1, Integer::sum);
            }
        }
        write("앱이 남긴 발송 실패 로그 " + failures);
        write("스레드 생성 실패(OutOfMemoryError) " + lines.stream()
                .filter(line -> line.startsWith("java.lang.OutOfMemoryError")
                        || line.startsWith("Caused by: java.lang.OutOfMemoryError")).count());
        lines.stream().filter(line -> line.startsWith("CHECK_DONE")).forEach(this::write);
        lines.stream().filter(line -> line.startsWith("PEAK_THREADS"))
                .reduce((first, second) -> second).ifPresent(this::write);
    }

    private void writeOutbox(String label) {
        if (fixture.hasOutbox()) {
            write(label + " " + jdbc.queryForList(
                    "SELECT status, attempt_count, COUNT(*) AS cnt FROM alert_mail_outbox "
                            + "GROUP BY status, attempt_count ORDER BY status, attempt_count"));
        }
    }

    private Map<String, Long> statementCounts() {
        Map<String, Long> counts = new TreeMap<>();
        jdbc.query("SHOW GLOBAL STATUS WHERE Variable_name IN "
                        + "('Com_insert', 'Com_select', 'Com_update', 'Com_commit')",
                row -> {
                    counts.put(row.getString(1), row.getLong(2));
                });
        return counts;
    }

    private String[] arguments(String... extra) {
        List<String> arguments = new ArrayList<>(List.of(
                "--logging.level.com.membershipflow.watchlist=WARN",
                "--app.alert.mail.batch-size=1000000",
                "--app.alert.mail.retry-delays=1s,2s,4s",
                "--app.alert.mail.lease=5s"));
        arguments.addAll(List.of(extra));
        return AlertApp.arguments(MYSQL, smtp, arguments.toArray(String[]::new));
    }

    private void write(String line) {
        System.out.println("BENCH " + line);
        try {
            Files.writeString(result, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int env(String name, int defaultValue) {
        String value = System.getenv(name);
        return value == null ? defaultValue : Integer.parseInt(value);
    }
}
