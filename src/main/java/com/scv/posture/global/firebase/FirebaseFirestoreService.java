package com.scv.posture.global.firebase;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.SetOptions;
import com.google.cloud.firestore.WriteBatch;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class FirebaseFirestoreService {

    private static final String DEVICE_ID = initDeviceId();

    private static String initDeviceId() {
        String comp = System.getenv("COMPUTERNAME");
        if (comp == null || comp.isBlank()) {
            comp = System.getenv("HOSTNAME");
        }
        String user = System.getProperty("user.name");
        String base = (comp != null && !comp.isBlank() ? comp : "PC") + "_" + (user != null && !user.isBlank() ? user : "USER");
        return base.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    public static String getDeviceId() {
        return DEVICE_ID;
    }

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

    private boolean isValidDocId(String docId) {
        return docId != null && !docId.isBlank() && !docId.contains("/");
    }

    private boolean isValidUserDoc(Map<String, Object> data) {
        if (data == null) return false;
        return hasNonBlankField(data, "email")
                || hasNonBlankField(data, "name")
                || hasNonBlankField(data, "password")
                || hasNonBlankField(data, "firebaseUid");
    }

    private boolean hasNonBlankField(Map<String, Object> data, String key) {
        Object val = data.get(key);
        return val != null && !val.toString().isBlank();
    }

    // # 사용자 프로필 Firestore 비동기 동기화
    public void syncUser(User user) {
        if (!isFirebaseEnabled() || user == null || !isValidDocId(user.getUserId())) return;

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

            // 1. Document ID(userId)로 직접 조회 (대소문자 정확히 일치, '/' 포함 경로 거부)
            if (isValidDocId(target)) {
                DocumentSnapshot doc = firestore.collection("users").document(target).get().get();
                if (doc.exists() && isValidUserDoc(doc.getData())) {
                    Map<String, Object> result = new HashMap<>(doc.getData());
                    result.putIfAbsent("userId", doc.getId());
                    return Optional.of(result);
                }
            }

            // 2. email 필드로 쿼리 조회 (대소문자 정확히 일치)
            QuerySnapshot query = firestore.collection("users")
                    .whereEqualTo("email", target)
                    .limit(1)
                    .get().get();
            if (!query.isEmpty()) {
                QueryDocumentSnapshot doc = query.getDocuments().get(0);
                if (isValidUserDoc(doc.getData())) {
                    Map<String, Object> result = new HashMap<>(doc.getData());
                    result.putIfAbsent("userId", doc.getId());
                    return Optional.of(result);
                }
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

    // # Firestore 전체 사용자 목록 조회 (사용자별 벤치마크 및 랭킹 산출용)
    public List<Map<String, Object>> fetchAllUsers() {
        if (!isFirebaseEnabled()) {
            return Collections.emptyList();
        }
        try {
            QuerySnapshot snapshot = firestore.collection("users").get().get();
            if (snapshot.isEmpty()) {
                return Collections.emptyList();
            }
            List<Map<String, Object>> list = new ArrayList<>(snapshot.size());
            for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                Map<String, Object> data = new HashMap<>(doc.getData());
                data.put("userId", doc.getId());
                list.add(data);
            }
            return list;
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to fetch all users from Firestore: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    // # Firestore 문서 삭제 (계정 ID 변경 시 이전 문서 정리 등)
    public void deleteDocument(String collectionName, String docId) {
        if (!isFirebaseEnabled() || !isValidDocId(docId)) return;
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

    // # Firestore 배치 일괄 등록 (최대 450건 단위 WriteBatch 커밋 - 일일 쿼리 제한/네트워크 라운드트립 방지)
    public void batchSetDocuments(String collectionName, Map<String, Map<String, Object>> documents) {
        if (!isFirebaseEnabled() || documents == null || documents.isEmpty()) return;
        try {
            List<Map.Entry<String, Map<String, Object>>> entries = new ArrayList<>(documents.entrySet());
            int batchSize = 450;
            for (int i = 0; i < entries.size(); i += batchSize) {
                WriteBatch batch = firestore.batch();
                int end = Math.min(i + batchSize, entries.size());
                for (int j = i; j < end; j++) {
                    Map.Entry<String, Map<String, Object>> entry = entries.get(j);
                    String docId = entry.getKey();
                    Map<String, Object> data = entry.getValue();
                    if (isValidDocId(docId) && data != null) {
                        batch.set(firestore.collection(collectionName).document(docId), data, SetOptions.merge());
                    }
                }
                batch.commit().get();
                log.info("[FirebaseFirestoreService] Batch committed {} documents to '{}'", (end - i), collectionName);
            }
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to batch commit to '{}': {}", collectionName, e.getMessage());
        }
    }

    // # 사용자 설정 Firestore 비동기 동기화
    public void syncUserConfig(UserConfig config) {
        if (!isFirebaseEnabled() || config == null || !isValidDocId(config.getUserId())) return;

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
        if (!isFirebaseEnabled() || !isValidDocId(userId)) {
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
        if (!isFirebaseEnabled() || !isValidDocId(userId) || !isValidDocId(dateStr)) {
            return Optional.empty();
        }
        try {
            String docId = userId.trim() + "_" + dateStr.trim();
            if (!isValidDocId(docId)) return Optional.empty();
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

    // # Firestore에서 특정 기간 범위의 일별 요약 통계 문서 비동기 삭제 (기간 삭제/최근 삭제 연동)
    public void deleteDashboardStatsByDateRange(String userId, LocalDate startDate, LocalDate endDate) {
        if (!isFirebaseEnabled() || !isValidDocId(userId) || startDate == null || endDate == null) {
            return;
        }
        String uid = userId.trim();
        asyncExecutor.submit(() -> {
            try {
                QuerySnapshot snapshot = firestore.collection("dashboard_stats")
                        .whereEqualTo("userId", uid)
                        .get()
                        .get();
                int deleted = 0;
                for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                    Object dateObj = doc.get("date");
                    if (dateObj == null) continue;
                    try {
                        LocalDate d = LocalDate.parse(dateObj.toString().trim());
                        if (!d.isBefore(startDate) && !d.isAfter(endDate)) {
                            doc.getReference().delete().get();
                            deleted++;
                        }
                    } catch (Exception ignored) {
                    }
                }
                log.debug("[FirebaseFirestoreService] Deleted {} dashboard_stats docs in range for user '{}'", deleted, uid);
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to delete dashboard_stats range for '{}': {}", uid, e.getMessage());
            }
        });
    }

    // # Firestore에서 특정 기간 범위의 일별 요약 통계 목록 조회 (최근 7일, 이번달 등)
    public List<Map<String, Object>> fetchDashboardStatsRange(String userId, LocalDate startDate, LocalDate endDate) {
        if (!isFirebaseEnabled() || !isValidDocId(userId) || startDate == null || endDate == null) {
            return new ArrayList<>();
        }
        try {
            long days = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate);
            // 3일 초과인 경우 (최근 7일, 이번달 등) 일자별 수십 회의 개별 HTTP 왕복 대신 단일 whereEqualTo 쿼리로 1번에 초고속 조회
            if (days > 3) {
                QuerySnapshot snapshot = firestore.collection("dashboard_stats")
                        .whereEqualTo("userId", userId.trim())
                        .get().get();
                if (snapshot.isEmpty()) {
                    return new ArrayList<>();
                }
                List<Map<String, Object>> result = new ArrayList<>();
                for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                    Map<String, Object> data = doc.getData();
                    Object dateObj = data.get("date");
                    if (dateObj == null) continue;
                    try {
                        LocalDate d = LocalDate.parse(dateObj.toString().trim());
                        if (!d.isBefore(startDate) && !d.isAfter(endDate)) {
                            result.add(data);
                        }
                    } catch (Exception ignored) {
                    }
                }
                return result;
            }

            List<Map<String, Object>> result = new ArrayList<>();
            LocalDate cur = startDate;
            while (!cur.isAfter(endDate)) {
                String docId = userId.trim() + "_" + cur.toString();
                try {
                    DocumentSnapshot doc = firestore.collection("dashboard_stats").document(docId).get().get();
                    if (doc.exists() && doc.getData() != null) {
                        result.add(doc.getData());
                    }
                } catch (Exception e) {
                    checkQuotaException(e);
                    log.debug("[FirebaseFirestoreService] Failed to fetch dashboard_stats doc '{}': {}", docId, e.getMessage());
                }
                cur = cur.plusDays(1);
            }
            return result;
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to query dashboard_stats range for '{}': {}", userId, e.getMessage());
            return new ArrayList<>();
        }
    }

    // # Firestore 전체 사용자의 일별 대시보드 통계 목록 조회 (벤치마크 및 통계 비교용)
    public List<Map<String, Object>> fetchAllDashboardStats(String dateStr) {
        if (!isFirebaseEnabled()) {
            return Collections.emptyList();
        }
        try {
            QuerySnapshot snapshot;
            if (dateStr != null && !dateStr.isBlank()) {
                snapshot = firestore.collection("dashboard_stats")
                        .whereEqualTo("date", dateStr.trim())
                        .get().get();
            } else {
                snapshot = firestore.collection("dashboard_stats")
                        .limit(500)
                        .get().get();
            }
            if (snapshot.isEmpty()) {
                return Collections.emptyList();
            }
            List<Map<String, Object>> result = new ArrayList<>(snapshot.size());
            for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                Map<String, Object> data = new HashMap<>(doc.getData());
                data.put("docId", doc.getId());
                result.add(data);
            }
            return result;
        } catch (Exception e) {
            checkQuotaException(e);
            log.warn("[FirebaseFirestoreService] Failed to fetch all dashboard_stats from Firestore: {}", e.getMessage());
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

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (기존 클라우드 문서 보호 및 다중 기기 독립 병합 지원)
    public java.util.concurrent.Future<?> syncDashboardStats(String userId, String targetDateStr, String period, PostureStatsResponseDto stats, boolean allowDowngrade) {
        if (!isFirebaseEnabled() || !isValidDocId(userId) || stats == null) return java.util.concurrent.CompletableFuture.completedFuture(null);

        return asyncExecutor.submit(() -> {
            try {
                String cleanUserId = userId.trim();
                String dateStr = (targetDateStr != null && !targetDateStr.isBlank()) ? targetDateStr.trim() : LocalDate.now().toString();
                String docId = cleanUserId + "_" + dateStr;
                if (!isValidDocId(docId)) return;
                String myDeviceId = getDeviceId();

                // 1. 기존 클라우드 문서 읽기 (읽기 실패 시 빈 맵으로 덮어쓰지 않도록 즉시 중단)
                DocumentSnapshot existingDoc;
                try {
                    existingDoc = firestore.collection("dashboard_stats").document(docId).get().get();
                } catch (Exception readEx) {
                    checkQuotaException(readEx);
                    log.warn("[FirebaseFirestoreService] Aborting syncDashboardStats for '{}' due to read failure: {}", docId, readEx.getMessage());
                    return;
                }

                // 2. 기존 devices 맵 복원 (다중 기기 측정 분리 보존)
                Map<String, Object> devicesMap = new HashMap<>();
                if (existingDoc != null && existingDoc.exists() && existingDoc.getData() != null) {
                    Object existingDevObj = existingDoc.get("devices");
                    if (existingDevObj instanceof Map<?, ?> exDev) {
                        for (Map.Entry<?, ?> entry : exDev.entrySet()) {
                            if (entry.getKey() != null && entry.getValue() instanceof Map<?, ?>) {
                                devicesMap.put(entry.getKey().toString(), new HashMap<>((Map<String, Object>) entry.getValue()));
                            }
                        }
                    } else {
                        // 레거시 문서 호환: devices 맵이 없었던 기존 문서의 데이터를 별도 기기 슬롯으로 보존
                        long exTotal = asLong(existingDoc.get("totalCount"), 0L);
                        if (exTotal > 0) {
                            String legacyDevId = asString(existingDoc.get("deviceId"), "legacy_device");
                            Map<String, Object> legacyDevMap = new HashMap<>();
                            legacyDevMap.put("deviceId", legacyDevId);
                            legacyDevMap.put("totalCount", exTotal);
                            legacyDevMap.put("totalMeasurementSeconds", asLong(existingDoc.get("totalMeasurementSeconds"), exTotal));
                            legacyDevMap.put("goodCount", asLong(existingDoc.get("goodCount"), 0L));
                            legacyDevMap.put("badCount", asLong(existingDoc.get("badCount"), 0L));
                            legacyDevMap.put("undetectedCount", asLong(existingDoc.get("undetectedCount"), 0L));
                            legacyDevMap.put("vibrationCount", asLong(existingDoc.get("vibrationCount"), 0L));
                            legacyDevMap.put("avgVisionAngle", asDouble(existingDoc.get("avgVisionAngle"), 0.0));
                            legacyDevMap.put("avgSensorAngle", asDouble(existingDoc.get("avgSensorAngle"), 0.0));
                            legacyDevMap.put("morningGoodRate", asDouble(existingDoc.get("morningGoodRate"), 0.0));
                            legacyDevMap.put("afternoonGoodRate", asDouble(existingDoc.get("afternoonGoodRate"), 0.0));
                            legacyDevMap.put("eveningGoodRate", asDouble(existingDoc.get("eveningGoodRate"), 0.0));
                            legacyDevMap.put("badPartCounts", existingDoc.get("badPartCounts"));
                            legacyDevMap.put("vibrationPartCounts", existingDoc.get("vibrationPartCounts"));
                            legacyDevMap.put("trendPoints", existingDoc.get("trendPoints"));
                            devicesMap.put(legacyDevId, legacyDevMap);
                        }
                    }
                }

                // 3. 현재 기기(myDeviceId)의 최신 데이터 맵 빌드
                List<Map<String, Object>> myTrendList = new ArrayList<>();
                if (stats.getTrendPoints() != null) {
                    for (PostureStatsResponseDto.TrendPointDto tp : stats.getTrendPoints()) {
                        Map<String, Object> tpMap = new HashMap<>();
                        tpMap.put("label", tp.getLabel());
                        tpMap.put("goodRate", tp.getGoodRate());
                        tpMap.put("badRate", tp.getBadRate());
                        tpMap.put("goodCount", tp.getGoodCount() != null ? tp.getGoodCount() : 0L);
                        tpMap.put("badCount", tp.getBadCount() != null ? tp.getBadCount() : 0L);
                        tpMap.put("detailTime", tp.getDetailTime());
                        tpMap.put("isMajorPoint", tp.getIsMajorPoint());
                        tpMap.put("dailyAvgRate", tp.getDailyAvgRate());
                        myTrendList.add(tpMap);
                    }
                }

                long myTotal = stats.getTotalCount() != null ? stats.getTotalCount() : 0L;
                long myGood = stats.getGoodCount() != null ? stats.getGoodCount() : 0L;
                long myBad = stats.getBadCount() != null ? stats.getBadCount() : 0L;
                long myUndetected = stats.getUndetectedCount() != null ? stats.getUndetectedCount() : 0L;
                long myVib = stats.getTotalVibrationCount() != null ? stats.getTotalVibrationCount() : 0L;

                Map<String, Object> myDevData = new HashMap<>();
                myDevData.put("deviceId", myDeviceId);
                myDevData.put("totalCount", myTotal);
                myDevData.put("totalMeasurementSeconds", myTotal);
                myDevData.put("goodCount", myGood);
                myDevData.put("badCount", myBad);
                myDevData.put("undetectedCount", myUndetected);
                myDevData.put("vibrationCount", myVib);
                myDevData.put("avgVisionAngle", stats.getAvgVisionAngle());
                myDevData.put("avgSensorAngle", stats.getAvgSensorAngle());
                myDevData.put("morningGoodRate", stats.getMorningGoodRate());
                myDevData.put("afternoonGoodRate", stats.getAfternoonGoodRate());
                myDevData.put("eveningGoodRate", stats.getEveningGoodRate());
                myDevData.put("badPartCounts", stats.getBadPartCounts() != null ? stats.getBadPartCounts() : Collections.emptyMap());
                myDevData.put("vibrationPartCounts", stats.getVibrationPartCounts() != null ? stats.getVibrationPartCounts() : Collections.emptyMap());
                myDevData.put("trendPoints", myTrendList);
                myDevData.put("lastUpdated", LocalDateTime.now().toString());

                // 만약 allowDowngrade가 false이고 이미 myDeviceId 데이터가 더 큰 값이 있으면 보호
                if (!allowDowngrade && devicesMap.containsKey(myDeviceId)) {
                    Object prevObj = devicesMap.get(myDeviceId);
                    if (prevObj instanceof Map<?, ?> prevMyDev) {
                        long prevTotal = asLong(prevMyDev.get("totalCount"), 0L);
                        if (prevTotal > myTotal) {
                            myDevData = new HashMap<>((Map<String, Object>) prevMyDev);
                        }
                    }
                }

                // 현재 기기 데이터 등록
                devicesMap.put(myDeviceId, myDevData);

                // 4. 모든 기기(devicesMap)의 데이터 합산하여 루트 통계 산출
                long rootGood = 0L;
                long rootBad = 0L;
                long rootUndetected = 0L;
                long rootVib = 0L;
                long rootTotal = 0L;
                double sumVisionWeight = 0.0;
                double sumSensorWeight = 0.0;
                long totalAngleCount = 0L;

                Map<String, Long> rootBadParts = new LinkedHashMap<>();
                rootBadParts.put("turtleNeck", 0L);
                rootBadParts.put("trunkFlexion", 0L);
                rootBadParts.put("roundShoulder", 0L);
                rootBadParts.put("leftShoulder", 0L);
                rootBadParts.put("rightShoulder", 0L);

                Map<String, Long> rootVibParts = new LinkedHashMap<>();
                rootVibParts.put("turtleNeck", 0L);
                rootVibParts.put("trunkFlexion", 0L);
                rootVibParts.put("roundShoulder", 0L);
                rootVibParts.put("leftShoulder", 0L);
                rootVibParts.put("rightShoulder", 0L);

                long[] hourlyGood = new long[24];
                long[] hourlyBad = new long[24];
                String[] hourlyDetail = new String[24];
                String[] hourlyLabel = new String[24];

                for (Map.Entry<String, Object> devEntry : devicesMap.entrySet()) {
                    if (!(devEntry.getValue() instanceof Map<?, ?>)) continue;
                    Map<String, Object> d = (Map<String, Object>) devEntry.getValue();

                    long dG = asLong(d.get("goodCount"), 0L);
                    long dB = asLong(d.get("badCount"), 0L);
                    long dU = asLong(d.get("undetectedCount"), 0L);
                    long dV = asLong(d.get("vibrationCount"), 0L);
                    long dT = asLong(d.get("totalCount"), dG + dB + dU);

                    rootGood += dG;
                    rootBad += dB;
                    rootUndetected += dU;
                    rootVib += dV;
                    rootTotal += dT;

                    Double va = asDouble(d.get("avgVisionAngle"), 0.0);
                    Double sa = asDouble(d.get("avgSensorAngle"), 0.0);
                    if (dT > 0 && va != null && sa != null) {
                        sumVisionWeight += (va * dT);
                        sumSensorWeight += (sa * dT);
                        totalAngleCount += dT;
                    }

                    // 부위별 집계
                    Object bpObj = d.get("badPartCounts");
                    if (bpObj instanceof Map<?, ?> bpMap) {
                        for (Map.Entry<?, ?> e : bpMap.entrySet()) {
                            if (e.getKey() != null) {
                                String k = e.getKey().toString();
                                rootBadParts.put(k, rootBadParts.getOrDefault(k, 0L) + asLong(e.getValue(), 0L));
                            }
                        }
                    }
                    Object vpObj = d.get("vibrationPartCounts");
                    if (vpObj instanceof Map<?, ?> vpMap) {
                        for (Map.Entry<?, ?> e : vpMap.entrySet()) {
                            if (e.getKey() != null) {
                                String k = e.getKey().toString();
                                rootVibParts.put(k, rootVibParts.getOrDefault(k, 0L) + asLong(e.getValue(), 0L));
                            }
                        }
                    }

                    // 시간대별 집계 (24시간)
                    Object tpObj = d.get("trendPoints");
                    if (tpObj instanceof List<?> tps) {
                        for (int h = 0; h < Math.min(24, tps.size()); h++) {
                            Object hItem = tps.get(h);
                            if (hItem instanceof Map<?, ?> hMap) {
                                long hG = asLong(hMap.get("goodCount"), 0L);
                                long hB = asLong(hMap.get("badCount"), 0L);
                                Double hGr = hMap.get("goodRate") != null ? asDouble(hMap.get("goodRate"), 0.0) : null;
                                Double hBr = hMap.get("badRate") != null ? asDouble(hMap.get("badRate"), 0.0) : null;
                                if (hG == 0L && hB == 0L) {
                                    double gr = hGr != null ? hGr : 0.0;
                                    double br = hBr != null ? hBr : 0.0;
                                    if (gr > 0.0 || br > 0.0) {
                                        hG = Math.round(gr);
                                        hB = Math.round(br);
                                    }
                                } else if (hG == 0L && hGr != null && hGr > 0.0 && hGr < 100.0 && hB > 0L) {
                                    hG = Math.max(1L, Math.round(hB * hGr / (100.0 - hGr)));
                                }
                                hourlyGood[h] += hG;
                                hourlyBad[h] += hB;
                                if (hMap.get("detailTime") != null) hourlyDetail[h] = hMap.get("detailTime").toString();
                                if (hMap.get("label") != null) hourlyLabel[h] = hMap.get("label").toString();
                            }
                        }
                    }
                }

                // 24시간 trendPoints 리스트 구성
                List<Map<String, Object>> rootTrendList = new ArrayList<>(24);
                long mG = 0, mV = 0;
                long aG = 0, aV = 0;
                long eG = 0, eV = 0;

                for (int h = 0; h < 24; h++) {
                    long hG = hourlyGood[h];
                    long hB = hourlyBad[h];
                    long hVal = hG + hB;

                    if (h < 12) { mG += hG; mV += hVal; }
                    else if (h < 18) { aG += hG; aV += hVal; }
                    else { eG += hG; eV += hVal; }

                    Map<String, Object> tpMap = new HashMap<>();
                    tpMap.put("label", hourlyLabel[h] != null ? hourlyLabel[h] : String.format("%02d시", h));
                    tpMap.put("detailTime", hourlyDetail[h]);
                    tpMap.put("goodCount", hG);
                    tpMap.put("badCount", hB);
                    if (hVal > 0) {
                        tpMap.put("goodRate", Math.round((hG * 100.0 / hVal) * 10.0) / 10.0);
                        tpMap.put("badRate", Math.round((hB * 100.0 / hVal) * 10.0) / 10.0);
                        tpMap.put("isMajorPoint", true);
                    } else {
                        tpMap.put("goodRate", null);
                        tpMap.put("badRate", null);
                        tpMap.put("isMajorPoint", false);
                    }
                    rootTrendList.add(tpMap);
                }

                long rootValid = rootGood + rootBad;
                double rootRate = rootValid > 0 ? Math.round((rootGood * 100.0 / rootValid) * 10.0) / 10.0 : 0.0;
                String rootFormattedTime = formatMeasurementSeconds(rootTotal);
                double rootVisionAngle = totalAngleCount > 0 ? Math.round((sumVisionWeight / totalAngleCount) * 10.0) / 10.0 : 0.0;
                double rootSensorAngle = totalAngleCount > 0 ? Math.round((sumSensorWeight / totalAngleCount) * 10.0) / 10.0 : 0.0;
                double morningRate = mV > 0 ? Math.round((mG * 100.0 / mV) * 10.0) / 10.0 : 0.0;
                double afternoonRate = aV > 0 ? Math.round((aG * 100.0 / aV) * 10.0) / 10.0 : 0.0;
                double eveningRate = eV > 0 ? Math.round((eG * 100.0 / eV) * 10.0) / 10.0 : 0.0;

                Map<String, Object> map = new HashMap<>();
                map.put("userId", cleanUserId);
                map.put("period", period != null ? period : "day");
                map.put("date", dateStr);
                map.put("deviceId", myDeviceId);
                map.put("devices", devicesMap);
                map.put("totalCount", rootTotal);
                map.put("goodPostureRate", rootRate);
                map.put("formattedTime", rootFormattedTime);
                map.put("totalMeasurementSeconds", rootTotal);
                map.put("goodCount", rootGood);
                map.put("badCount", rootBad);
                map.put("undetectedCount", rootUndetected);
                map.put("vibrationCount", rootVib);
                map.put("avgVisionAngle", rootVisionAngle);
                map.put("avgSensorAngle", rootSensorAngle);
                map.put("morningGoodRate", morningRate);
                map.put("afternoonGoodRate", afternoonRate);
                map.put("eveningGoodRate", eveningRate);
                map.put("badPartCounts", rootBadParts);
                map.put("vibrationPartCounts", rootVibParts);
                map.put("trendPoints", rootTrendList);
                map.put("lastUpdated", LocalDateTime.now().toString());

                // 5. dashboard_stats 컬렉션에 날짜별 요약 적재 (예: user1_2026-11-06)
                firestore.collection("dashboard_stats")
                        .document(docId)
                        .set(map, SetOptions.merge())
                        .get();

                // 6. 오늘 날짜인 경우 users 컬렉션에 실제 사용자 문서가 존재할 때만 최신 통계 요약 반영 (좀비 문서 생성 방지)
                if (LocalDate.now().toString().equals(dateStr)) {
                    DocumentSnapshot userSnap = firestore.collection("users").document(cleanUserId).get().get();
                    if (userSnap.exists()) {
                        Map<String, Object> userSummary = new HashMap<>();
                        userSummary.put("lastActiveAt", LocalDateTime.now().toString());
                        userSummary.put("todayGoodPostureRate", rootRate);
                        userSummary.put("todayMeasurementTime", rootFormattedTime);

                        firestore.collection("users")
                                .document(cleanUserId)
                                .set(userSummary, SetOptions.merge())
                                .get();
                    }
                }

                log.debug("[FirebaseFirestoreService] Synced multi-device dashboard_stats for '{}' (device: {}) to Firestore.", docId, myDeviceId);
            } catch (Exception e) {
                checkQuotaException(e);
                log.warn("[FirebaseFirestoreService] Failed to sync dashboard_stats to Firestore: {}", e.getMessage());
            }
        });
    }

    private double asDouble(Object val, double defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).doubleValue();
        try {
            return Double.parseDouble(val.toString());
        } catch (Exception e) {
            return defaultVal;
        }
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
