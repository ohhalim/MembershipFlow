package com.membershipflow.member.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.OAuth2Provider;
import com.membershipflow.member.repository.MemberRepository;
import com.membershipflow.subscription.service.PaddleCheckoutStateService;
import com.membershipflow.subscription.service.PaddleWebhookService;
import com.membershipflow.subscription.service.PaddleWebhookVerifier;
import com.membershipflow.watchlist.dto.WatchlistAddRequest;
import com.membershipflow.watchlist.service.WatchlistService;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "paddle.monthly-price-id=pri_monthly")
@Testcontainers(disabledWithoutDocker = true)
class MemberWithdrawalMySqlTest {

    private static final String EMAIL = "leaver@example.com";

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @MockitoBean
    PaddleWebhookVerifier verifier;
    @Autowired
    MemberWithdrawalService withdrawalService;
    @Autowired
    AuthService authService;
    @Autowired
    RefreshTokenService refreshTokenService;
    @Autowired
    WatchlistService watchlistService;
    @Autowired
    PaddleCheckoutStateService checkoutStateService;
    @Autowired
    PaddleWebhookService webhookService;
    @Autowired
    MemberRepository memberRepository;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    JdbcTemplate jdbc;

    private long memberId;
    private long otherId;
    private long planId;
    private long courseId;

    @BeforeEach
    void setUp() {
        for (String table : new String[]{"payment_webhook_event", "payment_history",
                "paddle_checkout_attempt", "billing_attempt", "subscription", "coupon", "attendance",
                "alert_log", "watchlist", "refresh_tokens", "member"}) {
            jdbc.update("DELETE FROM " + table);
        }
        memberId = login(EMAIL, "google-1").getId();
        otherId = login("other@example.com", "google-2").getId();
        planId = jdbc.queryForObject(
                "SELECT id FROM subscription_plan WHERE billing_cycle = 'MONTHLY' AND active = 1", Long.class);
        jdbc.update("INSERT INTO membership_course (name, region, course_type, membership_type) "
                + "SELECT '탈퇴 시험장', '경기', 'GOLF', 'REGULAR' FROM DUAL WHERE NOT EXISTS "
                + "(SELECT 1 FROM membership_course WHERE name = '탈퇴 시험장')");
        courseId = jdbc.queryForObject(
                "SELECT id FROM membership_course WHERE name = '탈퇴 시험장'", Long.class);
    }

    @Test
    @DisplayName("탈퇴하면 개인정보와 관심 종목, 알림, 로그인 정보를 지우고 결제 기록과 다른 회원 정보는 남긴다")
    void withdraw_erasesPersonalData_andKeepsPayments() {
        for (long id : new long[]{memberId, otherId}) {
            insertAlert(id);
            insertAttendance(id, 1);
            insertSubscription(id, "TOSS", "CANCELLED", "카드-" + id);
            refreshTokenService.create(id);
        }
        long paidCoupon = insertCoupon(memberId, 2);
        insertCoupon(memberId, 3);
        insertCheckout(memberId, "paid", "COMPLETED", paidCoupon, "txn_paid");
        insertCheckout(memberId, "unpaid", "FAILED", null, "txn_unpaid");
        insertPayment(memberId);

        withdrawalService.withdraw(memberId);

        Map<String, Object> member = jdbc.queryForMap("SELECT * FROM member WHERE id = ?", memberId);
        assertThat(member.get("email")).isEqualTo("withdrawn-" + memberId + "@withdrawn.invalid");
        assertThat(member).extractingByKeys(
                        "password", "nickname", "name", "profile_image_url")
                .containsOnlyNulls();
        assertThat(member.get("provider_id")).isEqualTo("withdrawn-" + memberId);
        assertThat(member.get("withdrawn_at")).isNotNull();
        assertThat(jdbc.queryForMap("SELECT billing_key, customer_key, card_number_masked, card_company "
                + "FROM subscription WHERE member_id = ?", memberId).values()).containsOnlyNulls();
        assertThat(count("watchlist", memberId)).isZero();
        assertThat(count("refresh_tokens", memberId)).isZero();
        assertThat(count("payment_history", memberId)).isOne();
        assertThat(jdbc.queryForList("SELECT id FROM paddle_checkout_attempt", String.class))
                .containsExactly("paid");
        assertThat(jdbc.queryForList("SELECT id FROM coupon", Long.class)).containsExactly(paidCoupon);
        assertThat(count("attendance", memberId)).isOne();

        assertThat(count("watchlist", otherId)).isOne();
        assertThat(count("attendance", otherId)).isOne();
        assertThat(count("refresh_tokens", otherId)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_log", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_mail_outbox", Long.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT card_company FROM subscription WHERE member_id = ?", String.class, otherId))
                .isEqualTo("카드-" + otherId);
    }

    @ParameterizedTest
    @CsvSource({"PADDLE,ACTIVE", "PADDLE,PAYMENT_FAILED", "PADDLE,SUSPENDED", "TOSS,ACTIVE"})
    @DisplayName("결제가 이어질 수 있는 구독이 있으면 탈퇴를 막고 아무것도 지우지 않는다")
    void withdraw_withLiveSubscription_isRefused(String provider, String status) {
        insertSubscription(memberId, provider, status, "카드");
        insertAlert(memberId);

        assertRefused(ErrorCode.WITHDRAWAL_SUBSCRIPTION_ACTIVE);
        assertThat(count("watchlist", memberId)).isOne();
    }

    @Test
    @DisplayName("해지한 구독은 이용 기간이 남아 있어도 탈퇴할 수 있다")
    void withdraw_withCancelledSubscription_isAllowed() {
        insertSubscription(memberId, "PADDLE", "CANCELLED", null);

        withdrawalService.withdraw(memberId);

        assertThat(jdbc.queryForObject("SELECT external_subscription_id FROM subscription "
                + "WHERE member_id = ?", String.class, memberId)).isEqualTo("sub_" + memberId);
    }

    @Test
    @DisplayName("결제창을 연 지 30분이 지나지 않았으면 탈퇴를 막는다")
    void withdraw_withPendingCheckout_isRefused() {
        insertCheckout(memberId, "pending", "PENDING", null, "txn_pending");

        assertRefused(ErrorCode.PAYMENT_IN_PROGRESS);
    }

    @Test
    @DisplayName("탈퇴한 뒤에는 남아 있는 로그인으로 관심 종목과 결제를 만들 수 없다")
    void withdrawnMember_cannotCreateData() {
        String refreshToken = refreshTokenService.create(memberId);

        withdrawalService.withdraw(memberId);

        assertThat(refreshTokenService.rotate(refreshToken)).isEmpty();
        assertThatThrownBy(() -> watchlistService.add(
                memberId, new WatchlistAddRequest(courseId, 100_000_000L, true)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> checkoutStateService.create(memberId, planId))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.MEMBER_NOT_FOUND));
        assertRefused(ErrorCode.MEMBER_NOT_FOUND);
    }

    @Test
    @DisplayName("탈퇴한 뒤 같은 Google 계정으로 로그인하면 새 회원으로 가입된다")
    void withdrawnMember_canJoinAgain() {
        withdrawalService.withdraw(memberId);

        Member rejoined = login(EMAIL, "google-1");

        assertThat(rejoined.getId()).isNotEqualTo(memberId);
        assertThat(rejoined.getEmail()).isEqualTo(EMAIL);
        assertThatCode(() -> withdrawalService.withdraw(rejoined.getId())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("오래된 결제창에서 탈퇴 후 결제가 완료되면 구독을 만들지 않고 거절한다")
    void lateCompletion_afterWithdrawal_isRefused() {
        insertCheckout(memberId, "late", "PENDING", null, "txn_late");
        jdbc.update("UPDATE paddle_checkout_attempt SET expires_at = ?", LocalDateTime.now().minusHours(1));

        withdrawalService.withdraw(memberId);

        String event = """
                {"event_id":"evt_late","event_type":"transaction.completed",
                 "occurred_at":"2026-12-23T00:00:00Z",
                 "data":{"id":"txn_late","subscription_id":"sub_late","customer_id":"ctm_late",
                 "custom_data":{"checkout_attempt_id":"late","member_id":"%d","plan_id":"%d"}}}
                """.formatted(memberId, planId);
        assertThatThrownBy(() -> webhookService.handle(event, "signature"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_DATA_MISMATCH));
        assertThat(count("subscription", memberId)).isZero();
    }

    @Test
    @DisplayName("결제 시작과 탈퇴가 겹치면 결제 시작이 끝난 뒤 확인해 탈퇴를 막는다")
    void withdraw_waitsForCheckoutCreation() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> withdrawal = transactionTemplate.execute(status -> {
                checkoutStateService.create(memberId, planId);
                Future<?> waiting = executor.submit(() -> withdrawalService.withdraw(memberId));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(TimeoutException.class);
                return waiting;
            });

            assertThatThrownBy(() -> withdrawal.get(30, TimeUnit.SECONDS))
                    .cause()
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS));
        } finally {
            executor.shutdownNow();
        }
        assertThat(memberRepository.findById(memberId).orElseThrow().isWithdrawn()).isFalse();
    }

    private void assertRefused(ErrorCode expected) {
        assertThatThrownBy(() -> withdrawalService.withdraw(memberId))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    private Member login(String email, String providerId) {
        return authService.saveOrUpdateOAuth2Member(Member.builder()
                .email(email)
                .name("홍길동")
                .provider(OAuth2Provider.GOOGLE)
                .providerId(providerId)
                .profileImageUrl("https://example.com/photo.png")
                .build());
    }

    private long count(String table, long id) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE member_id = ?", Long.class, id);
    }

    private long lastId() {
        return jdbc.queryForObject("SELECT MAX(id) FROM attendance", Long.class);
    }

    private void insertAlert(long id) {
        jdbc.update("INSERT INTO watchlist (member_id, course_id, target_price, alert_yn, created_at, "
                + "updated_at) VALUES (?, ?, 100000000, 1, NOW(), NOW())", id, courseId);
        jdbc.update("INSERT INTO alert_log (watchlist_id, triggered_price, source_id, sent_at) "
                + "SELECT w.id, 100000000, (SELECT MIN(id) FROM crawl_source), NOW() "
                + "FROM watchlist w WHERE w.member_id = ?", id);
        jdbc.update("INSERT INTO alert_mail_outbox (alert_log_id, target_price, status, attempt_count, "
                + "created_at) SELECT a.id, 100000000, 'SENT', 1, NOW() FROM alert_log a "
                + "JOIN watchlist w ON w.id = a.watchlist_id WHERE w.member_id = ?", id);
    }

    private long insertAttendance(long id, int day) {
        jdbc.update("INSERT INTO attendance (member_id, attend_date, day_no) VALUES (?, ?, ?)",
                id, LocalDateTime.of(2026, 11, day, 0, 0), day);
        return lastId();
    }

    private long insertCoupon(long id, int day) {
        jdbc.update("INSERT INTO coupon (member_id, attendance_id, discount_rate, expires_at, event_code) "
                + "VALUES (?, ?, 10, NOW(), ?)", id, insertAttendance(id, day), "event-" + day);
        return jdbc.queryForObject("SELECT MAX(id) FROM coupon", Long.class);
    }

    private void insertCheckout(long id, String attemptId, String status, Long couponId, String txn) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO paddle_checkout_attempt (id, member_id, plan_id, coupon_id, "
                        + "external_transaction_id, status, expires_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                attemptId, id, planId, couponId, txn, status, now.plusMinutes(30), now, now);
    }

    private void insertSubscription(long id, String provider, String status, String card) {
        LocalDateTime now = LocalDateTime.now();
        boolean paddle = "PADDLE".equals(provider);
        jdbc.update("INSERT INTO subscription (member_id, plan_id, status, payment_provider, billing_key, "
                        + "customer_key, external_customer_id, external_subscription_id, card_number_masked, "
                        + "card_company, fail_count, started_at, next_billing_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)",
                id, planId, status, provider, paddle ? null : "key", paddle ? null : "customer-" + id,
                paddle ? "ctm_" + id : null, paddle ? "sub_" + id : null, card, card,
                now.minusDays(1), now.plusDays(10), now, now);
    }

    private void insertPayment(long id) {
        jdbc.update("INSERT INTO payment_history (member_id, subscription_id, payment_provider, "
                + "toss_order_id, amount, status, billed_at) "
                + "SELECT ?, s.id, 'TOSS', ?, 10000, 'SUCCESS', NOW() FROM subscription s "
                + "WHERE s.member_id = ?", id, "order-" + id, id);
    }
}
