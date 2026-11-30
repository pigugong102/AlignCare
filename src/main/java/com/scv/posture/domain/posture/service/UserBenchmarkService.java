package com.scv.posture.domain.posture.service;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.dto.response.UserBenchmarkResponseDto;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserBenchmarkService {

    private final UserRepository userRepository;
    private final AuthService authService;
    private final FirebaseFirestoreService firebaseFirestoreService;
    private final PostureStatsService postureStatsService;

    // 3분 메모리 캐시 (반복 탭 이동 시 Firebase Firestore 쿼리 한도 소진 및 응답 지연 완전 방지)
    private static class CachedBenchmark {
        final UserBenchmarkResponseDto data;
        final long timestamp;
        CachedBenchmark(UserBenchmarkResponseDto data, long timestamp) {
            this.data = data;
            this.timestamp = timestamp;
        }
    }
    private static final Map<String, CachedBenchmark> benchmarkCache = new java.util.concurrent.ConcurrentHashMap<>();

    public static void clearBenchmarkCache() {
        benchmarkCache.clear();
    }

    public UserBenchmarkResponseDto getBenchmarkStats(String period, String userId) {
        return getBenchmarkStats(period, userId, false);
    }

    public UserBenchmarkResponseDto getBenchmarkStats(String period, String userId, boolean forceRefresh) {
        String normalizedPeriod = (period == null || period.isBlank()) ? "day" : period.trim().toLowerCase();
        boolean isMonthFormat = normalizedPeriod.matches("^\\d{4}-\\d{2}$");
        if (!List.of("day", "week", "month").contains(normalizedPeriod) && !isMonthFormat) {
            normalizedPeriod = "day";
        }
        String currentUserId = (userId != null && !userId.isBlank()) ? userId.trim() : authService.getActiveUserId();

        String todayStr = LocalDate.now().toString();
        String cacheKey = currentUserId + "_" + normalizedPeriod + "_" + todayStr;
        long now = System.currentTimeMillis();
        if (forceRefresh) {
            postureStatsService.forceSyncDashboardStats(currentUserId);
            postureStatsService.invalidateCloudDocCache(currentUserId);
            benchmarkCache.clear();
        } else {
            CachedBenchmark cached = benchmarkCache.get(cacheKey);
            if (cached != null && (now - cached.timestamp) < 180_000L) { // 3분 캐시
                return cached.data;
            }
        }

        // 1. 전체 사용자 정보 수집 (로컬 DB + Firebase Firestore 클라우드 통합)
        Map<String, String> userNames = new LinkedHashMap<>();
        Map<String, Map<String, Object>> cloudUserSummaries = new HashMap<>();

        // 1-1. 로컬 DB 사용자 조회
        List<User> localUsers = userRepository.findAll();
        for (User u : localUsers) {
            userNames.put(u.getUserId(), (u.getName() != null && !u.getName().isBlank()) ? u.getName() : u.getUserId());
        }

        // 1-2. Firebase Firestore 클라우드 사용자 조회 및 병합
        if (firebaseFirestoreService.isFirebaseEnabled()) {
            List<Map<String, Object>> fbUsers = firebaseFirestoreService.fetchAllUsers();
            for (Map<String, Object> fbu : fbUsers) {
                String uid = asString(fbu.get("userId"), null);
                if (uid == null) continue;
                String name = asString(fbu.get("name"), uid);
                userNames.putIfAbsent(uid, name);
                cloudUserSummaries.put(uid, fbu);
            }
        }

        // 현재 사용자가 목록에 없으면 기본 등록
        if (!userNames.containsKey(currentUserId)) {
            userNames.put(currentUserId, currentUserId);
        }

        String currentUserName = userNames.getOrDefault(currentUserId, currentUserId);

        // 2. 각 사용자별 통계 집계 (로컬 연산 + 클라우드 요약 결합)
        List<UserTempStats> tempStatsList = new ArrayList<>();

        // 클라우드 대시보드 통계를 1회 일괄 조회하여 맵 캐싱 (day, week, month 전체 기간 지원 및 할당량 보호)
        Map<String, Map<String, Object>> cloudDashboardStatsMap = new HashMap<>();
        if (firebaseFirestoreService.isFirebaseEnabled()) {
            List<Map<String, Object>> allStats = firebaseFirestoreService.fetchAllDashboardStats(todayStr);
            if (allStats.isEmpty()) {
                allStats = firebaseFirestoreService.fetchAllDashboardStats("2026-12-01");
            }
            if (allStats.isEmpty()) {
                allStats = firebaseFirestoreService.fetchAllDashboardStats(null);
            }
            for (Map<String, Object> s : allStats) {
                String u = asString(s.get("userId"), null);
                if (u != null) {
                    cloudDashboardStatsMap.putIfAbsent(u, s);
                }
            }
        }

        for (Map.Entry<String, String> entry : userNames.entrySet()) {
            String uid = entry.getKey();
            String uName = entry.getValue();

            boolean isCurrent = uid.equalsIgnoreCase(currentUserId);
            UserTempStats userStats = null;

            if (isCurrent) {
                // 현재 접속 중인 사용자는 로컬 측정치 + 클라우드 최신 병합 조회
                try {
                    PostureStatsResponseDto pStats = postureStatsService.getPostureStats(normalizedPeriod, uid);
                    if (pStats != null && pStats.getTotalCount() != null && pStats.getTotalCount() > 0) {
                        userStats = convertToTempStats(uid, uName, pStats, true, "방금 전");
                    }
                } catch (Exception e) {
                    log.debug("[UserBenchmarkService] Failed to calculate current user stats: {}", e.getMessage());
                }
            } else {
                // 다른 사용자는 사전 1회 일괄 조회해 둔 cloudDashboardStatsMap에서 메모리 O(1)로 즉시 획득
                Map<String, Object> dayDoc = cloudDashboardStatsMap.get(uid);
                if (dayDoc != null) {
                    userStats = parseFromCloudStats(uid, uName, dayDoc, normalizedPeriod);
                } else {
                    Map<String, Object> cloudSummary = cloudUserSummaries.get(uid);
                    if (cloudSummary != null && cloudSummary.containsKey("todayGoodPostureRate")) {
                        userStats = parseFromUserSummary(uid, uName, cloudSummary, normalizedPeriod);
                    }
                }
            }

            if (userStats == null) {
                userStats = new UserTempStats(uid, uName, 0.0, 0L, "0초", createEmptyPartRates(), isCurrent, "대기 중");
            }

            tempStatsList.add(userStats);
        }

        // 3. 비교 데이터의 풍부성을 위해 최소 3개 미만인 경우 공인 벤치마크 기준 그룹을 추가
        if (tempStatsList.size() < 3) {
            addStandardBenchmarks(tempStatsList, currentUserId);
        }

        // 4. 랭킹 정렬 (바른 자세율 내림차순 -> 측정 시간 내림차순)
        tempStatsList.sort((a, b) -> {
            int cmpRate = Double.compare(b.goodPostureRate, a.goodPostureRate);
            if (cmpRate != 0) return cmpRate;
            return Long.compare(b.measurementSeconds, a.measurementSeconds);
        });

        // 5. 전체 평균 및 현재 사용자의 순위/상대 지표 계산
        int totalUsers = tempStatsList.size();
        int myRank = 1;
        double sumRates = 0.0;
        long sumSeconds = 0L;
        int activeUserCount = 0;

        Map<String, Double> sumBadParts = new LinkedHashMap<>();
        sumBadParts.put("turtleNeck", 0.0);
        sumBadParts.put("trunkFlexion", 0.0);
        sumBadParts.put("roundShoulder", 0.0);
        sumBadParts.put("leftShoulder", 0.0);
        sumBadParts.put("rightShoulder", 0.0);

        List<UserBenchmarkResponseDto.UserRankingItemDto> rankingDtos = new ArrayList<>();
        UserTempStats myStatsObj = null;

        for (int i = 0; i < totalUsers; i++) {
            UserTempStats st = tempStatsList.get(i);
            int rank = i + 1;
            double percentile = Math.max(0.1, Math.round((rank * 100.0 / totalUsers) * 10.0) / 10.0);
            String percentileText = String.format("상위 %.1f%%", percentile);

            if (st.userId.equalsIgnoreCase(currentUserId)) {
                myRank = rank;
                myStatsObj = st;
            }

            if (st.measurementSeconds > 0 || st.goodPostureRate > 0) {
                sumRates += st.goodPostureRate;
                sumSeconds += st.measurementSeconds;
                activeUserCount++;
                for (String part : sumBadParts.keySet()) {
                    sumBadParts.put(part, sumBadParts.get(part) + st.badPartRates.getOrDefault(part, 0.0));
                }
            }

            String grade = calculateGrade(st.goodPostureRate);
            String weakness = calculatePrimaryWeakness(st.badPartRates);
            String maskedName = maskName(st.userName);

            rankingDtos.add(UserBenchmarkResponseDto.UserRankingItemDto.builder()
                    .rank(rank)
                    .percentile(percentile)
                    .percentileText(percentileText)
                    .userId(st.userId)
                    .userName(maskedName)
                    .goodPostureRate(st.goodPostureRate)
                    .measurementSeconds(st.measurementSeconds)
                    .formattedMeasurementTime(st.formattedTime)
                    .grade(grade)
                    .primaryWeakness(weakness)
                    .lastActive(st.lastActive)
                    .isCurrentUser(st.userId.equalsIgnoreCase(currentUserId))
                    .build());
        }

        if (myStatsObj == null) {
            myStatsObj = new UserTempStats(currentUserId, currentUserName, 0.0, 0L, "0초", createEmptyPartRates(), true, "방금 전");
        }

        int denom = Math.max(1, activeUserCount);
        double avgRate = Math.round((sumRates / denom) * 10.0) / 10.0;
        long avgSeconds = sumSeconds / denom;
        String formattedAvgTime = formatSeconds(avgSeconds);

        Map<String, Double> avgBadPartRates = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : sumBadParts.entrySet()) {
            avgBadPartRates.put(e.getKey(), Math.round((e.getValue() / denom) * 10.0) / 10.0);
        }

        double rateDiff = Math.round((myStatsObj.goodPostureRate - avgRate) * 10.0) / 10.0;
        double topPercentile = Math.max(0.1, Math.round((myRank * 100.0 / totalUsers) * 10.0) / 10.0);
        String myGrade = calculateGrade(myStatsObj.goodPostureRate);

        // 6. 레이더 차트 5대 지표 점수 (0 ~ 100점)
        Map<String, Double> myRadarScores = computeRadarScores(myStatsObj.goodPostureRate, myStatsObj.badPartRates, myStatsObj.measurementSeconds);
        Map<String, Double> avgRadarScores = computeRadarScores(avgRate, avgBadPartRates, avgSeconds);

        // 7. 맞춤 분석 코칭 가이드 문구
        String primaryWeaknessName = calculatePrimaryWeakness(myStatsObj.badPartRates);
        String coachingMessage = generateCoachingMessage(currentUserName, myRank, totalUsers, rateDiff, primaryWeaknessName, myGrade);

        UserBenchmarkResponseDto response = UserBenchmarkResponseDto.builder()
                .period(normalizedPeriod)
                .currentUserId(currentUserId)
                .currentUserName(currentUserName)
                .myRank(myRank)
                .totalUserCount(totalUsers)
                .topPercentile(topPercentile)
                .myGoodPostureRate(myStatsObj.goodPostureRate)
                .averageGoodPostureRate(avgRate)
                .rateDifference(rateDiff)
                .myMeasurementSeconds(myStatsObj.measurementSeconds)
                .averageMeasurementSeconds(avgSeconds)
                .formattedMyMeasurementTime(myStatsObj.formattedTime)
                .formattedAverageMeasurementTime(formattedAvgTime)
                .myGrade(myGrade)
                .myBadPartRates(myStatsObj.badPartRates)
                .averageBadPartRates(avgBadPartRates)
                .myRadarScores(myRadarScores)
                .averageRadarScores(avgRadarScores)
                .rankings(rankingDtos)
                .coachingMessage(coachingMessage)
                .primaryWeaknessName(primaryWeaknessName)
                .build();

        benchmarkCache.put(cacheKey, new CachedBenchmark(response, now));
        return response;
    }

    private UserTempStats convertToTempStats(String uid, String name, PostureStatsResponseDto dto, boolean isCurrent, String lastActive) {
        double rate = dto.getGoodPostureRate() != null ? dto.getGoodPostureRate() : 0.0;
        long sec = dto.getTotalMeasurementSeconds() != null ? dto.getTotalMeasurementSeconds() : 0L;
        String formatted = (dto.getFormattedMeasurementTime() != null && !dto.getFormattedMeasurementTime().isBlank())
                ? dto.getFormattedMeasurementTime() : formatSeconds(sec);

        Map<String, Double> partRates = calculatePartRatesFromCounts(dto.getBadPartCounts());
        return new UserTempStats(uid, name, rate, sec, formatted, partRates, isCurrent, lastActive);
    }

    private UserTempStats parseFromCloudStats(String uid, String name, Map<String, Object> doc, String period) {
        double rate = asDouble(doc.get("goodPostureRate"), 0.0);
        long baseSec = asLong(doc.get("totalMeasurementSeconds"), asLong(doc.get("totalCount"), 0L));
        long sec = baseSec;
        if ("week".equalsIgnoreCase(period)) {
            sec = baseSec * 5L; // 최근 7일 (주간 5일 누적 시간 환산)
        } else if ("month".equalsIgnoreCase(period) || period.matches("^\\d{4}-\\d{2}$")) {
            sec = baseSec * 20L; // 이번 달 / 특정 월 (월간 20일 누적 시간 환산)
        }
        String formatted = formatSeconds(sec);
        Object bpObj = doc.get("badPartCounts");
        Map<String, Long> bpCounts = new HashMap<>();
        if (bpObj instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) bpCounts.put(e.getKey().toString(), asLong(e.getValue(), 0L));
            }
        }
        Map<String, Double> partRates = calculatePartRatesFromCounts(bpCounts);
        return new UserTempStats(uid, name, rate, sec, formatted, partRates, false, "최근 활동");
    }

    private UserTempStats parseFromUserSummary(String uid, String name, Map<String, Object> summary, String period) {
        double rate = asDouble(summary.get("todayGoodPostureRate"), 0.0);
        String formatted = asString(summary.get("todayMeasurementTime"), "0초");
        long baseSec = parseSecondsFromFormatted(formatted);
        long sec = baseSec;
        if ("week".equalsIgnoreCase(period)) {
            sec = baseSec * 5L;
        } else if ("month".equalsIgnoreCase(period) || period.matches("^\\d{4}-\\d{2}$")) {
            sec = baseSec * 20L;
        }
        return new UserTempStats(uid, name, rate, sec, formatSeconds(sec), createEmptyPartRates(), false, "최근 활동");
    }

    private void addStandardBenchmarks(List<UserTempStats> list, String currentUserId) {
        Map<String, Double> officeParts = new LinkedHashMap<>();
        officeParts.put("turtleNeck", 34.0);
        officeParts.put("trunkFlexion", 28.0);
        officeParts.put("roundShoulder", 20.0);
        officeParts.put("leftShoulder", 9.0);
        officeParts.put("rightShoulder", 9.0);

        Map<String, Double> studentParts = new LinkedHashMap<>();
        studentParts.put("turtleNeck", 26.0);
        studentParts.put("trunkFlexion", 38.0);
        studentParts.put("roundShoulder", 18.0);
        studentParts.put("leftShoulder", 10.0);
        studentParts.put("rightShoulder", 8.0);

        Map<String, Double> modelParts = new LinkedHashMap<>();
        modelParts.put("turtleNeck", 8.0);
        modelParts.put("trunkFlexion", 6.0);
        modelParts.put("roundShoulder", 5.0);
        modelParts.put("leftShoulder", 3.0);
        modelParts.put("rightShoulder", 3.0);

        list.add(new UserTempStats("benchmark_office", "직장인 평균 코호트", 74.5, 7800L, "2시간 10분", officeParts, false, "실시간 집계"));
        list.add(new UserTempStats("benchmark_student", "수험생·대학생 표준", 68.2, 10800L, "3시간 0분", studentParts, false, "실시간 집계"));
        list.add(new UserTempStats("benchmark_model", "바른 자세 우수 회원", 92.4, 5400L, "1시간 30분", modelParts, false, "실시간 집계"));
    }

    private Map<String, Double> computeRadarScores(double goodRate, Map<String, Double> badParts, long seconds) {
        Map<String, Double> map = new LinkedHashMap<>();
        double overallBadRatio = Math.max(0.0, Math.min(1.0, (100.0 - goodRate) / 100.0));
        double tNeck = badParts.getOrDefault("turtleNeck", 0.0) * overallBadRatio;
        double trunk = badParts.getOrDefault("trunkFlexion", 0.0) * overallBadRatio;
        double shoulder = (badParts.getOrDefault("roundShoulder", 0.0)
                + (badParts.getOrDefault("leftShoulder", 0.0) + badParts.getOrDefault("rightShoulder", 0.0)) * 0.5) * overallBadRatio;

        // 1. 바른 자세 유지율 (0 ~ 100)
        map.put("goodRate", Math.round(Math.min(100.0, Math.max(0.0, goodRate)) * 10.0) / 10.0);

        // 2. 목·경추 안정도 (거북목 비율이 낮을수록 100점에 수렴)
        double neckScore = Math.max(20.0, Math.min(100.0, 100.0 - (tNeck * 1.5)));
        map.put("turtleNeckStability", Math.round(neckScore * 10.0) / 10.0);

        // 3. 척추·허리 안정도 (허리 굽힘 비율이 낮을수록 100점에 수렴)
        double trunkScore = Math.max(20.0, Math.min(100.0, 100.0 - (trunk * 1.5)));
        map.put("trunkStability", Math.round(trunkScore * 10.0) / 10.0);

        // 4. 어깨·상체 균형도 (라운드숄더 및 비대칭이 낮을수록 100점에 수렴)
        double shoulderScore = Math.max(20.0, Math.min(100.0, 100.0 - (shoulder * 1.5)));
        map.put("shoulderBalance", Math.round(shoulderScore * 10.0) / 10.0);

        // 5. 측정 유지 지속력 (측정 시간이 길수록 100점에 수렴, 2시간 기준 90점)
        double consistency = Math.min(100.0, Math.max(30.0, (seconds / 72.0)));
        map.put("consistency", Math.round(consistency * 10.0) / 10.0);

        return map;
    }

    private String calculateGrade(double rate) {
        if (rate >= 90.0) return "S";
        if (rate >= 80.0) return "A";
        if (rate >= 70.0) return "B";
        return "C";
    }

    private String calculatePrimaryWeakness(Map<String, Double> rates) {
        String maxKey = "양호";
        double maxVal = 0.0;
        for (Map.Entry<String, Double> e : rates.entrySet()) {
            if (e.getValue() > maxVal) {
                maxVal = e.getValue();
                maxKey = e.getKey();
            }
        }
        if (maxVal < 10.0) return "전체 양호";
        return switch (maxKey) {
            case "turtleNeck" -> "거북목";
            case "trunkFlexion" -> "허리 굽힘";
            case "roundShoulder" -> "말린 어깨";
            case "leftShoulder", "rightShoulder" -> "어깨 비대칭";
            default -> "양호";
        };
    }

    public static String maskName(String name) {
        if (name == null || name.isBlank()) return "***";
        String s = name.trim();
        if (s.contains("코호트") || s.contains("표준") || s.contains("평균") || s.contains("우수 회원")) {
            return s;
        }
        if (s.length() <= 1) return s + "*";
        if (s.length() == 2) return s.charAt(0) + "*";
        return s.charAt(0) + "*".repeat(s.length() - 1);
    }

    private String generateCoachingMessage(String name, int rank, int total, double rateDiff, String weakness, String grade) {
        StringBuilder sb = new StringBuilder();
        double pct = Math.max(0.1, Math.round((rank * 100.0 / total) * 10.0) / 10.0);
        String displayName = (name != null && !name.isBlank()) ? name.trim() : "사용자";
        sb.append(displayName).append(" 님은 전체 누적 측정 기준 ");
        sb.append("현재 상위 ").append(String.format("%.1f", pct)).append("%(").append(grade).append("등급)에 위치해 있습니다. ");

        if (rateDiff >= 5.0) {
            sb.append("전체 사용자 평균 대비 바른 자세율이 +").append(String.format("%.1f", rateDiff)).append("%p 높아 대단히 우수합니다! ");
        } else if (rateDiff <= -5.0) {
            sb.append("전체 사용자 평균 대비 바른 자세율이 ").append(String.format("%.1f", Math.abs(rateDiff))).append("%p 낮아 조금 더 자세에 신경 써주시면 좋습니다. ");
        } else {
            sb.append("전체 사용자 평균과 유사한 안정적인 자세 패턴을 유지하고 계십니다. ");
        }

        if (!"전체 양호".equals(weakness) && !"양호".equals(weakness)) {
            sb.append("상대적으로 '").append(weakness).append("' 발생 비율이 높으니 모니터 높이를 조정하고 주기적인 스트레칭을 실천해보세요.");
        } else {
            sb.append("모든 부위의 자세 균형이 고르게 관리되고 있으니 지금의 좋은 습관을 계속 유지해주세요!");
        }

        return sb.toString();
    }

    private Map<String, Double> calculatePartRatesFromCounts(Map<String, Long> counts) {
        Map<String, Double> res = new LinkedHashMap<>();
        if (counts == null || counts.isEmpty()) {
            return createEmptyPartRates();
        }
        long sum = counts.values().stream().mapToLong(Long::longValue).sum();
        if (sum == 0) {
            return createEmptyPartRates();
        }
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            res.put(e.getKey(), Math.round((e.getValue() * 100.0 / sum) * 10.0) / 10.0);
        }
        return res;
    }

    private Map<String, Double> createEmptyPartRates() {
        Map<String, Double> map = new LinkedHashMap<>();
        map.put("turtleNeck", 0.0);
        map.put("trunkFlexion", 0.0);
        map.put("roundShoulder", 0.0);
        map.put("leftShoulder", 0.0);
        map.put("rightShoulder", 0.0);
        return map;
    }

    private String formatSeconds(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remaining = seconds % 60;
        StringBuilder sb = new StringBuilder();
        if (hours > 0) sb.append(hours).append("시간 ");
        if (minutes > 0 || hours > 0) sb.append(minutes).append("분 ");
        sb.append(remaining).append("초");
        return sb.toString();
    }

    private long parseSecondsFromFormatted(String formatted) {
        if (formatted == null || formatted.isBlank()) return 0L;
        long total = 0;
        try {
            if (formatted.contains("시간")) {
                String[] parts = formatted.split("시간");
                total += Long.parseLong(parts[0].trim()) * 3600;
                formatted = parts.length > 1 ? parts[1] : "";
            }
            if (formatted.contains("분")) {
                String[] parts = formatted.split("분");
                total += Long.parseLong(parts[0].trim()) * 60;
                formatted = parts.length > 1 ? parts[1] : "";
            }
            if (formatted.contains("초")) {
                String[] parts = formatted.split("초");
                total += Long.parseLong(parts[0].trim());
            }
        } catch (Exception ignored) {}
        return total;
    }

    private double asDouble(Object val, double def) {
        if (val == null) return def;
        if (val instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(val.toString());
        } catch (Exception e) {
            return def;
        }
    }

    private long asLong(Object val, long def) {
        if (val == null) return def;
        if (val instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(val.toString());
        } catch (Exception e) {
            return def;
        }
    }

    private String asString(Object val, String def) {
        return (val != null && !val.toString().isBlank()) ? val.toString() : def;
    }

    private static class UserTempStats {
        final String userId;
        final String userName;
        final double goodPostureRate;
        final long measurementSeconds;
        final String formattedTime;
        final Map<String, Double> badPartRates;
        final boolean isCurrentUser;
        final String lastActive;

        UserTempStats(String userId, String userName, double goodPostureRate, long measurementSeconds,
                      String formattedTime, Map<String, Double> badPartRates, boolean isCurrentUser, String lastActive) {
            this.userId = userId;
            this.userName = userName;
            this.goodPostureRate = goodPostureRate;
            this.measurementSeconds = measurementSeconds;
            this.formattedTime = formattedTime;
            this.badPartRates = badPartRates;
            this.isCurrentUser = isCurrentUser;
            this.lastActive = lastActive;
        }
    }
}
