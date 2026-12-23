package com.membershipflow.course.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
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
class RegionCorrectionMigrationMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Test
    @DisplayName("V31은 이름과 잘못된 지역이 모두 맞는 행만 정정하고 상품 설명을 바꾼다")
    void v31_correctsOnlyKnownWrongRegions() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("30").load().migrate();
        jdbc.update("DELETE FROM membership_course");
        Map<String, List<String>> expected = Map.ofEntries(
                Map.entry("레이크사이드", List.of("서울", "경기")),
                Map.entry("태광", List.of("서울", "경기")),
                Map.entry("뉴코리아", List.of("서울", "경기")),
                Map.entry("비에이비스타무기명(30000)", List.of("서울", "경기")),
                Map.entry("도고", List.of("서울", "충남")),
                Map.entry("천룡(7000)", List.of("서울", "충북")),
                Map.entry("아난티중앙가족(舊.에머슨)", List.of("경기", "충북")),
                Map.entry("세종에머슨(10000)", List.of("경기", "세종")),
                Map.entry("정산(32000)", List.of("부산", "경남")),
                Map.entry("힐마루(15000)", List.of("대구", "경남")),
                Map.entry("대구", List.of("대구", "경북")),
                Map.entry("해내다(23000)", List.of("대구", "경북")),
                Map.entry("팔공", List.of("대구", "대구")),
                Map.entry("동래베네스트", List.of("부산", "부산")),
                Map.entry("레이크우드(동부)", List.of("경기", "경기")));
        expected.forEach((name, region) -> insertCourse(jdbc, name, region.get(0)));
        insertCourse(jdbc, "천룡(15000)", null);

        Flyway.configure().dataSource(dataSource).target("31").load().migrate();

        expected.forEach((name, region) ->
                assertThat(regionOf(jdbc, name)).as(name).isEqualTo(region.get(1)));
        assertThat(regionOf(jdbc, "천룡(15000)")).isNull();
        assertThat(jdbc.queryForList("SELECT description FROM subscription_plan "
                + "WHERE code IN ('MONTHLY', 'ANNUAL')", String.class))
                .hasSize(2).containsOnly("목표가 알림 + 차트 전체 기간 + 찜 무제한");
    }

    private void insertCourse(JdbcTemplate jdbc, String name, String region) {
        jdbc.update("INSERT INTO membership_course (name, region, course_type, membership_type) "
                + "VALUES (?, ?, 'GOLF', 'REGULAR')", name, region);
    }

    private String regionOf(JdbcTemplate jdbc, String name) {
        return jdbc.queryForObject("SELECT region FROM membership_course WHERE name = ?",
                String.class, name);
    }
}
