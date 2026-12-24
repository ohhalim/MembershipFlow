package com.membershipflow.subscription.repository;

import com.membershipflow.subscription.entity.PaymentHistory;
import com.membershipflow.subscription.entity.PaymentStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentHistoryRepository extends JpaRepository<PaymentHistory, Long> {

    Optional<PaymentHistory> findByTossOrderId(String tossOrderId);

    Optional<PaymentHistory> findByExternalTransactionId(String externalTransactionId);

    Optional<PaymentHistory> findFirstBySubscriptionIdAndStatusNotOrderByBilledAtDescIdDesc(
            Long subscriptionId, PaymentStatus status);

    boolean existsBySubscriptionIdAndStatusAndBilledAtAfter(
            Long subscriptionId, PaymentStatus status, LocalDateTime billedAt);

    @Query("""
            SELECT ph FROM PaymentHistory ph
            JOIN FETCH ph.subscription s
            JOIN FETCH s.plan
            WHERE ph.member.id = :memberId
            ORDER BY ph.billedAt DESC
            """)
    List<PaymentHistory> findByMemberIdWithPlan(@Param("memberId") Long memberId);
}
