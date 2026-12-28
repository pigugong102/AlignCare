package com.scv.posture.domain.user.dto.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserConfigRequestDto {

    // # 불량 자세 판정 각도 임계값 (내부 호환용)
    @DecimalMin(value = "0.0", message = "각도 임계값은 0도 이상이어야 합니다.")
    @DecimalMax(value = "90.0", message = "각도 임계값은 90도 이하여야 합니다.")
    private Double pitchThreshold;

    // # 진동 발생 지연 시간 (초)
    @Min(value = 1, message = "지연 시간은 최소 1초 이상이어야 합니다.")
    @Max(value = 60, message = "지연 시간은 최대 60초까지 설정 가능합니다.")
    private Integer badPostureDurationSec;

    // # 기본 진동 세기 (1~5)
    @Min(value = 1, message = "진동 세기는 1 이상이어야 합니다.")
    @Max(value = 5, message = "진동 세기는 5 이하여야 합니다.")
    private Integer defaultVibrationLevel;

    // # 비전 관절 신뢰도 점수 (0.0 ~ 1.0)
    @DecimalMin(value = "0.0", message = "비전 신뢰도 점수는 0.0 이상이어야 합니다.")
    @DecimalMax(value = "1.0", message = "비전 신뢰도 점수는 1.0 이하여야 합니다.")
    private Double visionConfidenceThreshold;

    // # 비전 자세 판정 민감도 (high / medium / low)
    @Size(max = 20, message = "민감도 설정은 20자 이하여야 합니다.")
    @Pattern(regexp = "^(?i)(high|medium|low)$", message = "민감도는 high, medium, low 중 하나여야 합니다.")
    private String sensitivity;
}
