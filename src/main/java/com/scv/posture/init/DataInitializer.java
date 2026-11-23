package com.scv.posture.init;

import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.domain.user.service.UserConfigService;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
    private final UserConfigService userConfigService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // 세상에 존재하지 않는 100% 가짜 더미 이름 (user1 ~ user10)
    private static final String[] DUMMY_NAMES = {
            "김가짜", "이가상", "박더미", "최모의", "정가공",
            "강허구", "조임시", "윤미존", "임허상", "한테스트"
    };

    // 비밀번호 1234 의 SHA-256 해시값
    private static final String DEFAULT_PW_HASH = "03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4";

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        initDefaultUsers();
    }

    // # 10개 테스트 계정 및 설정/대시보드 통계 초기화 (클라우드 기존 데이터 보존 우선)
    private void initDefaultUsers() {
        for (int i = 1; i <= 10; i++) {
            String userId = "user" + i;
            String name = DUMMY_NAMES[i - 1];
            String email = userId + "@aligncare.com";

            initUser(userId, name, email);
            initUserConfig(userId);
            initDashboardStatsIfAbsent(userId);
        }
    }

    private void initUser(String userId, String defaultName, String defaultEmail) {
        try {
            if (userRepository.findByUserId(userId).isPresent() || userRepository.findByEmail(defaultEmail).isPresent()) {
                return;
            }
            Optional<Map<String, Object>> cloudUserOpt = firebaseFirestoreService.findUser(userId);
            if (cloudUserOpt.isPresent()) {
                Map<String, Object> data = cloudUserOpt.get();
                Object rawEmail = data.get("email");
                Object rawPw = data.get("password");
                Object rawName = data.get("name");
                Object rawProvider = data.get("authProvider");
                String emailVal = (rawEmail != null && !rawEmail.toString().isBlank()) ? rawEmail.toString() : defaultEmail;
                if (userRepository.findByEmail(emailVal).isPresent()) {
                    return;
                }
                User synced = User.builder()
                        .userId(userId)
                        .email(emailVal)
                        .password((rawPw != null && !rawPw.toString().isBlank()) ? rawPw.toString() : DEFAULT_PW_HASH)
                        .name((rawName != null && !rawName.toString().isBlank()) ? rawName.toString() : defaultName)
                        .authProvider((rawProvider != null && !rawProvider.toString().isBlank()) ? rawProvider.toString() : "LOCAL")
                        .firebaseUid(data.get("firebaseUid") != null ? data.get("firebaseUid").toString() : null)
                        .build();
                userRepository.save(synced);
                log.info("[DataInitializer] Restored user from Firestore: {} ({})", userId, synced.getName());
            } else {
                User newUser = User.builder()
                        .userId(userId)
                        .email(defaultEmail)
                        .password(DEFAULT_PW_HASH) // 1234
                        .name(defaultName)
                        .authProvider("LOCAL")
                        .build();
                User saved = userRepository.save(newUser);
                firebaseFirestoreService.syncUser(saved);
                log.info("[DataInitializer] Test user created: {} ({})", userId, defaultName);
            }
        } catch (Exception e) {
            log.warn("[DataInitializer] Failed to initialize default user '{}': {}", userId, e.getMessage());
        }
    }

    private void initUserConfig(String userId) {
        if (!userConfigRepository.existsByUserId(userId)) {
            userConfigService.getUserConfig(userId);
        }
    }

    private void initDashboardStatsIfAbsent(String userId) {
        if (!firebaseFirestoreService.isFirebaseEnabled()) return;
        String todayStr = LocalDate.now().toString();
        if (firebaseFirestoreService.findDashboardStats(userId, todayStr).isPresent()) {
            // 이미 오늘자 클라우드 대시보드 통계가 존재하면 0으로 덮어쓰지 않고 보존
            return;
        }

        PostureStatsResponseDto initialStats = PostureStatsResponseDto.builder()
                .period("day")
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
                .build();
        firebaseFirestoreService.syncDashboardStats(userId, "day", initialStats);
    }
}
