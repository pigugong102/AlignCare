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
        status.put("collections", isFirebaseEnabled() ? new String[]{"users", "user_configs", "posture_logs"} : new String[]{});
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

    // # 자세 측정 로그 Firestore 비동기 적재 (기기 간 ID 충돌 방지를 위해 userId_timestamp 복합 문서 ID 사용)
    public void syncPostureLog(PostureLog logEntity) {
        if (!isFirebaseEnabled() || logEntity == null) return;

        asyncExecutor.submit(() -> {
            try {
                LocalDateTime ts = logEntity.getTimestamp() != null ? logEntity.getTimestamp() : LocalDateTime.now();
                String normalizedTs = ts.withNano(0).toString().replace(":", "-");
                String uid = (logEntity.getUserId() != null && !logEntity.getUserId().isBlank()) ? logEntity.getUserId() : "user1";
                String docId = uid + "_" + normalizedTs;

                firestore.collection("posture_logs")
                        .document(docId)
                        .set(logEntity.toFirestoreMap(), SetOptions.merge())
                        .get();
            } catch (Exception e) {
                log.debug("[FirebaseFirestoreService] Failed to sync posture log to Firestore: {}", e.getMessage());
            }
        });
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
        return syncDashboardStats(userId, todayStr, period, stats);
    }

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (지정 날짜 지원 - 과거 데이터 동기화용)
    public java.util.concurrent.Future<?> syncDashboardStats(String userId, String targetDateStr, String period, PostureStatsResponseDto stats) {
        if (!isFirebaseEnabled() || userId == null || stats == null) return java.util.concurrent.CompletableFuture.completedFuture(null);

        return asyncExecutor.submit(() -> {
            try {
                String dateStr = (targetDateStr != null && !targetDateStr.isBlank()) ? targetDateStr.trim() : LocalDate.now().toString();
                String docId = userId + "_" + dateStr;

                Map<String, Object> map = new HashMap<>();
                map.put("userId", userId);
                map.put("period", period != null ? period : "day");
                map.put("date", dateStr);
                map.put("totalCount", stats.getTotalCount());
                map.put("goodPostureRate", stats.getGoodPostureRate());
                map.put("formattedTime", stats.getFormattedMeasurementTime());
                map.put("totalMeasurementSeconds", stats.getTotalMeasurementSeconds());
                map.put("goodCount", stats.getGoodCount());
                map.put("badCount", stats.getBadCount());
                map.put("undetectedCount", stats.getUndetectedCount());
                map.put("vibrationCount", stats.getTotalVibrationCount());
                map.put("avgVisionAngle", stats.getAvgVisionAngle());
                map.put("avgSensorAngle", stats.getAvgSensorAngle());
                map.put("morningGoodRate", stats.getMorningGoodRate());
                map.put("afternoonGoodRate", stats.getAfternoonGoodRate());
                map.put("eveningGoodRate", stats.getEveningGoodRate());
                map.put("badPartCounts", stats.getBadPartCounts());
                map.put("vibrationPartCounts", stats.getVibrationPartCounts());

                if (stats.getTrendPoints() != null) {
                    List<Map<String, Object>> trendList = new ArrayList<>();
                    for (PostureStatsResponseDto.TrendPointDto tp : stats.getTrendPoints()) {
                        Map<String, Object> tpMap = new HashMap<>();
                        tpMap.put("label", tp.getLabel());
                        tpMap.put("goodRate", tp.getGoodRate());
                        tpMap.put("badRate", tp.getBadRate());
                        tpMap.put("badCount", tp.getBadCount());
                        tpMap.put("detailTime", tp.getDetailTime());
                        tpMap.put("isMajorPoint", tp.getIsMajorPoint());
                        tpMap.put("dailyAvgRate", tp.getDailyAvgRate());
                        trendList.add(tpMap);
                    }
                    map.put("trendPoints", trendList);
                }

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
                    userSummary.put("todayGoodPostureRate", stats.getGoodPostureRate());
                    userSummary.put("todayMeasurementTime", stats.getFormattedMeasurementTime());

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
}
