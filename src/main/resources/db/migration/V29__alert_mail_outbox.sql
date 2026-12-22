CREATE TABLE alert_mail_outbox
(
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    alert_log_id    BIGINT       NOT NULL,
    target_price    BIGINT       NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    attempt_count   INT          NOT NULL,
    next_attempt_at DATETIME(6)  NULL,
    last_error      VARCHAR(200) NULL,
    created_at      DATETIME(6)  NOT NULL,
    sent_at         DATETIME(6)  NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_mail_outbox_alert_log (alert_log_id),
    INDEX idx_alert_mail_outbox_next_attempt (next_attempt_at),
    CONSTRAINT fk_alert_mail_outbox_alert_log
        FOREIGN KEY (alert_log_id) REFERENCES alert_log (id) ON DELETE CASCADE,
    CONSTRAINT chk_alert_mail_outbox_status CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'FAILED'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;
