package com.scv.posture;

import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.dto.response.PostureStatsResponseDto;
import com.scv.posture.domain.posture.dto.response.UserBenchmarkResponseDto;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.domain.posture.service.UserBenchmarkService;
import com.scv.posture.domain.user.entity.User;
import com.scv.posture.domain.user.repository.UserRepository;
import com.scv.posture.global.firebase.FirebaseFirestoreService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserBenchmarkRefreshTest {

    private UserRepository userRepository;
    private AuthService authService;
    private FirebaseFirestoreService firebaseFirestoreService;
    private PostureStatsService postureStatsService;
    private UserBenchmarkService userBenchmarkService;

    @BeforeEach
    void setUp() {
        UserBenchmarkService.clearBenchmarkCache();
        userRepository = mock(UserRepository.class);
        authService = mock(AuthService.class);
        firebaseFirestoreService = mock(FirebaseFirestoreService.class);
        postureStatsService = mock(PostureStatsService.class);
        userBenchmarkService = new UserBenchmarkService(
                userRepository, authService, firebaseFirestoreService, postureStatsService
        );
    }

    @Test
    void normalCallCachesThreeMinutesAndSkipsForceUpload() {
        when(userRepository.findAll()).thenReturn(List.of(
                User.builder().userId("u1").name("Tester").build()
        ));
        when(firebaseFirestoreService.isFirebaseEnabled()).thenReturn(true);
        when(firebaseFirestoreService.fetchAllUsers()).thenReturn(List.of(
                Map.of("userId", "u2", "name", "PeerUser")
        ));
        when(firebaseFirestoreService.fetchAllDashboardStats(any())).thenReturn(List.of(
                Map.of("userId", "u2", "goodPostureRate", 75.0, "totalMeasurementSeconds", 120L)
        ));
        when(postureStatsService.getPostureStats("day", "u1")).thenReturn(
                PostureStatsResponseDto.builder()
                        .totalCount(60L)
                        .totalMeasurementSeconds(60L)
                        .goodPostureRate(80.0)
                        .formattedMeasurementTime("1분 0초")
                        .badPartCounts(Map.of("turtleNeck", 5L))
                        .build()
        );

        UserBenchmarkResponseDto first = userBenchmarkService.getBenchmarkStats("day", "u1", false);
        UserBenchmarkResponseDto second = userBenchmarkService.getBenchmarkStats("day", "u1", false);

        assertEquals(80.0, first.getMyGoodPostureRate(), 1e-6);
        assertEquals(80.0, second.getMyGoodPostureRate(), 1e-6);
        verify(postureStatsService, never()).forceSyncDashboardStats(anyString());
        verify(firebaseFirestoreService, times(1)).fetchAllUsers();
    }

    @Test
    void forceRefreshUploadsToFirebaseAndInvalidatesCacheBeforeRefetching() {
        when(userRepository.findAll()).thenReturn(List.of(
                User.builder().userId("u1").name("Tester").build()
        ));
        when(firebaseFirestoreService.isFirebaseEnabled()).thenReturn(true);
        when(firebaseFirestoreService.fetchAllUsers()).thenReturn(List.of(
                Map.of("userId", "u2", "name", "PeerUser")
        ));
        when(firebaseFirestoreService.fetchAllDashboardStats(any())).thenReturn(
                List.of(Map.of("userId", "u2", "goodPostureRate", 70.0, "totalMeasurementSeconds", 100L)),
                List.of(Map.of("userId", "u2", "goodPostureRate", 90.0, "totalMeasurementSeconds", 200L))
        );
        when(postureStatsService.getPostureStats("day", "u1")).thenReturn(
                PostureStatsResponseDto.builder()
                        .totalCount(60L).totalMeasurementSeconds(60L)
                        .goodPostureRate(80.0).formattedMeasurementTime("1분 0초")
                        .badPartCounts(Map.of())
                        .build(),
                PostureStatsResponseDto.builder()
                        .totalCount(120L).totalMeasurementSeconds(120L)
                        .goodPostureRate(88.5).formattedMeasurementTime("2분 0초")
                        .badPartCounts(Map.of())
                        .build()
        );

        // 1. 캐시 적재
        UserBenchmarkResponseDto initial = userBenchmarkService.getBenchmarkStats("day", "u1", false);
        assertEquals(80.0, initial.getMyGoodPostureRate(), 1e-6);

        // 2. 강제 새로고침: 업로드 + 캐시 무효화 선행 후 Firebase 재조회
        UserBenchmarkResponseDto refreshed = userBenchmarkService.getBenchmarkStats("day", "u1", true);
        assertEquals(88.5, refreshed.getMyGoodPostureRate(), 1e-6);
        assertTrue(refreshed.getRankings().stream()
                .anyMatch(r -> "u2".equals(r.getUserId()) && Math.abs(r.getGoodPostureRate() - 90.0) < 1e-6));

        InOrder inOrder = inOrder(postureStatsService, firebaseFirestoreService);
        inOrder.verify(postureStatsService).forceSyncDashboardStats("u1");
        inOrder.verify(postureStatsService).invalidateCloudDocCache("u1");
        inOrder.verify(firebaseFirestoreService).fetchAllUsers();
        inOrder.verify(firebaseFirestoreService).fetchAllDashboardStats(anyString());
        inOrder.verify(postureStatsService).getPostureStats("day", "u1");
    }
}
