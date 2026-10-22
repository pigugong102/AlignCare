package com.scv.posture.domain.auth.controller;

import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.response.AuthResponseDto;
import com.scv.posture.domain.auth.dto.response.UserProfileResponseDto;
import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // # 회원가입
    @PostMapping("/register")
    public ResponseEntity<AuthResponseDto> register(@Valid @RequestBody RegisterRequestDto requestDto) {
        AuthResponseDto response = authService.register(requestDto);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // # 일반 로그인
    @PostMapping("/login")
    public ResponseEntity<AuthResponseDto> login(@Valid @RequestBody LoginRequestDto requestDto) {
        AuthResponseDto response = authService.login(requestDto);
        return ResponseEntity.ok(response);
    }

    // # Firebase 인증 연동 로그인
    @PostMapping("/firebase-login")
    public ResponseEntity<AuthResponseDto> firebaseLogin(@Valid @RequestBody FirebaseLoginRequestDto requestDto) {
        AuthResponseDto response = authService.firebaseLogin(requestDto);
        return ResponseEntity.ok(response);
    }

    // # 로그아웃
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout() {
        authService.logout();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "로그아웃되었습니다.",
                "activeUserId", authService.getActiveUserId()
        ));
    }

    // # 현재 로그인된 사용자 정보 조회
    @GetMapping("/me")
    public ResponseEntity<UserProfileResponseDto> getMe() {
        UserProfileResponseDto response = authService.getMe();
        return ResponseEntity.ok(response);
    }

    // # 인증 및 Firebase 동기화 상태 종합 조회
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getAuthStatus() {
        Map<String, Object> status = firebaseFirestoreService.getStatus();
        status.put("activeUserId", authService.getActiveUserId());
        return ResponseEntity.ok(status);
    }
}
