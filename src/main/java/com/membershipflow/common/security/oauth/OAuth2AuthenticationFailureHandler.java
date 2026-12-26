package com.membershipflow.common.security.oauth;

import static org.springframework.util.StringUtils.hasText;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * OAuth2 로그인 실패 시 에러 메시지를 담아 프런트 콜백 URL로 리다이렉트한다.
 */
@Slf4j
@Component
public class OAuth2AuthenticationFailureHandler implements AuthenticationFailureHandler {

    private static final String DEFAULT_ERROR = "login_failed";

    @Value("${app.oauth2.redirect-uri}")
    private String redirectUri;

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException exception) throws IOException {
        if (isAuthorizationResponse(request)) {
            log.error("OAuth2 authentication failed", exception);
        } else {
            log.warn("OAuth2 callback without authorization response");
        }
        String message = URLEncoder.encode(
                Objects.requireNonNullElse(exception.getMessage(), DEFAULT_ERROR), StandardCharsets.UTF_8);
        String targetUrl = UriComponentsBuilder.fromUriString(redirectUri)
                .queryParam("success", "false")
                .queryParam("error", message)
                .build()
                .toUriString();
        response.sendRedirect(targetUrl);
    }

    private boolean isAuthorizationResponse(HttpServletRequest request) {
        return hasText(request.getParameter(OAuth2ParameterNames.STATE))
                && (hasText(request.getParameter(OAuth2ParameterNames.CODE))
                        || hasText(request.getParameter(OAuth2ParameterNames.ERROR)));
    }
}
