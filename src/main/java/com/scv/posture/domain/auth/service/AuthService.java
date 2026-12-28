package com.scv.posture.domain.auth.service;

import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateNameRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdatePasswordRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateUserIdRequestDto;
import com.scv.posture.domain.auth.dto.response.AuthResponseDto;
import com.scv.posture.domain.auth.dto.response.UserProfileResponseDto;
import com.scv.posture.domain.posture.repository.PostureLogRepository;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.domain.posture.service.UserBenchmarkService;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.domain.user.service.UserConfigService;
import com.scv.posture.global.exception.CustomException;
import com.scv.posture.global.exception.ErrorCode;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
public class AuthService {

    private static final SecureRandom TOKEN_RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
    private final PostureLogRepository postureLogRepository;
    private final FirebaseFirestoreService firebaseFirestoreService;
    private final UserConfigService userConfigService;
    private final PostureStatsService postureStatsService;

    public AuthService(UserRepository userRepository,
                       UserConfigRepository userConfigRepository,
                       PostureLogRepository postureLogRepository,
                       FirebaseFirestoreService firebaseFirestoreService,
                       UserConfigService userConfigService,
                       @Lazy PostureStatsService postureStatsService) {
        this.userRepository = userRepository;
        this.userConfigRepository = userConfigRepository;
        this.postureLogRepository = postureLogRepository;
        this.firebaseFirestoreService = firebaseFirestoreService;
        this.userConfigService = userConfigService;
        this.postureStatsService = postureStatsService;
    }

    // # 현재 데스크톱 프로세스에서 활성화된 사용자 ID (초기값: user1)
    private volatile String activeUserId = "user1";

    public String getActiveUserId() {
        return (activeUserId != null && !activeUserId.isBlank()) ? activeUserId : "user1";
    }

    public synchronized void setActiveUserId(String userId) {
        if (userId != null && !userId.isBlank()) {
            this.activeUserId = userId.trim();
            log.info("[AuthService] Active user switched to: {}", this.activeUserId);
        }
    }

    // # 세션 복원 시 계정 존재 확인 후 클라우드 계정/설정/자세 측정 데이터 동기화 (네트워크 I/O 중 DB 트랜잭션 점유 배제)
    public void restoreSession(String userId) {
        if (userId == null || userId.isBlank()) return;
        String target = userId.trim();
        if (target.contains("/")) return;

        boolean existsLocally = userRepository.findByUserId(target).isPresent();
        boolean syncedFromCloud = false;
        try {
            syncedFromCloud = syncUserFromFirebaseIfPresent(target).isPresent();
        } catch (Exception e) {
            log.warn("[AuthService] Cloud user lookup skipped during session restore for '{}': {}", target, e.getMessage());
        }

        if (!existsLocally && !syncedFromCloud) {
            log.warn("[AuthService] Ignoring session restore for unknown user '{}'.", target);
            return;
        }

        setActiveUserId(target);
        try {
            userConfigService.syncConfigFromCloud(target);
        } catch (Exception e) {
            log.warn("[AuthService] Session config sync skipped for '{}': {}", target, e.getMessage());
        }
        try {
            postureStatsService.syncLogsFromCloudAsync(target, true);
        } catch (Exception e) {
            log.warn("[AuthService] Session stats sync skipped for '{}': {}", target, e.getMessage());
        }
    }

    // # 회원가입 (아이디 또는 이메일 지원, 대소문자 엄격 구분, 이메일 인증 없이 즉시 가입 및 활성화)
    @Transactional
    public AuthResponseDto register(RegisterRequestDto dto) {
        String input = dto.getEmail().trim();
        // 한글 포함 여부 검증 (아이디 및 이메일에 한글 불가)
        if (input.matches(".*[ㄱ-ㅎㅏ-ㅣ가-힣].*")) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "아이디에는 한글을 사용할 수 없습니다. (영문 및 숫자 사용 권장)");
        }
        if (!input.contains("@")) {
            if (!input.matches("^[a-zA-Z0-9_.-]{3,50}$")) {
                throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "아이디는 3~50자의 영문, 숫자, 특수문자(-, _, .)만 사용 가능합니다.");
            }
        }
        if (input.contains("/") || input.length() > 50) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "아이디 형식이 올바르지 않습니다 (50자 이하, '/' 불가).");
        }
        if (userRepository.existsByEmail(input) || userRepository.existsByUserId(input)) {
            throw new CustomException(ErrorCode.DUPLICATE_EMAIL, "이미 사용 중인 아이디 또는 이메일입니다: " + input);
        }

        // 클라우드 Firestore 중복 확인 (다른 PC에서 이미 가입한 아이디 차단)
        if (firebaseFirestoreService.existsUser(input)) {
            throw new CustomException(ErrorCode.DUPLICATE_EMAIL, "클라우드에 이미 등록된 아이디 또는 이메일입니다: " + input);
        }

        String userId = input.contains("@") ? generateUserIdFromEmail(input) : input;
        String email = input.contains("@") ? input : input + "@aligncare.local";
        String hashedPassword = hashPassword(dto.getPassword());

        User user = User.builder()
                .userId(userId)
                .email(email)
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

    // # 로그인 (대소문자 엄격 구분 및 클라우드 최신 프로필/설정/자세 측정 로그 통합 동기화)
    @Transactional
    public AuthResponseDto login(LoginRequestDto dto) {
        String input = dto.getEmail().trim();

        // 1. 클라우드 Firestore에 계정 정보가 있으면 로컬 DB와 최신 상태 동기화 후 조회 (대소문자 정확히 일치 검증)
        User user = syncUserFromFirebaseIfPresent(input)
                .filter(u -> input.equals(u.getUserId()) || input.equals(u.getEmail()))
                .or(() -> userRepository.findByEmail(input).filter(u -> input.equals(u.getEmail())))
                .or(() -> userRepository.findByUserId(input).filter(u -> input.equals(u.getUserId())))
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "등록되지 않은 아이디 또는 이메일입니다."));

        String inputHashed = hashPassword(dto.getPassword());
        if (user.getPassword() == null || user.getPassword().isBlank() || !matchesPasswordHash(user.getPassword(), inputHashed)) {
            throw new CustomException(ErrorCode.INVALID_PASSWORD, "비밀번호가 올바르지 않습니다.");
        }

        // 2. 다른 기기/환경에서 저장한 설정 및 자세 측정 로그를 로컬 DB로 즉시 동기화
        userConfigService.syncConfigFromCloud(user.getUserId());
        if (!userConfigRepository.existsByUserId(user.getUserId())) {
            userConfigRepository.save(UserConfig.createDefault(user.getUserId()));
        }
        postureStatsService.clearStatsCache(user.getUserId());
        postureStatsService.syncLogsFromCloud(user.getUserId(), true);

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

    // # 클라우드 Firestore에서 사용자 계정 조회 후 로컬 DB에 생성 또는 최신화
    private Optional<User> syncUserFromFirebaseIfPresent(String input) {
        return firebaseFirestoreService.findUser(input)
                .flatMap(data -> {
                    String rawUserId = asNonBlankString(data.get("userId"));
                    String email = asNonBlankString(data.get("email"));
                    String password = asNonBlankString(data.get("password"));
                    String firebaseUid = asNonBlankString(data.get("firebaseUid"));
                    String rawName = asNonBlankString(data.get("name"));
                    if (rawUserId == null || (email == null && rawName == null && password == null && firebaseUid == null)) {
                        return Optional.empty();
                    }

                    String name = (rawName != null) ? rawName : rawUserId;
                    String rawProvider = asNonBlankString(data.get("authProvider"));
                    String authProvider = (rawProvider != null) ? rawProvider : "LOCAL";

                    Optional<User> existingOpt = userRepository.findByUserId(rawUserId)
                            .filter(u -> rawUserId.equals(u.getUserId()))
                            .or(() -> email != null ? userRepository.findByEmail(email).filter(u -> email.equals(u.getEmail())) : Optional.empty());

                    User saved;
                    if (existingOpt.isPresent()) {
                        User existing = existingOpt.get();
                        existing.updateProfile(name, firebaseUid);
                        if (password != null) {
                            existing.updatePassword(password);
                        }
                        if (email != null) {
                            existing.updateEmail(email);
                        }
                        saved = userRepository.save(existing);
                    } else {
                        User newUser = User.builder()
                                .userId(rawUserId)
                                .email(email != null ? email : rawUserId + "@aligncare.local")
                                .name(name)
                                .password(password)
                                .authProvider(authProvider)
                                .firebaseUid(firebaseUid)
                                .build();
                        saved = userRepository.save(newUser);
                        log.info("[AuthService] Cloud user '{}' successfully synced into local DB.", rawUserId);
                    }
                    return Optional.of(saved);
                });
    }

    // # Firebase 소셜 / 토큰 연동 로그인
    @Transactional
    public AuthResponseDto firebaseLogin(FirebaseLoginRequestDto dto) {
        boolean tokenVerified = false;
        if (dto.getIdToken() != null && !dto.getIdToken().isBlank() && !FirebaseApp.getApps().isEmpty()) {
            try {
                FirebaseToken decoded = FirebaseAuth.getInstance().verifyIdToken(dto.getIdToken().trim());
                if (!dto.getFirebaseUid().equals(decoded.getUid())) {
                    throw new CustomException(ErrorCode.UNAUTHORIZED_ACCESS, "Firebase 인증 토큰 UID가 일치하지 않습니다.");
                }
                tokenVerified = true;
            } catch (CustomException ce) {
                throw ce;
            } catch (Exception e) {
                throw new CustomException(ErrorCode.UNAUTHORIZED_ACCESS, "유효하지 않은 Firebase 인증 토큰입니다.");
            }
        }

        String email = (dto.getEmail() != null && !dto.getEmail().isBlank())
                ? dto.getEmail().trim().toLowerCase()
                : "fb_" + dto.getFirebaseUid() + "@aligncare.cloud";

        String name = (dto.getName() != null && !dto.getName().isBlank())
                ? dto.getName().trim()
                : "Firebase 사용자";

        Optional<User> existingUserOpt = syncUserFromFirebaseIfPresent(email)
                .or(() -> userRepository.findByFirebaseUid(dto.getFirebaseUid()))
                .or(() -> userRepository.findByEmail(email));

        if (existingUserOpt.isPresent()) {
            User existingUser = existingUserOpt.get();
            if (!tokenVerified
                    && "LOCAL".equalsIgnoreCase(existingUser.getAuthProvider())
                    && existingUser.getPassword() != null
                    && !existingUser.getPassword().isBlank()) {
                throw new CustomException(ErrorCode.UNAUTHORIZED_ACCESS,
                        "기존 로컬 계정은 유효한 Firebase 토큰 또는 비밀번호 인증이 필요합니다.");
            }
        }

        User user = existingUserOpt.orElseGet(() -> {
            String sanitizedUid = dto.getFirebaseUid().replaceAll("[^a-zA-Z0-9_-]", "");
            if (sanitizedUid.isBlank()) sanitizedUid = UUID.randomUUID().toString().substring(0, 8);
            String newUserId = "fb_" + sanitizedUid.substring(0, Math.min(sanitizedUid.length(), 16));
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

        // 클라우드 설정 및 자세 측정 로그 동기화
        userConfigService.syncConfigFromCloud(user.getUserId());
        if (!userConfigRepository.existsByUserId(user.getUserId())) {
            UserConfig config = UserConfig.createDefault(user.getUserId());
            userConfigRepository.save(config);
            firebaseFirestoreService.syncUserConfig(config);
        }
        postureStatsService.clearStatsCache(user.getUserId());
        postureStatsService.syncLogsFromCloud(user.getUserId(), true);

        firebaseFirestoreService.syncUser(user);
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

    // # 로그아웃 (로그아웃 직전까지 측정한 오늘 통계 리포트를 클라우드에 최종 즉시 동기화 및 카메라 정지)
    public void logout() {
        String oldUserId;
        synchronized (this) {
            oldUserId = this.activeUserId;
        }
        log.info("[AuthService] Logging out user: {}", oldUserId);
        try {
            if (oldUserId != null && !oldUserId.isBlank()) {
                postureStatsService.clearStatsCache(oldUserId);
                postureStatsService.forceSyncDashboardStats(oldUserId);
            }
        } catch (Exception e) {
            log.warn("[AuthService] Failed to sync stats on logout for '{}': {}", oldUserId, e.getMessage());
        }

        try {
            com.scv.posture.global.config.VisionProcessManager.stopVisionProcess();
            log.info("[AuthService] Camera/Vision AI process stopped on logout.");
        } catch (Exception e) {
            log.warn("[AuthService] Failed to stop vision process on logout: {}", e.getMessage());
        }

        synchronized (this) {
            if (oldUserId == null || oldUserId.equals(this.activeUserId)) {
                this.activeUserId = "user1";
            }
        }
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

    // # 1. 사용자 이름 변경
    @Transactional
    public UserProfileResponseDto updateName(String targetUserId, UpdateNameRequestDto dto) {
        String uid = (targetUserId != null && !targetUserId.isBlank()) ? targetUserId.trim() : getActiveUserId();
        User user = userRepository.findByUserId(uid)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "사용자를 찾을 수 없습니다: " + uid));

        user.updateProfile(dto.getName().trim(), null);
        User saved = userRepository.save(user);
        firebaseFirestoreService.syncUser(saved);
        log.info("[AuthService] User name updated: {} -> {}", uid, saved.getName());

        return UserProfileResponseDto.from(saved, firebaseFirestoreService.isFirebaseEnabled());
    }

    // # 2. 사용자 ID(아이디) 변경 및 기존 설정/자세로그/Firestore 문서 일괄 이관
    @Transactional
    public AuthResponseDto updateUserId(String targetUserId, UpdateUserIdRequestDto dto) {
        String oldUserId = (targetUserId != null && !targetUserId.isBlank()) ? targetUserId.trim() : getActiveUserId();
        String newUserId = dto.getNewUserId().trim();

        if (newUserId.matches(".*[ㄱ-ㅎㅏ-ㅣ가-힣].*")) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "아이디에는 한글을 사용할 수 없습니다. (영문 및 숫자 사용 권장)");
        }
        if (!newUserId.matches("^[a-zA-Z0-9_.-]{3,50}$")) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "아이디는 3~50자의 영문, 숫자, 특수문자(-, _, .)만 사용 가능합니다.");
        }

        if (oldUserId.equals(newUserId)) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE, "현재 사용 중인 아이디와 동일합니다.");
        }

        if (!oldUserId.equals(newUserId)) {
            if (userRepository.existsByUserId(newUserId) || userRepository.existsByEmail(newUserId)) {
                throw new CustomException(ErrorCode.DUPLICATE_EMAIL, "이미 사용 중인 아이디입니다: " + newUserId);
            }

            if (firebaseFirestoreService.existsUser(newUserId)) {
                throw new CustomException(ErrorCode.DUPLICATE_EMAIL, "클라우드에 이미 등록된 아이디입니다: " + newUserId);
            }
        }

        User user = userRepository.findByUserId(oldUserId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "사용자를 찾을 수 없습니다: " + oldUserId));

        // 가상/기본 이메일 포맷인 경우 아이디 변경에 맞춰 이메일도 자동 갱신
        if (user.getEmail() != null && (user.getEmail().endsWith("@aligncare.local")
                || user.getEmail().equals(oldUserId + "@aligncare.com"))) {
            String domain = user.getEmail().endsWith("@aligncare.com") ? "@aligncare.com" : "@aligncare.local";
            String candidateEmail = newUserId + domain;
            if (!userRepository.existsByEmail(candidateEmail)) {
                user.updateEmail(candidateEmail);
            }
        }

        user.updateUserId(newUserId);
        User savedUser = userRepository.saveAndFlush(user);

        // UserConfig 이관
        UserConfig savedConfig = userConfigRepository.findByUserId(oldUserId).map(config -> {
            config.updateUserId(newUserId);
            return userConfigRepository.saveAndFlush(config);
        }).orElse(null);

        // 자세 로그 데이터 전체 이관
        postureLogRepository.updateUserIdBulk(oldUserId, newUserId);

        // 로컬 영속화 완료 후 Firestore 신규 동기화, 구 문서 삭제 및 통계/벤치마크 캐시 초기화
        if (savedConfig != null) {
            firebaseFirestoreService.syncUserConfig(savedConfig);
        }
        firebaseFirestoreService.syncUser(savedUser);
        firebaseFirestoreService.deleteDocument("users", oldUserId);
        firebaseFirestoreService.deleteDocument("user_configs", oldUserId);
        postureStatsService.clearStatsCache(oldUserId);
        postureStatsService.clearStatsCache(newUserId);
        UserBenchmarkService.clearBenchmarkCache();

        setActiveUserId(newUserId);
        String token = generateSimpleToken(savedUser);

        log.info("[AuthService] UserId updated successfully: {} -> {}", oldUserId, newUserId);

        return AuthResponseDto.success(
                token,
                savedUser.getUserId(),
                savedUser.getEmail(),
                savedUser.getName(),
                savedUser.getAuthProvider(),
                firebaseFirestoreService.isFirebaseEnabled()
        );
    }

    // # 3. 비밀번호 변경
    @Transactional
    public void updatePassword(String targetUserId, UpdatePasswordRequestDto dto) {
        String uid = (targetUserId != null && !targetUserId.isBlank()) ? targetUserId.trim() : getActiveUserId();
        User user = userRepository.findByUserId(uid)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "사용자를 찾을 수 없습니다: " + uid));

        String currentHashed = hashPassword(dto.getCurrentPassword());
        if (user.getPassword() != null && !user.getPassword().isBlank()) {
            if (!matchesPasswordHash(user.getPassword(), currentHashed)) {
                throw new CustomException(ErrorCode.INVALID_PASSWORD, "현재 비밀번호가 일치하지 않습니다.");
            }
        } else if (!"FIREBASE".equalsIgnoreCase(user.getAuthProvider())) {
            throw new CustomException(ErrorCode.INVALID_PASSWORD, "현재 비밀번호가 올바르지 않습니다.");
        }

        String newHashed = hashPassword(dto.getNewPassword());
        user.updatePassword(newHashed);
        User saved = userRepository.save(user);
        firebaseFirestoreService.syncUser(saved);
        log.info("[AuthService] Password updated successfully for user: {}", uid);
    }

    // # 4. 회원 탈퇴 (로컬 DB 및 Firestore 일괄 영구 삭제)
    @Transactional
    public void deleteAccount(String targetUserId, String password) {
        String uid = (targetUserId != null && !targetUserId.isBlank()) ? targetUserId.trim() : getActiveUserId();
        User user = userRepository.findByUserId(uid)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND, "사용자를 찾을 수 없습니다: " + uid));

        if (user.getPassword() != null && !user.getPassword().isBlank()) {
            if (password == null || password.isBlank()) {
                throw new CustomException(ErrorCode.INVALID_PASSWORD, "비밀번호를 입력해야 회원탈퇴를 진행할 수 있습니다.");
            }
            String inputHashed = hashPassword(password);
            if (!matchesPasswordHash(user.getPassword(), inputHashed)) {
                throw new CustomException(ErrorCode.INVALID_PASSWORD, "비밀번호가 일치하지 않아 회원탈퇴를 진행할 수 없습니다.");
            }
        }

        // 1. 해당 사용자의 자세 측정 로그 벌크 영구 삭제
        postureLogRepository.deleteByUserIdBulk(uid);

        // 2. 해당 사용자의 설정 정보 삭제
        userConfigRepository.deleteByUserId(uid);

        // 3. 사용자 계정 삭제
        userRepository.delete(user);

        // 4. Firebase Firestore 클라우드 동기화 문서 삭제
        firebaseFirestoreService.deleteDocument("users", uid);
        firebaseFirestoreService.deleteDocument("user_configs", uid);

        // 5. 캐시 초기화
        postureStatsService.clearStatsCache(uid);
        UserBenchmarkService.clearBenchmarkCache();

        // 6. 활성 사용자 초기화
        if (uid.equals(getActiveUserId())) {
            setActiveUserId("user1");
        }

        log.info("[AuthService] Account deleted successfully: {}", uid);
    }

    // # 헬퍼: 이메일 기반 고유 userId 생성
    private String generateUserIdFromEmail(String email) {
        String prefix = email.split("@")[0].replaceAll("[^a-zA-Z0-9_-]", "");
        if (prefix.isBlank()) prefix = "user";
        if (prefix.length() > 40) {
            prefix = prefix.substring(0, 40);
        }
        if (!userRepository.existsByUserId(prefix) && !firebaseFirestoreService.existsUser(prefix)) {
            return prefix;
        }
        return prefix + "_" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String asNonBlankString(Object val) {
        if (val == null) return null;
        String s = val.toString().trim();
        return s.isBlank() ? null : s;
    }

    // # 헬퍼: 상수 시간 해시 비교 (타이밍 공격 방지)
    private boolean matchesPasswordHash(String storedHash, String candidateHash) {
        if (storedHash == null || candidateHash == null) return false;
        return MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.UTF_8),
                candidateHash.getBytes(StandardCharsets.UTF_8)
        );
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
        byte[] bytes = new byte[24];
        TOKEN_RANDOM.nextBytes(bytes);
        return "ACTK_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
