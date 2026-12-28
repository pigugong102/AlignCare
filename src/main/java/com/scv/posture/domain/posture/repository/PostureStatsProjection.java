package com.scv.posture.domain.posture.repository;

public interface PostureStatsProjection {
    Long getTotalCount();
    Long getGoodCount();
    Long getBadCount();
    Long getUndetectedCount();
    Long getVibrationCount();
    Double getAvgVisionAngle();
    Double getAvgSensorAngle();
}
