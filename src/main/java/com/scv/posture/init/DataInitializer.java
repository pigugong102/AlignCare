package com.scv.posture.init;

import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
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

    private final UserConfigRepository userConfigRepository;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        initDefaultUserConfig();
    }

    // # 기본 사용자 설정 초기화
    private void initDefaultUserConfig() {
        if (!userConfigRepository.existsByUserId("user1")) {
            UserConfig defaultConfig = UserConfig.createDefault("user1");
            userConfigRepository.save(defaultConfig);
            log.info("[DataInitializer] Default UserConfig created for 'user1'.");
        }
    }
}
