package com.scv.posture.global.firebase;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.cloud.FirestoreClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

@Slf4j
@Configuration
public class FirebaseConfig {

    @Value("${firebase.config.path:firebase-service-account.json}")
    private String configPath;

    @Value("${firebase.project-id:}")
    private String projectId;

    @Value("${firebase.enabled:true}")
    private boolean firebaseEnabled;

    @Bean(destroyMethod = "")
    public Firestore firestore() {
        if (!firebaseEnabled) {
            log.info("[FirebaseConfig] Firebase Cloud integration is explicitly disabled via configuration.");
            return null;
        }

        try {
            if (FirebaseApp.getApps().isEmpty()) {
                try (InputStream serviceAccountStream = resolveServiceAccountStream()) {
                    if (serviceAccountStream == null) {
                        log.warn("[FirebaseConfig] Firebase 서비스 계정 키 파일('{}')을 찾을 수 없습니다.", configPath);
                        log.info("[FirebaseConfig] Firebase 연동 없이 로컬 데이터베이스(MariaDB / H2) 모드로 안전하게 구동됩니다.");
                        log.info("[FirebaseConfig] Firebase Cloud DB를 사용하려면 프로젝트 루트 또는 resources에 'firebase-service-account.json'을 배치해주세요.");
                        return null;
                    }

                    FirebaseOptions.Builder optionsBuilder = FirebaseOptions.builder()
                            .setCredentials(GoogleCredentials.fromStream(serviceAccountStream));

                    if (projectId != null && !projectId.isBlank()) {
                        optionsBuilder.setProjectId(projectId.trim());
                    }

                    FirebaseApp.initializeApp(optionsBuilder.build());
                    log.info("[FirebaseConfig] FirebaseApp successfully initialized.");
                }
            }

            Firestore firestore = FirestoreClient.getFirestore();
            log.info("[FirebaseConfig] Google Cloud Firestore connected successfully.");
            return firestore;

        } catch (Exception e) {
            log.warn("[FirebaseConfig] Firebase 초기화 중 예외 발생: {}. 로컬 DB 모드로 대체합니다.", e.getMessage());
            return null;
        }
    }

    private InputStream resolveServiceAccountStream() {
        // 1. 환경 변수 FIREBASE_CONFIG_PATH 확인
        String envPath = System.getenv("FIREBASE_CONFIG_PATH");
        if (envPath != null && !envPath.isBlank()) {
            File envFile = new File(envPath);
            if (envFile.isFile()) {
                try {
                    log.info("[FirebaseConfig] Using service account key from environment: {}", envFile.getAbsolutePath());
                    return new FileInputStream(envFile);
                } catch (Exception ignored) {}
            }
        }

        // 2. 파일 시스템 및 클래스패스 후보 경로 순차 탐색
        String[] candidatePaths = {
                configPath,
                "scv-aligncare-firebase.json",
                "src/main/resources/scv-aligncare-firebase.json",
                "firebase-service-account.json",
                "serviceAccountKey.json"
        };

        for (String path : candidatePaths) {
            if (path == null || path.isBlank()) continue;

            // 로컬 파일 경로 확인
            File localFile = new File(path);
            if (localFile.isFile()) {
                try {
                    log.info("[FirebaseConfig] Using service account key from file: {}", localFile.getAbsolutePath());
                    return new FileInputStream(localFile);
                } catch (Exception ignored) {}
            }

            // 클래스패스 리소스 확인
            try {
                ClassPathResource resource = new ClassPathResource(path);
                if (resource.exists()) {
                    log.info("[FirebaseConfig] Using service account key from classpath: {}", path);
                    return resource.getInputStream();
                }
            } catch (Exception ignored) {}
        }

        return null;
    }
}
