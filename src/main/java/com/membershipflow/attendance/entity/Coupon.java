package com.membershipflow.attendance.entity;

import com.membershipflow.member.entity.Member;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "coupon")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Coupon {
    private static final int VALID_DAYS = 30;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id", nullable = false)
    private Member member;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "attendance_id", nullable = false)
    private Attendance attendance;

    @Column(name = "discount_rate", nullable = false)
    private int discountRate;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "used_at")
    private LocalDateTime usedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "event_code", nullable = false, length = 50)
    private String eventCode;

    @Builder
    public Coupon(int discountRate, Member member, Attendance attendance, String eventCode) {
        this.discountRate = discountRate;
        this.member = member;
        this.attendance = attendance;
        this.createdAt = LocalDateTime.now();
        this.expiresAt = createdAt.toLocalDate().plusDays(VALID_DAYS).atStartOfDay();
        this.eventCode = eventCode;
    }

    public CouponStatus status(LocalDateTime now) {
        if (usedAt != null) {
            return CouponStatus.USED;
        }
        return expiresAt.isAfter(now) ? CouponStatus.AVAILABLE : CouponStatus.EXPIRED;
    }

    public int discountAmount(int price) {
        return price * discountRate / 100;
    }

    public void use(LocalDateTime usedAt) {
        if (this.usedAt == null) {
            this.usedAt = usedAt;
        }
    }
}
