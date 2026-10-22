package com.scv.posture.domain.user.controller;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.user.dto.request.UserConfigRequestDto;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.service.UserConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class UserConfigController {

    private final UserConfigService userConfigService;
    private final AuthService authService;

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
