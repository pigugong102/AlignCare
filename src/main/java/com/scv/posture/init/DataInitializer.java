package com.scv.posture.init;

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

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
    private final FirebaseFirestoreService firebaseFirestoreService;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        initDefaultUser();
        initDefaultUserConfig();
    }

    // # 기본 사용자 계정 초기화
    private void initDefaultUser() {
        if (!userRepository.existsByUserId("user1")) {
            User defaultUser = User.builder()
                    .userId("user1")
                    .email("user1@aligncare.com")
                    .password("03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4") // 1234
                    .name("기본 사용자 (user1)")
                    .authProvider("LOCAL")
                    .build();
            User saved = userRepository.save(defaultUser);
            firebaseFirestoreService.syncUser(saved);
            log.info("[DataInitializer] Default User created for 'user1'.");
        }
    }

    // # 기본 사용자 설정 초기화
    private void initDefaultUserConfig() {
        if (!userConfigRepository.existsByUserId("user1")) {
            UserConfig defaultConfig = UserConfig.createDefault("user1");
            UserConfig saved = userConfigRepository.save(defaultConfig);
            firebaseFirestoreService.syncUserConfig(saved);
            log.info("[DataInitializer] Default UserConfig created for 'user1'.");
        }
    }
}
