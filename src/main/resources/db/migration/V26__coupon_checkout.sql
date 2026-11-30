UPDATE coupon
SET expires_at = DATE_ADD(DATE(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 9 HOUR)), INTERVAL 30 DAY)
WHERE expires_at IS NULL;

ALTER TABLE coupon
    MODIFY COLUMN expires_at DATETIME NOT NULL;

CREATE INDEX idx_coupon_member_used_expires
    ON coupon (member_id, used_at, expires_at);

ALTER TABLE paddle_checkout_attempt
    ADD COLUMN coupon_id BIGINT NULL,
    ADD CONSTRAINT fk_paddle_checkout_attempt_coupon
        FOREIGN KEY (coupon_id) REFERENCES coupon (id);
