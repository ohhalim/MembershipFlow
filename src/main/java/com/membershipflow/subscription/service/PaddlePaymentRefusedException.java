package com.membershipflow.subscription.service;

import java.time.LocalDateTime;
import lombok.Getter;

@Getter
class PaddlePaymentRefusedException extends PaddleEventRefusedException {

    private final String transactionId;
    private final String subscriptionId;
    private final Integer amount;
    private final LocalDateTime occurredAt;

    PaddlePaymentRefusedException(PaddleEventRefusedException cause, String transactionId,
                                  String subscriptionId, Integer amount, LocalDateTime occurredAt) {
        super(cause.getErrorCode(), cause.getCheck());
        initCause(cause);
        this.transactionId = transactionId;
        this.subscriptionId = subscriptionId;
        this.amount = amount;
        this.occurredAt = occurredAt;
    }
}
