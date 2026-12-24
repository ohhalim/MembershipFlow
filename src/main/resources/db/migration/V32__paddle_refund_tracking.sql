CREATE TABLE paddle_adjustment
(
    id                      BIGINT      NOT NULL AUTO_INCREMENT,
    external_adjustment_id  VARCHAR(64) NOT NULL,
    external_transaction_id VARCHAR(64) NOT NULL,
    action                  VARCHAR(30) NOT NULL,
    status                  VARCHAR(30) NOT NULL,
    adjustment_type         VARCHAR(20) NOT NULL,
    currency_code           VARCHAR(3)  NOT NULL,
    amount                  INT         NOT NULL,
    occurred_at             DATETIME(6) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_paddle_adjustment_external (external_adjustment_id),
    INDEX idx_paddle_adjustment_transaction (external_transaction_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE paddle_cancellation_request
(
    id                       BIGINT      NOT NULL AUTO_INCREMENT,
    external_subscription_id VARCHAR(64) NOT NULL,
    requested_at             DATETIME(6) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_paddle_cancellation_subscription (external_subscription_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE paddle_refused_payment
(
    id                       BIGINT      NOT NULL AUTO_INCREMENT,
    external_transaction_id  VARCHAR(64) NOT NULL,
    external_subscription_id VARCHAR(64) NULL,
    amount                   INT         NULL,
    reason                   VARCHAR(50) NOT NULL,
    refused_at               DATETIME(6) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_paddle_refused_payment_transaction (external_transaction_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;
