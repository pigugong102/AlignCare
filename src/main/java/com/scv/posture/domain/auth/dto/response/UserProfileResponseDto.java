package com.scv.posture.domain.auth.dto.response;

import com.scv.posture.domain.user.entity.User;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserProfileResponseDto {

    private String userId;
    private String email;
    private String name;
    private String authProvider;
    private boolean firebaseConnected;
    private LocalDateTime createdAt;

    public static UserProfileResponseDto from(User user, boolean firebaseConnected) {
        if (user == null) return null;
        return UserProfileResponseDto.builder()
                .userId(user.getUserId())
                .email(user.getEmail())
                .name(user.getName())
                .authProvider(user.getAuthProvider())
                .firebaseConnected(firebaseConnected)
                .createdAt(user.getCreatedAt())
                .build();
    }
}
