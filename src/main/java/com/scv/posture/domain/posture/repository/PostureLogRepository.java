package com.scv.posture.domain.posture.repository;

import com.scv.posture.domain.posture.entity.PostureLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface PostureLogRepository extends JpaRepository<PostureLog, Long> {

    // # [사용자별] 특정 기간 내 기존 로그 타임스탬프 목록 조회 (클라우드 동기화 중복 방지용)
    @Query("SELECT p.timestamp FROM PostureLog p WHERE p.userId = :userId AND p.timestamp >= :start AND p.timestamp <= :end")
    List<LocalDateTime> findTimestampsByUserIdAndPeriod(@Param("userId") String userId,
                                                        @Param("start") LocalDateTime start,
                                                        @Param("end") LocalDateTime end);

    // # [사용자별] 특정 기간 내 전체 로그 조회 (취약 부위·진동 원인 부위 및 시간대별 구간 유지율 정밀 산출용)
    @Query("SELECT p FROM PostureLog p WHERE p.userId = :userId AND p.timestamp >= :start AND p.timestamp <= :end")
    List<PostureLog> findLogsByUserIdAndPeriod(@Param("userId") String userId,
                                               @Param("start") LocalDateTime start,
                                               @Param("end") LocalDateTime end);

    // # [사용자별] 특정 기간 자세 측정 로그 벌크 삭제
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PostureLog p WHERE p.userId = :userId AND p.timestamp >= :start AND p.timestamp <= :end")
    int deleteByUserIdAndTimestampBetweenBulk(@Param("userId") String userId,
                                             @Param("start") LocalDateTime start,
                                             @Param("end") LocalDateTime end);

    // # [사용자 ID 변경] 특정 사용자의 모든 자세 측정 로그 신규 userId로 벌크 이관
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PostureLog p SET p.userId = :newUserId WHERE p.userId = :oldUserId")
    int updateUserIdBulk(@Param("oldUserId") String oldUserId, @Param("newUserId") String newUserId);

    // # [사용자 탈퇴] 특정 사용자의 모든 자세 측정 로그 벌크 영구 삭제
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PostureLog p WHERE p.userId = :userId")
    int deleteByUserIdBulk(@Param("userId") String userId);

    // # [전체 / 호환용] 특정 기간 자세 측정 로그 벌크 삭제
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PostureLog p WHERE p.timestamp >= :start AND p.timestamp <= :end")
    int deleteByTimestampBetweenBulk(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    // # [사용자별] 특정 기간 통계 DB 집계 쿼리
    @Query("SELECT " +
           "COUNT(p) AS totalCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'GOOD' THEN 1L ELSE 0L END), 0L) AS goodCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'BAD' THEN 1L ELSE 0L END), 0L) AS badCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'UNDETECTED' THEN 1L ELSE 0L END), 0L) AS undetectedCount, " +
           "COALESCE(SUM(CASE WHEN p.vibrationTriggered = true THEN 1L ELSE 0L END), 0L) AS vibrationCount, " +
           "COALESCE(AVG(p.visionAngle), 0.0) AS avgVisionAngle, " +
           "COALESCE(AVG(p.sensorAngle), 0.0) AS avgSensorAngle " +
           "FROM PostureLog p " +
           "WHERE p.userId = :userId AND p.timestamp >= :start AND p.timestamp <= :end")
    PostureStatsProjection getStatsByUserIdAndPeriod(@Param("userId") String userId,
                                                    @Param("start") LocalDateTime start,
                                                    @Param("end") LocalDateTime end);

    // # [전체 / 호환용] 특정 기간 통계 DB 집계 쿼리
    @Query("SELECT " +
           "COUNT(p) AS totalCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'GOOD' THEN 1L ELSE 0L END), 0L) AS goodCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'BAD' THEN 1L ELSE 0L END), 0L) AS badCount, " +
           "COALESCE(SUM(CASE WHEN UPPER(p.postureStatus) = 'UNDETECTED' THEN 1L ELSE 0L END), 0L) AS undetectedCount, " +
           "COALESCE(SUM(CASE WHEN p.vibrationTriggered = true THEN 1L ELSE 0L END), 0L) AS vibrationCount, " +
           "COALESCE(AVG(p.visionAngle), 0.0) AS avgVisionAngle, " +
           "COALESCE(AVG(p.sensorAngle), 0.0) AS avgSensorAngle " +
           "FROM PostureLog p " +
           "WHERE p.timestamp >= :start AND p.timestamp <= :end")
    PostureStatsProjection getStatsByPeriod(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);
}
