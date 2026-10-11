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

    // # 특정 기간 자세 측정 로그 벌크 삭제
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PostureLog p WHERE p.timestamp >= :start AND p.timestamp <= :end")
    int deleteByTimestampBetweenBulk(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    // # 특정 기간 통계 DB 집계 쿼리
    @Query("SELECT " +
           "COUNT(p) AS totalCount, " +
           "COALESCE(SUM(CASE WHEN p.postureStatus = 'GOOD' OR p.postureStatus = 'good' THEN 1L ELSE 0L END), 0L) AS goodCount, " +
           "COALESCE(SUM(CASE WHEN p.postureStatus = 'BAD' OR p.postureStatus = 'bad' THEN 1L ELSE 0L END), 0L) AS badCount, " +
           "COALESCE(SUM(CASE WHEN p.postureStatus = 'UNDETECTED' OR p.postureStatus = 'undetected' THEN 1L ELSE 0L END), 0L) AS undetectedCount, " +
           "COALESCE(SUM(CASE WHEN p.vibrationTriggered = true THEN 1L ELSE 0L END), 0L) AS vibrationCount, " +
           "COALESCE(AVG(p.visionAngle), 0.0) AS avgVisionAngle, " +
           "COALESCE(AVG(p.sensorAngle), 0.0) AS avgSensorAngle " +
           "FROM PostureLog p " +
           "WHERE p.timestamp >= :start AND p.timestamp <= :end")
    PostureStatsProjection getStatsByPeriod(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);
}
