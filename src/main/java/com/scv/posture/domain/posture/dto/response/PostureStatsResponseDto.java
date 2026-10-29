package com.scv.posture.domain.posture.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PostureStatsResponseDto {

    // # 조회 기간 (day, week, month)
    private String period;

    // # 조회 시작 시각
    private LocalDateTime startTime;

    // # 조회 종료 시각
    private LocalDateTime endTime;

    // # 총 측정 데이터 건수
    private Long totalCount;

    // # 전체 측정 시간 (초)
    private Long totalMeasurementSeconds;

    // # 포맷팅된 전체 측정 시간
    private String formattedMeasurementTime;

    // # 바른 자세 유지율 (%)
    private Double goodPostureRate;

    // # 총 진동 발생 횟수
    private Long totalVibrationCount;

    // # 평균 비전 각도
    private Double avgVisionAngle;

    // # 평균 센서 각도
    private Double avgSensorAngle;

    // # 바른 자세 건수
    private Long goodCount;

    // # 불량 자세 건수
    private Long badCount;

    // # 미인식 건수
    private Long undetectedCount;

    // # 시계열 추이 데이터 (일간 시간대별, 주간 요일별, 월간 주차별)
    private java.util.List<TrendPointDto> trendPoints;

    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class TrendPointDto {
        private String label;
        private Double goodRate;
        private Double badRate;
        private Long badCount;
    }
}
