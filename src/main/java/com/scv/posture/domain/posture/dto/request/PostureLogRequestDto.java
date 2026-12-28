package com.scv.posture.domain.posture.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.*;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PostureLogRequestDto {

    // # 사용자 식별자 (미지정 시 현재 로그인된 활성 사용자로 자동 바인딩)
    @Size(max = 50, message = "사용자 식별자는 50자 이하여야 합니다.")
    private String userId;

    // # 측정 시각
    private LocalDateTime timestamp;

    // # 웹캠 비전 산출 각도
    private Double visionAngle;

    // # 9축 센서 산출 각도
    private Double sensorAngle;

    // # 자세 상태 (GOOD, BAD, UNDETECTED)
    @NotBlank(message = "자세 상태(postureStatus)는 필수입니다. (GOOD, BAD, UNDETECTED)")
    private String postureStatus;

    // # 불량 자세 세부 부위 코드 목록 (콤마 구분: TURTLE_NECK, TRUNK_FLEXION, ROUND_SHOULDER, LEFT_SHOULDER, RIGHT_SHOULDER)
    @Size(max = 160, message = "세부 부위 목록은 160자 이하여야 합니다.")
    private String postureTypes;

    // # 진동 발생 여부
    @NotNull(message = "진동 발생 여부(vibrationTriggered)는 필수입니다.")
    private Boolean vibrationTriggered;

    // # 진동 세기 (0~5)
    @NotNull(message = "진동 세기(vibrationLevel)는 필수입니다.")
    @Min(value = 0, message = "진동 세기는 0 이상이어야 합니다.")
    @Max(value = 5, message = "진동 세기는 5 이하여야 합니다.")
    private Integer vibrationLevel;
}
