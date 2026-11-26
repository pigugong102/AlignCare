package com.scv.posture.init;

import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.entity.UserConfig;
import com.scv.posture.domain.user.repository.UserConfigRepository;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.domain.user.service.UserConfigService;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final UserRepository userRepository;
    private final UserConfigRepository userConfigRepository;
    private final UserConfigService userConfigService;
    private final FirebaseFirestoreService firebaseFirestoreService;

    // 초기 10명 더미 이름
    private static final String[] DUMMY_NAMES_10 = {
            "김가짜", "이가상", "박더미", "최모의", "정가공",
            "강허구", "조임시", "윤미존", "임허상", "한테스트"
    };

    // 성씨 및 이름 풀 (자연스러운 한국어 이름 조합용)
    private static final String[] SURNAMES = {
            "김", "이", "박", "최", "정", "강", "조", "윤", "장", "임",
            "한", "오", "서", "신", "권", "황", "안", "송", "류", "홍"
    };

    private static final String[] GIVEN_NAMES = {
            "민준", "서연", "도윤", "서윤", "예준", "지우", "시우", "하은", "하준", "지아",
            "주원", "서현", "지호", "수아", "준우", "하린", "건우", "지민", "우진", "예은",
            "지훈", "채원", "선우", "유나", "연우", "다은", "민재", "아린", "현우", "지원",
            "유준", "시은", "정우", "소율", "승우", "채은", "승현", "윤서", "시윤", "지유",
            "준혁", "서아", "은우", "다인", "시후", "은서", "진우", "수빈", "재윤", "나은"
    };

    // 비밀번호 1234 의 SHA-256 해시값
    private static final String DEFAULT_PW_HASH = "03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4";

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        initAllUsersAndDummyData();
    }

    // # user1 ~ user100 및 tuser1 ~ tuser100 배치 초기화 (로컬 DB + Firebase 일괄 커밋)
    private void initAllUsersAndDummyData() {
        log.info("[DataInitializer] Initializing users (user1~user100, tuser1~tuser100)...");

        // 1. 초기화 대상 계정 정보 맵 생성
        Map<String, UserSeed> seedMap = new LinkedHashMap<>();

        // 1-1. user1 ~ user100
        for (int i = 1; i <= 100; i++) {
            String uid = "user" + i;
            String name;
            if (i <= 10) {
                name = DUMMY_NAMES_10[i - 1];
            } else {
                name = SURNAMES[(i - 1) % SURNAMES.length] + GIVEN_NAMES[((i - 1) * 3) % GIVEN_NAMES.length];
            }
            String email = uid + "@aligncare.com";
            seedMap.put(uid, new UserSeed(uid, name, email, false, 0));
        }

        // 1-2. tuser1 ~ tuser100 (80% 근처 현실적 자세 통계 더미 데이터 포함)
        for (int i = 1; i <= 100; i++) {
            String uid = "tuser" + i;
            String name = "테스터" + i;
            String email = uid + "@aligncare.com";
            seedMap.put(uid, new UserSeed(uid, name, email, true, i));
        }

        // 2. 로컬 DB 유저 일괄 등록 (기존 사용자 보존)
        initLocalDatabase(seedMap);

        // 3. Firebase Cloud Firestore 배치 일괄 등록 (할당량 보호 - WriteBatch 1회 커밋)
        initCloudFirestoreBatch(seedMap);
    }

    private void initLocalDatabase(Map<String, UserSeed> seedMap) {
        try {
            List<User> existingUsers = userRepository.findAll();
            Set<String> existingUserIds = existingUsers.stream()
                    .map(User::getUserId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Set<String> existingEmails = existingUsers.stream()
                    .map(User::getEmail)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            List<User> usersToSave = new ArrayList<>();
            for (UserSeed seed : seedMap.values()) {
                if (!existingUserIds.contains(seed.userId) && !existingEmails.contains(seed.email)) {
                    usersToSave.add(User.builder()
                            .userId(seed.userId)
                            .name(seed.name)
                            .email(seed.email)
                            .password(DEFAULT_PW_HASH)
                            .authProvider("LOCAL")
                            .build());
                }
            }

            if (!usersToSave.isEmpty()) {
                userRepository.saveAll(usersToSave);
                log.info("[DataInitializer] Saved {} new users to local DB.", usersToSave.size());
            }

            // UserConfig 일괄 등록
            List<UserConfig> existingConfigs = userConfigRepository.findAll();
            Set<String> existingConfigUids = existingConfigs.stream()
                    .map(UserConfig::getUserId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            List<UserConfig> configsToSave = new ArrayList<>();
            for (String uid : seedMap.keySet()) {
                if (!existingConfigUids.contains(uid)) {
                    configsToSave.add(UserConfig.createDefault(uid));
                }
            }

            if (!configsToSave.isEmpty()) {
                userConfigRepository.saveAll(configsToSave);
                log.info("[DataInitializer] Saved {} new UserConfigs to local DB.", configsToSave.size());
            }
        } catch (Exception e) {
            log.warn("[DataInitializer] Error during local DB user initialization: {}", e.getMessage());
        }
    }

    private void initCloudFirestoreBatch(Map<String, UserSeed> seedMap) {
        if (!firebaseFirestoreService.isFirebaseEnabled()) return;

        try {
            String todayStr = LocalDate.now().toString();

            // 1. Cloud Firestore users 컬렉션 1회 쿼리
            List<Map<String, Object>> cloudUsers = firebaseFirestoreService.fetchAllUsers();
            Set<String> cloudUserIds = cloudUsers.stream()
                    .map(m -> (String) m.get("userId"))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            Map<String, Map<String, Object>> usersBatchMap = new LinkedHashMap<>();
            for (UserSeed seed : seedMap.values()) {
                if (!cloudUserIds.contains(seed.userId)) {
                    Map<String, Object> uDoc = new HashMap<>();
                    uDoc.put("userId", seed.userId);
                    uDoc.put("name", seed.name);
                    uDoc.put("email", seed.email);
                    uDoc.put("password", DEFAULT_PW_HASH);
                    uDoc.put("authProvider", "LOCAL");
                    uDoc.put("createdAt", LocalDateTime.now().toString());
                    uDoc.put("updatedAt", LocalDateTime.now().toString());

                    if (seed.isDummyStats) {
                        Map<String, Object> dummy = generateDummyStats(seed.userId, seed.seedIndex, todayStr);
                        uDoc.put("todayGoodPostureRate", dummy.get("goodPostureRate"));
                        uDoc.put("todayMeasurementTime", dummy.get("formattedTime"));
                    }
                    usersBatchMap.put(seed.userId, uDoc);
                }
            }

            if (!usersBatchMap.isEmpty()) {
                firebaseFirestoreService.batchSetDocuments("users", usersBatchMap);
                log.info("[DataInitializer] Batch synced {} users to Firestore.", usersBatchMap.size());
            }

            // 2. Cloud Firestore dashboard_stats 컬렉션 (오늘 날짜 및 12월 1일 기준 데이터 등록)
            List<Map<String, Object>> cloudStats = firebaseFirestoreService.fetchAllDashboardStats(todayStr);
            Set<String> cloudStatUserIds = cloudStats.stream()
                    .map(m -> (String) m.get("userId"))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            Map<String, Map<String, Object>> statsBatchMap = new LinkedHashMap<>();
            for (UserSeed seed : seedMap.values()) {
                if (!cloudStatUserIds.contains(seed.userId)) {
                    String docId = seed.userId + "_" + todayStr;
                    if (seed.isDummyStats) {
                        statsBatchMap.put(docId, generateDummyStats(seed.userId, seed.seedIndex, todayStr));
                    } else {
                        statsBatchMap.put(docId, generateEmptyStats(seed.userId, todayStr));
                    }
                }
            }

            // 12월 1일 기준 더미 데이터 추가 (월이 넘어가도 이번달/최근 통계가 유지되도록 보존)
            String decStr = "2026-12-01";
            List<Map<String, Object>> decStats = firebaseFirestoreService.fetchAllDashboardStats(decStr);
            Set<String> decStatUserIds = decStats.stream()
                    .map(m -> (String) m.get("userId"))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            for (UserSeed seed : seedMap.values()) {
                if (!decStatUserIds.contains(seed.userId)) {
                    String docId = seed.userId + "_" + decStr;
                    if (seed.isDummyStats) {
                        statsBatchMap.put(docId, generateDummyStats(seed.userId, seed.seedIndex, decStr));
                    } else {
                        statsBatchMap.put(docId, generateEmptyStats(seed.userId, decStr));
                    }
                }
            }

            if (!statsBatchMap.isEmpty()) {
                firebaseFirestoreService.batchSetDocuments("dashboard_stats", statsBatchMap);
                log.info("[DataInitializer] Batch synced {} dashboard_stats to Firestore.", statsBatchMap.size());
            }

        } catch (Exception e) {
            log.warn("[DataInitializer] Error during Firestore batch initialization: {}", e.getMessage());
        }
    }

    // # 80% 근처 현실적 자세 통계 더미 데이터 생성기
    private Map<String, Object> generateDummyStats(String userId, int index, String dateStr) {
        // 72.7% ~ 88.3% 범위 (평균 80.5%)
        int offset = ((index * 17 + 5) % 31) - 15;
        double goodRate = Math.round((80.5 + offset * 0.52) * 10.0) / 10.0;

        // 측정 시간: 1시간 30분 ~ 6시간 (5400s ~ 21600s, 평균 약 3.8시간)
        long totalSec = 5400L + ((index * 13 + 7) % 28) * 600L;
        long goodCount = Math.round(totalSec * (goodRate / 100.0));
        long badCount = Math.max(1L, totalSec - goodCount);

        // 부위별 불량 분포 (거북목 34%, 허리 28%, 라운드숄더 22%, 어깨 비대칭 16%)
        long turtleNeck = Math.round(badCount * (0.34 + ((index % 5) - 2) * 0.02));
        long trunkFlexion = Math.round(badCount * (0.28 + (((index + 2) % 5) - 2) * 0.02));
        long roundShoulder = Math.round(badCount * (0.22 + (((index + 1) % 5) - 2) * 0.02));
        long rem = Math.max(0L, badCount - turtleNeck - trunkFlexion - roundShoulder);
        long leftShoulder = rem / 2;
        long rightShoulder = rem - leftShoulder;

        Map<String, Long> badParts = new LinkedHashMap<>();
        badParts.put("turtleNeck", turtleNeck);
        badParts.put("trunkFlexion", trunkFlexion);
        badParts.put("roundShoulder", roundShoulder);
        badParts.put("leftShoulder", leftShoulder);
        badParts.put("rightShoulder", rightShoulder);

        long vibCount = Math.round(badCount * 0.18);
        String formatted = formatTime(totalSec);

        Map<String, Object> doc = new HashMap<>();
        doc.put("userId", userId);
        doc.put("period", "day");
        doc.put("date", dateStr);
        doc.put("deviceId", "dummy_device_" + (index % 10));
        doc.put("totalCount", totalSec);
        doc.put("totalMeasurementSeconds", totalSec);
        doc.put("goodPostureRate", goodRate);
        doc.put("formattedTime", formatted);
        doc.put("goodCount", goodCount);
        doc.put("badCount", badCount);
        doc.put("undetectedCount", 0L);
        doc.put("vibrationCount", vibCount);
        doc.put("avgVisionAngle", 14.5);
        doc.put("avgSensorAngle", 13.8);
        doc.put("badPartCounts", badParts);
        doc.put("vibrationPartCounts", badParts);

        return doc;
    }

    private Map<String, Object> generateEmptyStats(String userId, String dateStr) {
        Map<String, Long> emptyParts = new LinkedHashMap<>();
        emptyParts.put("turtleNeck", 0L);
        emptyParts.put("trunkFlexion", 0L);
        emptyParts.put("roundShoulder", 0L);
        emptyParts.put("leftShoulder", 0L);
        emptyParts.put("rightShoulder", 0L);

        Map<String, Object> doc = new HashMap<>();
        doc.put("userId", userId);
        doc.put("period", "day");
        doc.put("date", dateStr);
        doc.put("deviceId", "device_0");
        doc.put("totalCount", 0L);
        doc.put("totalMeasurementSeconds", 0L);
        doc.put("goodPostureRate", 0.0);
        doc.put("formattedTime", "0초");
        doc.put("goodCount", 0L);
        doc.put("badCount", 0L);
        doc.put("undetectedCount", 0L);
        doc.put("vibrationCount", 0L);
        doc.put("avgVisionAngle", 0.0);
        doc.put("avgSensorAngle", 0.0);
        doc.put("badPartCounts", emptyParts);
        doc.put("vibrationPartCounts", emptyParts);

        return doc;
    }

    private String formatTime(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        if (hours > 0) {
            return hours + "시간 " + minutes + "분";
        }
        return minutes + "분";
    }

    private record UserSeed(String userId, String name, String email, boolean isDummyStats, int seedIndex) {}
}
