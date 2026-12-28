package com.scv.posture.domain.auth.controller;

import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateNameRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdatePasswordRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateUserIdRequestDto;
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

    // # 세션 복원 및 활성 사용자 동기화
    @PostMapping("/session")
    public ResponseEntity<Map<String, Object>> restoreSession(@RequestBody Map<String, String> request) {
        String userId = request.get("userId");
        if (userId != null && !userId.isBlank()) {
            authService.restoreSession(userId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "activeUserId", authService.getActiveUserId()
            ));
        }
        return ResponseEntity.badRequest().body(Map.of("success", false, "message", "userId is required"));
    }

    // # 현재 로그인된 사용자 정보 조회
    @GetMapping("/me")
    public ResponseEntity<UserProfileResponseDto> getMe() {
        UserProfileResponseDto response = authService.getMe();
        return ResponseEntity.ok(response);
    }

    // # 사용자 이름 변경
    @RequestMapping(value = "/profile/name", method = {RequestMethod.POST, RequestMethod.PATCH})
    public ResponseEntity<UserProfileResponseDto> updateName(@Valid @RequestBody UpdateNameRequestDto requestDto) {
        UserProfileResponseDto response = authService.updateName(authService.getActiveUserId(), requestDto);
        return ResponseEntity.ok(response);
    }

    // # 사용자 아이디 변경
    @RequestMapping(value = "/profile/user-id", method = {RequestMethod.POST, RequestMethod.PATCH})
    public ResponseEntity<AuthResponseDto> updateUserId(@Valid @RequestBody UpdateUserIdRequestDto requestDto) {
        AuthResponseDto response = authService.updateUserId(authService.getActiveUserId(), requestDto);
        return ResponseEntity.ok(response);
    }

    // # 비밀번호 변경
    @RequestMapping(value = "/profile/password", method = {RequestMethod.POST, RequestMethod.PATCH})
    public ResponseEntity<Map<String, Object>> updatePassword(@Valid @RequestBody UpdatePasswordRequestDto requestDto) {
        authService.updatePassword(authService.getActiveUserId(), requestDto);
        return ResponseEntity.ok(Map.of("success", true, "message", "비밀번호가 성공적으로 변경되었습니다."));
    }

    // # 회원 탈퇴
    @DeleteMapping("/account")
    public ResponseEntity<Map<String, Object>> deleteAccount(
            @RequestParam(name = "userId", required = false) String userId,
            @RequestBody(required = false) Map<String, String> body) {
        String uid = (userId != null && !userId.isBlank()) ? userId : authService.getActiveUserId();
        String password = (body != null) ? body.get("password") : null;
        authService.deleteAccount(uid, password);
        return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "회원탈퇴가 성공적으로 완료되었습니다."
        ));
    }

    // # 인증 및 Firebase 동기화 상태 종합 조회
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getAuthStatus() {
        Map<String, Object> status = firebaseFirestoreService.getStatus();
        status.put("activeUserId", authService.getActiveUserId());
        return ResponseEntity.ok(status);
    }
}
