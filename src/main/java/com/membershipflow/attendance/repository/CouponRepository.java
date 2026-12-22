package com.membershipflow.attendance.repository;

import com.membershipflow.attendance.entity.Coupon;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CouponRepository extends JpaRepository<Coupon, Long> {
    long countByMemberIdAndEventCode(Long memberId, String eventCode);

    Optional<Coupon> findFirstByMemberIdAndUsedAtIsNullAndExpiresAtAfterOrderByCreatedAtAscIdAsc(
            Long memberId, LocalDateTime now);

    List<Coupon> findByMemberIdOrderByCreatedAtDescIdDesc(Long memberId);

    @Modifying
    @Query("""
            DELETE FROM Coupon c
            WHERE c.member.id = :memberId
              AND NOT EXISTS (SELECT a.id FROM PaddleCheckoutAttempt a WHERE a.coupon.id = c.id)
            """)
    int deleteUnpaidByMemberId(@Param("memberId") Long memberId);
}
