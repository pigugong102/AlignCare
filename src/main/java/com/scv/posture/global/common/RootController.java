package com.scv.posture.global.common;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.Map;

@Controller
public class RootController {

    // # 루트 접속 시 대시보드 UI 포워딩
    @GetMapping("/")
    public String index() {
        return "forward:/index.html";
    }

    // # 서버 상태 및 API 안내 JSON 엔드포인트
    @GetMapping("/api/info")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> apiInfo() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "RUNNING");
        response.put("service", "Posture Correction Backend Server");
        response.put("description", "비전-센서 융합 스마트 자세 교정 시스템 백엔드 API 서버");

        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("POST /api/posture/log", "1초 주기 자세 측정 로그 수신 및 적재");
        endpoints.put("GET /api/stats?period=day|week|month", "일/주/월 통계 및 유지율 집계 조회");
        endpoints.put("DELETE /api/posture/log/recent?minutes=10", "최근 N분간의 오작동 기록 일괄 삭제");
        endpoints.put("GET /api/config", "사용자 교정 설정 조회");
        endpoints.put("PUT /api/config", "사용자 교정 설정 수정");

        response.put("endpoints", endpoints);
        return ResponseEntity.ok(response);
    }

    @org.springframework.beans.factory.annotation.Value("${app.launch-window.enabled:false}")
    private boolean isProdWindow;

    private final org.springframework.beans.factory.ObjectProvider<com.scv.posture.domain.auth.service.AuthService> authServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.scv.posture.domain.posture.service.PostureStatsService> postureStatsServiceProvider;

    public RootController(
            org.springframework.beans.factory.ObjectProvider<com.scv.posture.domain.auth.service.AuthService> authServiceProvider,
            org.springframework.beans.factory.ObjectProvider<com.scv.posture.domain.posture.service.PostureStatsService> postureStatsServiceProvider) {
        this.authServiceProvider = authServiceProvider;
        this.postureStatsServiceProvider = postureStatsServiceProvider;
    }

    @GetMapping("/api/app/environment")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getEnvironment() {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("standaloneApp", isProdWindow);
        return ResponseEntity.ok(env);
    }

    private static volatile long lastPingTime = System.currentTimeMillis();
    private static volatile boolean monitorStarted = false;
    private static final java.util.List<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> sseEmitters = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static volatile boolean closeRequestedFlag = false;

    static {
        com.scv.posture.global.config.AppWindowCloseInterceptor.addCloseListener(() -> {
            closeRequestedFlag = true;
            broadcastEvent("show-close-modal", "OPEN");
        });
    }

    public static void onWindowMinimized() {
        isMinimizedToTray = true;
        closeRequestedFlag = false;
        broadcastEvent("window-minimized", "MINIMIZE");
    }

    public static void onWindowRestored() {
        isMinimizedToTray = false;
        closeRequestedFlag = false;
        broadcastEvent("hide-close-modal", "CLOSE");
        broadcastEvent("window-restored", "OPEN");
    }

    public static void broadcastEvent(String eventName, String data) {
        for (org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter : sseEmitters) {
            try {
                emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name(eventName).data(data));
            } catch (Exception e) {
                sseEmitters.remove(emitter);
            }
        }
    }

    // # SSE 실시간 앱 제어 이벤트 스트림
    @org.springframework.web.bind.annotation.GetMapping("/api/app/events")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribeAppEvents() {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        sseEmitters.add(emitter);
        emitter.onCompletion(() -> sseEmitters.remove(emitter));
        emitter.onTimeout(() -> sseEmitters.remove(emitter));
        emitter.onError(e -> sseEmitters.remove(emitter));
        try {
            emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name("connected").data("OK"));
        } catch (Exception ignored) {}
        return emitter;
    }

    // # 프론트엔드 활성 상태 확인 핑
    @org.springframework.web.bind.annotation.PostMapping("/api/app/ping")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> pingApp() {
        lastPingTime = System.currentTimeMillis();
        if (isProdWindow && !monitorStarted) {
            startInactivityMonitor();
        }
        boolean requested = false;
        if (!isMinimizedToTray) {
            requested = closeRequestedFlag;
            closeRequestedFlag = false;
        } else {
            closeRequestedFlag = false;
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "pong");
        res.put("closeRequested", requested);
        return ResponseEntity.ok(res);
    }

    // # 닫기 모달 취소 시 요청 플래그 즉시 초기화
    @org.springframework.web.bind.annotation.PostMapping("/api/app/close-cancel")
    @ResponseBody
    public ResponseEntity<String> cancelClose() {
        closeRequestedFlag = false;
        return ResponseEntity.ok("OK");
    }

    private static volatile boolean isMinimizedToTray = false;

    private synchronized void startInactivityMonitor() {
        if (monitorStarted) return;
        monitorStarted = true;
        Thread monitorThread = new Thread(() -> {
            try {
                // 초기 실행 45초 유예
                Thread.sleep(45000);
                while (true) {
                    Thread.sleep(10000);
                    // 트레이로 최소화된 상태에서는 백그라운드 블루투스 모니터링 유지를 위해 자동 종료하지 않음
                    if (!isMinimizedToTray && (System.currentTimeMillis() - lastPingTime > 60000)) {
                        System.exit(0);
                    }
                }
            } catch (InterruptedException ignored) {}
        }, "app-inactivity-monitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    // # 시스템 트레이로 최소화 (백그라운드에서 블루투스 센서 수신 지속)
    @org.springframework.web.bind.annotation.PostMapping("/api/app/tray/minimize")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> minimizeToTray() {
        onWindowMinimized();
        boolean success = com.scv.posture.global.config.AppSystemTray.hideAppWindow();
        return ResponseEntity.ok(Map.of("status", success ? "MINIMIZED" : "FAILED"));
    }

    // # 시스템 트레이에서 복원
    @org.springframework.web.bind.annotation.PostMapping("/api/app/tray/restore")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> restoreFromTray() {
        onWindowRestored();
        boolean success = com.scv.posture.global.config.AppSystemTray.restoreAppWindow();
        return ResponseEntity.ok(Map.of("status", success ? "RESTORED" : "FAILED"));
    }

    // # 앱 창 종료 시 백엔드 프로세스 자동 종료 (prod 환경에서만 동작)
    @org.springframework.web.bind.annotation.PostMapping("/api/app/exit")
    @ResponseBody
    public ResponseEntity<String> exitApp() {
        if (isProdWindow) {
            new Thread(() -> {
                try {
                    com.scv.posture.global.config.AppSystemTray.saveCurrentWindowState(com.scv.posture.global.config.AppSystemTray.getCachedAppHwnd());
                    // 앱 종료 직전 현재 사용자의 최신 오늘 통계를 Firestore에 최종 강제 동기화
                    com.scv.posture.domain.auth.service.AuthService as = authServiceProvider.getIfAvailable();
                    com.scv.posture.domain.posture.service.PostureStatsService ps = postureStatsServiceProvider.getIfAvailable();
                    if (as != null && ps != null) {
                        String uid = as.getActiveUserId();
                        if (uid != null && !uid.isBlank()) {
                            ps.forceSyncDashboardStats(uid);
                        }
                    }
                    Thread.sleep(300);
                } catch (Exception ignored) {}
                com.scv.posture.global.config.AppWindowLauncher.terminateBrowserProcess();
                System.exit(0);
            }).start();
            return ResponseEntity.ok("App shutting down");
        }
        return ResponseEntity.ok("Ignored in dev profile");
    }
}
