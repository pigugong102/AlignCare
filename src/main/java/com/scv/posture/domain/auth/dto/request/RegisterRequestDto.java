package com.scv.posture.domain.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RegisterRequestDto {

    @NotBlank(message = "아이디 또는 이메일을 입력해주세요.")
    @Size(min = 3, max = 100, message = "아이디 또는 이메일은 3자 이상 100자 이하여야 합니다.")
    private String email;

    @NotBlank(message = "비밀번호를 입력해주세요.")
    @Size(min = 4, message = "비밀번호는 최소 4자 이상이어야 합니다.")
    private String password;

    @NotBlank(message = "이름(닉네임)을 입력해주세요.")
    @Size(max = 50, message = "이름(닉네임)은 50자 이하여야 합니다.")
    private String name;
}
