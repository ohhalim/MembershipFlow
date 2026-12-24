package com.membershipflow.subscription.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withTooManyRequests;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class PaddlePaymentsClientTest {

    private MockRestServiceServer server;
    private RestClient restClient;
    private PaddlePaymentsClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        restClient = builder.baseUrl("https://sandbox-api.paddle.com").build();
        client = new PaddlePaymentsClient(restClient);
    }

    @Test
    void createTransaction_usesServerOwnedCheckoutMetadata() {
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "items":[{"price_id":"pri_monthly","quantity":1}],
                          "collection_mode":"automatic",
                          "custom_data":{
                            "checkout_attempt_id":"attempt-id",
                            "member_id":10,
                            "plan_id":20
                          }
                        }
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"data":{"id":"txn_01m0testtransaction000000000"}}
                        """, MediaType.APPLICATION_JSON));

        String transactionId = client.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null);

        assertThat(transactionId).isEqualTo("txn_01m0testtransaction000000000");
        server.verify();
    }

    @Test
    void createTransaction_sendsCouponDiscountWhenGiven() {
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "items":[{"price_id":"pri_monthly","quantity":1}],
                          "collection_mode":"automatic",
                          "discount_id":"dsc_attendance",
                          "custom_data":{
                            "checkout_attempt_id":"attempt-id",
                            "member_id":10,
                            "plan_id":20
                          }
                        }
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"data":{"id":"txn_01m0testtransaction000000000"}}
                        """, MediaType.APPLICATION_JSON));

        client.createTransaction("pri_monthly", "attempt-id", 10L, 20L, "dsc_attendance");

        server.verify();
    }

    @Test
    void createTransaction_classifiesClientRejectionAsRetrySafeFailure() {
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleTransactionRejectedException.class);
        server.verify();
    }

    @Test
    void createTransaction_keepsServerFailureAsUncertainResult() {
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServiceUnavailable());

        assertThatThrownBy(() -> client.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(BusinessException.class)
                .isNotInstanceOf(PaddleTransactionRejectedException.class);
        server.verify();
    }

    @Test
    void createTransaction_failsFastWithoutCallingPaddleWhenCircuitIsOpen() {
        CircuitBreaker circuitBreaker = transactionCircuitBreaker();
        circuitBreaker.transitionToOpenState();
        PaddlePaymentsClient openClient = new PaddlePaymentsClient(restClient, circuitBreaker);

        assertThatThrownBy(() -> openClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleCircuitOpenException.class);
        server.verify();
    }

    @Test
    void createTransaction_countsServerErrorTimeoutAndTooManyRequestsAsCircuitFailures() {
        CircuitBreaker circuitBreaker = transactionCircuitBreaker();
        PaddlePaymentsClient guardedClient = new PaddlePaymentsClient(restClient, circuitBreaker);
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withServiceUnavailable());
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withException(new SocketTimeoutException("Read timed out")));
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withTooManyRequests());

        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleTransactionRejectedException.class);

        assertThat(circuitBreaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(3);
        server.verify();
    }

    @Test
    void createTransaction_doesNotCountClientRejectionAsCircuitFailure() {
        CircuitBreaker circuitBreaker = transactionCircuitBreaker();
        PaddlePaymentsClient guardedClient = new PaddlePaymentsClient(restClient, circuitBreaker);
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withBadRequest());
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withResourceNotFound());

        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleTransactionRejectedException.class);
        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleTransactionRejectedException.class);

        assertThat(circuitBreaker.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        server.verify();
    }

    @Test
    void createTransaction_reportsAuthenticationFailureAsErrorWithoutCountingCircuitFailure(CapturedOutput output) {
        CircuitBreaker circuitBreaker = transactionCircuitBreaker();
        PaddlePaymentsClient guardedClient = new PaddlePaymentsClient(restClient, circuitBreaker);
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withUnauthorizedRequest());
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleAuthenticationException.class);
        assertThatThrownBy(() -> guardedClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleAuthenticationException.class);

        assertThat(output.getOut()).contains("ERROR").contains("Paddle 인증 실패로 거래 생성 불가")
                .contains("status=401").contains("status=403");
        assertThat(circuitBreaker.getMetrics().getNumberOfFailedCalls()).isZero();
        server.verify();
    }

    @Test
    void createTransaction_keepsOtherClientRejectionAsWarning(CapturedOutput output) {
        server.expect(requestTo("https://sandbox-api.paddle.com/transactions"))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .isInstanceOf(PaddleTransactionRejectedException.class);

        assertThat(output.getOut()).contains("WARN").contains("Paddle 거래 생성 거절")
                .doesNotContain("Paddle 인증 실패");
        server.verify();
    }

    private CircuitBreaker transactionCircuitBreaker() {
        return CircuitBreaker.of("paddleTransaction", CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(10)
                .recordException(new PaddleCircuitFailurePredicate())
                .build());
    }

    @Test
    void cancelSubscription_schedulesCancellationAtNextBillingPeriod() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"effective_from":"next_billing_period"}
                        """))
                .andRespond(withSuccess("""
                        {
                          "data":{
                            "id":"sub_test",
                            "status":"active",
                            "scheduled_change":{
                              "action":"cancel",
                              "effective_at":"2026-09-24T01:00:00Z"
                            }
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        PaddlePaymentsClient.CancellationResult result =
                client.cancelSubscription("sub_test");

        assertThat(result.effectiveAt()).isNotNull();
        server.verify();
    }

    @Test
    void cancelSubscriptionImmediately_returnsCanceledTime() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"effective_from":"immediately"}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {
                          "data":{
                            "id":"sub_test",
                            "status":"canceled",
                            "canceled_at":"2026-09-25T01:00:00Z",
                            "scheduled_change":null
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        PaddlePaymentsClient.CancellationResult result =
                client.cancelSubscriptionImmediately("sub_test");

        assertThat(result.effectiveAt()).isEqualTo(LocalDateTime.of(2026, 9, 25, 10, 0));
        server.verify();
    }

    @Test
    void cancelSubscriptionImmediately_rejectsResponseThatIsNotCanceled() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withSuccess("""
                        {
                          "data":{
                            "id":"sub_test",
                            "status":"past_due",
                            "canceled_at":null,
                            "scheduled_change":null
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.cancelSubscriptionImmediately("sub_test"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_STATUS_CHECK_FAILED));
        server.verify();
    }

    @Test
    void ensureSubscriptionCanceled_requestsImmediateCancellation() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"effective_from":"immediately"}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        client.ensureSubscriptionCanceled("sub_test");

        server.verify();
    }

    @Test
    void ensureRenewalStopped_requestsCancellationAtNextBillingPeriod() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"effective_from":"next_billing_period"}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        client.ensureRenewalStopped("sub_test");

        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"subscription_is_canceled_action_invalid", "subscription_locked_pending_changes"})
    void ensureRenewalStopped_acceptsSubscriptionThatWillNotRenew(String code) {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON).body("""
                        {"error":{"type":"request_error","code":"%s"}}
                        """.formatted(code)));

        client.ensureRenewalStopped("sub_test");

        server.verify();
    }

    @Test
    void ensureRenewalStopped_reportsLockedRenewal() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON).body("""
                        {"error":{"type":"request_error","code":"subscription_locked_renewal"}}
                        """));

        assertThatThrownBy(() -> client.ensureRenewalStopped("sub_test"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_STATUS_CHECK_FAILED));
        server.verify();
    }

    @Test
    void ensureSubscriptionCanceled_acceptsAlreadyCanceledSubscription() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON).body("""
                        {"error":{"type":"request_error",
                          "code":"subscription_is_canceled_action_invalid"}}
                        """));

        client.ensureSubscriptionCanceled("sub_test");

        server.verify();
    }

    @Test
    void ensureSubscriptionCanceled_reportsOtherFailures(CapturedOutput output) {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> client.ensureSubscriptionCanceled("sub_test"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_STATUS_CHECK_FAILED));

        assertThat(output.getOut()).contains("ERROR").contains("환불된 Paddle 구독 해지 실패")
                .contains("status=403");
        server.verify();
    }

    @Test
    void cancelSubscription_answersUnavailableAndReportsErrorWhenAuthenticationFails(CapturedOutput output) {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> client.cancelSubscription("sub_test"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_TEMPORARILY_UNAVAILABLE));

        assertThat(output.getOut()).contains("ERROR").contains("Paddle 인증 실패로 구독 해지 예약 불가")
                .contains("status=403");
        server.verify();
    }

    @Test
    void cancelSubscription_keepsStatusCheckFailureForServerError() {
        server.expect(requestTo("https://sandbox-api.paddle.com/subscriptions/sub_test/cancel"))
                .andRespond(withServiceUnavailable());

        assertThatThrownBy(() -> client.cancelSubscription("sub_test"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_STATUS_CHECK_FAILED));
        server.verify();
    }
}
