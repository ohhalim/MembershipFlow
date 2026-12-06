package com.membershipflow.attendance.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class CouponExpiryMigrationMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow")
            .withCommand("--default-time-zone=-09:00");

    @Test
    void v26_fillsMissingExpiryWithThirtyDaysFromKoreanDeployDate() throws SQLException {
        flyway("25").migrate();
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO member (id, email, provider_id) VALUES (1, 'coupon@test.com', 'google-1')");
            statement.executeUpdate("INSERT INTO attendance (id, member_id, attend_date, day_no) VALUES (1, 1, '2026-11-03', 7), (2, 1, '2026-11-10', 7)");
            statement.executeUpdate("INSERT INTO coupon (id, member_id, attendance_id, discount_rate, event_code) VALUES (1, 1, 1, 10, 'ATTENDANCE_2026_FALL')");
            statement.executeUpdate("INSERT INTO coupon (id, member_id, attendance_id, discount_rate, event_code, expires_at) VALUES (2, 1, 2, 10, 'ATTENDANCE_2026_FALL', '2027-01-01 00:00:00')");
        }

        flyway(null).migrate();

        String expected = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(30)
                .atStartOfDay().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertThat(expiresAt(1)).isEqualTo(expected);
        assertThat(expiresAt(2)).isEqualTo("2027-01-01 00:00:00");
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private String expiresAt(long couponId) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT DATE_FORMAT(expires_at, '%Y-%m-%d %H:%i:%s') FROM coupon WHERE id = " + couponId)) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    private Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
