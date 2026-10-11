package com.scv.posture.domain.posture.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PostureLogResponseDto {

    private String status;
    private String message;
    private Long savedId;

    public static PostureLogResponseDto success(Long savedId) {
        return PostureLogResponseDto.builder()
                .status("SUCCESS")
                .message("자세 로그가 성공적으로 저장되었습니다.")
                .savedId(savedId)
                .build();
    }
}
