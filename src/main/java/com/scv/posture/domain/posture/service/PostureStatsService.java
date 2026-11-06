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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class PostureStatsService {

    private final PostureLogRepository postureLogRepository;
    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // # 사용자별 클라우드 동기화 쿨다운 관리 및 동시 실행(Race Condition) 방지 락
    private final Map<String, Long> lastCloudSyncTimeMap = new ConcurrentHashMap<>();
    private final Object cloudSyncLock = new Object();
    private static final long CLOUD_SYNC_COOLDOWN_MS = 10_000L;
    private static final long MIN_FORCE_SYNC_INTERVAL_MS = 3_000L;

    // # [호환용] 기간별 자세 통계 산출 (현재 활성 사용자 기준)
    @Transactional
    public PostureStatsResponseDto getPostureStats(String period) {
        return getPostureStats(period, null);
    }

    private Map<String, Long> createEmptyPartMap() {
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("turtleNeck", 0L);
        map.put("trunkFlexion", 0L);
        map.put("roundShoulder", 0L);
        map.put("leftShoulder", 0L);
        map.put("rightShoulder", 0L);
        return map;
    }

    // # [사용자별] 기간별 자세 통계 산출 (클라우드 데이터 자동 병합 및 취약 부위·진동 원인 부위 집계 지원)
    @Transactional
    public PostureStatsResponseDto getPostureStats(String period, String userId) {
        String normalizedPeriod = (period == null || period.isBlank()) ? "day" : period.trim().toLowerCase();
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();

        // 다른 기기/환경에서 적재된 Firestore 데이터를 백그라운드 비동기로 동기화 (UI 블로킹 방지 및 즉각 응답)
        syncLogsFromCloudAsync(targetUserId, false);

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
                // # 이번달 (해당 월 1일 00:00:00부터 오늘 23:59:59까지)
                startTime = LocalDate.now().withDayOfMonth(1).atStartOfDay();
                endTime = LocalDate.now().atTime(LocalTime.MAX);
                break;
            default:
                throw new CustomException(ErrorCode.INVALID_PERIOD_TYPE,
                        "통계 조회 기간은 'day', 'week', 'month' 중 하나여야 합니다. (입력값: " + period + ")");
        }

        PostureStatsProjection projection = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, startTime, endTime);
        long totalCount = (projection != null && projection.getTotalCount() != null) ? projection.getTotalCount() : 0L;

        // # 세부 취약 부위 및 시간 단위 시계열 추이 산출용 전체 로그 조회
        List<PostureLog> periodLogs = (totalCount > 0L)
                ? postureLogRepository.findLogsByUserIdAndPeriod(targetUserId, startTime, endTime)
                : Collections.emptyList();

        List<PostureStatsResponseDto.TrendPointDto> trendPoints = buildTrendPoints(normalizedPeriod, targetUserId, startTime, endTime, periodLogs);

        Map<String, Long> badPartCounts = createEmptyPartMap();
        Map<String, Long> vibrationPartCounts = createEmptyPartMap();

        // # 0건일 때 실제 로그 기준(0건)으로 반환 및 오늘자 클라우드 요약 통계도 실제 건수로 동기화
        if (totalCount == 0L) {
            PostureStatsResponseDto zeroRes = PostureStatsResponseDto.builder()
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
                    .badPartCounts(badPartCounts)
                    .vibrationPartCounts(vibrationPartCounts)
                    .morningGoodRate(0.0)
                    .afternoonGoodRate(0.0)
                    .eveningGoodRate(0.0)
                    .build();
            if ("day".equalsIgnoreCase(normalizedPeriod)) {
                firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, zeroRes);
            }
            return zeroRes;
        }

        long goodCount = projection.getGoodCount() != null ? projection.getGoodCount() : 0L;
        long badCount = projection.getBadCount() != null ? projection.getBadCount() : 0L;
        long undetectedCount = projection.getUndetectedCount() != null ? projection.getUndetectedCount() : 0L;
        long vibrationCount = projection.getVibrationCount() != null ? projection.getVibrationCount() : 0L;

        // # 세부 취약 부위(거북목·허리굽힘·라운드숄더·왼쪽어깨·오른쪽어깨) 및 진동 원인 부위, 시간대 구간 유지율 정밀 집계
        long mGood = 0, mValid = 0;
        long aGood = 0, aValid = 0;
        long eGood = 0, eValid = 0;

        for (PostureLog pl : periodLogs) {
            String st = pl.getPostureStatus() != null ? pl.getPostureStatus().toUpperCase().trim() : "";
            boolean isGood = "GOOD".equals(st);
            boolean isBad = "BAD".equals(st);
            boolean isVib = Boolean.TRUE.equals(pl.getVibrationTriggered());

            if (pl.getTimestamp() != null && (isGood || isBad)) {
                int hr = pl.getTimestamp().getHour();
                if (hr < 12) {
                    mValid++;
                    if (isGood) mGood++;
                } else if (hr < 18) {
                    aValid++;
                    if (isGood) aGood++;
                } else {
                    eValid++;
                    if (isGood) eGood++;
                }
            }

            if (isBad || isVib) {
                String rawTypes = pl.getPostureTypes();
                boolean matchedAny = false;

                if (rawTypes != null && !rawTypes.isBlank()) {
                    String[] tokens = rawTypes.split(",");
                    for (String rawTok : tokens) {
                        String tok = rawTok.trim().toUpperCase();
                        String mappedKey = null;
                        if (tok.contains("TURTLE")) {
                            mappedKey = "turtleNeck";
                        } else if (tok.contains("TRUNK") || tok.contains("FLEXION") || tok.contains("BENT_BACK")) {
                            mappedKey = "trunkFlexion";
                        } else if (tok.contains("ROUND")) {
                            mappedKey = "roundShoulder";
                        } else if (tok.contains("LEFT_SHOULDER") || tok.contains("LEFT")) {
                            mappedKey = "leftShoulder";
                        } else if (tok.contains("RIGHT_SHOULDER") || tok.contains("RIGHT")) {
                            mappedKey = "rightShoulder";
                        } else if (tok.contains("ASYMMETRY") || tok.contains("SHOULDER")) {
                            mappedKey = "leftShoulder";
                        }

                        if (mappedKey != null) {
                            matchedAny = true;
                            if (isBad) {
                                badPartCounts.put(mappedKey, badPartCounts.get(mappedKey) + 1L);
                            }
                            if (isVib) {
                                vibrationPartCounts.put(mappedKey, vibrationPartCounts.get(mappedKey) + 1L);
                            }
                        }
                    }
                }

                // 기존 누적 로그(postureTypes 컬럼 도입 이전 기록) 호환 추정
                if (!matchedAny) {
                    double sAngle = pl.getSensorAngle() != null ? Math.abs(pl.getSensorAngle()) : 0.0;
                    double vAngle = pl.getVisionAngle() != null ? Math.abs(pl.getVisionAngle()) : 0.0;
                    String fallbackKey = (sAngle >= 12.0 && sAngle >= vAngle) ? "trunkFlexion" : "turtleNeck";
                    if (isBad) {
                        badPartCounts.put(fallbackKey, badPartCounts.get(fallbackKey) + 1L);
                    }
                    if (isVib) {
                        vibrationPartCounts.put(fallbackKey, vibrationPartCounts.get(fallbackKey) + 1L);
                    }
                }
            }
        }

        double morningRate = mValid > 0 ? Math.round((mGood * 100.0 / mValid) * 10.0) / 10.0 : 0.0;
        double afternoonRate = aValid > 0 ? Math.round((aGood * 100.0 / aValid) * 10.0) / 10.0 : 0.0;
        double eveningRate = eValid > 0 ? Math.round((eGood * 100.0 / eValid) * 10.0) / 10.0 : 0.0;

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
                .badPartCounts(badPartCounts)
                .vibrationPartCounts(vibrationPartCounts)
                .morningGoodRate(morningRate)
                .afternoonGoodRate(afternoonRate)
                .eveningGoodRate(eveningRate)
                .build();

        // Firebase Cloud Firestore에 일별/실시간 요약 통계 동기화 (실제 측정 데이터가 있을 때만 반영)
        if ("day".equalsIgnoreCase(normalizedPeriod) && totalCount > 0L) {
            firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, response);
        }

        return response;
    }

    // # 비동기 클라우드 동기화 스레드 풀 (UI 응답 속도 최적화: 대시보드 조회 즉시 반환)
    private final java.util.concurrent.ExecutorService cloudSyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();

    public void syncLogsFromCloudAsync(String userId, boolean force) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return;
        }
        cloudSyncExecutor.submit(() -> {
            try {
                syncLogsFromCloud(userId, force);
            } catch (Exception e) {
                log.debug("[PostureStatsService] Cloud background sync error: {}", e.getMessage());
            }
        });
    }

    // # 다른 기기/환경에서 쌓은 Firestore 자세 로그 및 일별 통계를 로컬 DB로 동기화 (동시 호출 중복 적재 방지)
    @Transactional
    public void syncLogsFromCloud(String userId, boolean force) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return;
        }
        synchronized (cloudSyncLock) {
            String targetUserId = userId.trim();
            long nowMs = System.currentTimeMillis();
            Long lastSync = lastCloudSyncTimeMap.get(targetUserId);
            long cooldown = force ? MIN_FORCE_SYNC_INTERVAL_MS : CLOUD_SYNC_COOLDOWN_MS;
            if (lastSync != null && (nowMs - lastSync) < cooldown) {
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
                        String postureTypes = data.get("postureTypes") != null
                                ? data.get("postureTypes").toString().toUpperCase().trim()
                                : null;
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
                                .postureTypes(postureTypes)
                                .vibrationTriggered(vibTriggered)
                                .vibrationLevel(vibLevel)
                                .build());
                        existingSecondSet.add(ts);
                    } catch (Exception ignored) {
                    }
                }

                if (!toSave.isEmpty()) {
                    postureLogRepository.saveAllAndFlush(toSave);
                    log.info("[PostureStatsService] Synced {} posture logs from Firestore for user '{}'.", toSave.size(), targetUserId);
                }
            } catch (Exception e) {
                log.warn("[PostureStatsService] Cloud log sync skipped or partially failed for '{}': {}", targetUserId, e.getMessage());
            }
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

    // # 기간별(일간, 주간, 월간) 시계열 추이 데이터 생성 (DB 실제 데이터 기반 시간 단위 정밀 집계)
    private List<PostureStatsResponseDto.TrendPointDto> buildTrendPoints(String normalizedPeriod,
                                                                         String targetUserId,
                                                                         LocalDateTime startTime,
                                                                         LocalDateTime endTime,
                                                                         List<PostureLog> periodLogs) {
        List<PostureStatsResponseDto.TrendPointDto> points = new ArrayList<>();
        if (periodLogs == null) periodLogs = Collections.emptyList();

        // 1. 기간 내 로그를 시간대(시간 단위)별로 메모리 인덱싱 (성능 최적화: O(N))
        Map<String, int[]> hourlyStats = new HashMap<>(); // key: "yyyyMMdd-HH" -> [goodCount, badCount]
        for (PostureLog pl : periodLogs) {
            if (pl.getTimestamp() == null) continue;
            String st = pl.getPostureStatus() != null ? pl.getPostureStatus().toUpperCase().trim() : "";
            if (!"GOOD".equals(st) && !"BAD".equals(st)) continue;
            String key = pl.getTimestamp().format(DateTimeFormatter.ofPattern("yyyyMMdd-HH"));
            hourlyStats.computeIfAbsent(key, k -> new int[2]);
            if ("GOOD".equals(st)) hourlyStats.get(key)[0]++;
            else hourlyStats.get(key)[1]++;
        }

        if ("day".equalsIgnoreCase(normalizedPeriod)) {
            // 오늘 00시부터 23시까지 24시간 전체 (00시 ~ 23시)
            LocalDate today = LocalDate.now();

            for (int h = 0; h < 24; h++) {
                String label = String.format("%02d시", h);
                String detailTime = String.format("%d월 %d일 %02d시", today.getMonthValue(), today.getDayOfMonth(), h);
                String key = String.format("%s-%02d", today.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
                int[] stats = hourlyStats.get(key);

                if (stats != null && (stats[0] + stats[1]) > 0) {
                    long good = stats[0];
                    long bad = stats[1];
                    long valid = good + bad;
                    double goodRate = Math.round((good * 100.0 / valid) * 10.0) / 10.0;
                    double badRate = Math.round((bad * 100.0 / valid) * 10.0) / 10.0;
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(goodRate)
                            .badRate(badRate)
                            .badCount(bad)
                            .detailTime(detailTime)
                            .isMajorPoint(true)
                            .build());
                } else {
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(null)
                            .badRate(null)
                            .badCount(null)
                            .detailTime(detailTime)
                            .isMajorPoint(false)
                            .build());
                }
            }

        } else if ("week".equalsIgnoreCase(normalizedPeriod)) {
            // 최근 7일 (오늘 포함 7일 전부터 오늘까지 순서대로)
            LocalDate today = LocalDate.now();

            for (int i = 6; i >= 0; i--) {
                LocalDate targetDate = today.minusDays(i);
                String dayDisplayName = targetDate.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.KOREAN);
                String dayShortName = targetDate.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.KOREAN);

                // 해당 일자에 데이터가 존재하는 시간대 중 최대 측정 건수 시간 찾기 (대표 포인트용)
                int maxCountHour = -1;
                long maxValid = 0;
                for (int h = 0; h < 24; h++) {
                    String key = String.format("%s-%02d", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
                    int[] stats = hourlyStats.get(key);
                    if (stats != null && (stats[0] + stats[1]) > maxValid) {
                        maxValid = stats[0] + stats[1];
                        maxCountHour = h;
                    }
                }
                int repHour = (maxCountHour >= 0) ? maxCountHour : 12;

                // 24시간 시간 단위 포인트 생성
                for (int h = 0; h < 24; h++) {
                    // X축 라벨은 각 요일의 정오(12시)에만 표시하여 7개 요일이 깔끔하게 표시되도록 함
                    String label = (h == 12) ? dayDisplayName : "";
                    String detailTime = String.format("%d월 %d일 (%s) %02d시",
                            targetDate.getMonthValue(), targetDate.getDayOfMonth(), dayShortName, h);
                    String key = String.format("%s-%02d", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
                    int[] stats = hourlyStats.get(key);
                    boolean isRep = (h == repHour && maxValid > 0);

                    if (stats != null && (stats[0] + stats[1]) > 0) {
                        long good = stats[0];
                        long bad = stats[1];
                        long valid = good + bad;
                        double goodRate = Math.round((good * 100.0 / valid) * 10.0) / 10.0;
                        double badRate = Math.round((bad * 100.0 / valid) * 10.0) / 10.0;
                        points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                .label(label)
                                .goodRate(goodRate)
                                .badRate(badRate)
                                .badCount(bad)
                                .detailTime(detailTime)
                                .isMajorPoint(isRep)
                                .build());
                    } else {
                        points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                .label(label)
                                .goodRate(null)
                                .badRate(null)
                                .badCount(null)
                                .detailTime(detailTime)
                                .isMajorPoint(false)
                                .build());
                    }
                }
            }

        } else if ("month".equalsIgnoreCase(normalizedPeriod)) {
            // 이번달 4개 주차별 분할 & 시간 단위 반영
            LocalDate today = LocalDate.now();
            int lengthOfMonth = today.lengthOfMonth();
            int[][] weekDayRanges = {
                    {1, 7},
                    {8, 14},
                    {15, 21},
                    {22, lengthOfMonth}
            };

            for (int w = 0; w < 4; w++) {
                String weekLabel = (w + 1) + "주차";
                int startDay = weekDayRanges[w][0];
                int endDay = weekDayRanges[w][1];
                int midDay = (startDay + endDay) / 2;

                // 주차 내 최대 측정 시간 찾기 (주차 대표 포인트)
                String maxHourKey = null;
                long maxValid = 0;
                for (int d = startDay; d <= endDay; d++) {
                    for (int h = 0; h < 24; h++) {
                        String key = String.format("%04d%02d%02d-%02d", today.getYear(), today.getMonthValue(), d, h);
                        int[] stats = hourlyStats.get(key);
                        if (stats != null && (stats[0] + stats[1]) > maxValid) {
                            maxValid = stats[0] + stats[1];
                            maxHourKey = key;
                        }
                    }
                }

                for (int d = startDay; d <= endDay; d++) {
                    for (int h = 0; h < 24; h++) {
                        String label = (d == midDay && h == 12) ? weekLabel : "";
                        String detailTime = String.format("%d월 %d일 %02d시 (%s)",
                                today.getMonthValue(), d, h, weekLabel);
                        String key = String.format("%04d%02d%02d-%02d", today.getYear(), today.getMonthValue(), d, h);
                        int[] stats = hourlyStats.get(key);
                        boolean isRep = (key.equals(maxHourKey) && maxValid > 0);

                        if (stats != null && (stats[0] + stats[1]) > 0) {
                            long good = stats[0];
                            long bad = stats[1];
                            long valid = good + bad;
                            double goodRate = Math.round((good * 100.0 / valid) * 10.0) / 10.0;
                            double badRate = Math.round((bad * 100.0 / valid) * 10.0) / 10.0;
                            points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                    .label(label)
                                    .goodRate(goodRate)
                                    .badRate(badRate)
                                    .badCount(bad)
                                    .detailTime(detailTime)
                                    .isMajorPoint(isRep)
                                    .build());
                        } else {
                            points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                    .label(label)
                                    .goodRate(null)
                                    .badRate(null)
                                    .badCount(null)
                                    .detailTime(detailTime)
                                    .isMajorPoint(false)
                                    .build());
                        }
                    }
                }
            }
        }

        // 측정하지 않은 빈 시간대는 실측값 사이를 자연스럽게 이어주도록 선형 보간 (SRS 추세선 연결)
        interpolateMissingPoints(points);

        return points;
    }

    // # 측정하지 않은 시간대 구간을 앞뒤 실측값이 모두 존재할 때만 자연스럽게 선으로 보간
    private void interpolateMissingPoints(List<PostureStatsResponseDto.TrendPointDto> points) {
        if (points == null || points.isEmpty()) return;

        // 1. 실측값이 존재하는 인덱스 수집
        List<Integer> validIndices = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            if (points.get(i).getGoodRate() != null) {
                validIndices.add(i);
            }
        }

        // 앞뒤 실측값이 모두 존재할 때(2개 이상)만 그 사이를 보간
        if (validIndices.size() < 2) return;

        // 2. 실측값 사이(앞뒤 실측값이 모두 존재) 구간만 선형 보간 (Linear Interpolation)
        for (int v = 0; v < validIndices.size() - 1; v++) {
            int startIdx = validIndices.get(v);
            int endIdx = validIndices.get(v + 1);
            double startGood = points.get(startIdx).getGoodRate();
            double endGood = points.get(endIdx).getGoodRate();
            double startBad = points.get(startIdx).getBadRate();
            double endBad = points.get(endIdx).getBadRate();
            int span = endIdx - startIdx;

            for (int i = startIdx + 1; i < endIdx; i++) {
                double ratio = (double) (i - startIdx) / span;
                double interpGood = Math.round((startGood + ratio * (endGood - startGood)) * 10.0) / 10.0;
                double interpBad = Math.round((startBad + ratio * (endBad - startBad)) * 10.0) / 10.0;
                PostureStatsResponseDto.TrendPointDto p = points.get(i);
                points.set(i, PostureStatsResponseDto.TrendPointDto.builder()
                        .label(p.getLabel())
                        .goodRate(interpGood)
                        .badRate(interpBad)
                        .badCount(0L)
                        .detailTime(p.getDetailTime())
                        .isMajorPoint(p.getIsMajorPoint())
                        .build());
            }
        }
    }
}
