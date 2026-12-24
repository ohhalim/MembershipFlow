package com.membershipflow.subscription.repository;

import com.membershipflow.subscription.entity.PaddleCancellationRequest;
import java.time.LocalDateTime;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaddleCancellationRequestRepository
        extends JpaRepository<PaddleCancellationRequest, Long> {

    boolean existsByExternalSubscriptionId(String externalSubscriptionId);

    @Modifying
    @Query("DELETE FROM PaddleCancellationRequest r WHERE r.externalSubscriptionId = :externalSubscriptionId")
    int deleteByExternalSubscriptionId(@Param("externalSubscriptionId") String externalSubscriptionId);

    @Modifying
    @Query("""
            DELETE FROM PaddleCancellationRequest r
            WHERE r.externalSubscriptionId = :externalSubscriptionId
              AND r.requestedAt <= :occurredAt
            """)
    int deleteRequestedUntil(@Param("externalSubscriptionId") String externalSubscriptionId,
                             @Param("occurredAt") LocalDateTime occurredAt);
}
