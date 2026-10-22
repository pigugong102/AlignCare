package com.scv.posture.domain.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AuthResponseDto {

    private boolean success;
    private String token;
    private String userId;
    private String email;
    private String name;
    private String authProvider;
    private boolean firebaseConnected;
    private String message;

    public static AuthResponseDto success(String token, String userId, String email, String name, String authProvider, boolean firebaseConnected) {
        return AuthResponseDto.builder()
                .success(true)
                .token(token)
                .userId(userId)
                .email(email)
                .name(name)
                .authProvider(authProvider)
                .firebaseConnected(firebaseConnected)
                .message("성공적으로 인증되었습니다.")
                .build();
    }

    public static AuthResponseDto failure(String message) {
        return AuthResponseDto.builder()
                .success(false)
                .message(message)
                .build();
    }
}
