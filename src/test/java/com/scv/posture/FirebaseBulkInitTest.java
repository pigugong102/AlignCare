package com.scv.posture;

import com.scv.posture.domain.posture.dto.response.UserBenchmarkResponseDto;
import com.scv.posture.domain.posture.service.UserBenchmarkService;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import com.scv.posture.init.DataInitializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "firebase.enabled=true",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.url=jdbc:h2:mem:migratedb;DB_CLOSE_DELAY=-1;MODE=MySQL",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class FirebaseBulkInitTest {

    @Autowired
    private DataInitializer dataInitializer;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private FirebaseFirestoreService firebaseFirestoreService;

    @Autowired
    private UserBenchmarkService userBenchmarkService;

    @Test
    @DisplayName("user100 및 tuser100 계정 생성, 12월 1일 통계 등록 및 day/week/month 벤치마크 일관성 검증")
    void testBulkInit() {
        assertNotNull(dataInitializer);
        assertTrue(firebaseFirestoreService.isFirebaseEnabled());

        // 1. DataInitializer 실행 (2026-12-01 데이터 포함 Firestore 일괄 커밋)
        dataInitializer.run(null);

        // 2. 12월 1일 데이터 등록 확인
        List<Map<String, Object>> decStats = firebaseFirestoreService.fetchAllDashboardStats("2026-12-01");
        assertFalse(decStats.isEmpty(), "12월 1일 통계가 등록되어 있어야 함");
        System.out.println("[FirebaseBulkInitTest] 2026-12-01 stats fetched: " + decStats.size());

        UserBenchmarkService.clearBenchmarkCache();

        // 3. day (오늘), week (최근 7일), month (이번달) 벤치마크 검증
        for (String period : List.of("day", "week", "month")) {
            UserBenchmarkResponseDto res = userBenchmarkService.getBenchmarkStats(period, "user1");
            assertNotNull(res);
            System.out.printf("[Benchmark %s] Total: %d, AvgRate: %.1f%%, MyRate: %.1f%%, MyRank: %d (상위 %.1f%%)%n",
                    period, res.getTotalUserCount(), res.getAverageGoodPostureRate(), res.getMyGoodPostureRate(), res.getMyRank(), res.getTopPercentile());

            // 7일/이번달로 넘어가도 200명의 더미 데이터가 유실되지 않고 80% 근처를 안정적으로 유지해야 함
            assertTrue(res.getTotalUserCount() >= 100, period + " 총 사용자 수가 100명 이상이어야 함");
            assertTrue(res.getAverageGoodPostureRate() >= 75.0 && res.getAverageGoodPostureRate() <= 85.0,
                    period + " 평균 자세율이 75%~85% 범위여야 함 (실제: " + res.getAverageGoodPostureRate() + "%)");
        }
    }
}
