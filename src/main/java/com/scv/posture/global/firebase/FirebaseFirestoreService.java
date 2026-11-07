package com.scv.posture.global.firebase;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.SetOptions;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.entity.PostureLog;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class FirebaseFirestoreService {

    private final Firestore firestore;
    private final ExecutorService asyncExecutor = Executors.newFixedThreadPool(2);
    private volatile long quotaExhaustedUntilMs = 0L;

    public FirebaseFirestoreService(ObjectProvider<Firestore> firestoreProvider) {
        this.firestore = firestoreProvider.getIfAvailable();
        if (this.firestore != null) {
            log.info("[FirebaseFirestoreService] Firebase Cloud Firestore service is active.");
        } else {
            log.info("[FirebaseFirestoreService] Firebase Cloud Firestore is inactive (running with local/MariaDB storage).");
        }
    }

    @PreDestroy
    public void shutdown() {
        try {
            asyncExecutor.shutdown();
            if (!asyncExecutor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)) {
                asyncExecutor.shutdownNow();
            }
        } catch (Exception ignored) {}
    }

    public boolean isFirebaseEnabled() {
        if (System.currentTimeMillis() < quotaExhaustedUntilMs) {
            return false;
        }
        return this.firestore != null;
    }

    public void markQuotaExhausted() {
        this.quotaExhaustedUntilMs = System.currentTimeMillis() + (30 * 60 * 1000L);
        log.warn("[FirebaseFirestoreService] Firebase Firestore 일일 무료 쿼터가 초과되었습니다. 30분간 클라우드 요청을 일시 중단하고 로컬 DB 전용 모드로 동작합니다.");
    }

    private void checkQuotaException(Throwable t) {
        if (t == null) return;
        String msg = t.getMessage();
        if (msg != null && (msg.contains("RESOURCE_EXHAUSTED") || msg.contains("Quota exceeded") || msg.contains("quota exceeded"))) {
            markQuotaExhausted();
        } else if (t.getCause() != null) {
            checkQuotaException(t.getCause());
        }
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("firebaseEnabled", isFirebaseEnabled());
        status.put("mode", isFirebaseEnabled() ? "FIREBASE_CLOUD" : "LOCAL_RELATIONAL");
        status.put("collections", isFirebaseEnabled() ? new String[]{"users", "user_configs", "dashboard_stats"} : new String[]{});
        return status;
    }

    // # 사용자 프로필 Firestore 비동기 동기화
    public void syncUser(User user) {
        if (!isFirebaseEnabled() || user == null) return;

        asyncExecutor.submit(() -> {
            try {
                firestore.collection("users")
                        .document(user.getUserId())
                        .set(user.toFirestoreMap(), SetOptions.merge())
                        .get();
                log.debug("[FirebaseFirestoreService] Synced user '{}' to Firestore.", user.getUserId());
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to sync user to Firestore: {}", e.getMessage());
            }
        });
    }

    // # Firestore에서 사용자 계정 조회 (다른 기기 로그인 지원)
    public Optional<Map<String, Object>> findUser(String userIdOrEmail) {
        if (!isFirebaseEnabled() || userIdOrEmail == null || userIdOrEmail.isBlank()) {
            return Optional.empty();
        }

        try {
            String target = userIdOrEmail.trim();

            // 1. Document ID(userId)로 직접 조회
            DocumentSnapshot doc = firestore.collection("users").document(target).get().get();
            if (doc.exists() && doc.getData() != null) {
                return Optional.of(doc.getData());
            }

            // 2. email 필드로 쿼리 조회
            QuerySnapshot query = firestore.collection("users")
                    .whereEqualTo("email", target.toLowerCase())
                    .limit(1)
                    .get().get();
            if (!query.isEmpty() && query.getDocuments().get(0).getData() != null) {
                return Optional.of(query.getDocuments().get(0).getData());
            }
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to query user '{}' from Firestore: {}", userIdOrEmail, e.getMessage());
        }
        return Optional.empty();
    }

    // # Firestore에 해당 사용자(userId 또는 email)가 이미 존재하는지 확인 (중복 가입 방지)
    public boolean existsUser(String userIdOrEmail) {
        return findUser(userIdOrEmail).isPresent();
    }

    // # Firestore 문서 삭제 (계정 ID 변경 시 이전 문서 정리 등)
    public void deleteDocument(String collectionName, String docId) {
        if (!isFirebaseEnabled() || docId == null || docId.isBlank()) return;
        asyncExecutor.submit(() -> {
            try {
                firestore.collection(collectionName).document(docId).delete().get();
                log.debug("[FirebaseFirestoreService] Deleted doc '{}' from '{}'", docId, collectionName);
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to delete doc '{}': {}", docId, e.getMessage());
            }
        });
    }

    // # 사용자 설정 Firestore 비동기 동기화
    public void syncUserConfig(UserConfig config) {
        if (!isFirebaseEnabled() || config == null) return;

        asyncExecutor.submit(() -> {
            try {
                firestore.collection("user_configs")
                        .document(config.getUserId())
                        .set(config.toFirestoreMap(), SetOptions.merge())
                        .get();
                log.debug("[FirebaseFirestoreService] Synced userConfig for '{}' to Firestore.", config.getUserId());
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to sync userConfig to Firestore: {}", e.getMessage());
            }
        });
    }

    // # Firestore에서 사용자 설정 조회 (다른 기기 로그인 시 설정 동기화 지원)
    public Optional<Map<String, Object>> findUserConfig(String userId) {
        if (!isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        try {
            DocumentSnapshot doc = firestore.collection("user_configs").document(userId.trim()).get().get();
            if (doc.exists() && doc.getData() != null) {
                return Optional.of(doc.getData());
            }
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to query userConfig '{}' from Firestore: {}", userId, e.getMessage());
        }
        return Optional.empty();
    }

    // # 자세 측정 로그 Firestore 비동기 적재 (비용 및 일일 쓰기 한도 20,000회 보호를 위해 1초 단위 낱개 로그는 적재하지 않음)
    public void syncPostureLog(PostureLog logEntity) {
        // [비용 및 한도 보호] posture_logs 컬렉션 대신 dashboard_stats 일별 요약 통계만 적재합니다.
    }

    // # Firestore에서 특정 사용자의 자세 측정 로그 전체 조회 (다른 기기/환경 데이터 동기화 지원)
    public List<Map<String, Object>> fetchPostureLogsByUserId(String userId) {
        if (!isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return Collections.emptyList();
        }
        try {
            QuerySnapshot snapshot = firestore.collection("posture_logs")
                    .whereEqualTo("userId", userId.trim())
                    .get()
                    .get();
            if (snapshot.isEmpty()) {
                return Collections.emptyList();
            }
            List<Map<String, Object>> result = new ArrayList<>(snapshot.size());
            for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                result.add(doc.getData());
            }
            return result;
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to fetch posture_logs for '{}' from Firestore: {}", userId, e.getMessage());
            return Collections.emptyList();
        }
    }

    // # Firestore에서 특정 기간의 자세 측정 로그 비동기 삭제 (로컬 삭제 시 클라우드도 함께 정리)
    public void deletePostureLogsByRange(String userId, LocalDateTime start, LocalDateTime end) {
        if (!isFirebaseEnabled() || userId == null || userId.isBlank() || start == null || end == null) {
            return;
        }
        asyncExecutor.submit(() -> {
            try {
                QuerySnapshot snapshot = firestore.collection("posture_logs")
                        .whereEqualTo("userId", userId.trim())
                        .get()
                        .get();
                int deleted = 0;
                for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                    Object tsObj = doc.get("timestamp");
                    if (tsObj != null) {
                        try {
                            LocalDateTime ts = LocalDateTime.parse(tsObj.toString());
                            if (!ts.isBefore(start) && !ts.isAfter(end)) {
                                doc.getReference().delete();
                                deleted++;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
                log.debug("[FirebaseFirestoreService] Deleted {} posture_logs in range for user '{}'", deleted, userId);
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to delete posture_logs in range for '{}': {}", userId, e.getMessage());
            }
        });
    }

    // # Firestore에서 특정 사용자의 일별 요약 통계 조회
    public Optional<Map<String, Object>> findDashboardStats(String userId, String dateStr) {
        if (!isFirebaseEnabled() || userId == null || userId.isBlank() || dateStr == null || dateStr.isBlank()) {
            return Optional.empty();
        }
        try {
            String docId = userId.trim() + "_" + dateStr.trim();
            DocumentSnapshot doc = firestore.collection("dashboard_stats").document(docId).get().get();
            if (doc.exists() && doc.getData() != null) {
                return Optional.of(doc.getData());
            }
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to query dashboard_stats '{}' from Firestore: {}", userId, e.getMessage());
        }
        return Optional.empty();
    }

    // # Firestore에서 특정 기간 범위의 일별 요약 통계 목록 조회 (최근 7일, 이번달 등)
    public List<Map<String, Object>> fetchDashboardStatsRange(String userId, LocalDate startDate, LocalDate endDate) {
        if (!isFirebaseEnabled() || userId == null || userId.isBlank() || startDate == null || endDate == null) {
            return Collections.emptyList();
        }
        try {
            List<Map<String, Object>> result = new ArrayList<>();
            LocalDate cur = startDate;
            while (!cur.isAfter(endDate)) {
                String docId = userId.trim() + "_" + cur.toString();
                try {
                    DocumentSnapshot doc = firestore.collection("dashboard_stats").document(docId).get().get();
                    if (doc.exists() && doc.getData() != null) {
                        result.add(doc.getData());
                    }
                } catch (Exception ignored) {}
                cur = cur.plusDays(1);
            }
            return result;
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to query dashboard_stats range for '{}': {}", userId, e.getMessage());
            return Collections.emptyList();
        }
    }

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (오늘 날짜 기본)
    public java.util.concurrent.Future<?> syncDashboardStats(String userId, String period, PostureStatsResponseDto stats) {
        String todayStr = LocalDate.now().toString();
        return syncDashboardStats(userId, todayStr, period, stats, false);
    }

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (지정 날짜 지원 - 과거 데이터 동기화용)
    public java.util.concurrent.Future<?> syncDashboardStats(String userId, String targetDateStr, String period, PostureStatsResponseDto stats) {
        return syncDashboardStats(userId, targetDateStr, period, stats, false);
    }

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (기존 클라우드 문서 보호 지원)
    public java.util.concurrent.Future<?> syncDashboardStats(String userId, String targetDateStr, String period, PostureStatsResponseDto stats, boolean allowDowngrade) {
        if (!isFirebaseEnabled() || userId == null || stats == null) return java.util.concurrent.CompletableFuture.completedFuture(null);

        return asyncExecutor.submit(() -> {
            try {
                String dateStr = (targetDateStr != null && !targetDateStr.isBlank()) ? targetDateStr.trim() : LocalDate.now().toString();
                String docId = userId + "_" + dateStr;

                // 기존 클라우드 문서가 존재하는 경우 시간대별 데이터 병합 (다중 기기 측정 데이터 보존 및 누적)
                DocumentSnapshot existingDoc = null;
                try {
                    existingDoc = firestore.collection("dashboard_stats").document(docId).get().get();
                } catch (Exception ignored) {}

                List<Map<String, Object>> trendList = new ArrayList<>();
                long finalGoodCount = stats.getGoodCount() != null ? stats.getGoodCount() : 0L;
                long finalBadCount = stats.getBadCount() != null ? stats.getBadCount() : 0L;
                long finalUndetectedCount = stats.getUndetectedCount() != null ? stats.getUndetectedCount() : 0L;
                long finalVibCount = stats.getTotalVibrationCount() != null ? stats.getTotalVibrationCount() : 0L;
                Map<String, Long> finalBadParts = new HashMap<>();
                if (stats.getBadPartCounts() != null) {
                    finalBadParts.putAll(stats.getBadPartCounts());
                }
                Map<String, Long> finalVibParts = new HashMap<>();
                if (stats.getVibrationPartCounts() != null) {
                    finalVibParts.putAll(stats.getVibrationPartCounts());
                }

                if (!allowDowngrade && existingDoc != null && existingDoc.exists() && existingDoc.getData() != null) {
                    // 1. 시간대별(24시간) 추이 병합
                    Object existingTpObj = existingDoc.get("trendPoints");
                    List<Map<String, Object>> existingTpList = (existingTpObj instanceof List) ? (List<Map<String, Object>>) existingTpObj : null;
                    List<PostureStatsResponseDto.TrendPointDto> newTpList = stats.getTrendPoints();

                    if (existingTpList != null && newTpList != null && existingTpList.size() == 24 && newTpList.size() == 24) {
                        long mergedGood = 0L;
                        long mergedBad = 0L;
                        for (int h = 0; h < 24; h++) {
                            Map<String, Object> exTp = existingTpList.get(h);
                            PostureStatsResponseDto.TrendPointDto nwTp = newTpList.get(h);

                            long exG = exTp != null ? asLong(exTp.get("goodCount"), 0L) : 0L;
                            long exB = exTp != null ? asLong(exTp.get("badCount"), 0L) : 0L;
                            long nwG = nwTp != null && nwTp.getGoodCount() != null ? nwTp.getGoodCount() : 0L;
                            long nwB = nwTp != null && nwTp.getBadCount() != null ? nwTp.getBadCount() : 0L;

                            long hG = Math.max(exG, nwG);
                            long hB = Math.max(exB, nwB);
                            long hValid = hG + hB;

                            mergedGood += hG;
                            mergedBad += hB;

                            Map<String, Object> tpMap = new HashMap<>();
                            String label = (nwTp != null && nwTp.getLabel() != null) ? nwTp.getLabel() : String.format("%02d시", h);
                            String detailTime = (nwTp != null && nwTp.getDetailTime() != null) ? nwTp.getDetailTime() : (exTp != null ? asString(exTp.get("detailTime"), null) : null);

                            tpMap.put("label", label);
                            tpMap.put("detailTime", detailTime);
                            tpMap.put("goodCount", hG);
                            tpMap.put("badCount", hB);
                            if (hValid > 0) {
                                tpMap.put("goodRate", Math.round((hG * 100.0 / hValid) * 10.0) / 10.0);
                                tpMap.put("badRate", Math.round((hB * 100.0 / hValid) * 10.0) / 10.0);
                                tpMap.put("isMajorPoint", true);
                            } else {
                                tpMap.put("goodRate", null);
                                tpMap.put("badRate", null);
                                tpMap.put("isMajorPoint", false);
                            }
                            trendList.add(tpMap);
                        }
                        finalGoodCount = mergedGood;
                        finalBadCount = mergedBad;
                        Long exUndet = existingDoc.getLong("undetectedCount");
                        if (exUndet != null) finalUndetectedCount = Math.max(exUndet, finalUndetectedCount);
                        Long exVib = existingDoc.getLong("vibrationCount");
                        if (exVib != null) finalVibCount = Math.max(exVib, finalVibCount);

                        // 부위별 병합
                        Object exBpObj = existingDoc.get("badPartCounts");
                        if (exBpObj instanceof Map<?, ?> exBp) {
                            for (Map.Entry<?, ?> e : exBp.entrySet()) {
                                String k = e.getKey().toString();
                                long v = asLong(e.getValue(), 0L);
                                finalBadParts.put(k, Math.max(finalBadParts.getOrDefault(k, 0L), v));
                            }
                        }
                        Object exVpObj = existingDoc.get("vibrationPartCounts");
                        if (exVpObj instanceof Map<?, ?> exVp) {
                            for (Map.Entry<?, ?> e : exVp.entrySet()) {
                                String k = e.getKey().toString();
                                long v = asLong(e.getValue(), 0L);
                                finalVibParts.put(k, Math.max(finalVibParts.getOrDefault(k, 0L), v));
                            }
                        }
                    }
                }

                if (trendList.isEmpty() && stats.getTrendPoints() != null) {
                    for (PostureStatsResponseDto.TrendPointDto tp : stats.getTrendPoints()) {
                        Map<String, Object> tpMap = new HashMap<>();
                        tpMap.put("label", tp.getLabel());
                        tpMap.put("goodRate", tp.getGoodRate());
                        tpMap.put("badRate", tp.getBadRate());
                        tpMap.put("goodCount", tp.getGoodCount());
                        tpMap.put("badCount", tp.getBadCount());
                        tpMap.put("detailTime", tp.getDetailTime());
                        tpMap.put("isMajorPoint", tp.getIsMajorPoint());
                        tpMap.put("dailyAvgRate", tp.getDailyAvgRate());
                        trendList.add(tpMap);
                    }
                }

                long finalValid = finalGoodCount + finalBadCount;
                long finalTotal = finalValid + finalUndetectedCount;
                double finalRate = finalValid > 0 ? Math.round((finalGoodCount * 100.0 / finalValid) * 10.0) / 10.0 : 0.0;
                String finalFormattedTime = formatMeasurementSeconds(finalTotal);

                Map<String, Object> map = new HashMap<>();
                map.put("userId", userId);
                map.put("period", period != null ? period : "day");
                map.put("date", dateStr);
                map.put("totalCount", finalTotal);
                map.put("goodPostureRate", finalRate);
                map.put("formattedTime", finalFormattedTime);
                map.put("totalMeasurementSeconds", finalTotal);
                map.put("goodCount", finalGoodCount);
                map.put("badCount", finalBadCount);
                map.put("undetectedCount", finalUndetectedCount);
                map.put("vibrationCount", finalVibCount);
                map.put("avgVisionAngle", stats.getAvgVisionAngle());
                map.put("avgSensorAngle", stats.getAvgSensorAngle());
                map.put("morningGoodRate", stats.getMorningGoodRate());
                map.put("afternoonGoodRate", stats.getAfternoonGoodRate());
                map.put("eveningGoodRate", stats.getEveningGoodRate());
                map.put("badPartCounts", finalBadParts);
                map.put("vibrationPartCounts", finalVibParts);
                map.put("trendPoints", trendList);
                map.put("lastUpdated", LocalDateTime.now().toString());

                // 1. dashboard_stats 컬렉션에 날짜별 요약 적재 (예: user1_2026-11-06)
                firestore.collection("dashboard_stats")
                        .document(docId)
                        .set(map, SetOptions.merge())
                        .get();

                // 2. 오늘 날짜인 경우 users 컬렉션에도 최신 통계 요약 즉시 반영
                if (LocalDate.now().toString().equals(dateStr)) {
                    Map<String, Object> userSummary = new HashMap<>();
                    userSummary.put("lastActiveAt", LocalDateTime.now().toString());
                    userSummary.put("todayGoodPostureRate", finalRate);
                    userSummary.put("todayMeasurementTime", finalFormattedTime);

                    firestore.collection("users")
                            .document(userId)
                            .set(userSummary, SetOptions.merge())
                            .get();
                }

                log.debug("[FirebaseFirestoreService] Synced dashboard_stats for '{}' to Firestore.", docId);
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to sync dashboard_stats to Firestore: {}", e.getMessage());
            }
        });
    }

    private long asLong(Object val, long defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).longValue();
        try {
            return Long.parseLong(val.toString());
        } catch (Exception e) {
            return defaultVal;
        }
    }

    private String asString(Object val, String defaultVal) {
        return (val != null && !val.toString().isBlank()) ? val.toString() : defaultVal;
    }

    private String formatMeasurementSeconds(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remaining = seconds % 60;
        StringBuilder sb = new StringBuilder();
        if (hours > 0) sb.append(hours).append("시간 ");
        if (minutes > 0 || hours > 0) sb.append(minutes).append("분 ");
        sb.append(remaining).append("초");
        return sb.toString();
    }
}
