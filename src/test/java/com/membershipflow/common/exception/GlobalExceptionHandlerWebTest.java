package com.membershipflow.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.membershipflow.attendance.controller.CouponController;
import com.membershipflow.attendance.service.CouponService;
import com.membershipflow.common.config.SecurityConfig;
import com.membershipflow.common.security.jwt.JwtAuthenticationEntryPoint;
import com.membershipflow.common.security.jwt.JwtAuthenticationFilter;
import com.membershipflow.common.security.oauth.CustomOAuth2UserService;
import com.membershipflow.common.security.oauth.OAuth2AuthenticationFailureHandler;
import com.membershipflow.common.security.oauth.OAuth2AuthenticationSuccessHandler;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CouponController.class)
@Import(SecurityConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerWebTest {

    @Autowired MockMvc mockMvc;

    @MockitoBean CouponService couponService;
    @MockitoBean JwtAuthenticationFilter jwtAuthenticationFilter;
    @MockitoBean JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint;
    @MockitoBean CustomOAuth2UserService customOAuth2UserService;
    @MockitoBean OAuth2AuthenticationSuccessHandler oAuth2SuccessHandler;
    @MockitoBean OAuth2AuthenticationFailureHandler oAuth2FailureHandler;

    @BeforeEach
    void passThroughJwtFilter() throws Exception {
        willAnswer(inv -> {
            ((FilterChain) inv.getArgument(2)).doFilter(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).given(jwtAuthenticationFilter).doFilter(any(), any(), any());
    }

    @Test
    void trailingSlashCourseListRequest_answersNotFoundWithoutErrorLog(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/api/v1/courses/"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        assertThat(output.getOut()).doesNotContain(" ERROR ").doesNotContain("Unhandled exception");
    }
}
