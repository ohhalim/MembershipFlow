package com.membershipflow.watchlist.repository;

import com.membershipflow.watchlist.entity.AlertMailOutbox;
import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface AlertMailOutboxRepository extends JpaRepository<AlertMailOutbox, Long> {

    @Query(value = """
            SELECT * FROM alert_mail_outbox
            WHERE next_attempt_at <= :now
            ORDER BY next_attempt_at, id
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<AlertMailOutbox> findNextDueForUpdate(@Param("now") LocalDateTime now);

    @Query(value = """
            SELECT * FROM alert_mail_outbox
            WHERE next_attempt_at <= :now
              AND (created_at < :expiredBefore OR attempt_count >= :maxAttempts)
            LIMIT :size
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<AlertMailOutbox> findUnsendableForUpdate(@Param("now") LocalDateTime now,
                                                  @Param("expiredBefore") LocalDateTime expiredBefore,
                                                  @Param("maxAttempts") int maxAttempts,
                                                  @Param("size") int size);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM AlertMailOutbox o WHERE o.id = :id")
    Optional<AlertMailOutbox> findByIdForUpdate(@Param("id") Long id);

    @Query("""
            SELECT new com.membershipflow.watchlist.event.PriceAlertTriggeredEvent(
                a.id, m.email, c.id, c.name, a.triggeredPrice, o.targetPrice, s.name)
            FROM AlertMailOutbox o
            JOIN o.alertLog a
            JOIN a.source s
            JOIN a.watchlist w
            JOIN w.member m
            JOIN w.course c
            WHERE o.id = :id
            """)
    PriceAlertTriggeredEvent findContent(@Param("id") Long id);
}
