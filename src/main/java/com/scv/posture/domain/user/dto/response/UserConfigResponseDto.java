package com.scv.posture.domain.user.dto.response;

import com.scv.posture.domain.user.entity.UserConfig;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserConfigResponseDto {

    private Long id;
    private String userId;
    private Double pitchThreshold;
    private Integer badPostureDurationSec;
    private Integer defaultVibrationLevel;
    private Double visionConfidenceThreshold;
    private String sensitivity;

    public static UserConfigResponseDto from(UserConfig config) {
        return UserConfigResponseDto.builder()
                .id(config.getId())
                .userId(config.getUserId())
                .pitchThreshold(config.getPitchThreshold())
                .badPostureDurationSec(config.getBadPostureDurationSec())
                .defaultVibrationLevel(config.getDefaultVibrationLevel())
                .visionConfidenceThreshold(config.getVisionConfidenceThreshold())
                .sensitivity(config.getSensitivity() != null ? config.getSensitivity() : "medium")
                .build();
    }
}
