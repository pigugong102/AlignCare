package com.scv.posture.domain.posture.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "TB_POSTURE_LOG", indexes = {
        @Index(name = "idx_posture_log_timestamp", columnList = "timestamp"),
        @Index(name = "idx_posture_log_time_status", columnList = "timestamp, posture_status")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class PostureLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "timestamp", nullable = false)
    private LocalDateTime timestamp;

    @Column(name = "vision_angle")
    private Double visionAngle;

    @Column(name = "sensor_angle")
    private Double sensorAngle;

    @Column(name = "posture_status", nullable = false, length = 20)
    private String postureStatus;

    @Column(name = "vibration_triggered", nullable = false)
    @Builder.Default
    private Boolean vibrationTriggered = false;

    @Column(name = "vibration_level", nullable = false)
    @Builder.Default
    private Integer vibrationLevel = 0;

    @PrePersist
    public void prePersist() {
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
}
