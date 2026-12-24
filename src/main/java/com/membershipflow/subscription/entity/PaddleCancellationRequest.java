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
@Table(name = "paddle_cancellation_request")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaddleCancellationRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "external_subscription_id", nullable = false, unique = true, length = 64)
    private String externalSubscriptionId;

    @Column(name = "requested_at", nullable = false)
    private LocalDateTime requestedAt;

    public PaddleCancellationRequest(String externalSubscriptionId, LocalDateTime requestedAt) {
        this.externalSubscriptionId = externalSubscriptionId;
        this.requestedAt = requestedAt;
    }
}
