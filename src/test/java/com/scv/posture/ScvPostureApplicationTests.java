package com.scv.posture;

import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateNameRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdatePasswordRequestDto;
import com.scv.posture.domain.auth.dto.request.UpdateUserIdRequestDto;
import com.scv.posture.domain.auth.dto.response.AuthResponseDto;
import com.scv.posture.domain.auth.dto.response.UserProfileResponseDto;
import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.request.PostureLogRequestDto;
import com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureLogResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.service.PostureLogService;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.domain.user.service.UserConfigService;
import com.scv.posture.global.common.RootController;
import com.scv.posture.global.exception.CustomException;
import com.scv.posture.global.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ScvPostureApplicationTests {

    @Autowired
    private PostureLogService postureLogService;

    @Autowired
    private PostureStatsService postureStatsService;

    @Autowired
    private UserConfigService userConfigService;

    @Autowired
    private UserConfigRepository userConfigRepository;

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RootController rootController;

    @Test
    @DisplayName("스프링 부트 컨텍스트 및 기본 서비스 빈 로딩 검증")
    void contextLoads() {
        assertNotNull(postureLogService);
        assertNotNull(postureStatsService);
        assertNotNull(userConfigService);
        assertNotNull(authService);
    }

    @Test
    @DisplayName("사용자 기본 설정 조회 및 정상 반환 검증")
    void testUserConfig() {
        UserConfigResponseDto config = userConfigService.getUserConfig("user1");
        assertNotNull(config);
        assertEquals("user1", config.getUserId());
        assertTrue(config.getPitchThreshold() > 0);
    }

    @Test
    @DisplayName("회원가입, 로그인 및 사용자별 데이터 분리 검증")
    void testAuthAndUserIsolation() {
        String testEmail = "test_" + System.currentTimeMillis() + "@aligncare.com";
        RegisterRequestDto registerDto = RegisterRequestDto.builder()
                .email(testEmail)
                .password("password123")
                .name("테스터")
                .build();

        AuthResponseDto registerRes = authService.register(registerDto);
        assertTrue(registerRes.isSuccess());
        assertNotNull(registerRes.getUserId());
        String testUserId = registerRes.getUserId();

        // 로그인 검증
        LoginRequestDto loginDto = LoginRequestDto.builder()
                .email(testEmail)
                .password("password123")
                .build();
        AuthResponseDto loginRes = authService.login(loginDto);
        assertTrue(loginRes.isSuccess());
        assertEquals(testUserId, loginRes.getUserId());

        // 사용자별 독립적인 자세 로그 적재
        PostureLogRequestDto logDto = PostureLogRequestDto.builder()
                .userId(testUserId)
                .visionAngle(10.0)
                .sensorAngle(9.5)
                .postureStatus("GOOD")
                .vibrationTriggered(false)
                .vibrationLevel(0)
                .build();
        PostureLogResponseDto savedLogRes = postureLogService.savePostureLog(logDto);
        assertNotNull(savedLogRes);

        // 해당 사용자의 통계 조회 시 최소 1건 확인
        PostureStatsResponseDto userStats = postureStatsService.getPostureStats("day", testUserId);
        assertNotNull(userStats);
        assertTrue(userStats.getTotalCount() >= 1L);

        // 다른 가상 사용자의 통계 조회 시 0건 (사용자 간 데이터 완벽 격리)
        PostureStatsResponseDto otherStats = postureStatsService.getPostureStats("day", "isolated_dummy_user");
        assertNotNull(otherStats);
        assertEquals(0L, otherStats.getTotalCount());
    }

    @Test
    @DisplayName("Firebase 연동 로그인 및 프로필 등록 검증")
    void testFirebaseLogin() {
        String fbUid = "fb_uid_" + System.currentTimeMillis();
        FirebaseLoginRequestDto fbDto = FirebaseLoginRequestDto.builder()
                .firebaseUid(fbUid)
                .email("cloud_user@google.com")
                .name("구글 클라우드 사용자")
                .build();

        AuthResponseDto fbRes = authService.firebaseLogin(fbDto);
        assertTrue(fbRes.isSuccess());
        assertEquals("FIREBASE", fbRes.getAuthProvider());
        assertNotNull(fbRes.getUserId());

        // Firebase 사용자 기본 설정 자동 생성 검증
        UserConfigResponseDto config = userConfigService.getUserConfig(fbRes.getUserId());
        assertNotNull(config);
        assertEquals(fbRes.getUserId(), config.getUserId());
    }

    @Test
    @DisplayName("자세 로그 저장 및 기간별 통계 집계 검증")
    void testPostureLogAndStats() {
        PostureLogRequestDto request = new PostureLogRequestDto();
        request.setVisionAngle(12.5);
        request.setSensorAngle(11.8);
        request.setPostureStatus("GOOD");
        request.setVibrationTriggered(false);
        request.setVibrationLevel(0);

        PostureLogResponseDto saveResult = postureLogService.savePostureLog(request);
        assertNotNull(saveResult);
        assertNotNull(saveResult.getSavedId());

        PostureStatsResponseDto stats = postureStatsService.getPostureStats("day");
        assertNotNull(stats);
        assertTrue(stats.getTotalCount() >= 1L);
    }

    @Test
    @DisplayName("달력 날짜 범위 기반 자세 측정 로그 일괄 삭제 검증")
    void testDateRangeDelete() {
        PostureLogRequestDto request = new PostureLogRequestDto();
        request.setVisionAngle(15.0);
        request.setSensorAngle(14.0);
        request.setPostureStatus("BAD");
        request.setVibrationTriggered(true);
        request.setVibrationLevel(3);

        postureLogService.savePostureLog(request);

        LocalDate today = LocalDate.now();
        PostureDeleteResponseDto deleteResult =
                postureStatsService.deleteLogsByDateRange(today, today);

        assertNotNull(deleteResult);
        assertTrue(deleteResult.getDeletedCount() >= 1);
        assertEquals(today.toString(), deleteResult.getStartDate());
        assertEquals(today.toString(), deleteResult.getEndDate());
    }

    @Test
    @DisplayName("Firebase 서비스 계정 키 파일 유효성 및 로딩 검증")
    void testFirebaseKeyFileLoads() throws Exception {
        java.io.File localKey = new java.io.File("src/main/resources/scv-aligncare-firebase.json");
        org.springframework.core.io.ClassPathResource resource =
                new org.springframework.core.io.ClassPathResource("scv-aligncare-firebase.json");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                localKey.isFile() || resource.exists(),
                "scv-aligncare-firebase.json이 로컬에 없어 검증을 건너뜁니다."
        );
        try (java.io.InputStream is = localKey.isFile()
                ? new java.io.FileInputStream(localKey)
                : resource.getInputStream()) {
            com.google.auth.oauth2.GoogleCredentials credentials =
                    com.google.auth.oauth2.GoogleCredentials.fromStream(is);
            assertNotNull(credentials);
        }
    }

    @Test
    @DisplayName("user1 ~ user10 가짜 이름(김가짜, 이가상 등) 초기화 및 존재 확인")
    void testDummyAccountsFakeNames() {
        String[] expectedNames = {
                "김가짜", "이가상", "박더미", "최모의", "정가공",
                "강허구", "조임시", "윤미존", "임허상", "한테스트"
        };
        for (int i = 1; i <= 10; i++) {
            String uid = "user" + i;
            User user = userRepository.findByUserId(uid).orElse(null);
            assertNotNull(user, uid + " 계정이 존재해야 합니다.");
            assertEquals(expectedNames[i - 1], user.getName(), uid + "의 이름이 가짜 이름이어야 합니다.");
        }
    }

    @Test
    @DisplayName("내 계정 정보 변경(이름 변경, 비밀번호 변경, 아이디 변경) 통합 검증")
    void testAccountModifications() {
        String origUid = "mod_user_" + System.currentTimeMillis();
        RegisterRequestDto reg = RegisterRequestDto.builder()
                .name("변경전이름")
                .email(origUid)
                .password("oldPass123")
                .build();
        AuthResponseDto regRes = authService.register(reg);
        assertEquals(origUid, regRes.getUserId());

        // 1. 이름 변경 검증
        UpdateNameRequestDto nameReq = UpdateNameRequestDto.builder().name("새로운이름").build();
        UserProfileResponseDto nameRes = authService.updateName(origUid, nameReq);
        assertEquals("새로운이름", nameRes.getName());

        // 2. 비밀번호 변경 검증
        UpdatePasswordRequestDto pwReq = UpdatePasswordRequestDto.builder()
                .currentPassword("oldPass123")
                .newPassword("newPass456")
                .build();
        authService.updatePassword(origUid, pwReq);

        // 변경된 비밀번호로 정상 로그인 확인
        AuthResponseDto loginRes = authService.login(LoginRequestDto.builder().email(origUid).password("newPass456").build());
        assertTrue(loginRes.isSuccess());

        // 3. 아이디 변경 검증
        String newUid = "mod_new_" + System.currentTimeMillis();
        UpdateUserIdRequestDto idReq = UpdateUserIdRequestDto.builder().newUserId(newUid).build();
        AuthResponseDto idRes = authService.updateUserId(origUid, idReq);
        assertEquals(newUid, idRes.getUserId());

        // 새 아이디로 로그인 확인
        AuthResponseDto newLoginRes = authService.login(LoginRequestDto.builder().email(newUid).password("newPass456").build());
        assertTrue(newLoginRes.isSuccess());
        assertEquals(newUid, newLoginRes.getUserId());

        // 구 아이디는 더 이상 조회되지 않음 확인
        assertTrue(userRepository.findByUserId(origUid).isEmpty());

        // 4. 회원 탈퇴 검증
        authService.deleteAccount(newUid, "newPass456");
        assertTrue(userRepository.findByUserId(newUid).isEmpty(), "탈퇴 후 유저 정보가 삭제되어야 합니다.");
        assertTrue(userConfigRepository.findByUserId(newUid).isEmpty(), "탈퇴 후 유저 설정이 삭제되어야 합니다.");
    }

    @Test
    @DisplayName("회원가입 시 아이디에 한글 포함 시 차단 검증")
    void testKoreanUserIdRejected() {
        RegisterRequestDto regKorean = RegisterRequestDto.builder()
                .name("테스터")
                .email("홍길동123")
                .password("pass1234")
                .build();

        assertThrows(CustomException.class, () -> {
            authService.register(regKorean);
        }, "아이디에 한글이 포함된 경우 회원가입이 거절되어야 합니다.");
    }

    @Test
    @DisplayName("로컬 계정 회원탈퇴 시 비밀번호 누락/공백 우회 차단 검증")
    void testDeleteAccountRequiresPasswordForLocalUser() {
        String uid = "del_sec_" + System.currentTimeMillis();
        RegisterRequestDto reg = RegisterRequestDto.builder()
                .name("탈퇴보안테스트")
                .email(uid)
                .password("pass1234")
                .build();
        authService.register(reg);

        CustomException exNull = assertThrows(CustomException.class, () -> authService.deleteAccount(uid, null));
        assertEquals(ErrorCode.INVALID_PASSWORD, exNull.getErrorCode());

        CustomException exBlank = assertThrows(CustomException.class, () -> authService.deleteAccount(uid, ""));
        assertEquals(ErrorCode.INVALID_PASSWORD, exBlank.getErrorCode());

        assertTrue(userRepository.findByUserId(uid).isPresent(), "비밀번호 미입력 시 계정이 삭제되면 안 됩니다.");

        authService.deleteAccount(uid, "pass1234");
        assertTrue(userRepository.findByUserId(uid).isEmpty(), "올바른 비밀번호 입력 시 계정이 삭제되어야 합니다.");
    }

    @Test
    @DisplayName("음성 파일 API 경로 탐색 및 비오디오 확장자 차단 검증")
    void testSoundFileServingBlocksTraversalAndNonAudio() {
        ResponseEntity<?> traversal = rootController.serveSoundFile(null, "../application.properties");
        assertEquals(HttpStatus.BAD_REQUEST, traversal.getStatusCode());

        ResponseEntity<?> badDir = rootController.serveSoundFile("..", "README.txt");
        assertEquals(HttpStatus.BAD_REQUEST, badDir.getStatusCode());

        ResponseEntity<?> nonAudio = rootController.serveSoundFile(null, "README.txt");
        assertEquals(HttpStatus.BAD_REQUEST, nonAudio.getStatusCode());

        ResponseEntity<?> validAudio = rootController.serveSoundFile("ai_female", "alert.mp3");
        assertEquals(HttpStatus.OK, validAudio.getStatusCode());
    }

    @Test
    @DisplayName("인증 토큰 난수화 및 예측 불가능성 검증")
    void testAuthTokenIsRandomAndNonPredictable() {
        String uid = "tok_sec_" + System.currentTimeMillis();
        RegisterRequestDto reg = RegisterRequestDto.builder()
                .name("토큰보안테스트")
                .email(uid)
                .password("pass1234")
                .build();
        authService.register(reg);

        AuthResponseDto login1 = authService.login(LoginRequestDto.builder().email(uid).password("pass1234").build());
        AuthResponseDto login2 = authService.login(LoginRequestDto.builder().email(uid).password("pass1234").build());

        assertNotNull(login1.getToken());
        assertNotNull(login2.getToken());
        assertTrue(login1.getToken().startsWith("ACTK_"));
        assertTrue(login1.getToken().length() >= 36);
        assertFalse(login1.getToken().contains(uid), "토큰에 사용자 ID가 평문 포함되면 안 됩니다.");
        assertNotEquals(login1.getToken(), login2.getToken(), "연속 로그인 토큰은 매번 달라야 합니다.");

        authService.deleteAccount(uid, "pass1234");
    }
}
