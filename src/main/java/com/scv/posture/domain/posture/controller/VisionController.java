package com.scv.posture.domain.posture.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scv.posture.domain.auth.service.AuthService;
import com.scv.posture.domain.posture.service.PostureStatsService;
import com.scv.posture.global.config.VisionProcessManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Slf4j
@RestController
@RequestMapping("/api/vision")
@RequiredArgsConstructor
public class VisionController {

    private final VisionProcessManager visionProcessManager;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<AuthService> authServiceProvider;
    private final ObjectProvider<PostureStatsService> postureStatsServiceProvider;

    @GetMapping("/cameras")
    public ResponseEntity<Map<String, Object>> listCameras() {
        String rawJson = visionProcessManager.getAvailableCamerasJson();
        List<Map<String, Object>> cameras = Collections.emptyList();
        try {
            Map<String, Object> parsed = objectMapper.readValue(rawJson, new TypeReference<>() {});
            Object listObj = parsed.get("cameras");
            if (listObj instanceof List<?>) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> casted = (List<Map<String, Object>>) listObj;
                cameras = casted;
            }
        } catch (Exception e) {
            log.warn("[VisionController] Failed to parse camera list JSON: {}", e.getMessage());
        }

        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        result.put("cameras", cameras);
        result.put("activeCameraIndex", visionProcessManager.getActiveCameraIndex());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startVision(
            @RequestParam(required = false) Integer cameraIndex,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Integer resolvedCamIdx = cameraIndex;
        if (resolvedCamIdx == null && body != null && body.get("cameraIndex") != null) {
            try {
                resolvedCamIdx = Integer.parseInt(String.valueOf(body.get("cameraIndex")));
            } catch (NumberFormatException ignored) {
            }
        }

        if (resolvedCamIdx != null && (resolvedCamIdx < 0 || resolvedCamIdx > 15)) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "유효하지 않은 카메라 인덱스입니다."
            ));
        }

        log.info("[VisionController] Received request to START camera/vision engine (cameraIndex={}).", resolvedCamIdx);
        boolean started = visionProcessManager.startVisionProcess(resolvedCamIdx);
        return ResponseEntity.ok(Map.of(
                "success", started,
                "running", VisionProcessManager.isRunning(),
                "cameraIndex", visionProcessManager.getActiveCameraIndex(),
                "streamPort", 28080
        ));
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopVision() {
        log.info("[VisionController] Received request to STOP camera/vision engine.");
        VisionProcessManager.stopVisionProcess();

        try {
            AuthService authService = authServiceProvider.getIfAvailable();
            PostureStatsService postureStatsService = postureStatsServiceProvider.getIfAvailable();
            if (authService != null && postureStatsService != null) {
                String activeUser = authService.getActiveUserId();
                if (activeUser != null && !activeUser.isBlank()) {
                    CompletableFuture.runAsync(() -> {
                        try {
                            postureStatsService.forceSyncDashboardStats(activeUser);
                            log.info("[VisionController] Synced stats on camera stop for user '{}'", activeUser);
                        } catch (Exception e) {
                            log.warn("[VisionController] Failed to sync stats on camera stop: {}", e.getMessage());
                        }
                    });
                }
            }
        } catch (Exception ignored) {}

        return ResponseEntity.ok(Map.of(
                "success", true,
                "running", false
        ));
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        boolean running = VisionProcessManager.isRunning();
        boolean streamReady = false;
        if (running) {
            try (Socket socket = new Socket("127.0.0.1", 28080)) {
                streamReady = true;
            } catch (Exception ignored) {
            }
        }
        return ResponseEntity.ok(Map.of(
                "running", running,
                "streamReady", streamReady,
                "cameraIndex", visionProcessManager.getActiveCameraIndex(),
                "streamPort", 28080
        ));
    }

    @PostMapping("/control")
    public ResponseEntity<String> proxyVisionControl(@RequestBody String rawJsonBody) {
        if (rawJsonBody != null && rawJsonBody.contains("\"calibrate\"") && !VisionProcessManager.isStreamPortListening()) {
            log.info("[VisionController] Calibration requested while vision stream is inactive. Auto-starting vision engine...");
            visionProcessManager.startVisionProcess(null);
            for (int i = 0; i < 12; i++) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (VisionProcessManager.isStreamPortListening()) {
                    break;
                }
            }
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create("http://127.0.0.1:28080/api/control").toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(800);
            conn.setReadTimeout(1500);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            byte[] payload = (rawJsonBody != null ? rawJsonBody : "{}").getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            if (code == 200) {
                try (InputStream is = conn.getInputStream()) {
                    String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(resp);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body("{\"success\":false}");
    }
}
