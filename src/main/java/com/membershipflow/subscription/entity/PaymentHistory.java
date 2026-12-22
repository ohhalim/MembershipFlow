package com.membershipflow.subscription.entity;

import com.membershipflow.member.entity.Member;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "payment_history")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentHistory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id", nullable = false)
    private Member member;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "subscription_id", nullable = false)
    private Subscription subscription;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_provider", nullable = false, length = 20)
    private PaymentProvider paymentProvider;

    @Column(name = "toss_order_id", unique = true, length = 64)
    private String tossOrderId;

    @Column(name = "toss_payment_key", length = 200)
    private String tossPaymentKey;

    @Column(name = "external_transaction_id", unique = true, length = 64)
    private String externalTransactionId;

    @Column(nullable = false)
    private int amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatus status;

    @Column(name = "billed_at", nullable = false)
    private LocalDateTime billedAt;

    @Column(name = "fail_reason", length = 500)
    private String failReason;

    @Builder
    public PaymentHistory(Member member, Subscription subscription,
                          String tossOrderId, String tossPaymentKey,
                          PaymentProvider paymentProvider, String externalTransactionId,
                          int amount, PaymentStatus status,
                          LocalDateTime billedAt, String failReason) {
        this.member         = member;
        this.subscription   = subscription;
        this.paymentProvider = paymentProvider != null ? paymentProvider : PaymentProvider.TOSS;
        this.tossOrderId    = tossOrderId;
        this.tossPaymentKey = tossPaymentKey;
        this.externalTransactionId = externalTransactionId;
        this.amount         = amount;
        this.status         = status;
        this.billedAt       = billedAt;
        this.failReason     = failReason;
    }

    public void refund() {
        this.status = PaymentStatus.CANCELLED;
    }

    public void completePaddle(LocalDateTime billedAt) {
        if (paymentProvider != PaymentProvider.PADDLE) {
            throw new IllegalStateException("Paddle 결제 이력만 완료 처리할 수 있습니다.");
        }
        this.status = PaymentStatus.SUCCESS;
        this.billedAt = billedAt;
        this.failReason = null;
    }
}
