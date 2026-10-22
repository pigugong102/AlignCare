package com.scv.posture;

import com.scv.posture.domain.auth.dto.request.FirebaseLoginRequestDto;
import com.scv.posture.domain.auth.dto.request.LoginRequestDto;
import com.scv.posture.domain.auth.dto.request.RegisterRequestDto;
import com.scv.posture.domain.auth.dto.response.AuthResponseDto;
import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.request.PostureLogRequestDto;
import com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureLogResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.service.PostureLogService;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.domain.user.dto.response.UserConfigResponseDto;
import com.scv.posture.domain.user.service.UserConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
    private AuthService authService;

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
        postureLogService.savePostureLog(logDto);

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
}
