package com.membershipflow.watchlist.service;

import com.membershipflow.watchlist.dto.ClaimedAlertMail;
import com.membershipflow.watchlist.entity.AlertMailOutbox;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import com.membershipflow.watchlist.repository.AlertLogRepository;
import com.membershipflow.watchlist.repository.AlertMailOutboxRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@ConditionalOnProperty(name = "app.alert.mail.enabled", havingValue = "true")
public class AlertMailOutboxService {

    static final String EXPIRED = "EXPIRED";
    static final String NO_RESULT = "NO_RESULT";

    private static final int CLOSE_SIZE = 500;

    private final AlertMailOutboxRepository outboxRepository;
    private final AlertLogRepository        alertLogRepository;
    private final List<Duration> retryDelays;
    private final Duration lease;
    private final Duration maxAge;

    public AlertMailOutboxService(AlertMailOutboxRepository outboxRepository,
                                  AlertLogRepository alertLogRepository,
                                  @Value("${app.alert.mail.retry-delays}") List<Duration> retryDelays,
                                  @Value("${app.alert.mail.lease}") Duration lease,
                                  @Value("${app.alert.mail.max-age}") Duration maxAge) {
        this.outboxRepository   = outboxRepository;
        this.alertLogRepository = alertLogRepository;
        this.retryDelays        = List.copyOf(retryDelays);
        this.lease              = lease;
        this.maxAge             = maxAge;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(PriceAlertTriggeredEvent event) {
        outboxRepository.save(new AlertMailOutbox(
                alertLogRepository.getReferenceById(event.alertLogId()),
                event.targetPrice(),
                LocalDateTime.now()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int closeUnsendable() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiredBefore = now.minus(maxAge);
        List<AlertMailOutbox> unsendable = outboxRepository.findUnsendableForUpdate(
                now, expiredBefore, maxAttempts(), CLOSE_SIZE);
        unsendable.forEach(outbox -> outbox.giveUp(
                outbox.getCreatedAt().isBefore(expiredBefore) ? EXPIRED : NO_RESULT));
        return unsendable.size();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedAlertMail> claimNext() {
        LocalDateTime now = LocalDateTime.now();
        return outboxRepository.findNextDueForUpdate(now)
                .map(outbox -> {
                    outbox.claim(now.plus(lease));
                    return new ClaimedAlertMail(outbox.getId(), outbox.getAttemptCount(),
                            outboxRepository.findContent(outbox.getId()));
                });
    }

    @Transactional
    public void markSent(ClaimedAlertMail mail) {
        claimed(mail).ifPresent(outbox -> outbox.markSent(LocalDateTime.now()));
    }

    @Transactional
    public void markFailed(ClaimedAlertMail mail, AlertMailFailure failure) {
        claimed(mail).ifPresent(outbox -> {
            if (failure.permanent() || mail.attempt() >= maxAttempts()) {
                outbox.giveUp(failure.summary());
                return;
            }
            Duration delay = retryDelays.get(mail.attempt() - 1);
            outbox.retryAt(LocalDateTime.now().plus(delay), failure.summary());
        });
    }

    private Optional<AlertMailOutbox> claimed(ClaimedAlertMail mail) {
        return outboxRepository.findByIdForUpdate(mail.outboxId())
                .filter(outbox -> outbox.isClaimedBy(mail.attempt()));
    }

    private int maxAttempts() {
        return retryDelays.size() + 1;
    }
}
