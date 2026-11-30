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
import java.time.YearMonth;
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
    private final Map<String, CachedCloudStats> cloudDocCache = new ConcurrentHashMap<>();
    private final Map<String, Optional<PostureStatsResponseDto>> recoveredSameDeviceDeltaCache = new ConcurrentHashMap<>();
    private final Object cloudSyncLock = new Object();
    private static final long CLOUD_SYNC_COOLDOWN_MS = 600_000L; // 10분 쿨다운 (빈번한 쿼터 소진 방지)
    private static final long MIN_FORCE_SYNC_INTERVAL_MS = 30_000L;

    private static class CachedCloudStats {
        final Map<String, Object> rawData;
        final long cachedAt;
        CachedCloudStats(Map<String, Object> rawData, long cachedAt) {
            this.rawData = rawData;
            this.cachedAt = cachedAt;
        }
    }

    // # [호환용] 기간별 자세 통계 산출 (현재 활성 사용자 기준)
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

    // # [사용자별] 기간별 자세 통계 산출 (다중 기기 독립 측정 실시간 합산 및 클라우드 동기화 지원)
    public PostureStatsResponseDto getPostureStats(String period, String userId) {
        String normalizedPeriod = (period == null || period.isBlank()) ? "day" : period.trim().toLowerCase();
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();

        LocalDateTime startTime;
        LocalDateTime endTime;
        YearMonth targetYm = null;
        LocalDate targetSpecificDate = null;
        if (normalizedPeriod.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
            try {
                targetSpecificDate = LocalDate.parse(normalizedPeriod);
            } catch (Exception ignored) {}
        } else if (normalizedPeriod.matches("^\\d{4}-\\d{2}$")) {
            try {
                targetYm = YearMonth.parse(normalizedPeriod);
            } catch (Exception ignored) {}
        }

        if (targetSpecificDate != null) {
            startTime = targetSpecificDate.atStartOfDay();
            endTime = targetSpecificDate.atTime(LocalTime.MAX);
        } else if (targetYm != null) {
            startTime = targetYm.atDay(1).atStartOfDay();
            endTime = targetYm.atEndOfMonth().atTime(LocalTime.MAX);
        } else {
            switch (normalizedPeriod) {
                case "day":
                    startTime = LocalDate.now().atStartOfDay();
                    endTime = LocalDate.now().atTime(LocalTime.MAX);
                    break;
                case "week":
                    startTime = LocalDate.now().minusDays(6).atStartOfDay();
                    endTime = LocalDate.now().atTime(LocalTime.MAX);
                    break;
                case "month":
                    startTime = LocalDate.now().withDayOfMonth(1).atStartOfDay();
                    endTime = LocalDate.now().atTime(LocalTime.MAX);
                    break;
                default:
                    throw new CustomException(ErrorCode.INVALID_PERIOD_TYPE,
                            "통계 조회 기간은 'day', 'week', 'month', 'YYYY-MM-DD' 또는 'YYYY-MM' 형식이어야 합니다. (입력값: " + period + ")");
            }
        }

        PostureStatsResponseDto localStats = calculateLocalStats(normalizedPeriod, targetUserId, startTime, endTime);

        if ("day".equalsIgnoreCase(normalizedPeriod) || targetSpecificDate != null) {
            PostureStatsResponseDto response = localStats;

            if (firebaseFirestoreService.isFirebaseEnabled()) {
                String queryDateStr = (targetSpecificDate != null) ? targetSpecificDate.toString() : LocalDate.now().toString();
                String cacheKey = targetUserId + "_day_" + queryDateStr;
                long nowMs = System.currentTimeMillis();
                CachedCloudStats cached = cloudDocCache.get(cacheKey);
                Map<String, Object> cloudData = null;

                if (cached != null && (nowMs - cached.cachedAt) < 30_000L) {
                    cloudData = cached.rawData;
                } else {
                    try {
                        Optional<Map<String, Object>> opt = firebaseFirestoreService.findDashboardStats(targetUserId, queryDateStr);
                        if (opt.isPresent()) {
                            cloudData = opt.get();
                            cloudDocCache.put(cacheKey, new CachedCloudStats(cloudData, nowMs));
                        }
                    } catch (Exception e) {
                        log.debug("[PostureStatsService] Cloud day stats lookup skipped: {}", e.getMessage());
                    }
                }

                if (cloudData != null) {
                    String myDeviceId = FirebaseFirestoreService.getDeviceId();
                    PostureStatsResponseDto otherDto = extractOtherDevicesStats(cloudData, myDeviceId, targetUserId, normalizedPeriod, startTime, endTime, localStats);
                    if (otherDto != null && otherDto.getTotalCount() != null && otherDto.getTotalCount() > 0L) {
                        response = combineDayStats(otherDto, localStats);
                    } else if (localStats.getTotalCount() == 0L && asLong(cloudData.get("totalCount"), 0L) > 0L) {
                        response = parseDashboardStatsFromCloud(cloudData, normalizedPeriod, startTime, endTime);
                    }
                }
            }

            // Firebase Cloud Firestore에 일별 요약 통계 동기화 (오늘 날짜인 경우에만 동기화)
            boolean isToday = targetSpecificDate == null || targetSpecificDate.equals(LocalDate.now());
            if (isToday && localStats.getTotalCount() > 0L && firebaseFirestoreService.isFirebaseEnabled()) {
                long nowMs = System.currentTimeMillis();
                Long lastStatsSync = lastDashboardStatsSyncMap.get(targetUserId);
                if (lastStatsSync == null || (nowMs - lastStatsSync) >= 180_000L) {
                    lastDashboardStatsSyncMap.put(targetUserId, nowMs);
                    String todayStr = LocalDate.now().toString();
                    PostureStatsResponseDto myDeviceStatsToSync = combineWithRecoveredSameDeviceDelta(targetUserId, todayStr, localStats);
                    firebaseFirestoreService.syncDashboardStats(targetUserId, "day", myDeviceStatsToSync);
                }
            }

            return response;

        } else if ("week".equalsIgnoreCase(normalizedPeriod) || "month".equalsIgnoreCase(normalizedPeriod) || targetYm != null) {
            if (firebaseFirestoreService.isFirebaseEnabled()) {
                try {
                    LocalDate sDate;
                    LocalDate eDate;
                    if (targetYm != null) {
                        sDate = targetYm.atDay(1);
                        eDate = targetYm.equals(YearMonth.now()) ? LocalDate.now() : targetYm.atEndOfMonth();
                    } else if ("week".equalsIgnoreCase(normalizedPeriod)) {
                        sDate = LocalDate.now().minusDays(6);
                        eDate = LocalDate.now();
                    } else {
                        sDate = LocalDate.now().withDayOfMonth(1);
                        eDate = LocalDate.now();
                    }
                    List<Map<String, Object>> dailyList = new ArrayList<>(
                            firebaseFirestoreService.fetchDashboardStatsRange(targetUserId, sDate, eDate)
                    );

                    // 과거 일자 중 클라우드에 미동기화되었거나 로컬 측정이 더 많은 날짜 병합
                    if (localStats != null && localStats.getTotalCount() != null && localStats.getTotalCount() > 0L) {
                        mergeUnsyncedPastLocalStats(dailyList, targetUserId, sDate, eDate);
                    }

                    // 오늘 날짜가 조회 기간 내에 포함되어 있는 경우에만 오늘 최신 병합 데이터 반영
                    if (!LocalDate.now().isBefore(sDate) && !LocalDate.now().isAfter(eDate)) {
                        PostureStatsResponseDto todayCombined = getPostureStats("day", targetUserId);
                        if (todayCombined != null && todayCombined.getTotalCount() != null && todayCombined.getTotalCount() > 0L) {
                            String todayStr = LocalDate.now().toString();
                            Map<String, Object> todayMap = convertDayDtoToMap(todayCombined, todayStr);
                            boolean found = false;
                            for (int i = 0; i < dailyList.size(); i++) {
                                if (todayStr.equals(asString(dailyList.get(i).get("date"), ""))) {
                                    dailyList.set(i, todayMap);
                                    found = true;
                                    break;
                                }
                            }
                            if (!found) {
                                dailyList.add(todayMap);
                            }
                        }
                    }

                    PostureStatsResponseDto restored = aggregateDashboardStatsFromCloud(dailyList, normalizedPeriod, startTime, endTime);
                    if (restored != null && restored.getTotalCount() != null && restored.getTotalCount() > 0L) {
                        return restored;
                    }
                } catch (Exception e) {
                    log.debug("[PostureStatsService] Cloud range stats lookup skipped: {}", e.getMessage());
                }
            }
            return localStats;
        }

        return localStats;
    }

    private void mergeUnsyncedPastLocalStats(List<Map<String, Object>> dailyList,
                                             String targetUserId,
                                             LocalDate sDate,
                                             LocalDate eDate) {
        LocalDate today = LocalDate.now();
        LocalDate pastEnd = eDate.isBefore(today) ? eDate : today.minusDays(1);
        if (sDate.isAfter(pastEnd)) {
            return;
        }
        List<PostureLog> pastLogs = postureLogRepository.findLogsByUserIdAndPeriod(
                targetUserId, sDate.atStartOfDay(), pastEnd.atTime(LocalTime.MAX));
        if (pastLogs == null || pastLogs.isEmpty()) {
            return;
        }
        Set<LocalDate> localDates = new HashSet<>();
        for (PostureLog pl : pastLogs) {
            if (pl.getTimestamp() != null) {
                localDates.add(pl.getTimestamp().toLocalDate());
            }
        }
        Map<String, Integer> cloudIdxMap = new HashMap<>();
        for (int i = 0; i < dailyList.size(); i++) {
            String dStr = asString(dailyList.get(i).get("date"), "");
            if (!dStr.isBlank()) {
                cloudIdxMap.put(dStr, i);
            }
        }
        String myDeviceId = FirebaseFirestoreService.getDeviceId();
        for (LocalDate d : localDates) {
            LocalDateTime dStart = d.atStartOfDay();
            LocalDateTime dEnd = d.atTime(LocalTime.MAX);
            PostureStatsResponseDto localDay = calculateLocalStats("day", targetUserId, dStart, dEnd);
            if (localDay == null || localDay.getTotalCount() == null || localDay.getTotalCount() <= 0L) {
                continue;
            }
            String dStr = d.toString();
            Integer idx = cloudIdxMap.get(dStr);
            if (idx == null) {
                dailyList.add(convertDayDtoToMap(localDay, dStr));
                cloudIdxMap.put(dStr, dailyList.size() - 1);
            } else {
                Map<String, Object> existingCloud = dailyList.get(idx);
                PostureStatsResponseDto otherDto = extractOtherDevicesStats(existingCloud, myDeviceId, targetUserId, "day", dStart, dEnd, localDay);
                if (otherDto != null && otherDto.getTotalCount() != null && otherDto.getTotalCount() > 0L) {
                    dailyList.set(idx, convertDayDtoToMap(combineDayStats(otherDto, localDay), dStr));
                } else if (localDay.getTotalCount() > asLong(existingCloud.get("totalCount"), 0L)) {
                    dailyList.set(idx, convertDayDtoToMap(localDay, dStr));
                }
            }
        }
    }

    // # 현재 로컬 DB 기반 순수 자세 통계 산출 (외부 클라우드 데이터 미포함)
    private PostureStatsResponseDto calculateLocalStats(String normalizedPeriod, String targetUserId, LocalDateTime startTime, LocalDateTime endTime) {
        PostureStatsProjection projection = postureLogRepository.getStatsByUserIdAndPeriod(targetUserId, startTime, endTime);
        long totalCount = (projection != null && projection.getTotalCount() != null) ? projection.getTotalCount() : 0L;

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

        List<PostureLog> periodLogs = postureLogRepository.findLogsByUserIdAndPeriod(targetUserId, startTime, endTime);
        List<PostureStatsResponseDto.TrendPointDto> trendPoints = buildTrendPoints(normalizedPeriod, targetUserId, startTime, endTime, periodLogs);

        Map<String, Long> badPartCounts = createEmptyPartMap();
        Map<String, Long> vibrationPartCounts = createEmptyPartMap();

        long goodCount = projection.getGoodCount() != null ? projection.getGoodCount() : 0L;
        long badCount = projection.getBadCount() != null ? projection.getBadCount() : 0L;
        long undetectedCount = projection.getUndetectedCount() != null ? projection.getUndetectedCount() : 0L;
        long vibrationCount = projection.getVibrationCount() != null ? projection.getVibrationCount() : 0L;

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

        long validTotal = goodCount + badCount;
        double goodRate = validTotal > 0 ? Math.round((goodCount * 100.0 / validTotal) * 10.0) / 10.0 : 0.0;

        double avgVisionAngle = projection.getAvgVisionAngle() != null
                ? Math.round(projection.getAvgVisionAngle() * 10.0) / 10.0 : 0.0;
        double avgSensorAngle = projection.getAvgSensorAngle() != null
                ? Math.round(projection.getAvgSensorAngle() * 10.0) / 10.0 : 0.0;

        long totalSeconds = totalCount;
        String formattedTime = formatSeconds(totalSeconds);

        return PostureStatsResponseDto.builder()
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
    }

    // # 동일 기기에서 로컬 DB 유실/교체 후 복원할 수 있는 선행 누적 차분을 세션별로 1회만 고정 산출
    @SuppressWarnings("unchecked")
    private PostureStatsResponseDto getSameDeviceRecoveredDelta(Map<String, Object> cloudData,
                                                                String myDeviceId,
                                                                String targetUserId,
                                                                String period,
                                                                LocalDateTime startTime,
                                                                LocalDateTime endTime,
                                                                PostureStatsResponseDto localStats) {
        if (cloudData == null || targetUserId == null || startTime == null || endTime == null) {
            return null;
        }
        String cacheKey = targetUserId.trim() + "_" + startTime.toLocalDate().toString();
        Optional<PostureStatsResponseDto> cached = recoveredSameDeviceDeltaCache.get(cacheKey);
        if (cached != null) {
            return cached.orElse(null);
        }

        Object devicesObj = cloudData.get("devices");
        if (!(devicesObj instanceof Map<?, ?> devMap) || !(devMap.get(myDeviceId) instanceof Map<?, ?> myDevRaw)) {
            return null;
        }

        Map<String, Object> myDevMap = (Map<String, Object>) myDevRaw;
        PostureStatsResponseDto myPrevDto = parseDashboardStatsFromCloud(myDevMap, period, startTime, endTime);

        LocalDateTime lastUpdated = null;
        Object lastUpdObj = myDevMap.get("lastUpdated");
        if (lastUpdObj != null) {
            try {
                lastUpdated = LocalDateTime.parse(lastUpdObj.toString().trim());
            } catch (Exception ignored) {}
        }

        PostureStatsResponseDto baselineLocal;
        if (lastUpdated != null) {
            if (!lastUpdated.isAfter(startTime)) {
                baselineLocal = null;
            } else {
                LocalDateTime clampEnd = lastUpdated.isBefore(endTime) ? lastUpdated : endTime;
                baselineLocal = calculateLocalStats(period, targetUserId, startTime, clampEnd);
            }
        } else {
            baselineLocal = localStats;
        }

        long myCloudCount = (myPrevDto != null && myPrevDto.getTotalCount() != null) ? myPrevDto.getTotalCount() : 0L;
        long baseLocalCount = (baselineLocal != null && baselineLocal.getTotalCount() != null) ? baselineLocal.getTotalCount() : 0L;
        PostureStatsResponseDto deltaDto = null;
        if (myCloudCount > baseLocalCount) {
            deltaDto = (baseLocalCount == 0L)
                    ? myPrevDto
                    : subtractLocalStatsFromCloud(myPrevDto, baselineLocal);
        }
        recoveredSameDeviceDeltaCache.put(cacheKey, Optional.ofNullable(deltaDto));
        return deltaDto;
    }

    private PostureStatsResponseDto combineWithRecoveredSameDeviceDelta(String userId, String dateStr, PostureStatsResponseDto localStats) {
        if (userId == null || dateStr == null || localStats == null) {
            return localStats;
        }
        Optional<PostureStatsResponseDto> cached = recoveredSameDeviceDeltaCache.get(userId.trim() + "_" + dateStr);
        if (cached != null && cached.isPresent()) {
            return combineDayStats(cached.get(), localStats);
        }
        return localStats;
    }

    // # 클라우드 문서에서 다른 기기들의 데이터만 추출 및 합산
    @SuppressWarnings("unchecked")
    private PostureStatsResponseDto extractOtherDevicesStats(Map<String, Object> cloudData,
                                                            String myDeviceId,
                                                            String targetUserId,
                                                            String period,
                                                            LocalDateTime startTime,
                                                            LocalDateTime endTime,
                                                            PostureStatsResponseDto localStats) {
        if (cloudData == null || cloudData.isEmpty()) return null;

        Object devicesObj = cloudData.get("devices");
        if (devicesObj instanceof Map<?, ?> devMap && !devMap.isEmpty()) {
            PostureStatsResponseDto otherCombined = null;
            for (Map.Entry<?, ?> entry : devMap.entrySet()) {
                if (entry.getKey() == null || !(entry.getValue() instanceof Map<?, ?>)) continue;
                String devId = entry.getKey().toString();
                if (devId.equals(myDeviceId)) {
                    // 동일 기기: 로컬 DB 초기화 전 클라우드 차분을 세션 내 1회만 고정해 이후 신규 측정 시간이 누적되도록 보장
                    PostureStatsResponseDto deltaDto = getSameDeviceRecoveredDelta(
                            cloudData, myDeviceId, targetUserId, period, startTime, endTime, localStats
                    );
                    if (deltaDto != null) {
                        otherCombined = combineDayStats(otherCombined, deltaDto);
                    }
                    continue;
                }
                PostureStatsResponseDto devDto = parseDashboardStatsFromCloud((Map<String, Object>) entry.getValue(), period, startTime, endTime);
                otherCombined = combineDayStats(otherCombined, devDto);
            }
            return otherCombined;
        }

        // 레거시 문서 호환: devices 맵이 없는 구버전 문서
        String docDevId = asString(cloudData.get("deviceId"), null);
        long cloudTotal = asLong(cloudData.get("totalCount"), 0L);
        long localTotal = localStats != null && localStats.getTotalCount() != null ? localStats.getTotalCount() : 0L;

        if (docDevId == null || !docDevId.equals(myDeviceId)) {
            if (cloudTotal > localTotal || localTotal == 0L) {
                return parseDashboardStatsFromCloud(cloudData, period, startTime, endTime);
            }
        }
        return null;
    }

    // # 동일 기기에서 로컬 DB 재시작 후 신규 로그가 누적될 때 클라우드 기존분 중 중복을 제외한 차분만 보존
    private PostureStatsResponseDto subtractLocalStatsFromCloud(PostureStatsResponseDto cloudDto, PostureStatsResponseDto localDto) {
        if (cloudDto == null) return null;
        if (localDto == null || localDto.getTotalCount() == null || localDto.getTotalCount() <= 0L) {
            return cloudDto;
        }
        long cTotal = cloudDto.getTotalCount() != null ? cloudDto.getTotalCount() : 0L;
        long lTotal = localDto.getTotalCount();
        long dTotal = Math.max(0L, cTotal - lTotal);
        if (dTotal <= 0L) {
            return null;
        }
        long dGood = Math.max(0L, (cloudDto.getGoodCount() != null ? cloudDto.getGoodCount() : 0L) - (localDto.getGoodCount() != null ? localDto.getGoodCount() : 0L));
        long dBad = Math.max(0L, (cloudDto.getBadCount() != null ? cloudDto.getBadCount() : 0L) - (localDto.getBadCount() != null ? localDto.getBadCount() : 0L));
        long dUndet = Math.max(0L, dTotal - dGood - dBad);
        long dVib = Math.max(0L, (cloudDto.getTotalVibrationCount() != null ? cloudDto.getTotalVibrationCount() : 0L) - (localDto.getTotalVibrationCount() != null ? localDto.getTotalVibrationCount() : 0L));

        Map<String, Long> badParts = createEmptyPartMap();
        if (cloudDto.getBadPartCounts() != null) {
            for (Map.Entry<String, Long> e : cloudDto.getBadPartCounts().entrySet()) {
                long lv = localDto.getBadPartCounts() != null ? localDto.getBadPartCounts().getOrDefault(e.getKey(), 0L) : 0L;
                badParts.put(e.getKey(), Math.max(0L, e.getValue() - lv));
            }
        }
        Map<String, Long> vibParts = createEmptyPartMap();
        if (cloudDto.getVibrationPartCounts() != null) {
            for (Map.Entry<String, Long> e : cloudDto.getVibrationPartCounts().entrySet()) {
                long lv = localDto.getVibrationPartCounts() != null ? localDto.getVibrationPartCounts().getOrDefault(e.getKey(), 0L) : 0L;
                vibParts.put(e.getKey(), Math.max(0L, e.getValue() - lv));
            }
        }

        List<PostureStatsResponseDto.TrendPointDto> cTp = cloudDto.getTrendPoints();
        List<PostureStatsResponseDto.TrendPointDto> lTp = localDto.getTrendPoints();
        List<PostureStatsResponseDto.TrendPointDto> deltaPoints = new ArrayList<>(24);
        long mG = 0, mV = 0, aG = 0, aV = 0, eG = 0, eV = 0;
        for (int h = 0; h < 24; h++) {
            PostureStatsResponseDto.TrendPointDto cp = (cTp != null && h < cTp.size()) ? cTp.get(h) : null;
            PostureStatsResponseDto.TrendPointDto lp = (lTp != null && h < lTp.size()) ? lTp.get(h) : null;
            long cg = (cp != null && cp.getGoodCount() != null) ? cp.getGoodCount() : 0L;
            long cb = (cp != null && cp.getBadCount() != null) ? cp.getBadCount() : 0L;
            long lg = (lp != null && lp.getGoodCount() != null) ? lp.getGoodCount() : 0L;
            long lb = (lp != null && lp.getBadCount() != null) ? lp.getBadCount() : 0L;
            long hg = Math.max(0L, cg - lg);
            long hb = Math.max(0L, cb - lb);
            long hv = hg + hb;
            if (h < 12) { mG += hg; mV += hv; }
            else if (h < 18) { aG += hg; aV += hv; }
            else { eG += hg; eV += hv; }
            deltaPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                    .label(cp != null && cp.getLabel() != null ? cp.getLabel() : String.format("%02d시", h))
                    .goodRate(hv > 0 ? Math.round((hg * 100.0 / hv) * 10.0) / 10.0 : null)
                    .badRate(hv > 0 ? Math.round((hb * 100.0 / hv) * 10.0) / 10.0 : null)
                    .goodCount(hv > 0 ? hg : null)
                    .badCount(hv > 0 ? hb : null)
                    .detailTime(cp != null ? cp.getDetailTime() : null)
                    .isMajorPoint(hv > 0)
                    .build());
        }

        long valid = dGood + dBad;
        return PostureStatsResponseDto.builder()
                .period(cloudDto.getPeriod())
                .startTime(cloudDto.getStartTime())
                .endTime(cloudDto.getEndTime())
                .totalCount(dTotal)
                .totalMeasurementSeconds(dTotal)
                .formattedMeasurementTime(formatSeconds(dTotal))
                .goodPostureRate(valid > 0 ? Math.round((dGood * 100.0 / valid) * 10.0) / 10.0 : 0.0)
                .totalVibrationCount(dVib)
                .avgVisionAngle(cloudDto.getAvgVisionAngle())
                .avgSensorAngle(cloudDto.getAvgSensorAngle())
                .goodCount(dGood)
                .badCount(dBad)
                .undetectedCount(dUndet)
                .trendPoints(deltaPoints)
                .badPartCounts(badParts)
                .vibrationPartCounts(vibParts)
                .morningGoodRate(mV > 0 ? Math.round((mG * 100.0 / mV) * 10.0) / 10.0 : 0.0)
                .afternoonGoodRate(aV > 0 ? Math.round((aG * 100.0 / aV) * 10.0) / 10.0 : 0.0)
                .eveningGoodRate(eV > 0 ? Math.round((eG * 100.0 / eV) * 10.0) / 10.0 : 0.0)
                .build();
    }

    // # 두 개의 일별 자세 통계 DTO를 수학적으로 완전하게 병합 (다중 기기 실시간 합산)
    private PostureStatsResponseDto combineDayStats(PostureStatsResponseDto a, PostureStatsResponseDto b) {
        if (a == null) return b;
        if (b == null) return a;

        long aTotal = a.getTotalCount() != null ? a.getTotalCount() : 0L;
        long bTotal = b.getTotalCount() != null ? b.getTotalCount() : 0L;
        long totalCount = aTotal + bTotal;
        if (totalCount == 0L) return a;

        long aGood = a.getGoodCount() != null ? a.getGoodCount() : 0L;
        long bGood = b.getGoodCount() != null ? b.getGoodCount() : 0L;
        long goodCount = aGood + bGood;

        long aBad = a.getBadCount() != null ? a.getBadCount() : 0L;
        long bBad = b.getBadCount() != null ? b.getBadCount() : 0L;
        long badCount = aBad + bBad;

        long aUndet = a.getUndetectedCount() != null ? a.getUndetectedCount() : 0L;
        long bUndet = b.getUndetectedCount() != null ? b.getUndetectedCount() : 0L;
        long undetectedCount = aUndet + bUndet;

        long aVib = a.getTotalVibrationCount() != null ? a.getTotalVibrationCount() : 0L;
        long bVib = b.getTotalVibrationCount() != null ? b.getTotalVibrationCount() : 0L;
        long totalVib = aVib + bVib;

        long valid = goodCount + badCount;
        double goodRate = valid > 0 ? Math.round((goodCount * 100.0 / valid) * 10.0) / 10.0 : 0.0;

        // 부위별 합산
        Map<String, Long> badParts = createEmptyPartMap();
        if (a.getBadPartCounts() != null) {
            for (Map.Entry<String, Long> e : a.getBadPartCounts().entrySet()) {
                badParts.put(e.getKey(), badParts.getOrDefault(e.getKey(), 0L) + e.getValue());
            }
        }
        if (b.getBadPartCounts() != null) {
            for (Map.Entry<String, Long> e : b.getBadPartCounts().entrySet()) {
                badParts.put(e.getKey(), badParts.getOrDefault(e.getKey(), 0L) + e.getValue());
            }
        }

        Map<String, Long> vibParts = createEmptyPartMap();
        if (a.getVibrationPartCounts() != null) {
            for (Map.Entry<String, Long> e : a.getVibrationPartCounts().entrySet()) {
                vibParts.put(e.getKey(), vibParts.getOrDefault(e.getKey(), 0L) + e.getValue());
            }
        }
        if (b.getVibrationPartCounts() != null) {
            for (Map.Entry<String, Long> e : b.getVibrationPartCounts().entrySet()) {
                vibParts.put(e.getKey(), vibParts.getOrDefault(e.getKey(), 0L) + e.getValue());
            }
        }

        // 24시간 trendPoints 합산
        List<PostureStatsResponseDto.TrendPointDto> mergedPoints = new ArrayList<>(24);
        List<PostureStatsResponseDto.TrendPointDto> aTp = a.getTrendPoints();
        List<PostureStatsResponseDto.TrendPointDto> bTp = b.getTrendPoints();

        long mG = 0, mV = 0;
        long aG = 0, aV = 0;
        long eG = 0, eV = 0;

        for (int h = 0; h < 24; h++) {
            PostureStatsResponseDto.TrendPointDto pA = (aTp != null && h < aTp.size()) ? aTp.get(h) : null;
            PostureStatsResponseDto.TrendPointDto pB = (bTp != null && h < bTp.size()) ? bTp.get(h) : null;

            long hGA = (pA != null && pA.getGoodCount() != null) ? pA.getGoodCount() : 0L;
            long hBA = (pA != null && pA.getBadCount() != null) ? pA.getBadCount() : 0L;
            if (hGA == 0L && pA != null && pA.getGoodRate() != null && pA.getGoodRate() > 0.0) {
                double grA = pA.getGoodRate();
                double brA = pA.getBadRate() != null ? pA.getBadRate() : Math.max(0.0, 100.0 - grA);
                if (hBA > 0L && grA < 100.0) {
                    hGA = Math.max(1L, Math.round(hBA * grA / (100.0 - grA)));
                } else {
                    hGA = Math.max(1L, Math.round(grA));
                    if (hBA == 0L && brA > 0.0) hBA = Math.round(brA);
                }
            }

            long hGB = (pB != null && pB.getGoodCount() != null) ? pB.getGoodCount() : 0L;
            long hBB = (pB != null && pB.getBadCount() != null) ? pB.getBadCount() : 0L;
            if (hGB == 0L && pB != null && pB.getGoodRate() != null && pB.getGoodRate() > 0.0) {
                double grB = pB.getGoodRate();
                double brB = pB.getBadRate() != null ? pB.getBadRate() : Math.max(0.0, 100.0 - grB);
                if (hBB > 0L && grB < 100.0) {
                    hGB = Math.max(1L, Math.round(hBB * grB / (100.0 - grB)));
                } else {
                    hGB = Math.max(1L, Math.round(grB));
                    if (hBB == 0L && brB > 0.0) hBB = Math.round(brB);
                }
            }

            long hGood = hGA + hGB;
            long hBad = hBA + hBB;
            long hValid = hGood + hBad;

            if (h < 12) { mG += hGood; mV += hValid; }
            else if (h < 18) { aG += hGood; aV += hValid; }
            else { eG += hGood; eV += hValid; }

            Double gr = hValid > 0 ? Math.round((hGood * 100.0 / hValid) * 10.0) / 10.0 : null;
            Double br = hValid > 0 ? Math.round((hBad * 100.0 / hValid) * 10.0) / 10.0 : null;
            Long gc = hValid > 0 ? hGood : null;
            Long bc = hValid > 0 ? hBad : null;

            String label = (pB != null && pB.getLabel() != null && !pB.getLabel().isBlank())
                    ? pB.getLabel() : (pA != null && pA.getLabel() != null ? pA.getLabel() : String.format("%02d시", h));
            String detailTime = (pB != null && pB.getDetailTime() != null)
                    ? pB.getDetailTime() : (pA != null ? pA.getDetailTime() : null);

            mergedPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                    .label(label)
                    .goodRate(gr)
                    .badRate(br)
                    .goodCount(gc)
                    .badCount(bc)
                    .detailTime(detailTime)
                    .isMajorPoint(hValid > 0)
                    .build());
        }

        double morningRate = mV > 0 ? Math.round((mG * 100.0 / mV) * 10.0) / 10.0 : 0.0;
        double afternoonRate = aV > 0 ? Math.round((aG * 100.0 / aV) * 10.0) / 10.0 : 0.0;
        double eveningRate = eV > 0 ? Math.round((eG * 100.0 / eV) * 10.0) / 10.0 : 0.0;

        double aVa = a.getAvgVisionAngle() != null ? a.getAvgVisionAngle() : 0.0;
        double bVa = b.getAvgVisionAngle() != null ? b.getAvgVisionAngle() : 0.0;
        double aSa = a.getAvgSensorAngle() != null ? a.getAvgSensorAngle() : 0.0;
        double bSa = b.getAvgSensorAngle() != null ? b.getAvgSensorAngle() : 0.0;

        double avgVision = totalCount > 0 ? Math.round(((aVa * aTotal) + (bVa * bTotal)) / totalCount * 10.0) / 10.0 : 0.0;
        double avgSensor = totalCount > 0 ? Math.round(((aSa * aTotal) + (bSa * bTotal)) / totalCount * 10.0) / 10.0 : 0.0;

        LocalDateTime sTime = a.getStartTime() != null ? a.getStartTime() : b.getStartTime();
        LocalDateTime eTime = b.getEndTime() != null ? b.getEndTime() : a.getEndTime();

        return PostureStatsResponseDto.builder()
                .period("day")
                .startTime(sTime)
                .endTime(eTime)
                .totalCount(totalCount)
                .totalMeasurementSeconds(totalCount)
                .formattedMeasurementTime(formatSeconds(totalCount))
                .goodPostureRate(goodRate)
                .totalVibrationCount(totalVib)
                .avgVisionAngle(avgVision)
                .avgSensorAngle(avgSensor)
                .goodCount(goodCount)
                .badCount(badCount)
                .undetectedCount(undetectedCount)
                .trendPoints(mergedPoints)
                .badPartCounts(badParts)
                .vibrationPartCounts(vibParts)
                .morningGoodRate(morningRate)
                .afternoonGoodRate(afternoonRate)
                .eveningGoodRate(eveningRate)
                .build();
    }

    // # PostureStatsResponseDto를 Firestore 일별 문서 형식 Map으로 변환 (주간/월간 집계 연동용)
    private Map<String, Object> convertDayDtoToMap(PostureStatsResponseDto dto, String dateStr) {
        Map<String, Object> map = new HashMap<>();
        map.put("date", dateStr);
        map.put("totalCount", dto.getTotalCount());
        map.put("totalMeasurementSeconds", dto.getTotalMeasurementSeconds());
        map.put("goodPostureRate", dto.getGoodPostureRate());
        map.put("formattedTime", dto.getFormattedMeasurementTime());
        map.put("goodCount", dto.getGoodCount());
        map.put("badCount", dto.getBadCount());
        map.put("undetectedCount", dto.getUndetectedCount());
        map.put("vibrationCount", dto.getTotalVibrationCount());
        map.put("avgVisionAngle", dto.getAvgVisionAngle());
        map.put("avgSensorAngle", dto.getAvgSensorAngle());
        map.put("morningGoodRate", dto.getMorningGoodRate());
        map.put("afternoonGoodRate", dto.getAfternoonGoodRate());
        map.put("eveningGoodRate", dto.getEveningGoodRate());
        map.put("badPartCounts", dto.getBadPartCounts());
        map.put("vibrationPartCounts", dto.getVibrationPartCounts());

        if (dto.getTrendPoints() != null) {
            List<Map<String, Object>> tps = new ArrayList<>();
            for (PostureStatsResponseDto.TrendPointDto tp : dto.getTrendPoints()) {
                Map<String, Object> tpMap = new HashMap<>();
                tpMap.put("label", tp.getLabel());
                tpMap.put("detailTime", tp.getDetailTime());
                tpMap.put("goodCount", tp.getGoodCount());
                tpMap.put("badCount", tp.getBadCount());
                tpMap.put("goodRate", tp.getGoodRate());
                tpMap.put("badRate", tp.getBadRate());
                tpMap.put("isMajorPoint", tp.getIsMajorPoint());
                tps.add(tpMap);
            }
            map.put("trendPoints", tps);
        }
        return map;
    }

    public void invalidateCloudDocCache(String userId) {
        if (userId == null || userId.isBlank()) {
            cloudDocCache.clear();
            return;
        }
        String prefix = userId.trim() + "_";
        cloudDocCache.keySet().removeIf(k -> k.startsWith(prefix));
    }

    // # 로그아웃 또는 종료/새로고침 시 특정 사용자의 오늘자 최신 통계 리포트를 Firestore에 즉시 동기화 (내 기기 측정치 전송)
    @Transactional
    public void forceSyncDashboardStats(String userId) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) return;
        try {
            LocalDate today = LocalDate.now();
            LocalDateTime startTime = today.atStartOfDay();
            LocalDateTime endTime = today.atTime(LocalTime.MAX);
            PostureStatsResponseDto localStats = calculateLocalStats("day", userId.trim(), startTime, endTime);
            PostureStatsResponseDto myDeviceStatsToSync = combineWithRecoveredSameDeviceDelta(userId.trim(), today.toString(), localStats);
            if (myDeviceStatsToSync != null && myDeviceStatsToSync.getTotalCount() != null && myDeviceStatsToSync.getTotalCount() > 0L) {
                lastDashboardStatsSyncMap.put(userId.trim(), System.currentTimeMillis());
                java.util.concurrent.Future<?> future = firebaseFirestoreService.syncDashboardStats(userId.trim(), today.toString(), "day", myDeviceStatsToSync);
                if (future != null) {
                    try {
                        future.get(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
                invalidateCloudDocCache(userId.trim());
                log.info("[PostureStatsService] Force-synced local dashboard stats for '{}'.", userId);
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
        } finally {
            try {
                cloudSyncExecutor.shutdown();
                if (!cloudSyncExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    cloudSyncExecutor.shutdownNow();
                }
            } catch (Exception e) {
                cloudSyncExecutor.shutdownNow();
            }
        }
    }

    public void clearStatsCache(String userId) {
        if (userId != null) {
            String prefix = userId.trim() + "_";
            cloudDocCache.keySet().removeIf(k -> k.startsWith(prefix));
            recoveredSameDeviceDeltaCache.keySet().removeIf(k -> k.startsWith(prefix));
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

        // # 클라우드 Firestore에서도 해당 기간 로그/일별 통계 정리 및 오늘 통계 갱신
        firebaseFirestoreService.deletePostureLogsByRange(targetUserId, thresholdTime, now);
        LocalDate today = LocalDate.now();
        if (thresholdTime.toLocalDate().isBefore(today)) {
            firebaseFirestoreService.deleteDashboardStatsByDateRange(targetUserId, thresholdTime.toLocalDate(), today.minusDays(1));
        }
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

        // # 클라우드 Firestore에서도 해당 기간 로그 및 일별 통계 문서 정리
        firebaseFirestoreService.deletePostureLogsByRange(targetUserId, start, end);
        LocalDate today = LocalDate.now();
        if (startDate.isBefore(today)) {
            LocalDate pastEnd = endDate.isBefore(today) ? endDate : today.minusDays(1);
            firebaseFirestoreService.deleteDashboardStatsByDateRange(targetUserId, startDate, pastEnd);
        }
        clearStatsCache(targetUserId);
        if (!startDate.isAfter(today) && !endDate.isBefore(today)) {
            syncTodayStatsAfterDelete(targetUserId);
        }

        log.info("Deleted posture logs for user {} by date range [{} ~ {}]. Count: {}", targetUserId, start, end, deletedCount);

        return PostureDeleteResponseDto.successRange(deletedCount, startDate.toString(), endDate.toString());
    }

    // # 데이터 삭제 직후 오늘자 클라우드 대시보드 요약 통계를 실제 남은 건수/추이/부위별로 완전 동기화
    private void syncTodayStatsAfterDelete(String targetUserId) {
        clearStatsCache(targetUserId);
        if (!firebaseFirestoreService.isFirebaseEnabled()) return;
        LocalDateTime startTime = LocalDate.now().atStartOfDay();
        LocalDateTime endTime = LocalDate.now().atTime(LocalTime.MAX);
        PostureStatsResponseDto updatedDto = calculateLocalStats("day", targetUserId, startTime, endTime);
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

        if ("day".equalsIgnoreCase(normalizedPeriod) || normalizedPeriod.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
            // 해당 일자의 00시부터 23시까지 24시간 전체 (00시 ~ 23시)
            LocalDate targetDate = normalizedPeriod.matches("^\\d{4}-\\d{2}-\\d{2}$")
                    ? LocalDate.parse(normalizedPeriod)
                    : (startTime != null ? startTime.toLocalDate() : LocalDate.now());

            for (int h = 0; h < 24; h++) {
                String label = String.format("%02d시", h);
                String detailTime = String.format("%d월 %d일 %02d시", targetDate.getMonthValue(), targetDate.getDayOfMonth(), h);
                String key = String.format("%s-%02d", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")), h);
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
                                .goodCount(good)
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

        } else if ("month".equalsIgnoreCase(normalizedPeriod) || normalizedPeriod.matches("^\\d{4}-\\d{2}$")) {
            // 월간 (1일 ~ 말일 날짜 단위 표기 및 일평균 포인트 산출)
            YearMonth targetMonth = normalizedPeriod.matches("^\\d{4}-\\d{2}$") ? YearMonth.parse(normalizedPeriod) : YearMonth.from(startTime);
            int totalDays = targetMonth.lengthOfMonth();

            for (int d = 1; d <= totalDays; d++) {
                // 해당 일자 하루 전체의 통계 집계 (일평균 파란색 선용)
                long dayGoodTotal = 0;
                long dayBadTotal = 0;
                for (int h = 0; h < 24; h++) {
                    String key = String.format("%04d%02d%02d-%02d", targetMonth.getYear(), targetMonth.getMonthValue(), d, h);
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
                            targetMonth.getMonthValue(), d, h);
                    String key = String.format("%04d%02d%02d-%02d", targetMonth.getYear(), targetMonth.getMonthValue(), d, h);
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
                                .goodCount(good)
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
        Long vibrationCount = asLong(data.get("vibrationCount"), 0L);
        Double avgVisionAngle = asDouble(data.get("avgVisionAngle"), 0.0);
        Double avgSensorAngle = asDouble(data.get("avgSensorAngle"), 0.0);
        Long goodCount = asLong(data.get("goodCount"), 0L);
        Long badCount = asLong(data.get("badCount"), 0L);
        Long undetectedCount = asLong(data.get("undetectedCount"), 0L);
        long validTotal = goodCount + badCount;
        Double goodRate = validTotal > 0
                ? Math.round((goodCount * 100.0 / validTotal) * 10.0) / 10.0
                : 0.0;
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
                    Long gc = tpMap.get("goodCount") != null ? asLong(tpMap.get("goodCount"), null) : null;
                    Long bc = tpMap.get("badCount") != null ? asLong(tpMap.get("badCount"), null) : null;
                    Double gr = tpMap.get("goodRate") != null ? asDouble(tpMap.get("goodRate"), null) : null;
                    Double br = tpMap.get("badRate") != null ? asDouble(tpMap.get("badRate"), null) : null;
                    if (gr != null && br != null && (gr + br) > 0.0) {
                        double sum = gr + br;
                        gr = Math.round((gr * 100.0 / sum) * 10.0) / 10.0;
                        br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                    } else if (gr != null && br == null) {
                        br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                    } else if (gr == null && gc != null && bc != null && (gc + bc) > 0L) {
                        long vVal = gc + bc;
                        gr = Math.round((gc * 100.0 / vVal) * 10.0) / 10.0;
                        br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                    }
                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(asString(tpMap.get("label"), ""))
                            .goodRate(gr)
                            .badRate(br)
                            .goodCount(gc)
                            .badCount(bc)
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
            boolean hasM = false, hasA = false, hasE = false;
            Object tpDayObj = day.get("trendPoints");
            if (tpDayObj instanceof List<?> tpDayList && !tpDayList.isEmpty()) {
                for (int h = 0; h < Math.min(24, tpDayList.size()); h++) {
                    Object hpObj = tpDayList.get(h);
                    if (hpObj instanceof Map<?, ?> hpMap) {
                        boolean active = hpMap.get("goodRate") != null || hpMap.get("badRate") != null
                                || asLong(hpMap.get("goodCount"), 0L) > 0L || asLong(hpMap.get("badCount"), 0L) > 0L;
                        if (active) {
                            if (h < 12) hasM = true;
                            else if (h < 18) hasA = true;
                            else hasE = true;
                        }
                    }
                }
            } else if (tc > 0) {
                hasM = (m != null && m > 0);
                hasA = (a != null && a > 0);
                hasE = (e != null && e > 0);
            }
            if (m != null && (hasM || m > 0)) { sumMorning += m; mDays++; }
            if (a != null && (hasA || a > 0)) { sumAfternoon += a; aDays++; }
            if (e != null && (hasE || e > 0)) { sumEvening += e; eDays++; }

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
                        if (hp != null && (hp.get("goodRate") != null || hp.get("badRate") != null)) {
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
                    Long gc = null;
                    Long bc = null;

                    if (hasHourlyData && subHourly != null && h < subHourly.size()) {
                        Map<String, Object> hPoint = subHourly.get(h);
                        if (hPoint != null) {
                            gr = (hPoint.get("goodRate") != null) ? asDouble(hPoint.get("goodRate"), null) : null;
                            br = (hPoint.get("badRate") != null) ? asDouble(hPoint.get("badRate"), null) : null;
                            gc = asLong(hPoint.get("goodCount"), null);
                            bc = asLong(hPoint.get("badCount"), null);
                            if (gr != null && br != null && (gr + br) > 0.0) {
                                double sum = gr + br;
                                gr = Math.round((gr * 100.0 / sum) * 10.0) / 10.0;
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            } else if (gr != null && br == null) {
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            } else if (gr == null && gc != null && bc != null && (gc + bc) > 0L) {
                                long hv = gc + bc;
                                gr = Math.round((gc * 100.0 / hv) * 10.0) / 10.0;
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            }
                        }
                    } else if (!hasHourlyData && dayAvg != null && h == 12) {
                        // 세부 시간대 로그가 없는 과거 클라우드 데이터인 경우 정오(12시)에 일평균 수치를 부여하여 메인 추세선이 단절되지 않도록 보장
                        gr = dayAvg;
                        br = Math.max(0.0, Math.round((100.0 - dayAvg) * 10.0) / 10.0);
                        gc = (dData != null) ? asLong(dData.get("goodCount"), null) : null;
                        bc = (dData != null) ? asLong(dData.get("badCount"), null) : null;
                    }

                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(gr)
                            .badRate(br)
                            .goodCount(gc)
                            .badCount(bc)
                            .detailTime(detailTime)
                            .isMajorPoint(false)
                            .dailyAvgRate(dailyAvg)
                            .build());
                }
            }
        } else if ("month".equalsIgnoreCase(period) || period.matches("^\\d{4}-\\d{2}$")) {
            YearMonth targetMonth = period.matches("^\\d{4}-\\d{2}$") ? YearMonth.parse(period) : YearMonth.from(startTime);
            int totalDays = targetMonth.lengthOfMonth();

            for (int d = 1; d <= totalDays; d++) {
                String dKey = String.format("%04d-%02d-%02d", targetMonth.getYear(), targetMonth.getMonthValue(), d);
                Map<String, Object> dData = dateMap.get(dKey);

                Double dayAvg = null;
                List<Map<String, Object>> subHourly = null;
                if (dData != null) {
                    long dGood = asLong(dData.get("goodCount"), 0L);
                    long dBad = asLong(dData.get("badCount"), 0L);
                    long dValid = dGood + dBad;
                    if (dValid > 0) {
                        dayAvg = Math.round((dGood * 100.0 / dValid) * 10.0) / 10.0;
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
                        if (hp != null && (hp.get("goodRate") != null || hp.get("badRate") != null)) {
                            hasHourlyData = true;
                            break;
                        }
                    }
                }

                boolean isMajorDate = (d == 1 || d % 5 == 0 || d == totalDays);

                for (int h = 0; h < 24; h++) {
                    String label = (isMajorDate && h == 12) ? String.format("%d일", d) : "";
                    String detailTime = String.format("%d월 %d일 %02d시", targetMonth.getMonthValue(), d, h);
                    Double dailyAvg = (h == 12) ? dayAvg : null;

                    Double gr = null;
                    Double br = null;
                    Long gc = null;
                    Long bc = null;

                    if (hasHourlyData && subHourly != null && h < subHourly.size()) {
                        Map<String, Object> hPoint = subHourly.get(h);
                        if (hPoint != null) {
                            gr = (hPoint.get("goodRate") != null) ? asDouble(hPoint.get("goodRate"), null) : null;
                            br = (hPoint.get("badRate") != null) ? asDouble(hPoint.get("badRate"), null) : null;
                            gc = asLong(hPoint.get("goodCount"), null);
                            bc = asLong(hPoint.get("badCount"), null);
                            if (gr != null && br != null && (gr + br) > 0.0) {
                                double sum = gr + br;
                                gr = Math.round((gr * 100.0 / sum) * 10.0) / 10.0;
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            } else if (gr != null && br == null) {
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            } else if (gr == null && gc != null && bc != null && (gc + bc) > 0L) {
                                long hv = gc + bc;
                                gr = Math.round((gc * 100.0 / hv) * 10.0) / 10.0;
                                br = Math.max(0.0, Math.round((100.0 - gr) * 10.0) / 10.0);
                            }
                        }
                    } else if (!hasHourlyData && dayAvg != null && h == 12) {
                        // 세부 시간대 로그가 없는 과거 클라우드 데이터인 경우 정오(12시)에 일평균 수치를 부여하여 메인 추세선이 단절되지 않도록 보장
                        gr = dayAvg;
                        br = Math.max(0.0, Math.round((100.0 - dayAvg) * 10.0) / 10.0);
                        gc = (dData != null) ? asLong(dData.get("goodCount"), null) : null;
                        bc = (dData != null) ? asLong(dData.get("badCount"), null) : null;
                    }

                    trendPoints.add(PostureStatsResponseDto.TrendPointDto.builder()
                            .label(label)
                            .goodRate(gr)
                            .badRate(br)
                            .goodCount(gc)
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
