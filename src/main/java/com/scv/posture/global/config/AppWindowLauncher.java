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

    public static void terminateBrowserProcess() {
        AppWindowCloseInterceptor.stop();
        if (appProcess != null && appProcess.isAlive()) {
            try {
                log.info("[AppWindowLauncher] Terminating browser process PID: {}", appProcess.pid());
                appProcess.destroyForcibly();
            } catch (Exception ignored) {}
        }
    }

    @Value("${app.launch-window.enabled:false}")
    private boolean launchWindowEnabled;

    @Value("${server.port:18080}")
    private int serverPort;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!launchWindowEnabled) {
            log.info("[AppWindowLauncher] Standalone app window launch is disabled (dev profile or property off).");
            AppSplashWindow.close();
            return;
        }

        new Thread(() -> {
            try {
                AppSystemTray.init();
                launchStandaloneWindow("http://localhost:" + serverPort);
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
                        if (AppSystemTray.getSavedX() >= 0 && AppSystemTray.getSavedY() >= 0) {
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

                    Process process = new ProcessBuilder(command).start();

                    appProcess = process;
                    AppSystemTray.setCachedAppHwnd(null);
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
