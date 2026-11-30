package com.membershipflow.attendance.service;

import com.membershipflow.attendance.dto.CouponResponse;
import com.membershipflow.attendance.repository.CouponRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CouponService {

    private final CouponRepository couponRepository;

    public List<CouponResponse> myCoupons(Long memberId) {
        return myCoupons(memberId, LocalDateTime.now());
    }

    List<CouponResponse> myCoupons(Long memberId, LocalDateTime now) {
        return couponRepository.findByMemberIdOrderByCreatedAtDescIdDesc(memberId).stream()
                .map(coupon -> CouponResponse.of(coupon, now))
                .toList();
    }
}
