package com.scv.posture.domain.posture.controller;

import com.scv.posture.global.config.VisionProcessManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.Socket;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/vision")
@RequiredArgsConstructor
public class VisionController {

    private final VisionProcessManager visionProcessManager;

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startVision() {
        log.info("[VisionController] Received request to START camera/vision engine.");
        boolean started = visionProcessManager.startVisionProcess();
        return ResponseEntity.ok(Map.of(
                "success", started,
                "running", VisionProcessManager.isRunning(),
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
                "streamPort", 28080
        ));
    }
}
