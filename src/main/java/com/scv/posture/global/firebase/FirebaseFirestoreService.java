package com.scv.posture.global.firebase;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.SetOptions;
import com.scv.posture.domain.posture.entity.PostureLog;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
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
}
