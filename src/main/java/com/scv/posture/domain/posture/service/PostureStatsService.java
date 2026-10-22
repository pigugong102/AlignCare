package com.scv.posture.domain.posture.service;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.repository.PostureLogRepository;
import com.scv.posture.domain.posture.repository.PostureStatsProjection;
import com.scv.posture.global.exception.CustomException;
import com.scv.posture.global.exception.ErrorCode;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class PostureStatsService {

    private final PostureLogRepository postureLogRepository;
    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // # [호환용] 기간별 자세 통계 산출 (현재 활성 사용자 기준)
    @Transactional(readOnly = true)
    public PostureStatsResponseDto getPostureStats(String period) {
        return getPostureStats(period, null);
    }

    // # [사용자별] 기간별 자세 통계 산출
    @Transactional(readOnly = true)
    public PostureStatsResponseDto getPostureStats(String period, String userId) {
        String normalizedPeriod = (period == null || period.isBlank()) ? "day" : period.trim().toLowerCase();
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime startTime;
        LocalDateTime endTime;

        switch (normalizedPeriod) {
            case "day":
                // # 오늘 00시부터 23:59:59까지 (오늘 전체)
                startTime = LocalDate.now().atStartOfDay();
                endTime = LocalDate.now().atTime(LocalTime.MAX);
                break;
            case "week":
                // # 최근 7일
                startTime = now.minusDays(7);
                endTime = now.plusMinutes(1);
                break;
            case "month":
                // # 최근 30일
                startTime = now.minusDays(30);
                endTime = now.plusMinutes(1);
                break;
            default:
                throw new CustomException(ErrorCode.INVALID_PERIOD_TYPE,
                        "통계 조회 기간은 'day', 'week', 'month' 중 하나여야 합니다. (입력값: " + period + ")");
        }

        PostureStatsProjection projection = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, startTime, endTime);
        long totalCount = (projection != null && projection.getTotalCount() != null) ? projection.getTotalCount() : 0L;

        // # 0건 예외 방어
        if (totalCount == 0L) {
            PostureStatsResponseDto emptyDto = PostureStatsResponseDto.builder()
                    .period(normalizedPeriod)
                    .startTime(startTime)
                    .endTime(endTime)
                    .totalCount(0L)
                    .totalMeasurementSeconds(0L)
                    .formattedMeasurementTime("0초")
                    .goodPostureRate(0.0)
                    .totalVibrationCount(0L)
                    .avgVisionAngle(0.0)
                    .avgSensorAngle(0.0)
                    .goodCount(0L)
                    .badCount(0L)
                    .undetectedCount(0L)
                    .build();

            if ("day".equalsIgnoreCase(normalizedPeriod)) {
                firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, emptyDto);
            }
            return emptyDto;
        }

        long goodCount = projection.getGoodCount() != null ? projection.getGoodCount() : 0L;
        long badCount = projection.getBadCount() != null ? projection.getBadCount() : 0L;
        long undetectedCount = projection.getUndetectedCount() != null ? projection.getUndetectedCount() : 0L;
        long vibrationCount = projection.getVibrationCount() != null ? projection.getVibrationCount() : 0L;

        // # 바른 자세 유지율 계산
        double goodRate = Math.round((goodCount * 100.0 / totalCount) * 10.0) / 10.0;

        // # 평균 각도 계산
        double avgVisionAngle = projection.getAvgVisionAngle() != null 
                ? Math.round(projection.getAvgVisionAngle() * 10.0) / 10.0 : 0.0;
        double avgSensorAngle = projection.getAvgSensorAngle() != null 
                ? Math.round(projection.getAvgSensorAngle() * 10.0) / 10.0 : 0.0;

        // # 1초 주기 데이터 건수 기준 측정 시간 계산
        long totalSeconds = totalCount;
        String formattedTime = formatSeconds(totalSeconds);

        PostureStatsResponseDto response = PostureStatsResponseDto.builder()
                .period(normalizedPeriod)
                .startTime(startTime)
                .endTime(endTime)
                .totalCount(totalCount)
                .totalMeasurementSeconds(totalSeconds)
                .formattedMeasurementTime(formattedTime)
                .goodPostureRate(goodRate)
                .totalVibrationCount(vibrationCount)
                .avgVisionAngle(avgVisionAngle)
                .avgSensorAngle(avgSensorAngle)
                .goodCount(goodCount)
                .badCount(badCount)
                .undetectedCount(undetectedCount)
                .build();

        // Firebase Cloud Firestore에 일별/실시간 요약 통계 동기화 (관리자 콘솔 모니터링용)
        if ("day".equalsIgnoreCase(normalizedPeriod)) {
            firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, response);
        }

        return response;
    }

    // # [호환용] 최근 N분 데이터 일괄 삭제
    @Transactional
    public PostureDeleteResponseDto deleteRecentLogs(int minutes) {
        return deleteRecentLogs(minutes, null);
    }

    // # [사용자별] 최근 N분 데이터 일괄 삭제
    @Transactional
    public PostureDeleteResponseDto deleteRecentLogs(int minutes, String userId) {
        if (minutes <= 0) {
            throw new CustomException(ErrorCode.INVALID_MINUTES_VALUE, "삭제 요청 분(minutes)은 1 이상이어야 합니다.");
        }

        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime thresholdTime = now.minusMinutes(minutes);

        // # 벌크 삭제 쿼리 실행
        int deletedCount = postureLogRepository.deleteByUserIdAndTimestampBetweenBulk(targetUserId, thresholdTime, now);

        log.info("Deleted recent {} minutes posture logs for user {}. Count: {}, Range: [{} ~ {}]",
                minutes, targetUserId, deletedCount, thresholdTime, now);

        return PostureDeleteResponseDto.success(deletedCount, minutes);
    }

    // # [호환용] 특정 날짜 범위 데이터 일괄 삭제
    @Transactional
    public PostureDeleteResponseDto deleteLogsByDateRange(LocalDate startDate, LocalDate endDate) {
        return deleteLogsByDateRange(startDate, endDate, null);
    }

    // # [사용자별] 특정 날짜 범위 데이터 일괄 삭제 (달력 범위 삭제)
    @Transactional
    public PostureDeleteResponseDto deleteLogsByDateRange(LocalDate startDate, LocalDate endDate, String userId) {
        if (startDate == null || endDate == null) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "시작 날짜와 종료 날짜는 필수입니다.");
        }
        if (startDate.isAfter(endDate)) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "시작 날짜는 종료 날짜보다 이전이어야 합니다.");
        }

        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();
        LocalDateTime start = startDate.atStartOfDay();
        LocalDateTime end = endDate.atTime(LocalTime.MAX);

        int deletedCount = postureLogRepository.deleteByUserIdAndTimestampBetweenBulk(targetUserId, start, end);

        log.info("Deleted posture logs for user {} by date range [{} ~ {}]. Count: {}", targetUserId, start, end, deletedCount);

        return PostureDeleteResponseDto.successRange(deletedCount, startDate.toString(), endDate.toString());
    }

    // # 시간 단위 문자열 변환
    private String formatSeconds(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remainingSeconds = seconds % 60;

        StringBuilder sb = new StringBuilder();
        if (hours > 0) {
            sb.append(hours).append("시간 ");
        }
        if (minutes > 0 || hours > 0) {
            sb.append(minutes).append("분 ");
        }
        sb.append(remainingSeconds).append("초");
        return sb.toString();
    }
}
