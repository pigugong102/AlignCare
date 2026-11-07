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
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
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

    // # 사용자별 클라우드 동기화 쿨다운 관리 및 동시 실행(Race Condition) 방지 락
    private final Map<String, Long> lastCloudSyncTimeMap = new ConcurrentHashMap<>();
    private final Map<String, Long> lastDashboardStatsSyncMap = new ConcurrentHashMap<>();
    private final Map<String, CachedStats> remoteStatsCache = new ConcurrentHashMap<>();
    private final Object cloudSyncLock = new Object();
    private static final long CLOUD_SYNC_COOLDOWN_MS = 600_000L; // 10분 쿨다운 (빈번한 쿼터 소진 방지)
    private static final long MIN_FORCE_SYNC_INTERVAL_MS = 30_000L;

    private static class CachedStats {
        final PostureStatsResponseDto dto;
        final long cachedAt;
        CachedStats(PostureStatsResponseDto dto, long cachedAt) {
            this.dto = dto;
            this.cachedAt = cachedAt;
        }
    }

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

        // UI 3초 폴링마다 불필요하게 클라우드 읽기를 수행하여 5만 건 일일 쿼터가 즉시 소진되는 현상을 방지하기 위해
        // 대시보드 통계 단순 조회 시에는 백그라운드 동기화를 생략하고 로컬 DB 기반으로 즉각 응답합니다.
        // syncLogsFromCloudAsync(targetUserId, false);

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

        // 클라우드(Firestore dashboard_stats) 통계 복원 및 다중 기기 데이터 비교
        if (firebaseFirestoreService.isFirebaseEnabled()) {
            String cacheKey = targetUserId + "_" + normalizedPeriod;
            long nowMs = System.currentTimeMillis();
            CachedStats cached = remoteStatsCache.get(cacheKey);
            if (cached != null && (nowMs - cached.cachedAt) < 30_000L && cached.dto != null) {
                // 캐시된 클라우드 데이터의 totalCount가 로컬 DB보다 크면 캐시된 클라우드 데이터 우선 채택
                if (cached.dto.getTotalCount() != null && cached.dto.getTotalCount() > totalCount) {
                    return cached.dto;
                }
            } else {
                try {
                    if ("day".equalsIgnoreCase(normalizedPeriod)) {
                        String todayStr = LocalDate.now().toString();
                        Optional<Map<String, Object>> cloudStatsOpt = firebaseFirestoreService.findDashboardStats(targetUserId, todayStr);
                        if (cloudStatsOpt.isPresent()) {
                            PostureStatsResponseDto restored = parseDashboardStatsFromCloud(cloudStatsOpt.get(), normalizedPeriod, startTime, endTime);
                            if (restored != null && restored.getTotalCount() != null) {
                                remoteStatsCache.put(cacheKey, new CachedStats(restored, nowMs));
                                if (restored.getTotalCount() > totalCount) {
                                    log.info("[PostureStatsService] Adopting Cloud dashboard_stats for '{}' (Cloud: {} > Local: {})",
                                            targetUserId, restored.getTotalCount(), totalCount);
                                    return restored;
                                }
                            }
                        }
                    } else if ("week".equalsIgnoreCase(normalizedPeriod)) {
                        LocalDate sDate = LocalDate.now().minusDays(6);
                        LocalDate eDate = LocalDate.now();
                        List<Map<String, Object>> dailyList = firebaseFirestoreService.fetchDashboardStatsRange(targetUserId, sDate, eDate);
                        PostureStatsResponseDto restored = aggregateDashboardStatsFromCloud(dailyList, normalizedPeriod, startTime, endTime);
                        if (restored != null && restored.getTotalCount() != null) {
                            remoteStatsCache.put(cacheKey, new CachedStats(restored, nowMs));
                            if (restored.getTotalCount() > totalCount) {
                                log.info("[PostureStatsService] Adopting Cloud week stats for '{}' (Cloud: {} > Local: {})",
                                        targetUserId, restored.getTotalCount(), totalCount);
                                return restored;
                            }
                        }
                    } else if ("month".equalsIgnoreCase(normalizedPeriod)) {
                        LocalDate sDate = LocalDate.now().withDayOfMonth(1);
                        LocalDate eDate = LocalDate.now();
                        List<Map<String, Object>> dailyList = firebaseFirestoreService.fetchDashboardStatsRange(targetUserId, sDate, eDate);
                        PostureStatsResponseDto restored = aggregateDashboardStatsFromCloud(dailyList, normalizedPeriod, startTime, endTime);
                        if (restored != null && restored.getTotalCount() != null) {
                            remoteStatsCache.put(cacheKey, new CachedStats(restored, nowMs));
                            if (restored.getTotalCount() > totalCount) {
                                log.info("[PostureStatsService] Adopting Cloud month stats for '{}' (Cloud: {} > Local: {})",
                                        targetUserId, restored.getTotalCount(), totalCount);
                                return restored;
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("[PostureStatsService] Cloud stats lookup skipped: {}", e.getMessage());
                }
            }
        }

        // 로컬 DB에도 데이터가 없고 클라우드에도 데이터가 없는 경우 0건 DTO 즉시 반환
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
                    .trendPoints(Collections.emptyList())
                    .badPartCounts(createEmptyPartMap())
                    .vibrationPartCounts(createEmptyPartMap())
                    .morningGoodRate(0.0)
                    .afternoonGoodRate(0.0)
                    .eveningGoodRate(0.0)
                    .build();
        }

        // # 세부 취약 부위 및 시간 단위 시계열 추이 산출용 전체 로그 조회
        List<PostureLog> periodLogs = postureLogRepository.findLogsByUserIdAndPeriod(targetUserId, startTime, endTime);

        List<PostureStatsResponseDto.TrendPointDto> trendPoints = buildTrendPoints(normalizedPeriod, targetUserId, startTime, endTime, periodLogs);

        Map<String, Long> badPartCounts = createEmptyPartMap();
        Map<String, Long> vibrationPartCounts = createEmptyPartMap();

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

        // # 바른 자세 유지율 계산 (미감지 시간 제외, 실제 감지/측정 시간 기준)
        long validTotal = goodCount + badCount;
        double goodRate = validTotal > 0 ? Math.round((goodCount * 100.0 / validTotal) * 10.0) / 10.0 : 0.0;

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

        // Firebase Cloud Firestore에 일별 요약 통계 동기화 (최소 3분 쿨다운을 두어 쓰기 한도 20,000회 보호)
        if ("day".equalsIgnoreCase(normalizedPeriod) && totalCount > 0L) {
            long nowMs = System.currentTimeMillis();
            remoteStatsCache.put(targetUserId + "_day", new CachedStats(response, nowMs));
            Long lastStatsSync = lastDashboardStatsSyncMap.get(targetUserId);
            if (lastStatsSync == null || (nowMs - lastStatsSync) >= 180_000L) {
                lastDashboardStatsSyncMap.put(targetUserId, nowMs);
                firebaseFirestoreService.syncDashboardStats(targetUserId, normalizedPeriod, response);
            }
        } else if (totalCount > 0L) {
            remoteStatsCache.put(targetUserId + "_" + normalizedPeriod, new CachedStats(response, System.currentTimeMillis()));
        }

        return response;
    }

    // # 로그아웃 또는 종료 시 특정 사용자의 오늘자 최신 통계 리포트를 Firestore에 즉시 동기화 (하루치 단일 문서 전송)
    @Transactional
    public void forceSyncDashboardStats(String userId) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) return;
        try {
            LocalDate today = LocalDate.now();
            PostureStatsResponseDto stats = getPostureStats("day", userId);
            if (stats != null && stats.getTotalCount() != null && stats.getTotalCount() > 0L) {
                lastDashboardStatsSyncMap.put(userId.trim(), System.currentTimeMillis());
                java.util.concurrent.Future<?> future = firebaseFirestoreService.syncDashboardStats(userId.trim(), today.toString(), "day", stats);
                if (future != null) {
                    try {
                        future.get(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
                log.info("[PostureStatsService] Force-synced today's dashboard stats for '{}' on logout/shutdown.", userId);
            }
        } catch (Exception e) {
            log.warn("[PostureStatsService] Failed to force-sync stats for '{}': {}", userId, e.getMessage());
        }
    }

    @PostConstruct
    public void initShutdownHook() {
        com.scv.posture.global.config.AppSystemTray.setShutdownSyncCallback(() -> {
            try {
                String activeUser = authService.getActiveUserId();
                if (activeUser != null && !activeUser.isBlank()) {
                    log.info("[PostureStatsService] Shutdown sync callback running for '{}'...", activeUser);
                    forceSyncDashboardStats(activeUser);
                }
            } catch (Exception e) {
                log.warn("[PostureStatsService] Shutdown sync callback error: {}", e.getMessage());
            }
        });
    }

    @PreDestroy
    public void onShutdown() {
        try {
            String currentUserId = authService.getActiveUserId();
            if (currentUserId != null && !currentUserId.isBlank()) {
                forceSyncDashboardStats(currentUserId);
            }
        } catch (Exception e) {
            log.debug("[PostureStatsService] Shutdown sync skipped: {}", e.getMessage());
        }
    }

    public void clearStatsCache(String userId) {
        if (userId != null) {
            String uid = userId.trim();
            remoteStatsCache.remove(uid + "_day");
            remoteStatsCache.remove(uid + "_week");
            remoteStatsCache.remove(uid + "_month");
        }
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
        // [비용 및 한도 보호] 초저비용 단일 통계 리포트 연동 방식으로 전환됨에 따라
        // 5만 건 일일 한도를 순식간에 소진시키는 원시 낱개 로그(posture_logs) 전체 스캔은 영구 차단합니다.
        // 다른 기기의 대시보드 통계는 getPostureStats() 시 dashboard_stats 단일 문서(1회 읽기)로 안전하게 복원됩니다.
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
        clearStatsCache(targetUserId);
        if (!firebaseFirestoreService.isFirebaseEnabled()) return;
        LocalDateTime startTime = LocalDate.now().atStartOfDay();
        LocalDateTime endTime = LocalDate.now().atTime(LocalTime.MAX);
        PostureStatsProjection projection = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, startTime, endTime);
        long totalCount = (projection != null && projection.getTotalCount() != null) ? projection.getTotalCount() : 0L;
        long goodCount = (projection != null && projection.getGoodCount() != null) ? projection.getGoodCount() : 0L;
        long badCount = (projection != null && projection.getBadCount() != null) ? projection.getBadCount() : 0L;
        long undetectedCount = (projection != null && projection.getUndetectedCount() != null) ? projection.getUndetectedCount() : 0L;
        long vibrationCount = (projection != null && projection.getVibrationCount() != null) ? projection.getVibrationCount() : 0L;
        long validTotal = goodCount + badCount;
        double goodRate = validTotal > 0 ? Math.round((goodCount * 100.0 / validTotal) * 10.0) / 10.0 : 0.0;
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
        firebaseFirestoreService.syncDashboardStats(targetUserId, LocalDate.now().toString(), "day", updatedDto, true);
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
                            .goodCount(good)
                            .badCount(bad)
                            .detailTime(detailTime)
                            .isMajorPoint(true) // 오늘 실측치가 있는 시간대 점 활성화
                            .build());
                } else {
                    points.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(null)
                            .badRate(null)
                            .goodCount(null)
                            .badCount(null)
                            .detailTime(detailTime)
                            .isMajorPoint(false)
                            .build());
                }
            }

        } else if ("week".equalsIgnoreCase(normalizedPeriod)) {
            // 최근 7일 (오늘 포함 7일 전부터 오늘까지 순서대로, 순수 실측치 매핑 및 일평균 포인트 산출)
            LocalDate today = LocalDate.now();

            for (int i = 6; i >= 0; i--) {
                LocalDate targetDate = today.minusDays(i);
                String dayDisplayName = targetDate.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.KOREAN);
                String dayShortName = targetDate.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.KOREAN);

                // 해당 일자 하루 전체의 통계 집계 (일평균 파란색 선용)
                long dayGoodTotal = 0;
                long dayBadTotal = 0;
                for (int h = 0; h < 24; h++) {
                    String key = String.format("%s-%02d", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
                    int[] stats = hourlyStats.get(key);
                    if (stats != null) {
                        dayGoodTotal += stats[0];
                        dayBadTotal += stats[1];
                    }
                }
                long dayValidTotal = dayGoodTotal + dayBadTotal;
                Double dayAvgGoodRate = dayValidTotal > 0
                        ? Math.round((dayGoodTotal * 100.0 / dayValidTotal) * 10.0) / 10.0
                        : null;

                // 24시간 시간 단위 포인트 생성
                for (int h = 0; h < 24; h++) {
                    String label = (h == 12) ? dayDisplayName : "";
                    String detailTime = String.format("%d월 %d일 (%s) %02d시",
                            targetDate.getMonthValue(), targetDate.getDayOfMonth(), dayShortName, h);
                    String key = String.format("%s-%02d", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
                    int[] stats = hourlyStats.get(key);

                    // h == 12 (정오)에만 해당 날짜의 일평균 바른 자세율(dailyAvgRate)을 부여 (미측정일은 null)
                    Double dailyAvg = (h == 12) ? dayAvgGoodRate : null;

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
                                .isMajorPoint(false)
                                .dailyAvgRate(dailyAvg)
                                .build());
                    } else {
                        points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                .label(label)
                                .goodRate(null)
                                .badRate(null)
                                .badCount(null)
                                .detailTime(detailTime)
                                .isMajorPoint(false)
                                .dailyAvgRate(dailyAvg)
                                .build());
                    }
                }
            }

        } else if ("month".equalsIgnoreCase(normalizedPeriod)) {
            // 이번달 (1일 ~ 말일 날짜 단위 표기 및 일평균 포인트 산출)
            LocalDate today = LocalDate.now();
            int totalDays = today.lengthOfMonth();

            for (int d = 1; d <= totalDays; d++) {
                // 해당 일자 하루 전체의 통계 집계 (일평균 파란색 선용)
                long dayGoodTotal = 0;
                long dayBadTotal = 0;
                for (int h = 0; h < 24; h++) {
                    String key = String.format("%04d%02d%02d-%02d", today.getYear(), today.getMonthValue(), d, h);
                    int[] stats = hourlyStats.get(key);
                    if (stats != null) {
                        dayGoodTotal += stats[0];
                        dayBadTotal += stats[1];
                    }
                }
                long dayValidTotal = dayGoodTotal + dayBadTotal;
                Double dayAvgGoodRate = dayValidTotal > 0
                        ? Math.round((dayGoodTotal * 100.0 / dayValidTotal) * 10.0) / 10.0
                        : null;

                // X축 라벨은 1일, 5일, 10일, 15일, 20일, 25일, 말일의 정오(12시)에 표시하여 가독성 극대화
                boolean isMajorDate = (d == 1 || d % 5 == 0 || d == totalDays);

                for (int h = 0; h < 24; h++) {
                    String label = (isMajorDate && h == 12) ? String.format("%d일", d) : "";
                    String detailTime = String.format("%d월 %d일 %02d시",
                            today.getMonthValue(), d, h);
                    String key = String.format("%04d%02d%02d-%02d", today.getYear(), today.getMonthValue(), d, h);
                    int[] stats = hourlyStats.get(key);

                    // h == 12 (정오)에만 해당 날짜의 일평균 바른 자세율(dailyAvgRate)을 부여 (미측정일은 null)
                    Double dailyAvg = (h == 12) ? dayAvgGoodRate : null;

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
                                .isMajorPoint(false)
                                .dailyAvgRate(dailyAvg)
                                .build());
                    } else {
                        points.add(PostureStatsResponseDto.TrendPointDto.builder()
                                .label(label)
                                .goodRate(null)
                                .badRate(null)
                                .badCount(null)
                                .detailTime(detailTime)
                                .isMajorPoint(false)
                                .dailyAvgRate(dailyAvg)
                                .build());
                    }
                }
            }
        }

        // 미측정 시간대는 임의의 가짜 수치를 만들어내지 않고 순수 null로 유지합니다.
        // 프론트엔드 Chart.js의 spanGaps=true로 선만 자연스럽게 이어지고, 마우스 호버링 시에는 데이터가 뜨지 않습니다.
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

    @SuppressWarnings("unchecked")
    private PostureStatsResponseDto parseDashboardStatsFromCloud(Map<String, Object> data, String period, LocalDateTime startTime, LocalDateTime endTime) {
        if (data == null || data.isEmpty()) return null;

        Long totalCount = asLong(data.get("totalCount"), 0L);
        Long totalSeconds = asLong(data.get("totalMeasurementSeconds"), 0L);
        String formattedTime = asString(data.get("formattedTime"), "0초");
        Double goodRate = asDouble(data.get("goodPostureRate"), 0.0);
        Long vibrationCount = asLong(data.get("vibrationCount"), 0L);
        Double avgVisionAngle = asDouble(data.get("avgVisionAngle"), 0.0);
        Double avgSensorAngle = asDouble(data.get("avgSensorAngle"), 0.0);
        Long goodCount = asLong(data.get("goodCount"), 0L);
        Long badCount = asLong(data.get("badCount"), 0L);
        Long undetectedCount = asLong(data.get("undetectedCount"), 0L);
        Double morningGoodRate = asDouble(data.get("morningGoodRate"), 0.0);
        Double afternoonGoodRate = asDouble(data.get("afternoonGoodRate"), 0.0);
        Double eveningGoodRate = asDouble(data.get("eveningGoodRate"), 0.0);

        Map<String, Long> badPartCounts = createEmptyPartMap();
        Object badPartObj = data.get("badPartCounts");
        if (badPartObj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) badPartObj;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    badPartCounts.put(entry.getKey().toString(), asLong(entry.getValue(), 0L));
                }
            }
        }

        Map<String, Long> vibrationPartCounts = createEmptyPartMap();
        Object vibPartObj = data.get("vibrationPartCounts");
        if (vibPartObj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) vibPartObj;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    vibrationPartCounts.put(entry.getKey().toString(), asLong(entry.getValue(), 0L));
                }
            }
        }

        List<PostureStatsResponseDto.TrendPointDto> trendPoints = new ArrayList<>();
        Object trendObj = data.get("trendPoints");
        if (trendObj instanceof List) {
            List<?> list = (List<?>) trendObj;
            for (Object item : list) {
                if (item instanceof Map) {
                    Map<?, ?> tpMap = (Map<?, ?>) item;
                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(asString(tpMap.get("label"), ""))
                            .goodRate(tpMap.get("goodRate") != null ? asDouble(tpMap.get("goodRate"), 0.0) : null)
                            .badRate(tpMap.get("badRate") != null ? asDouble(tpMap.get("badRate"), 0.0) : null)
                            .goodCount(tpMap.get("goodCount") != null ? asLong(tpMap.get("goodCount"), 0L) : null)
                            .badCount(tpMap.get("badCount") != null ? asLong(tpMap.get("badCount"), 0L) : null)
                            .detailTime(asString(tpMap.get("detailTime"), null))
                            .isMajorPoint(Boolean.TRUE.equals(tpMap.get("isMajorPoint")))
                            .dailyAvgRate(tpMap.get("dailyAvgRate") != null ? asDouble(tpMap.get("dailyAvgRate"), null) : null)
                            .build());
                }
            }
        }

        return PostureStatsResponseDto.builder()
                .period(period)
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
                .morningGoodRate(morningGoodRate)
                .afternoonGoodRate(afternoonGoodRate)
                .eveningGoodRate(eveningGoodRate)
                .build();
    }

    @SuppressWarnings("unchecked")
    private PostureStatsResponseDto aggregateDashboardStatsFromCloud(List<Map<String, Object>> dailyList,
                                                                     String period,
                                                                     LocalDateTime startTime,
                                                                     LocalDateTime endTime) {
        if (dailyList == null || dailyList.isEmpty()) return null;

        long totalCount = 0L;
        long totalSeconds = 0L;
        long goodCount = 0L;
        long badCount = 0L;
        long undetectedCount = 0L;
        long vibrationCount = 0L;
        double sumVisionAngle = 0.0;
        double sumSensorAngle = 0.0;
        int angleDays = 0;
        double sumMorning = 0.0;
        double sumAfternoon = 0.0;
        double sumEvening = 0.0;
        int mDays = 0, aDays = 0, eDays = 0;

        Map<String, Long> badPartCounts = createEmptyPartMap();
        Map<String, Long> vibrationPartCounts = createEmptyPartMap();
        Map<String, Map<String, Object>> dateMap = new HashMap<>();

        for (Map<String, Object> day : dailyList) {
            String dateStr = asString(day.get("date"), "");
            if (!dateStr.isBlank()) {
                dateMap.put(dateStr, day);
            }
            long tc = asLong(day.get("totalCount"), 0L);
            totalCount += tc;
            totalSeconds += asLong(day.get("totalMeasurementSeconds"), tc);
            goodCount += asLong(day.get("goodCount"), 0L);
            badCount += asLong(day.get("badCount"), 0L);
            undetectedCount += asLong(day.get("undetectedCount"), 0L);
            vibrationCount += asLong(day.get("vibrationCount"), 0L);

            Double va = asDouble(day.get("avgVisionAngle"), null);
            Double sa = asDouble(day.get("avgSensorAngle"), null);
            if (va != null && sa != null && tc > 0) {
                sumVisionAngle += va;
                sumSensorAngle += sa;
                angleDays++;
            }

            Double m = asDouble(day.get("morningGoodRate"), null);
            Double a = asDouble(day.get("afternoonGoodRate"), null);
            Double e = asDouble(day.get("eveningGoodRate"), null);
            if (m != null && m > 0) { sumMorning += m; mDays++; }
            if (a != null && a > 0) { sumAfternoon += a; aDays++; }
            if (e != null && e > 0) { sumEvening += e; eDays++; }

            Object badObj = day.get("badPartCounts");
            if (badObj instanceof Map<?, ?> mObj) {
                for (Map.Entry<?, ?> entry : mObj.entrySet()) {
                    if (entry.getKey() != null && badPartCounts.containsKey(entry.getKey().toString())) {
                        badPartCounts.put(entry.getKey().toString(), badPartCounts.get(entry.getKey().toString()) + asLong(entry.getValue(), 0L));
                    }
                }
            }

            Object vibObj = day.get("vibrationPartCounts");
            if (vibObj instanceof Map<?, ?> vObj) {
                for (Map.Entry<?, ?> entry : vObj.entrySet()) {
                    if (entry.getKey() != null && vibrationPartCounts.containsKey(entry.getKey().toString())) {
                        vibrationPartCounts.put(entry.getKey().toString(), vibrationPartCounts.get(entry.getKey().toString()) + asLong(entry.getValue(), 0L));
                    }
                }
            }
        }

        if (totalCount == 0L) return null;

        long validTotal = goodCount + badCount;
        double goodRate = validTotal > 0 ? Math.round((goodCount * 100.0 / validTotal) * 10.0) / 10.0 : 0.0;
        double avgVisionAngle = angleDays > 0 ? Math.round((sumVisionAngle / angleDays) * 10.0) / 10.0 : 0.0;
        double avgSensorAngle = angleDays > 0 ? Math.round((sumSensorAngle / angleDays) * 10.0) / 10.0 : 0.0;
        double morningRate = mDays > 0 ? Math.round((sumMorning / mDays) * 10.0) / 10.0 : 0.0;
        double afternoonRate = aDays > 0 ? Math.round((sumAfternoon / aDays) * 10.0) / 10.0 : 0.0;
        double eveningRate = eDays > 0 ? Math.round((sumEvening / eDays) * 10.0) / 10.0 : 0.0;

        List<PostureStatsResponseDto.TrendPointDto> trendPoints = new ArrayList<>();
        LocalDate today = LocalDate.now();

        if ("week".equalsIgnoreCase(period)) {
            String[] dayNames = {"일요일", "월요일", "화요일", "수요일", "목요일", "금요일", "토요일"};
            for (int i = 6; i >= 0; i--) {
                LocalDate d = today.minusDays(i);
                String dName = dayNames[d.getDayOfWeek().getValue() % 7];
                String dShort = d.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.KOREAN);
                String dKey = d.toString();
                Map<String, Object> dData = dateMap.get(dKey);

                Double dayAvg = null;
                List<Map<String, Object>> subHourly = null;
                if (dData != null) {
                    long dGood = asLong(dData.get("goodCount"), 0L);
                    long dBad = asLong(dData.get("badCount"), 0L);
                    long dValid = dGood + dBad;
                    if (dValid > 0) {
                        dayAvg = Math.round((dGood * 100.0 / dValid) * 10.0) / 10.0;
                    } else if (asLong(dData.get("totalCount"), 0L) > 0) {
                        dayAvg = asDouble(dData.get("goodPostureRate"), null);
                    }
                    Object tpObj = dData.get("trendPoints");
                    if (tpObj instanceof List<?> list && !list.isEmpty()) {
                        subHourly = (List<Map<String, Object>>) (List<?>) list;
                    }
                }

                // 해당 일자에 실제 시간대별 측정 데이터가 존재하는지 확인
                boolean hasHourlyData = false;
                if (subHourly != null) {
                    for (Map<String, Object> hp : subHourly) {
                        if (hp != null && hp.get("goodRate") != null) {
                            hasHourlyData = true;
                            break;
                        }
                    }
                }

                for (int h = 0; h < 24; h++) {
                    String label = (h == 12) ? dName : "";
                    String detailTime = String.format("%d월 %d일 (%s) %02d시", d.getMonthValue(), d.getDayOfMonth(), dShort, h);
                    Double dailyAvg = (h == 12) ? dayAvg : null;

                    Double gr = null;
                    Double br = null;
                    Long bc = null;

                    if (hasHourlyData && subHourly != null && h < subHourly.size()) {
                        Map<String, Object> hPoint = subHourly.get(h);
                        if (hPoint != null) {
                            gr = (hPoint.get("goodRate") != null) ? asDouble(hPoint.get("goodRate"), null) : null;
                            br = (hPoint.get("badRate") != null) ? asDouble(hPoint.get("badRate"), null) : null;
                            bc = asLong(hPoint.get("badCount"), null);
                        }
                    } else if (!hasHourlyData && dayAvg != null && h == 12) {
                        // 세부 시간대 로그가 없는 과거 클라우드 데이터인 경우 정오(12시)에 일평균 수치를 부여하여 메인 추세선이 단절되지 않도록 보장
                        gr = dayAvg;
                        br = Math.max(0.0, Math.round((100.0 - dayAvg) * 10.0) / 10.0);
                        bc = (dData != null) ? asLong(dData.get("badCount"), null) : null;
                    }

                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(gr)
                            .badRate(br)
                            .badCount(bc)
                            .detailTime(detailTime)
                            .isMajorPoint(false)
                            .dailyAvgRate(dailyAvg)
                            .build());
                }
            }
        } else if ("month".equalsIgnoreCase(period)) {
            int totalDays = today.lengthOfMonth();

            for (int d = 1; d <= totalDays; d++) {
                String dKey = String.format("%04d-%02d-%02d", today.getYear(), today.getMonthValue(), d);
                Map<String, Object> dData = dateMap.get(dKey);

                Double dayAvg = null;
                List<Map<String, Object>> subHourly = null;
                if (dData != null) {
                    long dGood = asLong(dData.get("goodCount"), 0L);
                    long dBad = asLong(dData.get("badCount"), 0L);
                    long dValid = dGood + dBad;
                    if (dValid > 0) {
                        dayAvg = Math.round((dGood * 100.0 / dValid) * 10.0) / 10.0;
                    } else if (asLong(dData.get("totalCount"), 0L) > 0) {
                        dayAvg = asDouble(dData.get("goodPostureRate"), null);
                    }
                    Object tpObj = dData.get("trendPoints");
                    if (tpObj instanceof List<?> list && !list.isEmpty()) {
                        subHourly = (List<Map<String, Object>>) (List<?>) list;
                    }
                }

                // 해당 일자에 실제 시간대별 측정 데이터가 존재하는지 확인
                boolean hasHourlyData = false;
                if (subHourly != null) {
                    for (Map<String, Object> hp : subHourly) {
                        if (hp != null && hp.get("goodRate") != null) {
                            hasHourlyData = true;
                            break;
                        }
                    }
                }

                boolean isMajorDate = (d == 1 || d % 5 == 0 || d == totalDays);

                for (int h = 0; h < 24; h++) {
                    String label = (isMajorDate && h == 12) ? String.format("%d일", d) : "";
                    String detailTime = String.format("%d월 %d일 %02d시", today.getMonthValue(), d, h);
                    Double dailyAvg = (h == 12) ? dayAvg : null;

                    Double gr = null;
                    Double br = null;
                    Long bc = null;

                    if (hasHourlyData && subHourly != null && h < subHourly.size()) {
                        Map<String, Object> hPoint = subHourly.get(h);
                        if (hPoint != null) {
                            gr = (hPoint.get("goodRate") != null) ? asDouble(hPoint.get("goodRate"), null) : null;
                            br = (hPoint.get("badRate") != null) ? asDouble(hPoint.get("badRate"), null) : null;
                            bc = asLong(hPoint.get("badCount"), null);
                        }
                    } else if (!hasHourlyData && dayAvg != null && h == 12) {
                        // 세부 시간대 로그가 없는 과거 클라우드 데이터인 경우 정오(12시)에 일평균 수치를 부여하여 메인 추세선이 단절되지 않도록 보장
                        gr = dayAvg;
                        br = Math.max(0.0, Math.round((100.0 - dayAvg) * 10.0) / 10.0);
                        bc = (dData != null) ? asLong(dData.get("badCount"), null) : null;
                    }

                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(gr)
                            .badRate(br)
                            .badCount(bc)
                            .detailTime(detailTime)
                            .isMajorPoint(false)
                            .dailyAvgRate(dailyAvg)
                            .build());
                }
            }
        }

        return PostureStatsResponseDto.builder()
                .period(period)
                .startTime(startTime)
                .endTime(endTime)
                .totalCount(totalCount)
                .totalMeasurementSeconds(totalSeconds)
                .formattedMeasurementTime(formatSeconds(totalSeconds))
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
    }

    private Long asLong(Object obj, Long def) {
        if (obj == null) return def;
        if (obj instanceof Number) return ((Number) obj).longValue();
        try {
            return Long.parseLong(obj.toString().trim());
        } catch (Exception e) {
            return def;
        }
    }

    private Double asDouble(Object obj, Double def) {
        if (obj == null) return def;
        if (obj instanceof Number) return ((Number) obj).doubleValue();
        try {
            return Double.parseDouble(obj.toString().trim());
        } catch (Exception e) {
            return def;
        }
    }

    private String asString(Object obj, String def) {
        if (obj == null) return def;
        return obj.toString();
    }
}
