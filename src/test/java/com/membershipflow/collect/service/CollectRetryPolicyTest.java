package com.membershipflow.collect.service;

import com.membershipflow.collect.collector.CollectException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.ResourceAccessException;

import static org.assertj.core.api.Assertions.assertThat;

class CollectRetryPolicyTest {

    @Test
    @DisplayName("application.yml 기본 재시도 간격은 1분, 5분이다")
    void applicationConfigBindsDefaultDelays() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(CollectRetryPolicy.class)
                .run(context -> assertThat(context.getBean(CollectRetryPolicy.class).delays())
                        .containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("환경변수 값으로 재시도 간격을 바꾸거나 빈 값으로 끌 수 있다")
    void delaysAreConfigurable() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("COLLECT_NETWORK_RETRY_DELAYS=30s, 2m,10m")
                .withUserConfiguration(CollectRetryPolicy.class)
                .run(context -> assertThat(context.getBean(CollectRetryPolicy.class).delays())
                        .containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10)));

        assertThat(CollectRetryPolicy.parse("")).isEmpty();
        assertThat(CollectRetryPolicy.parse(" ")).isEmpty();
    }

    @Test
    @DisplayName("DNS 조회 실패, 연결 실패, 시간 초과는 네트워크 오류로 본다")
    void networkFailuresAreDetectedThroughCauseChain() {
        List<Throwable> failures = List.of(
                new CollectException("동부회원권 HTML 요청 실패", new UnknownHostException("www.dbm-market.co.kr")),
                new CollectException("요청 실패", new ConnectException("Connection refused")),
                new CollectException("요청 실패", new SocketTimeoutException("Read timed out")),
                new CollectException("요청 실패",
                        new ResourceAccessException("I/O error", new UnknownHostException("example.com"))));

        assertThat(failures).allSatisfy(failure ->
                assertThat(CollectRetryPolicy.networkCause(failure)).isPresent());
    }

    @Test
    @DisplayName("HTTP 상태 오류와 파싱 실패는 네트워크 오류로 보지 않는다")
    void nonNetworkFailuresAreNotRetried() {
        assertThat(CollectRetryPolicy.networkCause(
                new CollectException("요청 실패", new IOException("HTTP error fetching URL. Status=500"))))
                .isEmpty();
        assertThat(CollectRetryPolicy.networkCause(
                new CollectException("동부회원권 파싱 실패: 행 없음")))
                .isEmpty();
    }
}
