package com.scv.posture;

import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.entity.PostureLog;
import com.scv.posture.domain.posture.repository.PostureLogRepository;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.domain.user.service.UserConfigService;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.Rollback;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

@SpringBootTest
@ActiveProfiles("dev")
public class DummyDataGeneratorTest {

    @Autowired
    private PostureLogRepository postureLogRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserConfigService userConfigService;

    @Autowired
    private FirebaseFirestoreService firebaseFirestoreService;

    @Test
    @Transactional
    @Rollback(false)
    void generate30DaysDummyDataForUser5() throws InterruptedException {
        String userId = "user5";

        // 1. user5 계정 및 설정 확인 및 등록
        if (!userRepository.existsByUserId(userId)) {
            User user = User.builder()
                    .userId(userId)
                    .email(userId + "@aligncare.com")
                    .password("03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4") // 1234
                    .name("정가공")
                    .authProvider("LOCAL")
                    .build();
            userRepository.save(user);
            firebaseFirestoreService.syncUser(user);
        }
        userConfigService.getUserConfig(userId);

        // 2. 기존 user5의 30일 범위 로그 정리 후 새로 적재 (중복 방지)
        LocalDate today = LocalDate.now();
        LocalDateTime rangeStart = today.minusDays(30).atStartOfDay();
        LocalDateTime rangeEnd = today.atTime(LocalTime.MAX);
        postureLogRepository.deleteByUserIdAndTimestampBetweenBulk(userId, rangeStart, rangeEnd);

        Random random = new Random(2026);
        List<PostureLog> allLogs = new ArrayList<>();

        for (int dayOffset = 29; dayOffset >= 0; dayOffset--) {
            LocalDate date = today.minusDays(dayOffset);

            // 날짜가 최근으로 올수록 점진적으로 자세가 개선되는 추세 (62% -> 85%)
            double baseGoodRatio = 0.62 + (0.23 * (30 - dayOffset) / 30.0);

            boolean isWeekend = (date.getDayOfWeek().getValue() >= 6);
            // 하루당 50~80건 (30일 총 약 1800~2000건 -> Firestore 할당량 안전)
            int logCount = isWeekend ? (35 + random.nextInt(15)) : (65 + random.nextInt(25));

            int dayGood = 0;
            int dayBad = 0;
            int dayUndetected = 0;
            int dayVib = 0;
            double sumVision = 0.0;
            double sumSensor = 0.0;
            int badStreak = 0;

            for (int i = 0; i < logCount; i++) {
                int hour = 9 + (int) ((i / (double) logCount) * 9); // 09:00 ~ 17:59
                int minute = random.nextInt(60);
                int second = random.nextInt(60);
                LocalDateTime logTime = date.atTime(hour, minute, second);

                double r = random.nextDouble();
                String status;
                double visionAngle;
                double sensorAngle;
                boolean vib = false;
                int vibLevel = 0;

                if (r < 0.04) {
                    status = "UNDETECTED";
                    visionAngle = 0.0;
                    sensorAngle = 8.0 + random.nextDouble() * 4.0;
                    dayUndetected++;
                    badStreak = 0;
                } else if (r < (0.04 + baseGoodRatio)) {
                    status = "GOOD";
                    visionAngle = 7.0 + random.nextDouble() * 5.5; // 7 ~ 12.5도
                    sensorAngle = 6.5 + random.nextDouble() * 6.0; // 6.5 ~ 12.5도
                    dayGood++;
                    badStreak = 0;
                } else {
                    status = "BAD";
                    visionAngle = 16.5 + random.nextDouble() * 9.0; // 16.5 ~ 25.5도
                    sensorAngle = 16.0 + random.nextDouble() * 8.5; // 16.0 ~ 24.5도
                    dayBad++;
                    badStreak++;
                    if (badStreak >= 3) {
                        vib = true;
                        vibLevel = 3;
                        dayVib++;
                    }
                }

                sumVision += visionAngle;
                sumSensor += sensorAngle;

                PostureLog logEntity = PostureLog.builder()
                        .userId(userId)
                        .timestamp(logTime)
                        .visionAngle(Math.round(visionAngle * 10.0) / 10.0)
                        .sensorAngle(Math.round(sensorAngle * 10.0) / 10.0)
                        .postureStatus(status)
                        .vibrationTriggered(vib)
                        .vibrationLevel(vibLevel)
                        .build();

                allLogs.add(logEntity);
            }

            // 일별 대시보드 요약 통계 생성 및 Firestore 동기화
            long total = dayGood + dayBad + dayUndetected;
            double rate = total > 0 ? Math.round((dayGood * 100.0 / total) * 10.0) / 10.0 : 0.0;
            double avgVis = total > 0 ? Math.round((sumVision / total) * 10.0) / 10.0 : 0.0;
            double avgSens = total > 0 ? Math.round((sumSensor / total) * 10.0) / 10.0 : 0.0;

            PostureStatsResponseDto dayStats = PostureStatsResponseDto.builder()
                    .period("day")
                    .startTime(date.atStartOfDay())
                    .endTime(date.atTime(LocalTime.MAX))
                    .totalCount(total)
                    .totalMeasurementSeconds(total)
                    .formattedMeasurementTime(total + "초")
                    .goodPostureRate(rate)
                    .totalVibrationCount((long) dayVib)
                    .avgVisionAngle(avgVis)
                    .avgSensorAngle(avgSens)
                    .goodCount((long) dayGood)
                    .badCount((long) dayBad)
                    .undetectedCount((long) dayUndetected)
                    .build();

            // Firestore dashboard_stats 동기화
            firebaseFirestoreService.syncDashboardStats(userId, date.toString(), dayStats);
            if (dayOffset == 0) {
                firebaseFirestoreService.syncDashboardStats(userId, "day", dayStats);
            }
        }

        // MariaDB에 전체 로그 배치 저장
        postureLogRepository.saveAll(allLogs);
        System.out.println("=================================================");
        System.out.println(">>> [성공] user5 계정에 30일치 더미 데이터 총 " + allLogs.size() + "건 적재 완료!");
        System.out.println("=================================================");

        // Firestore 개별 로그 비동기 동기화 (최근 일자 위주로 Firestore 적재)
        for (PostureLog pl : allLogs) {
            firebaseFirestoreService.syncPostureLog(pl);
        }

        // 비동기 작업 대기
        Thread.sleep(3000);
    }

    @Test
    void verifyDataCount() {
        LocalDate today = LocalDate.now();
        LocalDateTime rangeStart = today.minusDays(35).atStartOfDay();
        LocalDateTime rangeEnd = today.atTime(LocalTime.MAX);
        var stats = postureLogRepository.getStatsByUserIdAndPeriod("user5", rangeStart, rangeEnd);
        System.out.println("=================================================");
        System.out.println(">>> user5 검증 결과: totalCount=" + (stats != null ? stats.getTotalCount() : 0));
        System.out.println(">>> goodCount=" + (stats != null ? stats.getGoodCount() : 0));
        System.out.println(">>> badCount=" + (stats != null ? stats.getBadCount() : 0));
        System.out.println(">>> vibrationCount=" + (stats != null ? stats.getVibrationCount() : 0));
        System.out.println("=================================================");
    }
}
