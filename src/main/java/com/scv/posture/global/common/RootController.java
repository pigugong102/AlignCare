package com.scv.posture.global.common;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Controller
public class RootController {

    // # 루트 접속 시 대시보드 UI 포워딩
    @GetMapping("/")
    public String index() {
        lastClientActivityMs = System.currentTimeMillis();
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
    private static volatile long lastClientActivityMs = 0L;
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
                synchronized (emitter) {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name(eventName).data(data));
                }
            } catch (Exception e) {
                sseEmitters.remove(emitter);
            }
        }
    }

    // # SSE 실시간 앱 제어 이벤트 스트림
    @org.springframework.web.bind.annotation.GetMapping("/api/app/events")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribeAppEvents() {
        lastClientActivityMs = System.currentTimeMillis();
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        sseEmitters.add(emitter);
        emitter.onCompletion(() -> sseEmitters.remove(emitter));
        emitter.onTimeout(() -> sseEmitters.remove(emitter));
        emitter.onError(e -> sseEmitters.remove(emitter));
        try {
            synchronized (emitter) {
                emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name("connected").data("OK"));
            }
        } catch (Exception e) {
            sseEmitters.remove(emitter);
        }
        return emitter;
    }

    // # 프론트엔드 활성 상태 확인 핑
    @org.springframework.web.bind.annotation.PostMapping("/api/app/ping")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> pingApp() {
        long now = System.currentTimeMillis();
        lastPingTime = now;
        lastClientActivityMs = now;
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

    public static boolean isMinimizedToTray() {
        return isMinimizedToTray;
    }

    public static boolean hasClientActivitySince(long sinceMs) {
        return lastClientActivityMs >= sinceMs || !sseEmitters.isEmpty();
    }

    // # 프론트엔드 창 가시성/포커스 상태 실시간 동기화 (최소화·가려짐 감지 보조)
    @org.springframework.web.bind.annotation.PostMapping("/api/app/window-state")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> updateWindowState(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        if (body != null && body.containsKey("hiddenOrUnfocused")) {
            boolean hiddenOrUnfocused = Boolean.parseBoolean(String.valueOf(body.get("hiddenOrUnfocused")));
            com.scv.posture.global.config.AppSystemTray.setClientWindowHiddenOrUnfocused(hiddenOrUnfocused);
        }
        return ResponseEntity.ok(Map.of("status", "OK"));
    }

    // # 화면 우측 하단 팝업 알림 (트레이 배너) 설정 조회
    @org.springframework.web.bind.annotation.GetMapping("/api/app/config/tray-notification")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getTrayNotificationConfig() {
        return ResponseEntity.ok(Map.of(
                "enabled", com.scv.posture.global.config.AppSystemTray.isTrayNotificationEnabled(),
                "reAlertEnabled", com.scv.posture.global.config.AppSystemTray.isReAlertEnabled(),
                "reAlertIntervalSec", com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec()
        ));
    }

    // # 화면 우측 하단 팝업 알림 (트레이 배너) On/Off 설정
    @org.springframework.web.bind.annotation.PostMapping("/api/app/config/tray-notification")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setTrayNotificationConfig(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        boolean enabled = com.scv.posture.global.config.AppSystemTray.isTrayNotificationEnabled();
        if (body != null && body.containsKey("enabled")) {
            enabled = Boolean.parseBoolean(String.valueOf(body.get("enabled")));
            com.scv.posture.global.config.AppSystemTray.setTrayNotificationEnabled(enabled);
        }
        if (body != null && (body.containsKey("reAlertEnabled") || body.containsKey("reAlertIntervalSec"))) {
            boolean reEnabled = body.containsKey("reAlertEnabled")
                    ? Boolean.parseBoolean(String.valueOf(body.get("reAlertEnabled")))
                    : com.scv.posture.global.config.AppSystemTray.isReAlertEnabled();
            int reInterval = com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec();
            if (body.containsKey("reAlertIntervalSec")) {
                try {
                    reInterval = Integer.parseInt(String.valueOf(body.get("reAlertIntervalSec")));
                } catch (NumberFormatException ignored) {}
            }
            com.scv.posture.global.config.AppSystemTray.setReAlertConfig(reEnabled, reInterval);
        }
        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "enabled", com.scv.posture.global.config.AppSystemTray.isTrayNotificationEnabled(),
                "reAlertEnabled", com.scv.posture.global.config.AppSystemTray.isReAlertEnabled(),
                "reAlertIntervalSec", com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec()
        ));
    }

    // # 불량 자세 유지 시 알림 재전송 설정 조회
    @org.springframework.web.bind.annotation.GetMapping("/api/app/config/realert")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getReAlertConfig() {
        return ResponseEntity.ok(Map.of(
                "enabled", com.scv.posture.global.config.AppSystemTray.isReAlertEnabled(),
                "intervalSec", com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec()
        ));
    }

    // # 불량 자세 유지 시 알림 재전송 On/Off 및 주기 설정
    @org.springframework.web.bind.annotation.PostMapping("/api/app/config/realert")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setReAlertConfig(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        boolean enabled = com.scv.posture.global.config.AppSystemTray.isReAlertEnabled();
        int intervalSec = com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec();
        if (body != null) {
            if (body.containsKey("enabled")) {
                enabled = Boolean.parseBoolean(String.valueOf(body.get("enabled")));
            }
            if (body.containsKey("intervalSec")) {
                try {
                    intervalSec = Integer.parseInt(String.valueOf(body.get("intervalSec")));
                } catch (NumberFormatException ignored) {}
            }
        }
        com.scv.posture.global.config.AppSystemTray.setReAlertConfig(enabled, intervalSec);
        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "enabled", com.scv.posture.global.config.AppSystemTray.isReAlertEnabled(),
                "intervalSec", com.scv.posture.global.config.AppSystemTray.getReAlertIntervalSec()
        ));
    }

    // # 팝업 알림 테마(dark/light) 조회
    @org.springframework.web.bind.annotation.GetMapping("/api/app/config/theme")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getThemeConfig() {
        return ResponseEntity.ok(Map.of(
                "theme", com.scv.posture.global.config.AppSystemTray.getAppTheme()
        ));
    }

    // # 팝업 알림 테마(dark/light) 실시간 동기화
    @org.springframework.web.bind.annotation.PostMapping("/api/app/config/theme")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setThemeConfig(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        if (body != null && body.get("theme") != null) {
            com.scv.posture.global.config.AppSystemTray.setAppTheme(String.valueOf(body.get("theme")));
        }
        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "theme", com.scv.posture.global.config.AppSystemTray.getAppTheme()
        ));
    }

    // # 팝업 알림 (트레이 배너) 즉시 테스트 발송
    @org.springframework.web.bind.annotation.PostMapping("/api/app/notify/test")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> testTrayNotification(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        if (body != null && body.get("theme") != null) {
            com.scv.posture.global.config.AppSystemTray.setAppTheme(String.valueOf(body.get("theme")));
        }
        boolean shownDesktop = com.scv.posture.global.config.AppSystemTray.showTestNotification();
        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "mode", shownDesktop ? "desktop-banner" : "browser-fallback"
        ));
    }

    // # 음성 알림 파일 탐색 API (외부 sounds/ 폴더 및 static/sounds/ 폴더 자동 탐색, AI 보이스/기타 지원)
    @org.springframework.web.bind.annotation.GetMapping("/api/sounds/resolve")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resolveSoundFile(
            @org.springframework.web.bind.annotation.RequestParam(value = "type", required = false, defaultValue = "TURTLE_NECK") String type,
            @org.springframework.web.bind.annotation.RequestParam(value = "voiceType", required = false, defaultValue = "ai_female") String voiceType) {
        String normalized = (type == null) ? "TURTLE_NECK" : type.trim().toUpperCase();
        String specificPrefix;
        if (normalized.contains("TEST")) {
            specificPrefix = "test";
        } else if (normalized.contains("BENT") || normalized.contains("TRUNK") || normalized.contains("FLEXION")) {
            specificPrefix = "bent_back";
        } else if (normalized.contains("ROUND")) {
            specificPrefix = "round_shoulder";
        } else if (normalized.contains("SHOULDER") || normalized.contains("TILT") || normalized.contains("ASYMMETRY")) {
            specificPrefix = "shoulder_tilt";
        } else {
            specificPrefix = "turtle_neck";
        }

        String folder = "";
        if ("ai_female".equalsIgnoreCase(voiceType)) {
            folder = "ai_female/";
        } else if ("ai_male".equalsIgnoreCase(voiceType)) {
            folder = "ai_male/";
        }

        // 우선순위: 1) 해당 보이스 폴더 내 부위별 파일 -> 2) 해당 보이스 폴더 내 alert -> 3) 기본 루트 파일
        List<String> candidates = new ArrayList<>();
        if (!folder.isEmpty()) {
            candidates.add(folder + specificPrefix + ".mp3");
            candidates.add(folder + specificPrefix + ".m4a");
            candidates.add(folder + specificPrefix + ".wav");
            candidates.add(folder + "alert.mp3");
            candidates.add(folder + "alert.m4a");
        }
        candidates.add(specificPrefix + ".mp3");
        candidates.add(specificPrefix + ".m4a");
        candidates.add(specificPrefix + ".wav");
        candidates.add(specificPrefix + ".ogg");
        candidates.add("alert.mp3");
        candidates.add("alert.m4a");
        candidates.add("alert.wav");
        candidates.add("alert.ogg");

        for (String path : candidates) {
            if (findSoundResource(path) != null) {
                Map<String, Object> found = new LinkedHashMap<>();
                found.put("available", true);
                found.put("filename", path);
                found.put("url", "/api/sounds/file/" + path);
                return ResponseEntity.ok(found);
            }
        }

        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("available", false);
        return ResponseEntity.ok(empty);
    }

    private static final java.util.regex.Pattern SAFE_SOUND_DIR_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final java.util.regex.Pattern SAFE_SOUND_FILE_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}\\.(mp3|m4a|wav|ogg)$", java.util.regex.Pattern.CASE_INSENSITIVE);

    // # 음성 알림 오디오 스트리밍 제공 API (단일 파일 및 서브 디렉토리 파일 지원)
    @org.springframework.web.bind.annotation.GetMapping(value = {"/api/sounds/file/{filename:.+}", "/api/sounds/file/{dir}/{filename:.+}"})
    @ResponseBody
    public ResponseEntity<org.springframework.core.io.Resource> serveSoundFile(
            @org.springframework.web.bind.annotation.PathVariable(value = "dir", required = false) String dir,
            @org.springframework.web.bind.annotation.PathVariable("filename") String filename) {
        if (filename == null || filename.contains("..") || !SAFE_SOUND_FILE_PATTERN.matcher(filename).matches()) {
            return ResponseEntity.badRequest().build();
        }
        if (dir != null && !dir.isBlank() && !SAFE_SOUND_DIR_PATTERN.matcher(dir).matches()) {
            return ResponseEntity.badRequest().build();
        }
        String relativePath = (dir != null && !dir.isBlank()) ? (dir + "/" + filename) : filename;
        org.springframework.core.io.Resource resource = findSoundResource(relativePath);
        if (resource == null || !resource.exists()) {
            return ResponseEntity.notFound().build();
        }
        String lower = filename.toLowerCase();
        org.springframework.http.MediaType mediaType = org.springframework.http.MediaType.APPLICATION_OCTET_STREAM;
        if (lower.endsWith(".mp3")) {
            mediaType = org.springframework.http.MediaType.parseMediaType("audio/mpeg");
        } else if (lower.endsWith(".m4a")) {
            mediaType = org.springframework.http.MediaType.parseMediaType("audio/mp4");
        } else if (lower.endsWith(".wav")) {
            mediaType = org.springframework.http.MediaType.parseMediaType("audio/wav");
        } else if (lower.endsWith(".ogg")) {
            mediaType = org.springframework.http.MediaType.parseMediaType("audio/ogg");
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-cache")
                .body(resource);
    }

    private org.springframework.core.io.Resource findSoundResource(String filename) {
        try {
            // 1. 외부 sounds/ 폴더 우선 탐색 (빌드 없이 파일만 넣어도 즉시 적용)
            java.io.File[] externalDirs = new java.io.File[] {
                    new java.io.File("sounds"),
                    new java.io.File("src/main/resources/static/sounds"),
                    new java.io.File("../sounds")
            };
            for (java.io.File dir : externalDirs) {
                java.io.File f = new java.io.File(dir, filename);
                String canonicalDir = dir.getCanonicalPath();
                String canonicalFile = f.getCanonicalPath();
                if (!canonicalFile.startsWith(canonicalDir + java.io.File.separator)) {
                    continue;
                }
                if (f.exists() && f.isFile() && f.length() > 0) {
                    return new org.springframework.core.io.FileSystemResource(f);
                }
            }
            // 2. 패키징된 JAR 내부 classpath:/static/sounds/ 탐색
            org.springframework.core.io.ClassPathResource cp = new org.springframework.core.io.ClassPathResource("static/sounds/" + filename);
            if (cp.exists() && cp.contentLength() > 0) {
                return cp;
            }
        } catch (Exception ignored) {}
        return null;
    }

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
        boolean success = com.scv.posture.global.config.AppSystemTray.hideAppWindow();
        if (success) {
            onWindowMinimized();
        }
        return ResponseEntity.ok(Map.of("status", success ? "MINIMIZED" : "FAILED"));
    }

    // # 시스템 트레이에서 복원
    @org.springframework.web.bind.annotation.PostMapping("/api/app/tray/restore")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> restoreFromTray() {
        boolean success = com.scv.posture.global.config.AppSystemTray.restoreAppWindow();
        if (success) {
            onWindowRestored();
        }
        return ResponseEntity.ok(Map.of("status", success ? "RESTORED" : "FAILED"));
    }

    // # 앱 창 종료 시 백엔드 프로세스 자동 종료 (prod 환경에서만 동작)
    @org.springframework.web.bind.annotation.PostMapping("/api/app/exit")
    @ResponseBody
    public ResponseEntity<String> exitApp() {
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
            if (isProdWindow) {
                System.exit(0);
            }
        }).start();
        return ResponseEntity.ok("App shutting down");
    }
}
