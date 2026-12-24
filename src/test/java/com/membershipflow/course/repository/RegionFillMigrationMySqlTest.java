package com.membershipflow.course.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class RegionFillMigrationMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Test
    @DisplayName("V32는 근거가 있는 이름의 빈 지역만 채우고 값이 있거나 비활성인 종목은 바꾸지 않는다")
    void v32_fillsOnlyKnownEmptyRegions() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("31").load().migrate();
        jdbc.update("DELETE FROM membership_course");
        Map<String, String> filled = Map.ofEntries(
                Map.entry("수원주식(有)", "경기"),
                Map.entry("김포SEASIDE", "경기"),
                Map.entry("아시아드(15000)", "부산"),
                Map.entry("부곡", "경남"),
                Map.entry("인터불고경산", "경북"),
                Map.entry("오크밸리(12000)", "강원"),
                Map.entry("천룡(15000)", "충북"),
                Map.entry("보라(29000)", "울산"),
                Map.entry("핀크스", "제주"),
                Map.entry("세종에머슨", "세종"),
                Map.entry("인천국제", "인천"),
                Map.entry("골드레이크주중(3000)", "전남"),
                Map.entry("무주덕유산", "전북"));
        filled.keySet().forEach(name -> insertCourse(jdbc, name, "REGULAR", null, true));
        insertCourse(jdbc, "김포SEASIDE", "FEMALE", null, true);
        insertCourse(jdbc, "수원", "REGULAR", "서울", true);
        insertCourse(jdbc, "여주", "REGULAR", null, false);
        insertCourse(jdbc, "에이원(11000)", "REGULAR", null, true);
        insertCourse(jdbc, "상떼힐익산", "REGULAR", null, true);

        Flyway.configure().dataSource(dataSource).target("32").load().migrate();

        filled.forEach((name, region) ->
                assertThat(regionOf(jdbc, name, "REGULAR")).as(name).isEqualTo(region));
        assertThat(regionOf(jdbc, "김포SEASIDE", "FEMALE")).isEqualTo("경기");
        assertThat(regionOf(jdbc, "수원", "REGULAR")).isEqualTo("서울");
        assertThat(regionOf(jdbc, "여주", "REGULAR")).isNull();
        assertThat(regionOf(jdbc, "에이원(11000)", "REGULAR")).isNull();
        assertThat(regionOf(jdbc, "상떼힐익산", "REGULAR")).isNull();
    }

    private void insertCourse(JdbcTemplate jdbc, String name, String membershipType,
                              String region, boolean active) {
        jdbc.update("INSERT INTO membership_course (name, region, course_type, membership_type, active) "
                + "VALUES (?, ?, 'GOLF', ?, ?)", name, region, membershipType, active);
    }

    private String regionOf(JdbcTemplate jdbc, String name, String membershipType) {
        return jdbc.queryForObject(
                "SELECT region FROM membership_course WHERE name = ? AND membership_type = ?",
                String.class, name, membershipType);
    }
}
