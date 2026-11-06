package com.scv.posture.domain.posture.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scv.posture.global.config.VisionProcessManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.Socket;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/vision")
@RequiredArgsConstructor
public class VisionController {

    private final VisionProcessManager visionProcessManager;
    private final ObjectMapper objectMapper;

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
}
