package com.membershipflow.subscription.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "paddle_refused_payment")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaddleRefusedPayment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "external_transaction_id", nullable = false, unique = true, length = 64)
    private String externalTransactionId;

    @Column(name = "external_subscription_id", length = 64)
    private String externalSubscriptionId;

    @Column
    private Integer amount;

    @Column(nullable = false, length = 50)
    private String reason;

    @Column(name = "refused_at", nullable = false)
    private LocalDateTime refusedAt;

    public PaddleRefusedPayment(String externalTransactionId, String externalSubscriptionId,
                                Integer amount, String reason, LocalDateTime refusedAt) {
        this.externalTransactionId = externalTransactionId;
        this.externalSubscriptionId = externalSubscriptionId;
        this.amount = amount;
        this.reason = reason;
        this.refusedAt = refusedAt;
    }
}
