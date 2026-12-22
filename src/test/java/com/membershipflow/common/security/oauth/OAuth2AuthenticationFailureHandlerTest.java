package com.membershipflow.common.security.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.test.util.ReflectionTestUtils;

class OAuth2AuthenticationFailureHandlerTest {

    private static final String CALLBACK = "https://membershipflow.site/auth/callback";

    private final OAuth2AuthenticationFailureHandler handler = new OAuth2AuthenticationFailureHandler();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(handler, "redirectUri", CALLBACK);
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

    private String redirectedUrl(AuthenticationException exception) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(new MockHttpServletRequest(), response, exception);
        return response.getRedirectedUrl();
    }
}
