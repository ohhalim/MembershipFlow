package com.membershipflow.member.dto;

import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.OAuth2Provider;
import java.time.LocalDateTime;

public record MemberProfileResponse(
        String name,
        String email,
        String profileImageUrl,
        OAuth2Provider provider,
        LocalDateTime joinedAt
) {
    public static MemberProfileResponse from(Member member) {
        return new MemberProfileResponse(
                member.getName() == null ? "" : member.getName(),
                member.getEmail(),
                member.getProfileImageUrl(),
                member.getProvider(),
                member.getCreatedAt());
    }
}
