package com.scv.posture.init;

import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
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

    // # 10개 테스트 계정 및 설정/대시보드 통계 초기화 (user1 ~ user10, 비밀번호: 1234)
    private void initDefaultUsers() {
        for (int i = 1; i <= 10; i++) {
            String userId = "user" + i;
            String name = DUMMY_NAMES[i - 1];
            String email = userId + "@aligncare.com";

            initUser(userId, name, email);
            initUserConfig(userId);
            initDashboardStats(userId);
        }
    }

    private void initUser(String userId, String name, String email) {
        Optional<User> existingUser = userRepository.findByUserId(userId);
        if (existingUser.isEmpty()) {
            User newUser = User.builder()
                    .userId(userId)
                    .email(email)
                    .password(DEFAULT_PW_HASH) // 1234
                    .name(name)
                    .authProvider("LOCAL")
                    .build();
            User saved = userRepository.save(newUser);
            firebaseFirestoreService.syncUser(saved);
            log.info("[DataInitializer] Test user created: {} ({})", userId, name);
        } else {
            User user = existingUser.get();
            // 가짜 이름으로 항상 최신 동기화
            if (!name.equals(user.getName())) {
                user.updateProfile(name, null);
                User saved = userRepository.save(user);
                firebaseFirestoreService.syncUser(saved);
                log.info("[DataInitializer] Updated dummy user name for: {} -> {}", userId, name);
            }
        }
    }

    private void initUserConfig(String userId) {
        if (!userConfigRepository.existsByUserId(userId)) {
            UserConfig defaultConfig = UserConfig.createDefault(userId);
            UserConfig saved = userConfigRepository.save(defaultConfig);
            firebaseFirestoreService.syncUserConfig(saved);
            log.info("[DataInitializer] UserConfig created for: {}", userId);
        }
    }

    private void initDashboardStats(String userId) {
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
