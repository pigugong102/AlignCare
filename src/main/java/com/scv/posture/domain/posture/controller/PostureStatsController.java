package com.scv.posture.domain.posture.controller;

import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.service.PostureStatsService;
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

    // # 바른 자세 유지율 및 통계 집계 조회
    @GetMapping
    public ResponseEntity<PostureStatsResponseDto> getStats(
            @RequestParam(name = "period", defaultValue = "day") String period) {
        PostureStatsResponseDto responseDto = postureStatsService.getPostureStats(period);
        return ResponseEntity.ok(responseDto);
    }
}
