package com.membershipflow.watchlist.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "alert_mail_outbox",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_alert_mail_outbox_alert_log",
                columnNames = "alert_log_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AlertMailOutbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "alert_log_id", nullable = false)
    private AlertLog alertLog;

    @Column(name = "target_price", nullable = false)
    private long targetPrice;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AlertMailStatus status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_attempt_at")
    private LocalDateTime nextAttemptAt;

    @Column(name = "last_error", length = 200)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    public AlertMailOutbox(AlertLog alertLog, long targetPrice, LocalDateTime now) {
        this.alertLog      = alertLog;
        this.targetPrice   = targetPrice;
        this.status        = AlertMailStatus.PENDING;
        this.nextAttemptAt = now;
        this.createdAt     = now;
    }

    public void claim(LocalDateTime leaseUntil) {
        this.status        = AlertMailStatus.SENDING;
        this.nextAttemptAt = leaseUntil;
        this.attemptCount++;
    }

    public boolean isClaimedBy(int attempt) {
        return status == AlertMailStatus.SENDING && attemptCount == attempt;
    }

    public void markSent(LocalDateTime now) {
        this.status        = AlertMailStatus.SENT;
        this.nextAttemptAt = null;
        this.lastError     = null;
        this.sentAt        = now;
    }

    public void retryAt(LocalDateTime nextAttemptAt, String error) {
        this.status        = AlertMailStatus.PENDING;
        this.nextAttemptAt = nextAttemptAt;
        this.lastError     = error;
    }

    public void giveUp(String error) {
        this.status        = AlertMailStatus.FAILED;
        this.nextAttemptAt = null;
        this.lastError     = error;
    }
}
