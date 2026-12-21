package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.Locale;

@Slf4j
@Component
@ConditionalOnProperty(name = "app.alert.mail.enabled", havingValue = "true")
public class PriceAlertMailListener {

    private static final String BODY = """
            관심 종목 %s의 가격이 목표가에 도달했습니다.

            현재가: %,d원 (%s)
            목표가: %,d원

            시세 보기: %s/courses/%d
            """;

    private final JavaMailSender mailSender;
    private final String from;
    private final String frontendUrl;

    public PriceAlertMailListener(JavaMailSender mailSender,
                                  @Value("${app.alert.mail.from:}") String from,
                                  @Value("${spring.mail.username:}") String username,
                                  @Value("${app.frontend-url}") String frontendUrl) {
        this.mailSender  = mailSender;
        this.from        = StringUtils.hasText(from) ? from : username;
        this.frontendUrl = frontendUrl;
        Assert.hasText(this.from, "app.alert.mail.from 또는 spring.mail.username 설정이 필요합니다");
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPriceAlertTriggered(PriceAlertTriggeredEvent event) {
        try {
            mailSender.send(compose(event));
            log.info("[알림 메일] 발송 alertLogId={}", event.alertLogId());
        } catch (MailException e) {
            log.warn("[알림 메일] 발송 실패 alertLogId={} reason={}", event.alertLogId(), e.getMessage());
        }
    }

    SimpleMailMessage compose(PriceAlertTriggeredEvent event) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(event.email());
        message.setSubject("[MembershipFlow] " + event.courseName() + " 목표가 도달");
        message.setText(String.format(Locale.KOREA, BODY,
                event.courseName(),
                event.triggeredPrice(), event.sourceName(),
                event.targetPrice(),
                frontendUrl, event.courseId()));
        return message;
    }
}
