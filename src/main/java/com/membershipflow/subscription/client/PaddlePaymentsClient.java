package com.membershipflow.subscription.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Slf4j
@Component
public class PaddlePaymentsClient {

    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");
    private static final String ALREADY_CANCELED = "subscription_is_canceled_action_invalid";
    private static final String ALREADY_SCHEDULED = "subscription_locked_pending_changes";
    static final String TRANSACTION_CIRCUIT = "paddleTransaction";

    private final RestClient restClient;
    private final CircuitBreaker transactionCircuitBreaker;

    @Autowired
    public PaddlePaymentsClient(
            RestClient.Builder builder,
            @Value("${paddle.api-base-url}") String baseUrl,
            @Value("${paddle.api-key}") String apiKey,
            @Value("${paddle.connect-timeout}") Duration connectTimeout,
            @Value("${paddle.read-timeout}") Duration readTimeout,
            CircuitBreakerRegistry circuitBreakerRegistry) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(connectTimeout);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = builder
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .requestFactory(requestFactory)
                .build();
        this.transactionCircuitBreaker = withStateLogging(
                circuitBreakerRegistry.circuitBreaker(TRANSACTION_CIRCUIT));
    }

    PaddlePaymentsClient(RestClient restClient) {
        this(restClient, CircuitBreaker.ofDefaults(TRANSACTION_CIRCUIT));
    }

    PaddlePaymentsClient(RestClient restClient, CircuitBreaker transactionCircuitBreaker) {
        this.restClient = restClient;
        this.transactionCircuitBreaker = withStateLogging(transactionCircuitBreaker);
    }

    private static CircuitBreaker withStateLogging(CircuitBreaker circuitBreaker) {
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            CircuitBreaker.StateTransition transition = event.getStateTransition();
            if (transition == CircuitBreaker.StateTransition.CLOSED_TO_OPEN) {
                CircuitBreaker.Metrics metrics = circuitBreaker.getMetrics();
                log.error("Paddle 거래 생성 서킷 열림: failureRate={}, slowCallRate={}",
                        metrics.getFailureRate(), metrics.getSlowCallRate());
                return;
            }
            log.warn("Paddle 거래 생성 서킷 상태 변경: {}", transition);
        });
        return circuitBreaker;
    }

    public String createTransaction(String priceId, String attemptId,
                                    Long memberId, Long planId, String discountId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", List.of(Map.of("price_id", priceId, "quantity", 1)));
        body.put("collection_mode", "automatic");
        if (discountId != null) {
            body.put("discount_id", discountId);
        }
        body.put("custom_data", Map.of(
                "checkout_attempt_id", attemptId,
                "member_id", memberId,
                "plan_id", planId));
        try {
            JsonNode response = transactionCircuitBreaker.executeSupplier(() -> restClient.post()
                    .uri("/transactions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class));
            String transactionId = response == null ? null : response.path("data").path("id").asText(null);
            if (transactionId == null || !transactionId.startsWith("txn_")) {
                throw new BusinessException(ErrorCode.PAYMENT_FAILED_ERROR);
            }
            return transactionId;
        } catch (CallNotPermittedException e) {
            throw new PaddleCircuitOpenException(e);
        } catch (BusinessException e) {
            throw e;
        } catch (RestClientResponseException e) {
            if (isAuthenticationFailure(e)) {
                log.error("Paddle 인증 실패로 거래 생성 불가, API 키 만료와 권한 확인 필요: attemptId={}, status={}",
                        attemptId, e.getStatusCode().value());
                throw new PaddleAuthenticationException(e);
            }
            if (e.getStatusCode().is4xxClientError()) {
                log.warn("Paddle 거래 생성 거절: attemptId={}, status={}",
                        attemptId, e.getStatusCode().value());
                throw new PaddleTransactionRejectedException(e);
            }
            log.error("Paddle 거래 생성 응답 실패: attemptId={}, status={}",
                    attemptId, e.getStatusCode().value(), e);
            throw new BusinessException(ErrorCode.PAYMENT_FAILED_ERROR);
        } catch (RestClientException e) {
            log.error("Paddle 거래 생성 실패: attemptId={}", attemptId, e);
            throw new BusinessException(ErrorCode.PAYMENT_FAILED_ERROR);
        }
    }

    public CancellationResult cancelSubscription(String subscriptionId) {
        return requestCancellation(subscriptionId, "next_billing_period", data -> {
            JsonNode scheduledChange = data.path("scheduled_change");
            return "cancel".equals(scheduledChange.path("action").asText(null))
                    ? scheduledChange.path("effective_at").asText(null) : null;
        });
    }

    public CancellationResult cancelSubscriptionImmediately(String subscriptionId) {
        return requestCancellation(subscriptionId, "immediately", data ->
                "canceled".equals(data.path("status").asText(null))
                        ? data.path("canceled_at").asText(null) : null);
    }

    public void ensureSubscriptionCanceled(String subscriptionId) {
        ensureCanceled(subscriptionId, "immediately", List.of(ALREADY_CANCELED));
    }

    public void ensureRenewalStopped(String subscriptionId) {
        ensureCanceled(subscriptionId, "next_billing_period",
                List.of(ALREADY_CANCELED, ALREADY_SCHEDULED));
    }

    private void ensureCanceled(String subscriptionId, String effectiveFrom,
                                List<String> alreadyStoppedCodes) {
        try {
            restClient.post()
                    .uri("/subscriptions/{subscriptionId}/cancel", subscriptionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("effective_from", effectiveFrom))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException e) {
            if (alreadyStoppedCodes.stream().anyMatch(e.getResponseBodyAsString()::contains)) {
                return;
            }
            log.error("환불된 Paddle 구독 해지 실패, 다음 결제를 막으려면 직접 해지 필요: subscriptionId={}, status={}",
                    subscriptionId, e.getStatusCode().value());
            throw new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED);
        } catch (RestClientException e) {
            log.error("환불된 Paddle 구독 해지 실패, 다음 결제를 막으려면 직접 해지 필요: subscriptionId={}",
                    subscriptionId, e);
            throw new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED);
        }
    }

    private CancellationResult requestCancellation(String subscriptionId, String effectiveFrom,
                                                   Function<JsonNode, String> effectiveAtReader) {
        try {
            JsonNode response = restClient.post()
                    .uri("/subscriptions/{subscriptionId}/cancel", subscriptionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("effective_from", effectiveFrom))
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode data = response == null ? null : response.path("data");
            String effectiveAt = data == null ? null : effectiveAtReader.apply(data);
            if (effectiveAt == null || !subscriptionId.equals(data.path("id").asText(null))) {
                throw new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED);
            }
            return new CancellationResult(
                    OffsetDateTime.parse(effectiveAt)
                            .atZoneSameInstant(SERVICE_ZONE)
                            .toLocalDateTime());
        } catch (BusinessException e) {
            throw e;
        } catch (RestClientResponseException e) {
            if (isAuthenticationFailure(e)) {
                log.error("Paddle 인증 실패로 구독 해지 예약 불가, API 키 만료와 권한 확인 필요: subscriptionId={}, status={}",
                        subscriptionId, e.getStatusCode().value());
                throw new BusinessException(ErrorCode.PAYMENT_TEMPORARILY_UNAVAILABLE);
            }
            log.error("Paddle 구독 해지 요청 실패: subscriptionId={}, effectiveFrom={}",
                    subscriptionId, effectiveFrom, e);
            throw new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED);
        } catch (RestClientException | java.time.format.DateTimeParseException e) {
            log.error("Paddle 구독 해지 요청 실패: subscriptionId={}, effectiveFrom={}",
                    subscriptionId, effectiveFrom, e);
            throw new BusinessException(ErrorCode.PAYMENT_STATUS_CHECK_FAILED);
        }
    }

    private static boolean isAuthenticationFailure(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        return status == HttpStatus.UNAUTHORIZED.value() || status == HttpStatus.FORBIDDEN.value();
    }

    public record CancellationResult(LocalDateTime effectiveAt) {}
}
