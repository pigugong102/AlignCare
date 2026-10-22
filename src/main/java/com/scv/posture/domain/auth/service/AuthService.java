package com.scv.posture.domain.auth.service;

import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.response.AuthResponseDto;
import com.scv.posture.domain.auth.dto.response.UserProfileResponseDto;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.global.exception.CustomException;
import com.scv.posture.global.exception.ErrorCode;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // # 현재 데스크톱 프로세스에서 활성화된 사용자 ID (기본값: user1)
    private volatile String activeUserId = "user1";

    public String getActiveUserId() {
        return (activeUserId != null && !activeUserId.isBlank()) ? activeUserId : "user1";
    }

    public synchronized void setActiveUserId(String userId) {
        if (userId != null && !userId.isBlank()) {
            this.activeUserId = userId;
            log.info("[AuthService] Active user switched to: {}", userId);
        }
    }

    // # 회원가입
    @Transactional
    public AuthResponseDto register(RegisterRequestDto dto) {
        if (userRepository.existsByEmail(dto.getEmail())) {
            throw new CustomException(ErrorCode.DUPLICATE_EMAIL, "이미 존재하는 이메일입니다: " + dto.getEmail());
        }

        String userId = generateUserIdFromEmail(dto.getEmail());
        String hashedPassword = hashPassword(dto.getPassword());

        User user = User.builder()
                .userId(userId)
                .email(dto.getEmail().trim().toLowerCase())
                .password(hashedPassword)
                .name(dto.getName().trim())
                .authProvider("LOCAL")
                .build();

        User savedUser = userRepository.save(user);

        // 신규 사용자 기본 설정 생성
        if (!userConfigRepository.existsByUserId(userId)) {
            UserConfig config = UserConfig.createDefault(userId);
            userConfigRepository.save(config);
            firebaseFirestoreService.syncUserConfig(config);
        }

        // Firebase Cloud DB 비동기 동기화
        firebaseFirestoreService.syncUser(savedUser);

        setActiveUserId(userId);
        String token = generateSimpleToken(savedUser);

        return AuthResponseDto.success(
                token,
                savedUser.getUserId(),
                savedUser.getEmail(),
                savedUser.getName(),
                savedUser.getAuthProvider(),
                firebaseFirestoreService.isFirebaseEnabled()
        );
    }

    // # 로컬 로그인
    @Transactional(readOnly = true)
    public AuthResponseDto login(LoginRequestDto dto) {
        String input = dto.getEmail().trim().toLowerCase();
        User user = userRepository.findByEmail(input)
                .or(() -> userRepository.findByUserId(input))
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "등록되지 않은 사용자입니다."));

        String inputHashed = hashPassword(dto.getPassword());
        if (user.getPassword() != null && !user.getPassword().equals(inputHashed)) {
            throw new CustomException(ErrorCode.INVALID_PASSWORD, "비밀번호가 올바르지 않습니다.");
        }

        setActiveUserId(user.getUserId());
        String token = generateSimpleToken(user);

        return AuthResponseDto.success(
                token,
                user.getUserId(),
                user.getEmail(),
                user.getName(),
                user.getAuthProvider(),
                firebaseFirestoreService.isFirebaseEnabled()
        );
    }

    // # Firebase 소셜 / 토큰 연동 로그인
    @Transactional
    public AuthResponseDto firebaseLogin(FirebaseLoginRequestDto dto) {
        String email = (dto.getEmail() != null && !dto.getEmail().isBlank())
                ? dto.getEmail().trim().toLowerCase()
                : "fb_" + dto.getFirebaseUid() + "@aligncare.cloud";

        String name = (dto.getName() != null && !dto.getName().isBlank())
                ? dto.getName().trim()
                : "Firebase 사용자";

        User user = userRepository.findByFirebaseUid(dto.getFirebaseUid())
                .or(() -> userRepository.findByEmail(email))
                .orElseGet(() -> {
                    String newUserId = "fb_" + dto.getFirebaseUid().substring(0, Math.min(dto.getFirebaseUid().length(), 16));
                    User newUser = User.builder()
                            .userId(newUserId)
                            .email(email)
                            .name(name)
                            .authProvider("FIREBASE")
                            .firebaseUid(dto.getFirebaseUid())
                            .build();
                    return userRepository.save(newUser);
                });

        user.updateProfile(name, dto.getFirebaseUid());

        // 사용자 기본 설정 보장
        if (!userConfigRepository.existsByUserId(user.getUserId())) {
            UserConfig config = UserConfig.createDefault(user.getUserId());
            userConfigRepository.save(config);
            firebaseFirestoreService.syncUserConfig(config);
        }

        firebaseFirestoreService.syncUser(user);
        setActiveUserId(user.getUserId());
        String token = generateSimpleToken(user);

        return AuthResponseDto.success(
                token,
                user.getUserId(),
                user.getEmail(),
                user.getName(),
                "FIREBASE",
                firebaseFirestoreService.isFirebaseEnabled()
        );
    }

    // # 로그아웃
    public void logout() {
        log.info("[AuthService] Logging out user: {}", activeUserId);
        this.activeUserId = "user1"; // 기본 게스트 사용자 세션으로 리셋
    }

    // # 현재 활성 사용자 프로필 조회
    @Transactional(readOnly = true)
    public UserProfileResponseDto getMe() {
        String currentId = getActiveUserId();
        User user = userRepository.findByUserId(currentId)
                .orElseGet(() -> User.builder()
                        .userId(currentId)
                        .email(currentId + "@aligncare.local")
                        .name("사용자 (" + currentId + ")")
                        .authProvider("LOCAL")
                        .build());

        return UserProfileResponseDto.from(user, firebaseFirestoreService.isFirebaseEnabled());
    }

    // # 헬퍼: 이메일 기반 고유 userId 생성
    private String generateUserIdFromEmail(String email) {
        String prefix = email.split("@")[0].replaceAll("[^a-zA-Z0-9_-]", "");
        if (prefix.isBlank()) prefix = "user";
        if (!userRepository.existsByUserId(prefix)) {
            return prefix;
        }
        return prefix + "_" + UUID.randomUUID().toString().substring(0, 6);
    }

    // # 헬퍼: SHA-256 비밀번호 해싱
    private String hashPassword(String raw) {
        if (raw == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encoded = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : encoded) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    private String generateSimpleToken(User user) {
        return "ACTK_" + user.getUserId() + "_" + System.currentTimeMillis();
    }
}
