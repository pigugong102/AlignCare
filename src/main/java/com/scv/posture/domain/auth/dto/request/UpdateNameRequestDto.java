package com.scv.posture.domain.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UpdateNameRequestDto {

    @NotBlank(message = "새로운 이름을 입력해주세요.")
    @Size(min = 1, max = 50, message = "이름은 1자 이상 50자 이하여야 합니다.")
    private String name;
}
