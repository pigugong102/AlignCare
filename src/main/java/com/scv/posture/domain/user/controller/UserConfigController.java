package com.scv.posture.domain.user.controller;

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

    // # 사용자 교정 설정 조회
    @GetMapping
    public ResponseEntity<UserConfigResponseDto> getConfig(
            @RequestParam(name = "userId", required = false, defaultValue = "user1") String userId) {
        UserConfigResponseDto response = userConfigService.getUserConfig(userId);
        return ResponseEntity.ok(response);
    }

    // # 사용자 교정 설정 수정
    @PutMapping
    public ResponseEntity<UserConfigResponseDto> updateConfig(
            @RequestParam(name = "userId", required = false, defaultValue = "user1") String userId,
            @Valid @RequestBody UserConfigRequestDto requestDto) {
        UserConfigResponseDto response = userConfigService.updateUserConfig(userId, requestDto);
        return ResponseEntity.ok(response);
    }
}
