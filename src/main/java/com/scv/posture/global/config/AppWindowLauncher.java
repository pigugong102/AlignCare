package com.scv.posture.global.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.awt.Desktop;
import java.io.File;
import java.net.URI;
import java.util.List;

@Slf4j
@Component
public class AppWindowLauncher {

    public static volatile Process appProcess = null;
    private static volatile long appLaunchedAtMs = 0L;

    public static void terminateBrowserProcess() {
        AppWindowCloseInterceptor.stop();
        Process proc = appProcess;
        if (proc != null) {
            try {
                log.info("[AppWindowLauncher] Terminating browser process PID: {}", proc.pid());
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
            } catch (Exception ignored) {}
            appProcess = null;
        }
    }

    @Value("${app.launch-window.enabled:false}")
    private boolean launchWindowEnabled;

    @Value("${app.open-browser.enabled:false}")
    private boolean openBrowserEnabled;

    @Value("${server.port:18080}")
    private int serverPort;

    @EventListener(org.springframework.boot.web.context.WebServerInitializedEvent.class)
    public void onWebServerInitialized(org.springframework.boot.web.context.WebServerInitializedEvent event) {
        this.serverPort = event.getWebServer().getPort();
        AppSystemTray.setCurrentServerPort(this.serverPort);
        log.info("[AppWindowLauncher] Web server listening on actual port: {}", this.serverPort);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!launchWindowEnabled) {
            log.info("[AppWindowLauncher] Standalone app window launch is disabled (dev/web mode).");
            AppSplashWindow.close();
            if (openBrowserEnabled) {
                openStandardBrowser("http://127.0.0.1:" + serverPort);
            }
            return;
        }

        new Thread(() -> {
            try {
                AppSystemTray.init();
                waitForServerReady(serverPort, 3000);
                launchStandaloneWindow("http://127.0.0.1:" + serverPort);
                AppWindowCloseInterceptor.start();
            } catch (Exception e) {
                log.warn("[AppWindowLauncher] Failed to launch standalone window automatically: {}", e.getMessage());
            } finally {
                // Short buffer to ensure browser window renders before closing splash
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {}
                AppSplashWindow.close();
            }
        }, "app-window-launcher-thread").start();
    }

    private static void waitForServerReady(int port, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 150);
                return;
            } catch (Exception ignored) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static boolean isDedicatedBrowserAlive(long launcherPid, long launchedAtMs) {
        try {
            if (com.scv.posture.global.common.RootController.isMinimizedToTray()
                    || com.scv.posture.global.common.RootController.hasClientActivitySince(launchedAtMs)
                    || AppSystemTray.findAppWindowHwnd() != null) {
                return true;
            }
            return ProcessHandle.allProcesses().anyMatch(ph -> {
                if (ph.pid() == launcherPid || !ph.isAlive()) {
                    return false;
                }
                return ph.info().commandLine()
                        .map(cmd -> cmd.toLowerCase().contains("aligncare-app-profile"))
                        .orElse(false);
            });
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void openStandardBrowser(String targetUrl) {
        new Thread(() -> {
            try {
                Thread.sleep(300);
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    log.info("[AppWindowLauncher] Opening standard web browser tab: {}", targetUrl);
                    Desktop.getDesktop().browse(new URI(targetUrl));
                }
            } catch (Exception e) {
                log.warn("[AppWindowLauncher] Failed to open standard browser tab: {}", e.getMessage());
            }
        }, "standard-browser-thread").start();
    }

    public static void launchStandaloneWindow(String targetUrl) {
        // Search candidates for Chromium-based browser to open with --app (Discord-like window frame)
        List<String> browserCandidates = List.of(
                "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
                "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("LOCALAPPDATA") != null 
                        ? System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe" 
                        : ""
        );

        for (String browserPath : browserCandidates) {
            if (browserPath.isBlank()) continue;
            File exeFile = new File(browserPath);
            if (exeFile.exists() && exeFile.canExecute()) {
                try {
                    log.info("[AppWindowLauncher] Launching dedicated app window with: {}", browserPath);
                    File profileDir = new File(System.getProperty("java.io.tmpdir"), "aligncare-app-profile");
                    
                    AppSystemTray.loadWindowStateFromFile();
                    java.util.List<String> command = new java.util.ArrayList<>();
                    command.add(browserPath);
                    command.add("--app=" + targetUrl);
                    if (AppSystemTray.isSavedWasMaximized()) {
                        command.add("--start-maximized");
                    } else {
                        command.add("--window-size=" + AppSystemTray.getSavedWidth() + "," + AppSystemTray.getSavedHeight());
                        if (AppSystemTray.hasSavedWindowPosition()) {
                            command.add("--window-position=" + AppSystemTray.getSavedX() + "," + AppSystemTray.getSavedY());
                        }
                    }
                    command.add("--user-data-dir=" + profileDir.getAbsolutePath());
                    command.add("--no-first-run");
                    command.add("--no-default-browser-check");
                    command.add("--disable-sync");
                    command.add("--disable-cache");
                    command.add("--disk-cache-size=1");
                    command.add("--disable-features=msImplicitSignin,msEdgeSyncNotice,msEdgeSyncPromotion,msFirstRunExperience,msEdgeDefaultBrowserNotice,msSignInPrompt,msHubApps");

                    ProcessBuilder pb = new ProcessBuilder(command);
                    pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                    pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                    Process process = pb.start();
                    final long launchedAt = System.currentTimeMillis();
                    appLaunchedAtMs = launchedAt;

                    appProcess = process;
                    AppSystemTray.setCachedAppHwnd(null);

                    // 창 프로세스 종료 시 백엔드 종료 (단, 콜드 프로필 부트스트랩/기존 창 핸드오프로 런처가 먼저 종료된 경우는 유지)
                    final long launcherPid = process.pid();
                    process.onExit().thenAccept(p -> {
                        long aliveMs = System.currentTimeMillis() - launchedAt;
                        int exitCode = -1;
                        try {
                            exitCode = p.exitValue();
                        } catch (Exception ignored) {}

                        if (exitCode == 0 && aliveMs < 8000L) {
                            long waitDeadline = System.currentTimeMillis() + 6000L;
                            while (System.currentTimeMillis() < waitDeadline) {
                                if (isDedicatedBrowserAlive(launcherPid, launchedAt)) {
                                    log.info("[AppWindowLauncher] Browser launcher (PID: {}) handed off to dedicated app window in {}ms; keeping backend alive.",
                                            launcherPid, aliveMs);
                                    return;
                                }
                                try {
                                    Thread.sleep(250);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        } else if (isDedicatedBrowserAlive(launcherPid, launchedAt)) {
                            log.info("[AppWindowLauncher] Browser launcher (PID: {}) exited (aliveMs={}, code={}), but dedicated app window or tray is still active; keeping backend alive.",
                                    launcherPid, aliveMs, exitCode);
                            return;
                        }

                        log.info("[AppWindowLauncher] Standalone app window terminated (PID: {}, aliveMs={}, code={}). Exiting immediately.",
                                launcherPid, aliveMs, exitCode);
                        try {
                            AppSystemTray.saveCurrentWindowState(AppSystemTray.getCachedAppHwnd());
                            AppSystemTray.runShutdownSyncOnce();
                        } catch (Exception ignored) {}
                        System.exit(0);
                    });

                    log.info("[AppWindowLauncher] Dedicated app window launched with PID: {}, remembered maximized={}",
                            process.pid(), AppSystemTray.isSavedWasMaximized());
                    return;
                } catch (Exception e) {
                    log.warn("[AppWindowLauncher] Error launching {}: {}", browserPath, e.getMessage());
                }
            }
        }

        // Fallback: standard system default browser
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                log.info("[AppWindowLauncher] Chromium app mode not found. Opening with system default browser.");
                Desktop.getDesktop().browse(new URI(targetUrl));
            }
        } catch (Exception e) {
            log.warn("[AppWindowLauncher] Default browser fallback failed: {}", e.getMessage());
        }
    }
}
