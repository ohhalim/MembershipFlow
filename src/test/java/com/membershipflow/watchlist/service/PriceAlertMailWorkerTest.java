package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.dto.ClaimedAlertMail;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

class PriceAlertMailWorkerTest {

    private static final PriceAlertTriggeredEvent CONTENT = new PriceAlertTriggeredEvent(
            501L, "member@test.com", 10L, "레이크사이드CC",
            380_000_000L, 400_000_000L, "동부회원권");
    private static final ClaimedAlertMail FIRST = new ClaimedAlertMail(1L, 1, CONTENT);
    private static final ClaimedAlertMail SECOND = new ClaimedAlertMail(2L, 1, CONTENT);
    private static final int BATCH_SIZE = 10;

    private final JavaMailSender mailSender = mock(JavaMailSender.class);
    private final AlertMailOutboxService outboxService = mock(AlertMailOutboxService.class);

    @BeforeEach
    void setUp() {
        given(outboxService.claimNext())
                .willReturn(Optional.of(FIRST), Optional.of(SECOND), Optional.empty());
    }

    private PriceAlertMailWorker worker(String from, String username, int batchSize) {
        return new PriceAlertMailWorker(outboxService, mailSender, from, username,
                "https://membershipflow.site", batchSize);
    }

    private PriceAlertMailWorker worker(int batchSize) {
        return worker("alert@membershipflow.site", "sender@gmail.com", batchSize);
    }

    @Test
    @DisplayName("회원 이메일로 종목명, 도달 가격, 목표가, 출처, 종목 링크를 담은 메일을 보내고 결과를 남긴다")
    void sendDueMails_sendsMailToMember() {
        worker(1).sendDueMails();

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
        then(outboxService).should().markSent(FIRST);
    }

    @Test
    @DisplayName("보내는 주소가 비어 있으면 SMTP 로그인 계정을 보내는 주소로 쓴다")
    void blankFrom_usesUsername() {
        SimpleMailMessage message = worker("", "sender@gmail.com", BATCH_SIZE).compose(CONTENT);

        assertThat(message.getFrom()).isEqualTo("sender@gmail.com");
    }

    @Test
    @DisplayName("보내는 주소와 로그인 계정이 모두 비어 있으면 생성 시점에 실패한다")
    void blankFromAndUsername_failsFast() {
        assertThatThrownBy(() -> worker("", "", BATCH_SIZE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("메일 한 건이 실패하면 실패를 기록하고 다음 메일을 이어서 보낸다")
    void mailFailure_isRecordedAndNextMailIsSent() {
        willThrow(new MailSendException("rejected")).given(mailSender).send(any(SimpleMailMessage.class));

        worker(BATCH_SIZE).sendDueMails();

        then(outboxService).should().markFailed(eq(FIRST), any());
        then(outboxService).should().markFailed(eq(SECOND), any());
        then(outboxService).should(never()).markSent(any());
    }

    @Test
    @DisplayName("메일 서버 로그인에 실패하면 남은 메일의 시도 횟수를 쓰지 않고 이번 실행을 멈춘다")
    void serverFailure_stopsThisRun() {
        willThrow(new MailAuthenticationException("login failed"))
                .given(mailSender).send(any(SimpleMailMessage.class));

        worker(BATCH_SIZE).sendDueMails();

        then(outboxService).should().markFailed(eq(FIRST), any());
        then(outboxService).should(times(1)).claimNext();
    }

    @Test
    @DisplayName("서버가 종료를 시작하면 다음 메일을 꺼내지 않는다")
    void stop_doesNotClaimNextMail() {
        PriceAlertMailWorker worker = worker(BATCH_SIZE);
        worker.stop();

        worker.sendDueMails();

        then(outboxService).should(never()).claimNext();
    }

    @Test
    @DisplayName("메일 알림 플래그가 꺼져 있으면 발송 작업을 등록하지 않고, 켜져 있으면 등록한다")
    void workerIsRegisteredOnlyWhenEnabled() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withInitializer(context -> context.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withBean(JavaMailSender.class, () -> mailSender)
                .withBean(AlertMailOutboxService.class, () -> outboxService)
                .withUserConfiguration(PriceAlertMailWorker.class)
                .withPropertyValues(
                        "app.frontend-url=https://membershipflow.site",
                        "app.alert.mail.batch-size=10",
                        "spring.mail.username=sender@gmail.com");

        runner.run(context -> assertThat(context).doesNotHaveBean(PriceAlertMailWorker.class));
        runner.withPropertyValues("app.alert.mail.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(PriceAlertMailWorker.class));
        runner.withPropertyValues("app.alert.mail.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(PriceAlertMailWorker.class));
    }
}
