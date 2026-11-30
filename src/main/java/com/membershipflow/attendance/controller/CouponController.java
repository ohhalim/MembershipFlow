package com.membershipflow.attendance.controller;

import com.membershipflow.attendance.dto.CouponResponse;
import com.membershipflow.attendance.service.CouponService;
import com.membershipflow.member.entity.OAuth2UserPrincipal;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/coupons")
@RequiredArgsConstructor
public class CouponController {

    private final CouponService couponService;

    @GetMapping("/me")
    public ResponseEntity<List<CouponResponse>> myCoupons(
            @AuthenticationPrincipal OAuth2UserPrincipal principal) {
        return ResponseEntity.ok(couponService.myCoupons(principal.getMemberId()));
    }
}
