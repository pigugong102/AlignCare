package com.scv.posture.domain.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FirebaseLoginRequestDto {

    @NotBlank(message = "Firebase UID는 필수입니다.")
    private String firebaseUid;

    private String email;

    private String name;

    private String idToken;
}
