package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.dto.ClaimedAlertMail;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.Locale;
import java.util.Optional;

@Slf4j
@Component
@ConditionalOnProperty(name = "app.alert.mail.enabled", havingValue = "true")
public class PriceAlertMailWorker {

    private static final String BODY = """
            관심 종목 %s의 가격이 목표가에 도달했습니다.

            현재가: %,d원 (%s)
            목표가: %,d원

            시세 보기: %s/courses/%d
            """;

    private final AlertMailOutboxService outboxService;
    private final JavaMailSender mailSender;
    private final String from;
    private final String frontendUrl;
    private final int batchSize;

    private volatile boolean stopping;

    public PriceAlertMailWorker(AlertMailOutboxService outboxService,
                                JavaMailSender mailSender,
                                @Value("${app.alert.mail.from:}") String from,
                                @Value("${spring.mail.username:}") String username,
                                @Value("${app.frontend-url}") String frontendUrl,
                                @Value("${app.alert.mail.batch-size}") int batchSize) {
        this.outboxService = outboxService;
        this.mailSender    = mailSender;
        this.from          = StringUtils.hasText(from) ? from : username;
        this.frontendUrl   = frontendUrl;
        this.batchSize     = batchSize;
        Assert.hasText(this.from, "app.alert.mail.from 또는 spring.mail.username 설정이 필요합니다");
    }

    @Scheduled(fixedDelayString = "${app.alert.mail.poll-interval}",
               scheduler = AlertMailSchedulerConfig.SCHEDULER)
    public void sendDueMails() {
        int closed;
        while ((closed = outboxService.closeUnsendable()) > 0) {
            log.warn("[알림 메일] 기한이나 시도 횟수를 넘겨 발송 중단 {}건", closed);
        }
        for (int i = 0; i < batchSize && !stopping; i++) {
            Optional<ClaimedAlertMail> mail = outboxService.claimNext();
            if (mail.isEmpty() || !send(mail.get())) {
                return;
            }
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void stop() {
        stopping = true;
    }

    private boolean send(ClaimedAlertMail mail) {
        Long alertLogId = mail.content().alertLogId();
        try {
            mailSender.send(compose(mail.content()));
        } catch (MailException e) {
            AlertMailFailure failure = AlertMailFailure.from(e);
            outboxService.markFailed(mail, failure);
            log.warn("[알림 메일] 발송 실패 alertLogId={} attempt={} reason={}",
                    alertLogId, mail.attempt(), failure.summary());
            return !failure.serverUnavailable();
        }
        outboxService.markSent(mail);
        log.info("[알림 메일] 발송 alertLogId={} attempt={}", alertLogId, mail.attempt());
        return true;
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
