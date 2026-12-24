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
@Table(name = "paddle_adjustment")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaddleAdjustment {

    public static final String APPROVED = "approved";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "external_adjustment_id", nullable = false, unique = true, length = 64)
    private String externalAdjustmentId;

    @Column(name = "external_transaction_id", nullable = false, length = 64)
    private String externalTransactionId;

    @Column(nullable = false, length = 30)
    private String action;

    @Column(nullable = false, length = 30)
    private String status;

    @Column(name = "adjustment_type", nullable = false, length = 20)
    private String adjustmentType;

    @Column(name = "currency_code", nullable = false, length = 3)
    private String currencyCode;

    @Column(nullable = false)
    private int amount;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    public PaddleAdjustment(String externalAdjustmentId, String externalTransactionId, String action) {
        this.externalAdjustmentId = externalAdjustmentId;
        this.externalTransactionId = externalTransactionId;
        this.action = action;
    }

    public void sync(String status, String adjustmentType, String currencyCode, int amount,
                     LocalDateTime occurredAt) {
        if (this.occurredAt != null && occurredAt.isBefore(this.occurredAt)) return;
        this.status = status;
        this.adjustmentType = adjustmentType;
        this.currencyCode = currencyCode;
        this.amount = amount;
        this.occurredAt = occurredAt;
    }

    public boolean isApproved() {
        return APPROVED.equals(status);
    }

    public boolean isFull() {
        return "full".equals(adjustmentType);
    }
}
