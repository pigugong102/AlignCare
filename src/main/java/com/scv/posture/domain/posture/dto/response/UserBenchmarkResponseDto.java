package com.scv.posture.domain.posture.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserBenchmarkResponseDto {

    private String period; // day, week, month
    private String currentUserId;
    private String currentUserName;

    // 나의 요약 및 랭킹 지표
    private Integer myRank;
    private Integer totalUserCount;
    private Double topPercentile; // 상위 몇 % (예: 20.0%)
    private Double myGoodPostureRate;
    private Double averageGoodPostureRate;
    private Double rateDifference; // 내 점수 - 평균 점수 (예: +12.5%p)
    private Long myMeasurementSeconds;
    private Long averageMeasurementSeconds;
    private String formattedMyMeasurementTime;
    private String formattedAverageMeasurementTime;
    private String myGrade; // S, A, B, C

    // 5대 핵심 부위별 불량 비율 비교 (turtleNeck, trunkFlexion, roundShoulder, leftShoulder, rightShoulder)
    private Map<String, Double> myBadPartRates;
    private Map<String, Double> averageBadPartRates;

    // 레이더 차트용 5대 지표 점수 (0 ~ 100점)
    // 항목: goodRate(유지율), turtleNeckStability(거북목안정도), trunkStability(허리안정도), shoulderBalance(어깨균형도), consistency(측정지속력)
    private Map<String, Double> myRadarScores;
    private Map<String, Double> averageRadarScores;

    // 전체 사용자 랭킹 리더보드
    private List<UserRankingItemDto> rankings;

    // 맞춤 코칭 메시지 및 주요 취약 부위
    private String coachingMessage;
    private String primaryWeaknessName;

    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UserRankingItemDto {
        private Integer rank;
        private Double percentile;
        private String percentileText;
        private String userId;
        private String userName;
        private Double goodPostureRate;
        private Long measurementSeconds;
        private String formattedMeasurementTime;
        private String grade; // S, A, B, C
        private String primaryWeakness;
        private String lastActive;
        private Boolean isCurrentUser;
    }
}
