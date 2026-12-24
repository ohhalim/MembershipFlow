package com.membershipflow.course.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class DuplicateCourseMergeMigrationMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    private static final String DUPLICATE = "수원주식";
    private static final String KEPT = "수원주식(有)";
    private static final String OLD_TIME = "2026-12-21 07:00:06";
    private static final String NEW_TIME = "2026-12-24 07:00:16";

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void migrateToV33() {
        dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        migrateTo("33");
        jdbc.update("DELETE FROM membership_course");
    }

    @Test
    @DisplayName("V34는 시세, 링크 코드, 소개 자료를 남길 종목으로 옮기고 중복 종목은 비활성화만 한다")
    void v33_movesDataAndDeactivatesDuplicate() {
        long duplicate = insertCourse(DUPLICATE, "REGULAR", true, 345_000_000L, "에이스회원권", OLD_TIME);
        long kept = insertCourse(KEPT, "REGULAR", true, 368_000_000L, "동아골프", NEW_TIME);
        insertPrice(duplicate, "에이스회원권", 345_000_000L, OLD_TIME);
        insertPrice(duplicate, "에이스회원권", 344_000_000L, "2026-12-20 07:00:06");
        insertPrice(kept, "동아골프", 368_000_000L, NEW_TIME);
        insertMapping(duplicate, "에이스회원권", "e10:e10_p02");
        insertMapping(kept, "동아골프", "10069:1051");
        insertInfo(duplicate, "경기도 용인시");

        migrateTo("34");

        assertThat(jdbc.queryForList("SELECT course_id FROM price_history", Long.class))
                .hasSize(3).containsOnly(kept);
        assertThat(jdbc.queryForList("SELECT source_key FROM course_source_mapping WHERE course_id = ? "
                + "ORDER BY source_key", String.class, kept)).containsExactly("10069:1051", "e10:e10_p02");
        assertThat(jdbc.queryForObject("SELECT address FROM course_info WHERE course_id = ?",
                String.class, kept)).isEqualTo("경기도 용인시");
        assertThat(isActive(duplicate)).isFalse();
        assertThat(isActive(kept)).isTrue();
        assertThat(latestOf(kept)).isEqualTo(Map.of(
                "latest_price", 368_000_000L, "latest_price_source", "동아골프", "at", NEW_TIME));
    }

    @Test
    @DisplayName("V34는 중복 종목의 수집 시각이 더 늦으면 남길 종목의 최신가를 갱신한다")
    void v33_copiesNewerLatestPrice() {
        insertCourse(DUPLICATE, "REGULAR", true, 345_000_000L, "에이스회원권", NEW_TIME);
        long kept = insertCourse(KEPT, "REGULAR", true, 368_000_000L, "동아골프", OLD_TIME);

        migrateTo("34");

        assertThat(latestOf(kept)).isEqualTo(Map.of(
                "latest_price", 345_000_000L, "latest_price_source", "에이스회원권", "at", NEW_TIME));
    }

    @Test
    @DisplayName("V34는 두 종목을 모두 등록한 회원의 켜진 알림 중 높은 목표가를 남기고 알림 기록을 옮긴다")
    void v33_mergesWatchlistsOfSameMember() {
        long duplicate = insertCourse(DUPLICATE, "REGULAR", true, null, null, null);
        long kept = insertCourse(KEPT, "REGULAR", true, null, null, null);
        long onlyDuplicate = insertMember("only-duplicate");
        long bothOn = insertMember("both-on");
        long keptOff = insertMember("kept-off");
        long duplicateOff = insertMember("duplicate-off");
        long bothOff = insertMember("both-off");
        insertWatch(onlyDuplicate, duplicate, 300L, true);
        long moved = insertWatch(bothOn, duplicate, 340L, true);
        long target = insertWatch(bothOn, kept, 330L, true);
        insertWatch(keptOff, duplicate, 310L, true);
        insertWatch(keptOff, kept, 350L, false);
        insertWatch(duplicateOff, duplicate, 360L, false);
        insertWatch(duplicateOff, kept, null, true);
        insertWatch(bothOff, duplicate, 320L, false);
        insertWatch(bothOff, kept, 315L, false);
        jdbc.update("INSERT INTO alert_log (watchlist_id, triggered_price, source_id) "
                + "SELECT ?, 335, MIN(id) FROM crawl_source", moved);

        migrateTo("34");

        assertThat(jdbc.queryForList("SELECT DISTINCT course_id FROM watchlist", Long.class))
                .containsExactly(kept);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM watchlist", Integer.class)).isEqualTo(5);
        assertThat(watchOf(onlyDuplicate)).isEqualTo("300/true");
        assertThat(watchOf(bothOn)).isEqualTo("340/true");
        assertThat(watchOf(keptOff)).isEqualTo("310/true");
        assertThat(watchOf(duplicateOff)).isEqualTo("360/false");
        assertThat(watchOf(bothOff)).isEqualTo("315/false");
        assertThat(jdbc.queryForList("SELECT watchlist_id FROM alert_log", Long.class))
                .containsExactly(target);
    }

    @Test
    @DisplayName("V34는 같은 거래소의 링크 코드와 소개 자료가 양쪽에 있으면 남길 종목의 값을 유지한다")
    void v33_keepsExistingValuesOnConflict() {
        long duplicate = insertCourse(DUPLICATE, "REGULAR", true, null, null, null);
        long kept = insertCourse(KEPT, "REGULAR", true, null, null, null);
        insertMapping(duplicate, "에이스회원권", "e10:e10_p02");
        insertMapping(kept, "에이스회원권", "e10:e10_p09");
        insertInfo(duplicate, "중복 주소");
        insertInfo(kept, "남길 주소");

        migrateTo("34");

        assertThat(jdbc.queryForList("SELECT source_key FROM course_source_mapping WHERE course_id = ?",
                String.class, kept)).containsExactly("e10:e10_p09");
        assertThat(jdbc.queryForList("SELECT address FROM course_info WHERE course_id = ?",
                String.class, kept)).containsExactly("남길 주소");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM course_source_mapping", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM course_info", Integer.class)).isEqualTo(2);
        assertThat(isActive(duplicate)).isFalse();
    }

    @Test
    @DisplayName("V34는 구분이 다르거나 남길 종목이 활성 상태로 없으면 아무것도 옮기지 않는다")
    void v33_ignoresPairsThatDoNotMatch() {
        long otherType = insertCourse(DUPLICATE, "SHAREHOLDER", true, 1L, "동아골프", OLD_TIME);
        insertCourse(KEPT, "REGULAR", true, 2L, "동아골프", OLD_TIME);
        long withoutActiveKept = insertCourse("오펠(14,000)", "REGULAR", true, 3L, "에이스회원권", NEW_TIME);
        insertCourse("오펠(14000)", "REGULAR", false, 4L, "동아골프", OLD_TIME);
        long withoutKept = insertCourse("여주", "REGULAR", true, 5L, "동부회원권", OLD_TIME);
        insertPrice(otherType, "동아골프", 1L, OLD_TIME);
        insertPrice(withoutActiveKept, "에이스회원권", 3L, NEW_TIME);
        insertPrice(withoutKept, "동부회원권", 5L, OLD_TIME);
        List<Map<String, Object>> courses = jdbc.queryForList("SELECT * FROM membership_course ORDER BY id");
        List<Map<String, Object>> prices = jdbc.queryForList("SELECT * FROM price_history ORDER BY id");

        migrateTo("34");

        assertThat(jdbc.queryForList("SELECT * FROM membership_course ORDER BY id")).isEqualTo(courses);
        assertThat(jdbc.queryForList("SELECT * FROM price_history ORDER BY id")).isEqualTo(prices);
    }

    @Test
    @DisplayName("V34는 옛 표기 별칭을 남길 종목으로 바꾸고 이미 있는 별칭은 덮어쓰지 않는다")
    void v33_updatesAliasesWithoutOverwriting() {
        jdbc.update("INSERT INTO course_alias (alias_name, canonical_name) VALUES ('캐슬렉스', '직접등록')");
        jdbc.update("UPDATE course_alias SET canonical_name = '직접수정' WHERE alias_name = 'YJC GC(구,여주CC)-주식'");

        migrateTo("34");

        assertThat(aliasOf("캐슬렉스")).isEqualTo("직접등록/null");
        assertThat(aliasOf("YJC GC(구,여주CC)-주식")).isEqualTo("직접수정/REGULAR");
        assertThat(aliasOf("포천아도니스-일반(분1.8억)")).isEqualTo("포천아도니스(일반-18000)/REGULAR");
        assertThat(aliasOf("아난티중앙-가족분담금(구, 진천에머슨)")).isEqualTo("아난티중앙가족(舊.에머슨)/FAMILY");
        assertThat(aliasOf("김포시사이드")).isEqualTo("김포/null");
        assertThat(jdbc.queryForList("""
                SELECT canonical_name FROM course_alias WHERE canonical_name IN
                ('포천아도니스(18000)', '여주주식', '아난티중앙가족(舊에머슨)', '아난티중앙개인(舊에머슨)',
                 '프리스틴밸리주중가족(6500)')
                """, String.class)).isEmpty();
    }

    private void migrateTo(String version) {
        Flyway.configure().dataSource(dataSource).target(version).load().migrate();
    }

    private long insertCourse(String name, String membershipType, boolean active,
                              Long latestPrice, String latestSource, String latestAt) {
        jdbc.update("INSERT INTO membership_course (name, course_type, membership_type, active, "
                + "latest_price, latest_price_source, latest_price_at) VALUES (?, 'GOLF', ?, ?, ?, ?, ?)",
                name, membershipType, active, latestPrice, latestSource, latestAt);
        return lastId("membership_course");
    }

    private void insertPrice(long courseId, String source, long price, String collectedAt) {
        jdbc.update("INSERT INTO price_history (course_id, source_id, price, collected_at) VALUES (?, ?, ?, ?)",
                courseId, sourceId(source), price, collectedAt);
    }

    private void insertMapping(long courseId, String source, String key) {
        jdbc.update("INSERT INTO course_source_mapping (course_id, source_id, source_key) VALUES (?, ?, ?)",
                courseId, sourceId(source), key);
    }

    private void insertInfo(long courseId, String address) {
        jdbc.update("INSERT INTO course_info (course_id, address) VALUES (?, ?)", courseId, address);
    }

    private long insertMember(String key) {
        jdbc.update("INSERT INTO member (email, provider, provider_id) VALUES (?, 'GOOGLE', ?)",
                key + "@example.test", key);
        return lastId("member");
    }

    private long insertWatch(long memberId, long courseId, Long targetPrice, boolean alert) {
        jdbc.update("INSERT INTO watchlist (member_id, course_id, target_price, alert_yn) VALUES (?, ?, ?, ?)",
                memberId, courseId, targetPrice, alert);
        return lastId("watchlist");
    }

    private long lastId(String table) {
        return jdbc.queryForObject("SELECT MAX(id) FROM " + table, Long.class);
    }

    private long sourceId(String name) {
        return jdbc.queryForObject("SELECT id FROM crawl_source WHERE name = ?", Long.class, name);
    }

    private boolean isActive(long courseId) {
        return jdbc.queryForObject("SELECT active FROM membership_course WHERE id = ?", Boolean.class, courseId);
    }

    private Map<String, Object> latestOf(long courseId) {
        return jdbc.queryForMap("SELECT latest_price, latest_price_source, "
                + "CAST(latest_price_at AS CHAR) AS at FROM membership_course WHERE id = ?", courseId);
    }

    private String watchOf(long memberId) {
        return jdbc.queryForObject("SELECT target_price, alert_yn FROM watchlist WHERE member_id = ?",
                (rs, row) -> rs.getObject(1) + "/" + rs.getBoolean(2), memberId);
    }

    private String aliasOf(String aliasName) {
        return jdbc.queryForObject("SELECT canonical_name, membership_type FROM course_alias WHERE alias_name = ?",
                (rs, row) -> rs.getString(1) + "/" + rs.getString(2), aliasName);
    }
}
