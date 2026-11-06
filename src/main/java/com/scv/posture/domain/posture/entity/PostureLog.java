package com.scv.posture.domain.posture.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@Entity
@Table(name = "TB_POSTURE_LOG", indexes = {
        @Index(name = "idx_posture_log_timestamp", columnList = "timestamp"),
        @Index(name = "idx_posture_log_time_status", columnList = "timestamp, posture_status"),
        @Index(name = "idx_posture_log_user_time", columnList = "user_id, timestamp")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class PostureLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, length = 50, columnDefinition = "varchar(50) default 'user1'")
    @Builder.Default
    private String userId = "user1";

    @Column(name = "timestamp", nullable = false)
    private LocalDateTime timestamp;

    @Column(name = "vision_angle")
    private Double visionAngle;

    @Column(name = "sensor_angle")
    private Double sensorAngle;

    @Column(name = "posture_status", nullable = false, length = 20)
    private String postureStatus;

    @Column(name = "posture_types", length = 160)
    private String postureTypes;

    @Column(name = "vibration_triggered", nullable = false)
    @Builder.Default
    private Boolean vibrationTriggered = false;

    @Column(name = "vibration_level", nullable = false)
    @Builder.Default
    private Integer vibrationLevel = 0;

    @PrePersist
    public void prePersist() {
        if (this.userId == null || this.userId.isBlank()) {
            this.userId = "user1";
        }
        if (this.timestamp == null) {
            this.timestamp = LocalDateTime.now();
        }
        if (this.vibrationTriggered == null) {
            this.vibrationTriggered = false;
        }
        if (this.vibrationLevel == null) {
            this.vibrationLevel = 0;
        }
    }

    public Map<String, Object> toFirestoreMap() {
        Map<String, Object> map = new HashMap<>();
        map.put("userId", this.userId);
        map.put("timestamp", this.timestamp != null ? this.timestamp.toString() : LocalDateTime.now().toString());
        map.put("visionAngle", this.visionAngle);
        map.put("sensorAngle", this.sensorAngle);
        map.put("postureStatus", this.postureStatus);
        if (this.postureTypes != null && !this.postureTypes.isBlank()) {
            map.put("postureTypes", this.postureTypes);
        }
        map.put("vibrationTriggered", this.vibrationTriggered);
        map.put("vibrationLevel", this.vibrationLevel);
        return map;
    }
}
