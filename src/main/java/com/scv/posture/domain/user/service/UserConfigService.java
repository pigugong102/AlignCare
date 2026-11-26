package com.scv.posture.domain.user.service;

import com.scv.posture.domain.user.dto.request.UserConfigRequestDto;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserConfigService {

    private final UserConfigRepository userConfigRepository;
    private final FirebaseFirestoreService firebaseFirestoreService;
    private static final String DEFAULT_USER_ID = "user1";

    // # 사용자 설정 조회 (클라우드 우선 확인 후 없으면 기본값 생성, 동시 삽입 경합 시 재조회)
    public UserConfigResponseDto getUserConfig(String userId) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : DEFAULT_USER_ID;

        UserConfig config = userConfigRepository.findByUserId(targetUserId)
                .orElseGet(() -> {
                    try {
                        return fetchAndSaveConfigFromCloudOrDefault(targetUserId);
                    } catch (DataIntegrityViolationException e) {
                        log.debug("[UserConfigService] Concurrent UserConfig creation detected for '{}', retrying lookup.", targetUserId);
                        return userConfigRepository.findByUserId(targetUserId).orElseThrow(() -> e);
                    }
                });

        return UserConfigResponseDto.from(config);
    }

    // # 클라우드 Firestore에서 사용자 설정을 조회하여 로컬 DB와 동기화 (로그인/세션 복원 시 호출)
    @Transactional
    public void syncConfigFromCloud(String userId) {
        if (!firebaseFirestoreService.isFirebaseEnabled() || userId == null || userId.isBlank()) {
            return;
        }
        String targetUserId = userId.trim();
        Optional<Map<String, Object>> cloudOpt = firebaseFirestoreService.findUserConfig(targetUserId);
        if (cloudOpt.isEmpty()) {
            return;
        }
        Map<String, Object> data = cloudOpt.get();
        Double pitch = toDouble(data.get("pitchThreshold"));
        Integer duration = toInt(data.get("badPostureDurationSec"));
        Integer vibLevel = toInt(data.get("defaultVibrationLevel"));
        Double conf = toDouble(data.get("visionConfidenceThreshold"));
        String sens = data.get("sensitivity") != null ? data.get("sensitivity").toString() : null;

        UserConfig config = userConfigRepository.findByUserId(targetUserId)
                .orElseGet(() -> UserConfig.createDefault(targetUserId));
        config.update(pitch, duration, vibLevel, conf, sens);
        userConfigRepository.save(config);
        log.debug("[UserConfigService] Synced UserConfig from Firestore for user '{}'.", targetUserId);
    }

    private UserConfig fetchAndSaveConfigFromCloudOrDefault(String targetUserId) {
        Optional<Map<String, Object>> cloudOpt = firebaseFirestoreService.findUserConfig(targetUserId);
        UserConfig config = UserConfig.createDefault(targetUserId);
        if (cloudOpt.isPresent()) {
            Map<String, Object> data = cloudOpt.get();
            String sens = data.get("sensitivity") != null ? data.get("sensitivity").toString() : null;
            config.update(
                    toDouble(data.get("pitchThreshold")),
                    toInt(data.get("badPostureDurationSec")),
                    toInt(data.get("defaultVibrationLevel")),
                    toDouble(data.get("visionConfidenceThreshold")),
                    sens
            );
            return userConfigRepository.save(config);
        }
        log.info("UserConfig not found for userId={}, creating default config.", targetUserId);
        UserConfig saved = userConfigRepository.save(config);
        firebaseFirestoreService.syncUserConfig(saved);
        return saved;
    }

    private Double toDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number) return ((Number) val).doubleValue();
        try {
            return Double.parseDouble(val.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private Integer toInt(Object val) {
        if (val == null) return null;
        if (val instanceof Number) return ((Number) val).intValue();
        try {
            return Integer.parseInt(val.toString());
        } catch (Exception e) {
            return null;
        }
    }

    // # 사용자 설정 수정
    @Transactional
    public UserConfigResponseDto updateUserConfig(String userId, UserConfigRequestDto requestDto) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId.trim() : DEFAULT_USER_ID;

        UserConfig config = userConfigRepository.findByUserId(targetUserId)
                .orElseGet(() -> {
                    log.info("UserConfig not found during update for userId={}, creating new config.", targetUserId);
                    return UserConfig.createDefault(targetUserId);
                });

        config.update(
                requestDto.getPitchThreshold(),
                requestDto.getBadPostureDurationSec(),
                requestDto.getDefaultVibrationLevel(),
                requestDto.getVisionConfidenceThreshold(),
                requestDto.getSensitivity()
        );

        UserConfig updated = userConfigRepository.save(config);
        firebaseFirestoreService.syncUserConfig(updated);
        log.info("UserConfig updated for userId={}: pitchThreshold={}, durationSec={}, vibrationLevel={}, sensitivity={}",
                targetUserId, updated.getPitchThreshold(), updated.getBadPostureDurationSec(),
                updated.getDefaultVibrationLevel(), updated.getSensitivity());

        return UserConfigResponseDto.from(updated);
    }
}
