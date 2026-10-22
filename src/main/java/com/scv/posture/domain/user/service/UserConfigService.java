package com.scv.posture.domain.user.service;

import com.scv.posture.domain.user.dto.request.UserConfigRequestDto;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserConfigService {

    private final UserConfigRepository userConfigRepository;
    private final FirebaseFirestoreService firebaseFirestoreService;
    private static final String DEFAULT_USER_ID = "user1";

    // # 사용자 설정 조회 (없으면 기본값 생성)
    @Transactional
    public UserConfigResponseDto getUserConfig(String userId) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId : DEFAULT_USER_ID;

        UserConfig config = userConfigRepository.findByUserId(targetUserId)
                .orElseGet(() -> {
                    log.info("UserConfig not found for userId={}, creating default config.", targetUserId);
                    UserConfig newConfig = userConfigRepository.save(UserConfig.createDefault(targetUserId));
                    firebaseFirestoreService.syncUserConfig(newConfig);
                    return newConfig;
                });

        return UserConfigResponseDto.from(config);
    }

    // # 사용자 설정 수정
    @Transactional
    public UserConfigResponseDto updateUserConfig(String userId, UserConfigRequestDto requestDto) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId : DEFAULT_USER_ID;

        UserConfig config = userConfigRepository.findByUserId(targetUserId)
                .orElseGet(() -> {
                    log.info("UserConfig not found during update for userId={}, creating new config.", targetUserId);
                    return UserConfig.createDefault(targetUserId);
                });

        config.update(
                requestDto.getPitchThreshold(),
                requestDto.getBadPostureDurationSec(),
                requestDto.getDefaultVibrationLevel(),
                requestDto.getVisionConfidenceThreshold()
        );

        UserConfig updated = userConfigRepository.save(config);
        firebaseFirestoreService.syncUserConfig(updated);
        log.info("UserConfig updated for userId={}: pitchThreshold={}, durationSec={}, vibrationLevel={}",
                targetUserId, updated.getPitchThreshold(), updated.getBadPostureDurationSec(), updated.getDefaultVibrationLevel());

        return UserConfigResponseDto.from(updated);
    }
}
