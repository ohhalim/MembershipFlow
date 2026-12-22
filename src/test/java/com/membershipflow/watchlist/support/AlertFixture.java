package com.membershipflow.watchlist.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

public class AlertFixture {

    public static final long TARGET_PRICE = 400_000_000L;
    public static final long PRICE = 380_000_000L;

    private static final long FIRST_ID = 1_000_000L;
    private static final int COURSES = 100;
    private static final int BATCH = 1_000;

    private final JdbcTemplate jdbc;

    public AlertFixture(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static String email(int index) {
        return "alert-%05d@example.test".formatted(index);
    }

    public void seedReachedTargets(int count) {
        LocalDateTime now = LocalDateTime.now();
        long sourceId = jdbc.queryForObject("SELECT MIN(id) FROM crawl_source WHERE active", Long.class);
        long planId = jdbc.queryForObject("SELECT id FROM subscription_plan WHERE code = 'MONTHLY'", Long.class);

        batch("INSERT INTO membership_course (id, name, course_type, membership_type) VALUES (?, ?, 'GOLF', 'REGULAR')",
                Math.min(count, COURSES), i -> new Object[]{FIRST_ID + i, "알림CC" + i});
        batch("INSERT INTO price_history (course_id, source_id, price, collected_at) VALUES (?, ?, ?, ?)",
                Math.min(count, COURSES), i -> new Object[]{FIRST_ID + i, sourceId, PRICE, now.minusMinutes(1)});
        batch("INSERT INTO member (id, email, provider, provider_id) VALUES (?, ?, 'GOOGLE', ?)",
                count, i -> new Object[]{FIRST_ID + i, email(i), "alert-" + i});
        batch("""
                INSERT INTO subscription (member_id, plan_id, status, billing_key, customer_key, started_at, next_billing_at)
                VALUES (?, ?, 'ACTIVE', 'test', ?, ?, ?)
                """, count, i -> new Object[]{FIRST_ID + i, planId, "alert-" + i, now, now.plusDays(30)});
        batch("INSERT INTO watchlist (id, member_id, course_id, target_price, alert_yn) VALUES (?, ?, ?, ?, TRUE)",
                count, i -> new Object[]{FIRST_ID + i, FIRST_ID + i, FIRST_ID + i % COURSES, TARGET_PRICE});
    }

    public void clear() {
        clearAlerts();
        jdbc.update("DELETE FROM watchlist");
        jdbc.update("DELETE FROM subscription");
        jdbc.update("DELETE FROM price_history");
        jdbc.update("DELETE FROM collect_run");
        jdbc.update("DELETE FROM member");
        jdbc.update("DELETE FROM membership_course WHERE id >= ?", FIRST_ID);
    }

    public void clearAlerts() {
        if (hasOutbox()) {
            jdbc.update("DELETE FROM alert_mail_outbox");
        }
        jdbc.update("DELETE FROM alert_log");
    }

    public boolean hasOutbox() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'alert_mail_outbox'
                """, Integer.class) > 0;
    }

    public int alertLogCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM alert_log", Integer.class);
    }

    public int outboxCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM alert_mail_outbox", Integer.class);
    }

    private void batch(String sql, int count, IntFunction<Object[]> row) {
        List<Object[]> rows = IntStream.range(0, count).mapToObj(row).toList();
        for (int from = 0; from < rows.size(); from += BATCH) {
            jdbc.batchUpdate(sql, rows.subList(from, Math.min(from + BATCH, rows.size())));
        }
    }
}
