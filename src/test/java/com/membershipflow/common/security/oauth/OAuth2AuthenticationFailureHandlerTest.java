package com.membershipflow.common.security.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.test.util.ReflectionTestUtils;

class OAuth2AuthenticationFailureHandlerTest {

    private static final String CALLBACK = "https://membershipflow.site/auth/callback";

    private final OAuth2AuthenticationFailureHandler handler = new OAuth2AuthenticationFailureHandler();
    private final Logger logger = (Logger) LoggerFactory.getLogger(OAuth2AuthenticationFailureHandler.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(handler, "redirectUri", CALLBACK);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    @Test
    @DisplayName("예외 메시지가 없어도 로그인 실패 화면으로 이동한다")
    void redirectsWithoutExceptionMessage() throws Exception {
        assertThat(redirectedUrl(new OAuth2AuthenticationException("OAuth2 user processing failed")))
                .isEqualTo(CALLBACK + "?success=false&error=login_failed");
    }

    @Test
    @DisplayName("예외 메시지가 있으면 함께 전달한다")
    void redirectsWithExceptionMessage() throws Exception {
        assertThat(redirectedUrl(new BadCredentialsException("access denied")))
                .isEqualTo(CALLBACK + "?success=false&error=access+denied");
    }

    @ParameterizedTest
    @DisplayName("인증 응답이 아닌 콜백 요청은 WARN으로 남기고 로그인 실패 화면으로 이동한다")
    @CsvSource({",,", "state-value,,", ",code-value,", ",,access_denied"})
    void logsWarnWhenCallbackIsNotAuthorizationResponse(String state, String code, String error) throws Exception {
        MockHttpServletResponse response = fail(state, code, error, OAuth2ErrorCodes.INVALID_REQUEST);

        assertThat(response.getRedirectedUrl()).startsWith(CALLBACK + "?success=false");
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @ParameterizedTest
    @DisplayName("구글이 돌려준 오류와 토큰 교환 실패는 ERROR와 예외를 남긴다")
    @CsvSource({
            "state-value,,invalid_request,invalid_request",
            "state-value,code-value,,invalid_token_response"
    })
    void logsErrorWhenAuthorizationResponseFails(String state, String code, String error, String errorCode)
            throws Exception {
        fail(state, code, error, errorCode);

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    private MockHttpServletResponse fail(String state, String code, String error, String errorCode) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (state != null) request.addParameter("state", state);
        if (code != null) request.addParameter("code", code);
        if (error != null) request.addParameter("error", error);
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(
                request, response, new OAuth2AuthenticationException(new OAuth2Error(errorCode)));
        return response;
    }

    private String redirectedUrl(AuthenticationException exception) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(new MockHttpServletRequest(), response, exception);
        return response.getRedirectedUrl();
    }
}
