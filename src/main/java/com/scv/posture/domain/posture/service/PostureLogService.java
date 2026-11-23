package com.scv.posture.domain.posture.service;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.request.PostureLogRequestDto;
import com.scv.posture.domain.posture.dto.response.PostureLogResponseDto;
import com.scv.posture.domain.posture.entity.PostureLog;
import com.scv.posture.domain.posture.entity.PostureStatus;
import com.scv.posture.domain.posture.repository.PostureLogRepository;
import com.scv.posture.global.exception.CustomException;
import com.scv.posture.global.exception.ErrorCode;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class PostureLogService {

    private final PostureLogRepository postureLogRepository;
    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;
    private final ObjectProvider<PostureStatsService> postureStatsServiceProvider;

    private final Map<String, Long> lastPeriodicSyncTimeMap = new ConcurrentHashMap<>();

    private static final double MIN_ANGLE = -180.0;
    private static final double MAX_ANGLE = 180.0;

    // # 1초 주기 자세 측정 로그 적재 (사용자 분리, 세부 불량 부위 및 Firebase Cloud 동기화 지원)
    @Transactional
    public PostureLogResponseDto savePostureLog(PostureLogRequestDto requestDto) {
        validatePostureLog(requestDto);

        String targetUserId = (requestDto.getUserId() != null && !requestDto.getUserId().isBlank())
                ? requestDto.getUserId().trim()
                : authService.getActiveUserId();

        LocalDateTime recordTime = requestDto.getTimestamp() != null
                ? requestDto.getTimestamp()
                : LocalDateTime.now();

        String normalizedTypes = (requestDto.getPostureTypes() != null && !requestDto.getPostureTypes().isBlank())
                ? requestDto.getPostureTypes().trim().toUpperCase()
                : null;

        PostureLog postureLog = PostureLog.builder()
                .userId(targetUserId)
                .timestamp(recordTime)
                .visionAngle(requestDto.getVisionAngle())
                .sensorAngle(requestDto.getSensorAngle())
                .postureStatus(requestDto.getPostureStatus().toUpperCase().trim())
                .postureTypes(normalizedTypes)
                .vibrationTriggered(requestDto.getVibrationTriggered())
                .vibrationLevel(requestDto.getVibrationLevel())
                .build();

        PostureLog saved = postureLogRepository.save(postureLog);
        log.debug("Posture log saved: id={}, userId={}, status={}, types={}, vision={}, sensor={}, vib={}",
                saved.getId(), saved.getUserId(), saved.getPostureStatus(), saved.getPostureTypes(),
                saved.getVisionAngle(), saved.getSensorAngle(), saved.getVibrationTriggered());

        // 창이 최소화/가려져 있을 때 윈도우 우하단 트레이 알림 및 음성 알림 트리거
        // (트랜잭션 내부 블로킹 소켓/락 방지를 위해 volatile 프로세스 상태만 확인)
        Process vp = com.scv.posture.global.config.VisionProcessManager.visionProcess;
        boolean isConfirmedBad = "BAD".equalsIgnoreCase(saved.getPostureStatus())
                && (Boolean.TRUE.equals(saved.getVibrationTriggered())
                || (vp != null && vp.isAlive()));
        com.scv.posture.global.config.AppSystemTray.onPostureEvaluated(
                saved.getPostureStatus(),
                saved.getPostureTypes(),
                isConfirmedBad
        );

        // 3분(180초) 주기 백그라운드 클라우드 통계 자동 동기화 (대시보드 탭을 열지 않고 측정만 지속하더라도 보장)
        long nowMs = System.currentTimeMillis();
        Long lastSyncMs = lastPeriodicSyncTimeMap.get(targetUserId);
        if (lastSyncMs == null) {
            lastPeriodicSyncTimeMap.put(targetUserId, nowMs);
        } else if (nowMs - lastSyncMs >= 180_000L) {
            lastPeriodicSyncTimeMap.put(targetUserId, nowMs);
            PostureStatsService statsService = postureStatsServiceProvider.getIfAvailable();
            if (statsService != null) {
                CompletableFuture.runAsync(() -> {
                    try {
                        statsService.forceSyncDashboardStats(targetUserId);
                        log.info("[PostureLogService] 3-minute periodic auto-sync completed for user '{}'", targetUserId);
                    } catch (Exception e) {
                        log.warn("[PostureLogService] Periodic auto-sync failed for user '{}': {}", targetUserId, e.getMessage());
                    }
                });
            }
        }

        return PostureLogResponseDto.success(saved.getId());
    }

    // # 자세 측정 데이터 유효성 검증
    private void validatePostureLog(PostureLogRequestDto dto) {
        if (dto == null) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "요청 데이터가 null입니다.");
        }

        // # postureStatus 유효성 검증
        if (!PostureStatus.isValid(dto.getPostureStatus())) {
            throw new CustomException(ErrorCode.INVALID_POSTURE_STATUS,
                    "자세 상태는 'GOOD', 'BAD', 'UNDETECTED' 중 하나여야 합니다. (입력값: " + dto.getPostureStatus() + ")");
        }

        // # 비전 각도 이상치 검증
        if (dto.getVisionAngle() != null) {
            if (Double.isNaN(dto.getVisionAngle()) || Double.isInfinite(dto.getVisionAngle())
                    || dto.getVisionAngle() < MIN_ANGLE || dto.getVisionAngle() > MAX_ANGLE) {
                throw new CustomException(ErrorCode.INVALID_ANGLE_VALUE,
                        "비전 각도(visionAngle)가 유효 범위를 벗어났습니다. (-180° ~ 180° 허용, 입력값: " + dto.getVisionAngle() + ")");
            }
        }

        // # 센서 각도 이상치 검증
        if (dto.getSensorAngle() != null) {
            if (Double.isNaN(dto.getSensorAngle()) || Double.isInfinite(dto.getSensorAngle())
                    || dto.getSensorAngle() < MIN_ANGLE || dto.getSensorAngle() > MAX_ANGLE) {
                throw new CustomException(ErrorCode.INVALID_ANGLE_VALUE,
                        "센서 각도(sensorAngle)가 유효 범위를 벗어났습니다. (-180° ~ 180° 허용, 입력값: " + dto.getSensorAngle() + ")");
            }
        }
    }
}
