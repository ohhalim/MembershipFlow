package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

class PriceAlertMailListenerTest {

    private static final PriceAlertTriggeredEvent EVENT = new PriceAlertTriggeredEvent(
            501L, "member@test.com", 10L, "레이크사이드CC",
            380_000_000L, 400_000_000L, "동부회원권");

    private final JavaMailSender mailSender = mock(JavaMailSender.class);

    private PriceAlertMailListener listener(String from, String username) {
        return new PriceAlertMailListener(mailSender, from, username, "https://membershipflow.site");
    }

    @Test
    @DisplayName("회원 이메일로 종목명, 도달 가격, 목표가, 출처, 종목 링크를 담은 메일을 보낸다")
    void onPriceAlertTriggered_sendsMailToMember() {
        listener("alert@membershipflow.site", "sender@gmail.com").onPriceAlertTriggered(EVENT);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        then(mailSender).should().send(captor.capture());
        SimpleMailMessage message = captor.getValue();
        assertThat(message.getTo()).containsExactly("member@test.com");
        assertThat(message.getFrom()).isEqualTo("alert@membershipflow.site");
        assertThat(message.getSubject()).isEqualTo("[MembershipFlow] 레이크사이드CC 목표가 도달");
        assertThat(message.getText())
                .contains("현재가: 380,000,000원 (동부회원권)")
                .contains("목표가: 400,000,000원")
                .contains("https://membershipflow.site/courses/10");
    }

    @Test
    @DisplayName("보내는 주소가 비어 있으면 SMTP 로그인 계정을 보내는 주소로 쓴다")
    void blankFrom_usesUsername() {
        SimpleMailMessage message = listener("", "sender@gmail.com").compose(EVENT);

        assertThat(message.getFrom()).isEqualTo("sender@gmail.com");
    }

    @Test
    @DisplayName("보내는 주소와 로그인 계정이 모두 비어 있으면 생성 시점에 실패한다")
    void blankFromAndUsername_failsFast() {
        assertThatThrownBy(() -> listener("", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("메일 발송에 실패해도 예외를 밖으로 던지지 않는다")
    void sendFailure_isNotPropagated() {
        willThrow(new MailSendException("smtp down")).given(mailSender).send(any(SimpleMailMessage.class));

        assertThatCode(() -> listener("alert@membershipflow.site", "").onPriceAlertTriggered(EVENT))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("메일 알림 플래그가 꺼져 있으면 리스너를 등록하지 않고, 켜져 있으면 등록한다")
    void listenerIsRegisteredOnlyWhenEnabled() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(JavaMailSender.class, () -> mailSender)
                .withUserConfiguration(PriceAlertMailListener.class)
                .withPropertyValues(
                        "app.frontend-url=https://membershipflow.site",
                        "spring.mail.username=sender@gmail.com");

        runner.run(context -> assertThat(context).doesNotHaveBean(PriceAlertMailListener.class));
        runner.withPropertyValues("app.alert.mail.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(PriceAlertMailListener.class));
        runner.withPropertyValues("app.alert.mail.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(PriceAlertMailListener.class));
    }
}
