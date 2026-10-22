package com.scv.posture.domain.posture.controller;

import com.scv.posture.domain.posture.dto.request.PostureLogRequestDto;
import com.scv.posture.domain.posture.dto.response.PostureDeleteResponseDto;
import com.scv.posture.domain.posture.dto.response.PostureLogResponseDto;
import com.scv.posture.domain.posture.service.PostureLogService;
import com.scv.posture.domain.posture.service.PostureStatsService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/posture/log")
@RequiredArgsConstructor
public class PostureLogController {

    private final PostureLogService postureLogService;
    private final PostureStatsService postureStatsService;

    // # 자세 측정 로그 수신 및 적재
    @PostMapping
    public ResponseEntity<PostureLogResponseDto> createPostureLog(@Valid @RequestBody PostureLogRequestDto requestDto) {
        PostureLogResponseDto responseDto = postureLogService.savePostureLog(requestDto);
        return ResponseEntity.status(HttpStatus.CREATED).body(responseDto);
    }

    // # 최근 N분간의 데이터 일괄 삭제
    @DeleteMapping("/recent")
    public ResponseEntity<PostureDeleteResponseDto> deleteRecentLogs(
            @RequestParam(name = "minutes", defaultValue = "10") int minutes,
            @RequestParam(name = "userId", required = false) String userId) {
        PostureDeleteResponseDto responseDto = postureStatsService.deleteRecentLogs(minutes, userId);
        return ResponseEntity.ok(responseDto);
    }

    // # 특정 날짜 범위 데이터 일괄 삭제 (달력 범위 삭제)
    @DeleteMapping("/range")
    public ResponseEntity<PostureDeleteResponseDto> deleteLogsByDateRange(
            @RequestParam(name = "startDate") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(name = "endDate") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(name = "userId", required = false) String userId) {
        PostureDeleteResponseDto responseDto = postureStatsService.deleteLogsByDateRange(startDate, endDate, userId);
        return ResponseEntity.ok(responseDto);
    }
}
