package com.scv.posture;

import com.scv.posture.domain.posture.dto.request.PostureLogRequestDto;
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

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("prod")
class ScvPostureApplicationTests {

    @Autowired
    private PostureLogService postureLogService;

    @Autowired
    private PostureStatsService postureStatsService;

    @Autowired
    private UserConfigService userConfigService;

    @Test
    @DisplayName("스프링 부트 컨텍스트 및 기본 서비스 빈 로딩 검증")
    void contextLoads() {
        assertNotNull(postureLogService);
        assertNotNull(postureStatsService);
        assertNotNull(userConfigService);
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

        java.time.LocalDate today = java.time.LocalDate.now();
        com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto deleteResult =
                postureStatsService.deleteLogsByDateRange(today, today);

        assertNotNull(deleteResult);
        assertTrue(deleteResult.getDeletedCount() >= 1);
        assertEquals(today.toString(), deleteResult.getStartDate());
        assertEquals(today.toString(), deleteResult.getEndDate());
    }
}
