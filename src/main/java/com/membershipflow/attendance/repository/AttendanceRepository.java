package com.membershipflow.attendance.repository;

import com.membershipflow.attendance.entity.Attendance;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Optional;

public interface AttendanceRepository extends JpaRepository<Attendance, Long> {
    Optional<Attendance> findByMemberIdAndAttendDate(Long memberId, LocalDate attendDate);

    long countByAttendDate(LocalDate attendDate);

    @Modifying
    @Query("""
            DELETE FROM Attendance t
            WHERE t.member.id = :memberId
              AND NOT EXISTS (SELECT c.id FROM Coupon c WHERE c.attendance.id = t.id)
            """)
    int deleteWithoutCouponByMemberId(@Param("memberId") Long memberId);

    Optional<Attendance> findTopByMemberIdAndAttendDateBeforeOrderByAttendDateDesc(Long memberId, LocalDate attendDate);
}
