package com.scv.posture.domain.user.entity;

import jakarta.persistence.*;
import lombok.*;

import java.util.HashMap;
import java.util.Map;

@Entity
@Table(name = "TB_USER_CONFIG", uniqueConstraints = {
        @UniqueConstraint(name = "uk_user_config_user_id", columnNames = {"user_id"})
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class UserConfig {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, length = 50)
    @Builder.Default
    private String userId = "user1";

    @Column(name = "pitch_threshold", nullable = false)
    @Builder.Default
    private Double pitchThreshold = 12.0;

    @Column(name = "bad_posture_duration_sec", nullable = false)
    @Builder.Default
    private Integer badPostureDurationSec = 3;

    @Column(name = "default_vibration_level", nullable = false)
    @Builder.Default
    private Integer defaultVibrationLevel = 3;

    @Column(name = "vision_confidence_threshold", nullable = false)
    @Builder.Default
    private Double visionConfidenceThreshold = 0.6;

    @Column(name = "sensitivity", length = 20)
    @Builder.Default
    private String sensitivity = "medium";

    public void update(Double pitchThreshold, Integer badPostureDurationSec,
                       Integer defaultVibrationLevel, Double visionConfidenceThreshold) {
        update(pitchThreshold, badPostureDurationSec, defaultVibrationLevel, visionConfidenceThreshold, null);
    }

    public void update(Double pitchThreshold, Integer badPostureDurationSec,
                       Integer defaultVibrationLevel, Double visionConfidenceThreshold, String sensitivity) {
        if (pitchThreshold != null) {
            this.pitchThreshold = pitchThreshold;
        }
        if (badPostureDurationSec != null) {
            this.badPostureDurationSec = badPostureDurationSec;
        }
        if (defaultVibrationLevel != null) {
            this.defaultVibrationLevel = defaultVibrationLevel;
        }
        if (visionConfidenceThreshold != null) {
            this.visionConfidenceThreshold = visionConfidenceThreshold;
        }
        if (sensitivity != null && !sensitivity.isBlank()) {
            this.sensitivity = sensitivity.trim().toLowerCase();
        }
    }

    public void updateUserId(String newUserId) {
        if (newUserId != null && !newUserId.isBlank()) {
            this.userId = newUserId;
        }
    }

    public static UserConfig createDefault(String userId) {
        return UserConfig.builder()
                .userId(userId != null ? userId : "user1")
                .pitchThreshold(12.0)
                .badPostureDurationSec(3)
                .defaultVibrationLevel(3)
                .visionConfidenceThreshold(0.6)
                .sensitivity("medium")
                .build();
    }

    public Map<String, Object> toFirestoreMap() {
        Map<String, Object> map = new HashMap<>();
        map.put("userId", this.userId);
        map.put("pitchThreshold", this.pitchThreshold);
        map.put("badPostureDurationSec", this.badPostureDurationSec);
        map.put("defaultVibrationLevel", this.defaultVibrationLevel);
        map.put("visionConfidenceThreshold", this.visionConfidenceThreshold);
        map.put("sensitivity", this.sensitivity != null ? this.sensitivity : "medium");
        return map;
    }
}
