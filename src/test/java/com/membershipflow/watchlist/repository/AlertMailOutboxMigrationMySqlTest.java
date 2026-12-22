package com.membershipflow.watchlist.repository;

import com.membershipflow.watchlist.support.AlertFixture;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class AlertMailOutboxMigrationMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Test
    @DisplayName("V29는 기존 알림 이력을 바꾸지 않고 과거 알림의 메일도 만들지 않는다")
    void v29_keepsExistingAlertsWithoutMail() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("28").load().migrate();
        new AlertFixture(jdbc).seedReachedTargets(3);
        jdbc.update("""
                INSERT INTO alert_log (watchlist_id, triggered_price, source_id, sent_at)
                SELECT id, 380000000, (SELECT MIN(id) FROM crawl_source), NOW() FROM watchlist
                """);
        List<Map<String, Object>> alerts = jdbc.queryForList("SELECT * FROM alert_log ORDER BY id");

        Flyway.configure().dataSource(dataSource).load().migrate();

        assertThat(alerts).hasSize(3);
        assertThat(jdbc.queryForList("SELECT * FROM alert_log ORDER BY id")).isEqualTo(alerts);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_mail_outbox", Integer.class)).isZero();
    }
}
