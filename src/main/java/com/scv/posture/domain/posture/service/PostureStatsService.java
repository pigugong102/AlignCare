package com.scv.posture.domain.posture.service;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.entity.PostureLog;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class PostureStatsService {

    private final PostureLogRepository postureLogRepository;
    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // # 사용자별 클라우드 동기화 쿨다운 관리 (과도한 Firestore 읽기 방지, 기본 10초 주기)
    private final Map<String, Long> lastCloudSyncTimeMap = new ConcurrentHashMap<>();
    private static final long CLOUD_SYNC_COOLDOWN_MS = 10_000L;

    // # [호환용] 기간별 자세 통계 산출 (현재 활성 사용자 기준)
    @Transactional
    public PostureStatsResponseDto getPostureStats(String period) {
        return getPostureStats(period, null);
    }

    // # [사용자별] 기간별 자세 통계 산출 (클라우드 데이터 자동 병합 지원)
    @Transactional
    public PostureStatsResponseDto getPostureStats(String period, String userId) {
        String normalizedPeriod = (period == null || period.isBlank()) ? "day" : period.trim().toLowerCase();
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();

        // 다른 기기/환경에서 적재된 Firestore 데이터를 로컬 DB로 동기화
        syncLogsFromCloud(targetUserId, false);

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
                // # 최근 7일 (오늘 포함 최근 7일 전체)
                startTime = LocalDate.now().minusDays(6).atStartOfDay();
                endTime = LocalDate.now().atTime(LocalTime.MAX);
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

        List<PostureStatsResponseDto.TrendPointDto> trendPoints = buildTrendPoints(normalizedPeriod, targetUserId);

        // # 0건 예외 방어 (로컬이 0건일 때 클라우드 dashboard_stats를 0으로 덮어쓰지 않도록 보호)
        if (totalCount == 0L) {
            return PostureStatsResponseDto.builder()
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
                    .trendPoints(trendPoints)
                    .build();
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
                .trendPoints(trendPoints)
                .build();

        // Firebase Cloud Firestore에 일별/실시간 요약 통계 동기화 (실제 측정 데이터가 있을 때만 반영)
        if ("day".equalsIgnoreCase(normalizedPeriod) && totalCount > 0L) {
            firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, response);
        }

        return response;
    }

    // # 다른 기기/환경에서 쌓은 Firestore 자세 로그 및 일별 통계를 로컬 DB로 동기화
    @Transactional
    public void syncLogsFromCloud(String userId, boolean force) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return;
        }
        String targetUserId = userId.trim();
        long nowMs = System.currentTimeMillis();
        Long lastSync = lastCloudSyncTimeMap.get(targetUserId);
        if (!force && lastSync != null && (nowMs - lastSync) < CLOUD_SYNC_COOLDOWN_MS) {
            return;
        }
        lastCloudSyncTimeMap.put(targetUserId, nowMs);

        try {
            LocalDateTime rangeStart = LocalDateTime.now().minusDays(35);
            LocalDateTime rangeEnd = LocalDateTime.now().plusDays(1);

            List<LocalDateTime> existingTimestamps = postureLogRepository.findTimestampsByUserIdAndPeriod(
                    targetUserId, rangeStart, rangeEnd);
            Set<LocalDateTime> existingSecondSet = new HashSet<>();
            for (LocalDateTime ts : existingTimestamps) {
                if (ts != null) {
                    existingSecondSet.add(ts.withNano(0));
                }
            }

            // 1. Firestore posture_logs 컬렉션에서 개별 로그 병합
            List<Map<String, Object>> cloudLogs = firebaseFirestoreService.fetchPostureLogsByUserId(targetUserId);
            List<PostureLog> toSave = new ArrayList<>();

            for (Map<String, Object> data : cloudLogs) {
                try {
                    Object tsObj = data.get("timestamp");
                    if (tsObj == null) continue;
                    LocalDateTime ts = LocalDateTime.parse(tsObj.toString()).withNano(0);
                    if (ts.isBefore(rangeStart) || existingSecondSet.contains(ts)) {
                        continue;
                    }

                    String status = data.get("postureStatus") != null
                            ? data.get("postureStatus").toString().toUpperCase().trim()
                            : "GOOD";
                    Double visionAngle = toDouble(data.get("visionAngle"));
                    Double sensorAngle = toDouble(data.get("sensorAngle"));
                    Boolean vibTriggered = data.get("vibrationTriggered") instanceof Boolean
                            ? (Boolean) data.get("vibrationTriggered")
                            : Boolean.parseBoolean(String.valueOf(data.getOrDefault("vibrationTriggered", "false")));
                    Integer vibLevel = toInt(data.get("vibrationLevel"), 0);

                    toSave.add(PostureLog.builder()
                            .userId(targetUserId)
                            .timestamp(ts)
                            .visionAngle(visionAngle)
                            .sensorAngle(sensorAngle)
                            .postureStatus(status)
                            .vibrationTriggered(vibTriggered)
                            .vibrationLevel(vibLevel)
                            .build());
                    existingSecondSet.add(ts);
                } catch (Exception ignored) {
                }
            }

            if (!toSave.isEmpty()) {
                postureLogRepository.saveAll(toSave);
                log.info("[PostureStatsService] Synced {} posture logs from Firestore for user '{}'.", toSave.size(), targetUserId);
            }

            // 2. 오늘자 dashboard_stats 요약 데이터와 비교하여 누락된 건수가 있으면 보정 (구버전 로그 덮어쓰기 대비)
            LocalDate today = LocalDate.now();
            Optional<Map<String, Object>> todayStatsOpt = firebaseFirestoreService.findDashboardStats(targetUserId, today.toString());
            if (todayStatsOpt.isPresent()) {
                Map<String, Object> statsMap = todayStatsOpt.get();
                long cloudGood = toLong(statsMap.get("goodCount"), 0L);
                long cloudBad = toLong(statsMap.get("badCount"), 0L);
                long cloudUndetected = toLong(statsMap.get("undetectedCount"), 0L);
                long cloudTotal = cloudGood + cloudBad + cloudUndetected;

                if (cloudTotal > 0L) {
                    LocalDateTime todayStart = today.atStartOfDay();
                    LocalDateTime todayEnd = today.atTime(LocalTime.MAX);
                    PostureStatsProjection localToday = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, todayStart, todayEnd);
                    long localGood = (localToday != null && localToday.getGoodCount() != null) ? localToday.getGoodCount() : 0L;
                    long localBad = (localToday != null && localToday.getBadCount() != null) ? localToday.getBadCount() : 0L;
                    long localUndetected = (localToday != null && localToday.getUndetectedCount() != null) ? localToday.getUndetectedCount() : 0L;
                    long localVib = (localToday != null && localToday.getVibrationCount() != null) ? localToday.getVibrationCount() : 0L;

                    long diffGood = Math.max(0L, cloudGood - localGood);
                    long diffBad = Math.max(0L, cloudBad - localBad);
                    long diffUndetected = Math.max(0L, cloudUndetected - localUndetected);
                    long diffVib = Math.max(0L, toLong(statsMap.get("vibrationCount"), 0L) - localVib);

                    long totalDiff = diffGood + diffBad + diffUndetected;
                    if (totalDiff > 0L && totalDiff <= 86400L) {
                        Double avgVision = toDouble(statsMap.get("avgVisionAngle"));
                        Double avgSensor = toDouble(statsMap.get("avgSensorAngle"));
                        List<PostureLog> backfillLogs = new ArrayList<>((int) totalDiff);
                        LocalDateTime cursor = LocalDateTime.now().withNano(0).minusSeconds(1);
                        LocalDateTime minToday = todayStart.plusSeconds(1);

                        for (long i = 0; i < totalDiff; i++) {
                            while (existingSecondSet.contains(cursor) && cursor.isAfter(minToday)) {
                                cursor = cursor.minusSeconds(1);
                            }
                            existingSecondSet.add(cursor);

                            String st;
                            if (diffGood > 0) {
                                st = "GOOD";
                                diffGood--;
                            } else if (diffBad > 0) {
                                st = "BAD";
                                diffBad--;
                            } else {
                                st = "UNDETECTED";
                                diffUndetected--;
                            }

                            boolean vib = false;
                            if (diffVib > 0) {
                                vib = true;
                                diffVib--;
                            }

                            backfillLogs.add(PostureLog.builder()
                                    .userId(targetUserId)
                                    .timestamp(cursor)
                                    .visionAngle(avgVision != null ? avgVision : 0.0)
                                    .sensorAngle(avgSensor != null ? avgSensor : 0.0)
                                    .postureStatus(st)
                                    .vibrationTriggered(vib)
                                    .vibrationLevel(vib ? 1 : 0)
                                    .build());

                            if (cursor.isAfter(minToday)) {
                                cursor = cursor.minusSeconds(1);
                            }
                        }

                        postureLogRepository.saveAll(backfillLogs);
                        log.info("[PostureStatsService] Backfilled {} summary logs from Firestore dashboard_stats for user '{}'.",
                                backfillLogs.size(), targetUserId);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[PostureStatsService] Cloud log sync skipped or partially failed for '{}': {}", targetUserId, e.getMessage());
        }
    }

    private Double toDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number) return ((Number) val).doubleValue();
        try {
            return Double.parseDouble(val.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private Integer toInt(Object val, int defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).intValue();
        try {
            return Integer.parseInt(val.toString());
        } catch (Exception e) {
            return defaultVal;
        }
    }

    private long toLong(Object val, long defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).longValue();
        try {
            return Long.parseLong(val.toString());
        } catch (Exception e) {
            return defaultVal;
        }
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

        // # 클라우드 Firestore에서도 해당 기간 로그 삭제 및 오늘 통계 갱신
        firebaseFirestoreService.deletePostureLogsByRange(targetUserId, thresholdTime, now);
        syncTodayStatsAfterDelete(targetUserId);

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

        // # 클라우드 Firestore에서도 해당 기간 로그 삭제 및 오늘 통계 갱신
        firebaseFirestoreService.deletePostureLogsByRange(targetUserId, start, end);
        syncTodayStatsAfterDelete(targetUserId);

        log.info("Deleted posture logs for user {} by date range [{} ~ {}]. Count: {}", targetUserId, start, end, deletedCount);

        return PostureDeleteResponseDto.successRange(deletedCount, startDate.toString(), endDate.toString());
    }

    // # 데이터 삭제 직후 오늘자 클라우드 대시보드 요약 통계를 실제 남은 건수로 동기화
    private void syncTodayStatsAfterDelete(String targetUserId) {
        if (!firebaseFirestoreService.isFirebaseEnabled()) return;
        LocalDateTime startTime = LocalDate.now().atStartOfDay();
        LocalDateTime endTime = LocalDate.now().atTime(LocalTime.MAX);
        PostureStatsProjection projection = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, startTime, endTime);
        long totalCount = (projection != null && projection.getTotalCount() != null) ? projection.getTotalCount() : 0L;
        long goodCount = (projection != null && projection.getGoodCount() != null) ? projection.getGoodCount() : 0L;
        long badCount = (projection != null && projection.getBadCount() != null) ? projection.getBadCount() : 0L;
        long undetectedCount = (projection != null && projection.getUndetectedCount() != null) ? projection.getUndetectedCount() : 0L;
        long vibrationCount = (projection != null && projection.getVibrationCount() != null) ? projection.getVibrationCount() : 0L;
        double goodRate = totalCount > 0 ? Math.round((goodCount * 100.0 / totalCount) * 10.0) / 10.0 : 0.0;
        double avgVision = (projection != null && projection.getAvgVisionAngle() != null) ? Math.round(projection.getAvgVisionAngle() * 10.0) / 10.0 : 0.0;
        double avgSensor = (projection != null && projection.getAvgSensorAngle() != null) ? Math.round(projection.getAvgSensorAngle() * 10.0) / 10.0 : 0.0;

        PostureStatsResponseDto updatedDto = PostureStatsResponseDto.builder()
                .period("day")
                .startTime(startTime)
                .endTime(endTime)
                .totalCount(totalCount)
                .totalMeasurementSeconds(totalCount)
                .formattedMeasurementTime(formatSeconds(totalCount))
                .goodPostureRate(goodRate)
                .totalVibrationCount(vibrationCount)
                .avgVisionAngle(avgVision)
                .avgSensorAngle(avgSensor)
                .goodCount(goodCount)
                .badCount(badCount)
                .undetectedCount(undetectedCount)
                .build();
        firebaseFirestoreService.syncDashboardStats(targetUserId, "day", updatedDto);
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


    // # 기간별(일간, 주간, 월간) 시계열 추이 데이터 생성 (DB 실제 데이터 기반 정밀 집계)
    private List<PostureStatsResponseDto.TrendPointDto> buildTrendPoints(String normalizedPeriod, String targetUserId) {
        List<PostureStatsResponseDto.TrendPointDto> points = new ArrayList<>();

        if ("day".equalsIgnoreCase(normalizedPeriod)) {
            LocalDate today = LocalDate.now();

            // 09시부터 18시까지 각 시간대별 집계 (실제 측정 데이터가 존재하는 시간은 표시하고 없는 시간은 null 처리)
            for (int h = 9; h <= 18; h++) {
                String label = String.format("%02d시", h);
                LocalDateTime hStart = today.atTime(h, 0, 0);
                LocalDateTime hEnd = today.atTime(h, 59, 59);
                PostureStatsProjection proj = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, hStart, hEnd);

                long tot = (proj != null && proj.getTotalCount() != null) ? proj.getTotalCount() : 0L;
                if (tot > 0) {
                    long good = proj.getGoodCount() != null ? proj.getGoodCount() : 0L;
                    long bad = proj.getBadCount() != null ? proj.getBadCount() : 0L;
                    long valid = good + bad;
                    double goodRate = valid > 0 ? Math.round((good * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    double badRate = valid > 0 ? Math.round((bad * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(goodRate)
                            .badRate(badRate)
                            .badCount(bad)
                            .build());
                } else {
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(null)
                            .badRate(null)
                            .badCount(null)
                            .build());
                }
            }

        } else if ("week".equalsIgnoreCase(normalizedPeriod)) {
            // 최근 7일 (오늘 포함 7일 전부터 오늘까지 순서대로)
            LocalDate today = LocalDate.now();
            for (int i = 6; i >= 0; i--) {
                LocalDate targetDate = today.minusDays(i);
                String label = targetDate.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.KOREAN);
                LocalDateTime dStart = targetDate.atStartOfDay();
                LocalDateTime dEnd = targetDate.atTime(LocalTime.MAX);
                PostureStatsProjection proj = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, dStart, dEnd);

                long tot = (proj != null && proj.getTotalCount() != null) ? proj.getTotalCount() : 0L;
                if (tot > 0) {
                    long good = proj.getGoodCount() != null ? proj.getGoodCount() : 0L;
                    long bad = proj.getBadCount() != null ? proj.getBadCount() : 0L;
                    long valid = good + bad;
                    double goodRate = valid > 0 ? Math.round((good * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    double badRate = valid > 0 ? Math.round((bad * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(goodRate)
                            .badRate(badRate)
                            .badCount(bad)
                            .build());
                } else {
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(null)
                            .badRate(null)
                            .badCount(null)
                            .build());
                }
            }

        } else if ("month".equalsIgnoreCase(normalizedPeriod)) {
            // 최근 30일을 4개 주차로 분할 (1주차, 2주차, 3주차, 4주차)
            LocalDate today = LocalDate.now();
            int[][] weekRanges = {
                    {28, 22},
                    {21, 15},
                    {14, 8},
                    {7, 0}
            };

            for (int w = 0; w < 4; w++) {
                String label = (w + 1) + "주차";
                LocalDateTime wStart = today.minusDays(weekRanges[w][0]).atStartOfDay();
                LocalDateTime wEnd = today.minusDays(weekRanges[w][1]).atTime(LocalTime.MAX);
                PostureStatsProjection proj = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, wStart, wEnd);

                long tot = (proj != null && proj.getTotalCount() != null) ? proj.getTotalCount() : 0L;
                if (tot > 0) {
                    long good = proj.getGoodCount() != null ? proj.getGoodCount() : 0L;
                    long bad = proj.getBadCount() != null ? proj.getBadCount() : 0L;
                    long valid = good + bad;
                    double goodRate = valid > 0 ? Math.round((good * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    double badRate = valid > 0 ? Math.round((bad * 100.0 / valid) * 10.0) / 10.0 : 0.0;
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(goodRate)
                            .badRate(badRate)
                            .badCount(bad)
                            .build());
                } else {
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(null)
                            .badRate(null)
                            .badCount(null)
                            .build());
                }
            }
        }

        return points;
    }
}
