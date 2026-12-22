package com.membershipflow.watchlist.service;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;

import java.net.ConnectException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AlertMailFailureTest {

    @Test
    @DisplayName("없는 주소라는 응답은 영구 실패이고 요약에 주소를 남기지 않는다")
    void unknownAddress_isPermanentWithoutAddress() throws Exception {
        AlertMailFailure failure = AlertMailFailure.from(recipientRejected(550,
                "550 5.1.1 <member@test.com> The email account that you tried to reach does not exist."));

        assertThat(failure).isEqualTo(
                new AlertMailFailure("SMTPAddressFailedException 550 5.1.1", true, false));
    }

    @Test
    @DisplayName("비활성 메일함처럼 주소 형식 문제가 아닌 거절은 다시 시도한다")
    void inactiveMailbox_isRetried() throws Exception {
        AlertMailFailure failure = AlertMailFailure.from(recipientRejected(550, "550 5.2.1 inactive"));

        assertThat(failure.permanent()).isFalse();
        assertThat(failure.serverUnavailable()).isFalse();
    }

    @Test
    @DisplayName("일일 발송 한도 초과는 550이어도 영구 실패가 아니며 이번 실행을 멈추게 한다")
    void dailyLimit_isRetriedAndStopsRun() {
        AlertMailFailure failure = AlertMailFailure.from(sendRejected(550,
                "550-5.4.5 Daily user sending limit exceeded."));

        assertThat(failure).isEqualTo(
                new AlertMailFailure("SMTPSendFailedException 550 5.4.5", false, true));
    }

    @Test
    @DisplayName("일시 거절은 다시 시도하고 다음 메일도 이어서 보낸다")
    void temporaryRejection_isRetried() {
        assertThat(AlertMailFailure.from(sendRejected(451, "451 4.3.0 try again later")))
                .isEqualTo(new AlertMailFailure("SMTPSendFailedException 451 4.3.0", false, false));
    }

    @Test
    @DisplayName("연결 실패와 로그인 실패는 서버 문제로 본다")
    void connectionAndLoginFailure_areServerProblems() {
        MessagingException connect = new MessagingException("connect", new ConnectException("refused"));
        MailException connectionFailed = new MailSendException("Mail server connection failed", connect,
                Map.of("message", connect));
        MailException loginFailed = new MailAuthenticationException(
                new AuthenticationFailedException("535-5.7.8 Username and Password not accepted"));

        assertThat(AlertMailFailure.from(connectionFailed))
                .isEqualTo(new AlertMailFailure("ConnectException", false, true));
        assertThat(AlertMailFailure.from(loginFailed))
                .isEqualTo(new AlertMailFailure("AuthenticationFailedException 535 5.7.8", false, true));
    }

    private static MailSendException recipientRejected(int code, String reply) throws Exception {
        SMTPAddressFailedException rejected = new SMTPAddressFailedException(
                new InternetAddress("member@test.com"), "RCPT TO:<member@test.com>", code, reply);
        return new MailSendException(Map.of("message", new SendFailedException("Invalid Addresses", rejected)));
    }

    private static MailSendException sendRejected(int code, String reply) {
        return new MailSendException(Map.of("message",
                new SMTPSendFailedException("DATA", code, reply, null, null, null, null)));
    }
}
