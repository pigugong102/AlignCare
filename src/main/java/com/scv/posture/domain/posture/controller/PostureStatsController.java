package com.scv.posture.domain.posture.controller;

import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.dto.response.UserBenchmarkResponseDto;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.domain.posture.service.UserBenchmarkService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/stats")
@RequiredArgsConstructor
public class PostureStatsController {

    private final PostureStatsService postureStatsService;
    private final UserBenchmarkService userBenchmarkService;

    // # 바른 자세 유지율 및 통계 집계 조회 (사용자별 분리 지원)
    @GetMapping
    public ResponseEntity<PostureStatsResponseDto> getStats(
            @RequestParam(name = "period", defaultValue = "day") String period,
            @RequestParam(name = "userId", required = false) String userId) {
        PostureStatsResponseDto responseDto = postureStatsService.getPostureStats(period, userId);
        return ResponseEntity.ok(responseDto);
    }

    // # 유저별 통계 및 상대 비교 벤치마크 조회 (Firebase 클라우드 연동)
    @GetMapping("/benchmark")
    public ResponseEntity<UserBenchmarkResponseDto> getBenchmark(
            @RequestParam(name = "period", defaultValue = "day") String period,
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        UserBenchmarkResponseDto benchmarkDto = userBenchmarkService.getBenchmarkStats(period, userId, refresh);
        return ResponseEntity.ok(benchmarkDto);
    }
}
