package com.scv.posture.domain.user.controller;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.user.dto.request.UserConfigRequestDto;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.service.SensorThresholdFileService;
import com.scv.posture.domain.user.service.UserConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class UserConfigController {

    private final UserConfigService userConfigService;
    private final AuthService authService;
    private final SensorThresholdFileService sensorThresholdFileService;

    // # 외부 텍스트 파일(sensor-threshold.txt) 기반 센서 판정 임계값 조회
    @GetMapping("/sensor-threshold")
    public ResponseEntity<Map<String, Object>> getSensorThreshold() {
        return ResponseEntity.ok(sensorThresholdFileService.getThresholds());
    }

    // # 사용자 교정 설정 조회
    @GetMapping
    public ResponseEntity<UserConfigResponseDto> getConfig(
            @RequestParam(name = "userId", required = false) String userId) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId : authService.getActiveUserId();
        UserConfigResponseDto response = userConfigService.getUserConfig(targetUserId);
        return ResponseEntity.ok(response);
    }

    // # 사용자 교정 설정 수정
    @PutMapping
    public ResponseEntity<UserConfigResponseDto> updateConfig(
            @RequestParam(name = "userId", required = false) String userId,
            @Valid @RequestBody UserConfigRequestDto requestDto) {
        String targetUserId = (userId != null && !userId.isBlank()) ? userId : authService.getActiveUserId();
        UserConfigResponseDto response = userConfigService.updateUserConfig(targetUserId, requestDto);
        return ResponseEntity.ok(response);
    }
}
