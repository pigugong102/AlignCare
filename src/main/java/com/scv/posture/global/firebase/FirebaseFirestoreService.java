package com.scv.posture.global.firebase;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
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
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class FirebaseFirestoreService {

    private final Firestore firestore;
    private final ExecutorService asyncExecutor = Executors.newFixedThreadPool(2);

    public FirebaseFirestoreService(ObjectProvider<Firestore> firestoreProvider) {
        this.firestore = firestoreProvider.getIfAvailable();
        if (this.firestore != null) {
            log.info("[FirebaseFirestoreService] Firebase Cloud Firestore service is active.");
        } else {
            log.info("[FirebaseFirestoreService] Firebase Cloud Firestore is inactive (running with local/MariaDB storage).");
        }
    }

    public boolean isFirebaseEnabled() {
        return this.firestore != null;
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
                log.warn("[FirebaseFirestoreService] Failed to sync userConfig to Firestore: {}", e.getMessage());
            }
        });
    }

    // # 자세 측정 로그 Firestore 비동기 적재 (실시간 스트리밍 성능 영향 없도록 비동기 풀 실행)
    public void syncPostureLog(PostureLog logEntity) {
        if (!isFirebaseEnabled() || logEntity == null) return;

        asyncExecutor.submit(() -> {
            try {
                String docId = logEntity.getId() != null ? String.valueOf(logEntity.getId()) : null;
                if (docId != null) {
                    firestore.collection("posture_logs")
                            .document(docId)
                            .set(logEntity.toFirestoreMap(), SetOptions.merge())
                            .get();
                } else {
                    firestore.collection("posture_logs")
                            .add(logEntity.toFirestoreMap())
                            .get();
                }
            } catch (Exception e) {
                log.debug("[FirebaseFirestoreService] Failed to sync posture log to Firestore: {}", e.getMessage());
            }
        });
    }

    // # 대시보드 일별 통계 요약 Firestore 비동기 적재 (관리자 한눈에 모니터링 최적화)
    public void syncDashboardStats(String userId, String period, PostureStatsResponseDto stats) {
        if (!isFirebaseEnabled() || userId == null || stats == null) return;

        asyncExecutor.submit(() -> {
            try {
                String todayStr = LocalDate.now().toString();
                String docId = userId + "_" + todayStr;

                Map<String, Object> map = new HashMap<>();
                map.put("userId", userId);
                map.put("period", period != null ? period : "day");
                map.put("date", todayStr);
                map.put("goodPostureRate", stats.getGoodPostureRate());
                map.put("formattedTime", stats.getFormattedMeasurementTime());
                map.put("totalMeasurementSeconds", stats.getTotalMeasurementSeconds());
                map.put("goodCount", stats.getGoodCount());
                map.put("badCount", stats.getBadCount());
                map.put("undetectedCount", stats.getUndetectedCount());
                map.put("vibrationCount", stats.getTotalVibrationCount());
                map.put("avgVisionAngle", stats.getAvgVisionAngle());
                map.put("avgSensorAngle", stats.getAvgSensorAngle());
                map.put("lastUpdated", LocalDateTime.now().toString());

                // 1. dashboard_stats 컬렉션에 날짜별 요약 적재 (예: user1_2026-10-23)
                firestore.collection("dashboard_stats")
                        .document(docId)
                        .set(map, SetOptions.merge())
                        .get();

                // 2. users 컬렉션에도 최신 통계 요약 즉시 반영
                Map<String, Object> userSummary = new HashMap<>();
                userSummary.put("lastActiveAt", LocalDateTime.now().toString());
                userSummary.put("todayGoodPostureRate", stats.getGoodPostureRate());
                userSummary.put("todayMeasurementTime", stats.getFormattedMeasurementTime());

                firestore.collection("users")
                        .document(userId)
                        .set(userSummary, SetOptions.merge())
                        .get();

                log.debug("[FirebaseFirestoreService] Synced dashboard_stats for '{}' to Firestore.", docId);
            } catch (Exception e) {
                log.warn("[FirebaseFirestoreService] Failed to sync dashboard_stats to Firestore: {}", e.getMessage());
            }
        });
    }
}
