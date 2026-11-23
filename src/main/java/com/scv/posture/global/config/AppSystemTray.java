package com.scv.posture.global.config;

import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.awt.*;
import java.awt.image.BufferedImage;

@Slf4j
@Component
public class AppSystemTray {

    private static TrayIcon trayIcon;
    private static SystemTray systemTray;
    private static volatile boolean isInitialized = false;
    private static volatile HWND cachedAppHwnd = null;

    private static volatile long lastWindowSearchTime = 0;

    private static volatile boolean savedWasMaximized = false;
    private static volatile int savedX = Integer.MIN_VALUE;
    private static volatile int savedY = Integer.MIN_VALUE;
    private static volatile int savedWidth = 1280;
    private static volatile int savedHeight = 840;
    private static volatile WinUser.WINDOWPLACEMENT savedPlacement = null;
    private static volatile boolean trayNotificationShown = false;
    private static volatile int currentServerPort = 18080;
    private static volatile Runnable shutdownSyncCallback = null;
    private static final java.util.concurrent.atomic.AtomicBoolean shutdownSyncDone = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean exitTriggered = new java.util.concurrent.atomic.AtomicBoolean(false);

    // # 불량 자세 백그라운드 윈도우 우하단 알림 및 음성 알림 상태 관리
    private static volatile boolean clientWindowHiddenOrUnfocused = false;
    private static volatile boolean wasBadPostureActive = false;
    private static volatile long undetectedSinceMs = 0L;
    private static volatile long badPostureStartedMs = 0L;
    private static volatile long lastPostureAlertTime = 0L;
    private static final long UNDETECTED_BAD_RESET_MS = 5_000L; // 파이썬 5초 자리비움 타임아웃과 동기화
    private static volatile boolean reAlertEnabled = true;
    private static volatile int reAlertIntervalSec = 20; // 불량 자세 유지 시 재알림 주기 (5~300초)
    private static volatile boolean trayNotificationEnabled = true;
    private static volatile String appTheme = "dark";

    public static void setAppTheme(String theme) {
        String normalized = "light".equalsIgnoreCase(theme) ? "light" : "dark";
        appTheme = normalized;
        DesktopToastBanner.setLightTheme("light".equals(normalized));
        persistWindowStateToFile(savedWasMaximized, savedX, savedY, savedWidth, savedHeight);
        log.debug("[AppSystemTray] App theme updated to: {}", appTheme);
    }

    public static String getAppTheme() {
        return appTheme;
    }

    public static void setTrayNotificationEnabled(boolean enabled) {
        trayNotificationEnabled = enabled;
        log.info("[AppSystemTray] Tray notification enabled set to: {}", enabled);
    }

    public static boolean isTrayNotificationEnabled() {
        return trayNotificationEnabled;
    }

    public static void setReAlertConfig(boolean enabled, int intervalSec) {
        reAlertEnabled = enabled;
        reAlertIntervalSec = Math.max(5, Math.min(300, intervalSec));
        log.info("[AppSystemTray] Re-alert config updated: enabled={}, intervalSec={}", reAlertEnabled, reAlertIntervalSec);
    }

    public static boolean isReAlertEnabled() {
        return reAlertEnabled;
    }

    public static int getReAlertIntervalSec() {
        return reAlertIntervalSec;
    }

    public static boolean showTestNotification() {
        boolean shown = DesktopToastBanner.show(
                "AlignCare 알림 테스트",
                "우측 하단 팝업 알림(트레이 배너)이\n정상적으로 작동하고 있습니다.",
                false,
                4500
        );
        if (shown) {
            return true;
        }
        Thread fallbackThread = new Thread(() -> {
            try {
                if (!isInitialized) {
                    init();
                }
                if (trayIcon != null) {
                    trayIcon.displayMessage(
                            "AlignCare 알림 테스트",
                            "우측 하단 팝업 알림(트레이 배너)이\n정상적으로 작동하고 있습니다.",
                            TrayIcon.MessageType.INFO
                    );
                }
            } catch (Exception e) {
                log.warn("[AppSystemTray] Failed to display test notification: {}", e.getMessage());
            }
        }, "tray-test-fallback");
        fallbackThread.setDaemon(true);
        fallbackThread.start();
        return false;
    }

    @jakarta.annotation.PostConstruct
    public void autoInitOnStartup() {
        init();
    }

    public static void setClientWindowHiddenOrUnfocused(boolean hiddenOrUnfocused) {
        clientWindowHiddenOrUnfocused = hiddenOrUnfocused;
    }

    public static boolean isWindowMinimizedOrCovered() {
        if (com.scv.posture.global.common.RootController.isMinimizedToTray()) {
            return true;
        }
        if (clientWindowHiddenOrUnfocused) {
            return true;
        }
        try {
            HWND appHwnd = getCachedAppHwnd();
            if (appHwnd == null || !User32.INSTANCE.IsWindow(appHwnd)) {
                return false;
            }
            if (!User32.INSTANCE.IsWindowVisible(appHwnd)) {
                return true;
            }
            if (AppWindowCloseInterceptor.CustomUser32.INSTANCE.IsIconic(appHwnd)) {
                return true;
            }
            HWND fgHwnd = User32.INSTANCE.GetForegroundWindow();
            if (fgHwnd == null) {
                return true;
            }
            return !AppWindowCloseInterceptor.isSameAppWindow(fgHwnd, appHwnd);
        } catch (Exception e) {
            return clientWindowHiddenOrUnfocused;
        }
    }

    public static void onPostureEvaluated(String postureStatus, String postureTypes, boolean isConfirmedBad) {
        long now = System.currentTimeMillis();

        if ("UNDETECTED".equalsIgnoreCase(postureStatus)) {
            if (wasBadPostureActive) {
                if (undetectedSinceMs == 0L) {
                    undetectedSinceMs = now;
                } else if ((now - undetectedSinceMs) >= UNDETECTED_BAD_RESET_MS) {
                    wasBadPostureActive = false;
                    undetectedSinceMs = 0L;
                    badPostureStartedMs = 0L;
                }
            }
            return;
        }

        if (!"BAD".equalsIgnoreCase(postureStatus) || !isConfirmedBad) {
            wasBadPostureActive = false;
            undetectedSinceMs = 0L;
            badPostureStartedMs = 0L;
            return;
        }

        undetectedSinceMs = 0L;
        boolean isFirstBadTransition = !wasBadPostureActive;
        long intervalMs = Math.max(5, reAlertIntervalSec) * 1000L;
        boolean isReAlertDue = !isFirstBadTransition && reAlertEnabled && (now - lastPostureAlertTime) >= intervalMs;

        if (!isFirstBadTransition && !isReAlertDue) {
            return;
        }

        if (isFirstBadTransition) {
            badPostureStartedMs = now;
        }
        wasBadPostureActive = true;
        lastPostureAlertTime = now;

        String primaryType = extractPrimaryPostureType(postureTypes);
        String korLabel = formatKoreanPostureLabel(postureTypes);
        long sustainedSec = isFirstBadTransition ? 0L : Math.max(reAlertIntervalSec, (now - badPostureStartedMs) / 1000L);

        // 1. 음성 알림 이벤트 브로드캐스트 (프론트엔드 오디오 플레이어 연동)
        try {
            com.scv.posture.global.common.RootController.broadcastEvent("posture-voice-alert", primaryType);
        } catch (Exception ignored) {}

        // 1-2. 불량 자세 유지 주기 재알림 시 웹 UI 인앱 토스트 리마인더 브로드캐스트
        if (!isFirstBadTransition) {
            try {
                com.scv.posture.global.common.RootController.broadcastEvent("posture-realert", korLabel + "|" + sustainedSec);
            } catch (Exception ignored) {}
        }

        // 2. 창이 최소화되어 있거나 다른 창에 가려진(백그라운드/비활성) 상태일 때만 윈도우 우측 하단 시스템 알림 표출
        if (trayNotificationEnabled && isWindowMinimizedOrCovered()) {
            String title = isFirstBadTransition ? "AlignCare 자세 교정 알림" : "AlignCare 자세 교정 재알림";
            String body = isFirstBadTransition
                    ? "[" + korLabel + "] 불량 자세가 감지되었습니다.\n바른 자세로 교정해주세요!"
                    : "[" + korLabel + "] 불량 자세가 " + formatKoreanDuration(sustainedSec) + "째 유지 중입니다.\n바른 자세로 교정해주세요!";
            boolean shown = DesktopToastBanner.show(title, body, true, 4500);
            if (!shown) {
                try {
                    if (!isInitialized) {
                        init();
                    }
                    if (trayIcon != null) {
                        trayIcon.displayMessage(title, body, TrayIcon.MessageType.WARNING);
                    }
                } catch (Exception e) {
                    log.debug("[AppSystemTray] Failed to display posture tray notification: {}", e.getMessage());
                }
            }
        }
    }

    private static String formatKoreanDuration(long totalSec) {
        if (totalSec < 60) {
            return totalSec + "초";
        }
        long mins = totalSec / 60;
        long secs = totalSec % 60;
        if (secs == 0) {
            return mins + "분";
        }
        return mins + "분 " + secs + "초";
    }

    private static String extractPrimaryPostureType(String postureTypes) {
        if (postureTypes == null || postureTypes.isBlank()) {
            return "TURTLE_NECK";
        }
        String up = postureTypes.toUpperCase();
        if (up.contains("TURTLE")) return "TURTLE_NECK";
        if (up.contains("TRUNK") || up.contains("FLEXION") || up.contains("BENT_BACK")) return "BENT_BACK";
        if (up.contains("ROUND")) return "ROUND_SHOULDER";
        if (up.contains("LEFT_SHOULDER") || up.contains("RIGHT_SHOULDER") || up.contains("ASYMMETRY")) return "SHOULDER_TILT";
        return "TURTLE_NECK";
    }

    private static String formatKoreanPostureLabel(String postureTypes) {
        if (postureTypes == null || postureTypes.isBlank()) {
            return "자세 불량";
        }
        java.util.List<String> labels = new java.util.ArrayList<>();
        String up = postureTypes.toUpperCase();
        if (up.contains("TURTLE")) labels.add("거북목");
        if (up.contains("TRUNK") || up.contains("FLEXION") || up.contains("BENT_BACK")) labels.add("상체/허리 숙임");
        if (up.contains("ROUND")) labels.add("라운드숄더");
        if (up.contains("LEFT_SHOULDER") || up.contains("RIGHT_SHOULDER") || up.contains("ASYMMETRY")) labels.add("어깨 비대칭");
        return labels.isEmpty() ? "자세 불량" : String.join(", ", labels);
    }

    public static void setShutdownSyncCallback(Runnable callback) {
        shutdownSyncCallback = callback;
        shutdownSyncDone.set(false);
    }

    public static Runnable getShutdownSyncCallback() {
        return shutdownSyncCallback;
    }

    public static void runShutdownSyncOnce() {
        if (shutdownSyncDone.compareAndSet(false, true)) {
            Runnable cb = shutdownSyncCallback;
            if (cb != null) {
                cb.run();
            }
        }
    }

    public static boolean hasSavedWindowPosition() {
        return savedX != Integer.MIN_VALUE
                && savedY != Integer.MIN_VALUE
                && savedX > -16000
                && savedY > -16000
                && !(savedX == -1 && savedY == -1);
    }

    public static void setCurrentServerPort(int port) {
        currentServerPort = port;
    }

    public static int getCurrentServerPort() {
        return currentServerPort;
    }

    static {
        loadWindowStateFromFile();
    }

    public static boolean isSavedWasMaximized() {
        return savedWasMaximized;
    }

    public static int getSavedX() {
        return savedX;
    }

    public static int getSavedY() {
        return savedY;
    }

    public static int getSavedWidth() {
        return savedWidth;
    }

    public static int getSavedHeight() {
        return savedHeight;
    }

    public static void setCachedAppHwnd(HWND hwnd) {
        cachedAppHwnd = hwnd;
    }

    public static HWND getCachedAppHwnd() {
        if (cachedAppHwnd != null) {
            if (User32.INSTANCE.IsWindow(cachedAppHwnd)) {
                return cachedAppHwnd;
            }
            cachedAppHwnd = null;
        }

        long now = System.currentTimeMillis();
        if (now - lastWindowSearchTime < 300) {
            return null;
        }
        lastWindowSearchTime = now;

        HWND found = findAppWindowHwnd();
        if (found != null) {
            cachedAppHwnd = found;
        }
        return cachedAppHwnd;
    }

    public static synchronized void init() {
        if (isInitialized || GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
            return;
        }

        try {
            systemTray = SystemTray.getSystemTray();

            // 32x32 crisp AlignCare icon
            Image iconImage = createTrayIconImage();

            PopupMenu popup = new PopupMenu();

            MenuItem openItem = new MenuItem("AlignCare 열기");
            openItem.setFont(new Font("Malgun Gothic", Font.BOLD, 12));
            openItem.addActionListener(e -> restoreAppWindow());
            popup.add(openItem);

            MenuItem hideItem = new MenuItem("트레이로 최소화");
            hideItem.setFont(new Font("Malgun Gothic", Font.PLAIN, 12));
            hideItem.addActionListener(e -> hideAppWindow());
            popup.add(hideItem);

            popup.addSeparator();

            MenuItem exitItem = new MenuItem("프로그램 완전 종료");
            exitItem.setFont(new Font("Malgun Gothic", Font.PLAIN, 12));
            exitItem.addActionListener(e -> exitApplication());
            popup.add(exitItem);

            trayIcon = new TrayIcon(iconImage, "AlignCare - 스마트 자세 교정 시스템 (실행 중)", popup);
            trayIcon.setImageAutoSize(true);

            // 마우스 좌클릭/더블클릭 중복 호출 방지를 위해 단일 mouseReleased 리스너만 등록
            trayIcon.addMouseListener(new java.awt.event.MouseAdapter() {
                @Override
                public void mouseReleased(java.awt.event.MouseEvent e) {
                    if (e.getButton() == java.awt.event.MouseEvent.BUTTON1) {
                        restoreAppWindow();
                    }
                }
            });

            systemTray.add(trayIcon);
            isInitialized = true;
            log.info("[AppSystemTray] Windows System Tray icon registered successfully.");
        } catch (Exception e) {
            log.warn("[AppSystemTray] Failed to initialize System Tray: {}", e.getMessage());
        }
    }

    public static void saveCurrentWindowState(HWND hwnd) {
        if (hwnd == null || !User32.INSTANCE.IsWindow(hwnd)) return;
        try {
            boolean isMax = AppWindowCloseInterceptor.CustomUser32.INSTANCE.IsZoomed(hwnd);
            savedWasMaximized = isMax;

            WinUser.WINDOWPLACEMENT wp = new WinUser.WINDOWPLACEMENT();
            WinDef.BOOL wpRes = User32.INSTANCE.GetWindowPlacement(hwnd, wp);
            if (wpRes != null && wpRes.booleanValue()) {
                savedPlacement = wp;
                if (wp.showCmd == 3 /* SW_SHOWMAXIMIZED */) {
                    savedWasMaximized = true;
                }
                if (wp.rcNormalPosition != null) {
                    int w = wp.rcNormalPosition.right - wp.rcNormalPosition.left;
                    int h = wp.rcNormalPosition.bottom - wp.rcNormalPosition.top;
                    if (w > 200 && h > 200) {
                        savedWidth = w;
                        savedHeight = h;
                        savedX = wp.rcNormalPosition.left;
                        savedY = wp.rcNormalPosition.top;
                    }
                }
            }

            if (!isMax) {
                WinDef.RECT rect = new WinDef.RECT();
                if (User32.INSTANCE.GetWindowRect(hwnd, rect)) {
                    int w = rect.right - rect.left;
                    int h = rect.bottom - rect.top;
                    if (w > 200 && h > 200) {
                        savedWidth = w;
                        savedHeight = h;
                        savedX = rect.left;
                        savedY = rect.top;
                    }
                }
            }
            persistWindowStateToFile(savedWasMaximized, savedX, savedY, savedWidth, savedHeight);
            log.info("[AppSystemTray] Current window state saved (maximized={}, x={}, y={}, size={}x{}).",
                    savedWasMaximized, savedX, savedY, savedWidth, savedHeight);
        } catch (Exception e) {
            log.warn("[AppSystemTray] Failed to save window state: {}", e.getMessage());
        }
    }

    private static synchronized void persistWindowStateToFile(boolean isMax, int x, int y, int w, int h) {
        try {
            java.io.File dataDir = new java.io.File("data");
            if (!dataDir.exists()) dataDir.mkdirs();
            java.io.File file = new java.io.File(dataDir, "window-state.properties");
            java.util.Properties props = new java.util.Properties();
            props.setProperty("maximized", String.valueOf(isMax));
            props.setProperty("x", String.valueOf(x));
            props.setProperty("y", String.valueOf(y));
            props.setProperty("width", String.valueOf(w));
            props.setProperty("height", String.valueOf(h));
            props.setProperty("theme", appTheme);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(file)) {
                props.store(fos, "AlignCare Window State");
            }
        } catch (Exception ignored) {}
    }

    public static void loadWindowStateFromFile() {
        try {
            java.io.File file = new java.io.File("data", "window-state.properties");
            if (file.exists()) {
                java.util.Properties props = new java.util.Properties();
                try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                    props.load(fis);
                }
                savedWasMaximized = Boolean.parseBoolean(props.getProperty("maximized", "false"));
                savedX = Integer.parseInt(props.getProperty("x", String.valueOf(Integer.MIN_VALUE)));
                savedY = Integer.parseInt(props.getProperty("y", String.valueOf(Integer.MIN_VALUE)));
                savedWidth = Integer.parseInt(props.getProperty("width", "1280"));
                savedHeight = Integer.parseInt(props.getProperty("height", "840"));
                appTheme = "light".equalsIgnoreCase(props.getProperty("theme", "dark")) ? "light" : "dark";
                DesktopToastBanner.setLightTheme("light".equals(appTheme));
                log.info("[AppSystemTray] Loaded window state from file: maximized={}, x={}, y={}, size={}x{}, theme={}",
                        savedWasMaximized, savedX, savedY, savedWidth, savedHeight, appTheme);
            }
        } catch (Exception ignored) {}
    }

    public static boolean hideAppWindow() {
        try {
            HWND hwnd = (cachedAppHwnd != null && User32.INSTANCE.IsWindow(cachedAppHwnd)) ? cachedAppHwnd : findAppWindowHwnd();
            if (hwnd != null) {
                cachedAppHwnd = hwnd;
                // [이전 창 크기 기억] 숨기기 직전의 크기, 좌표 및 최대화 여부를 완벽히 저장
                saveCurrentWindowState(hwnd);
                User32.INSTANCE.ShowWindow(hwnd, WinUser.SW_HIDE);
                com.scv.posture.global.common.RootController.onWindowMinimized();
                log.info("[AppSystemTray] App window hidden to system tray.");
                if (!trayNotificationShown) {
                    trayNotificationShown = true;
                    boolean shown = DesktopToastBanner.show(
                            "AlignCare",
                            "시스템 트레이로 최소화되었습니다.\n작업표시줄 우측 트레이 아이콘을 클릭하면 다시 열립니다.",
                            false,
                            4000
                    );
                    if (!shown && trayIcon != null) {
                        trayIcon.displayMessage(
                                "AlignCare",
                                "시스템 트레이로 최소화되었습니다.\n작업표시줄 우측 트레이 아이콘을 클릭하면 다시 열립니다.",
                                TrayIcon.MessageType.INFO
                        );
                    }
                }
                return true;
            } else {
                log.warn("[AppSystemTray] AlignCare window handle not found for hiding.");
            }
        } catch (Exception e) {
            log.warn("[AppSystemTray] Error hiding window: {}", e.getMessage());
        }
        return false;
    }

    public static boolean restoreAppWindow() {
        try {
            HWND hwnd = (cachedAppHwnd != null && User32.INSTANCE.IsWindow(cachedAppHwnd)) ? cachedAppHwnd : findAppWindowHwnd();
            if (hwnd != null) {
                cachedAppHwnd = hwnd;
                com.scv.posture.global.common.RootController.onWindowRestored();

                // [번쩍임 방지 및 자연스러운 복원]
                // 1. 창이 아직 숨겨진 상태에서 위치/크기를 먼저 설정 (화면에 보이기 전 조용히 세팅하여 크기변경 번쩍임 완전 제거)
                if (!savedWasMaximized && savedWidth > 200 && savedHeight > 200 && hasSavedWindowPosition()) {
                    User32.INSTANCE.SetWindowPos(
                            hwnd,
                            null,
                            savedX, savedY, savedWidth, savedHeight,
                            WinUser.SWP_NOZORDER | WinUser.SWP_NOACTIVATE
                    );
                } else if (savedPlacement != null) {
                    try {
                        User32.INSTANCE.SetWindowPlacement(hwnd, savedPlacement);
                    } catch (Exception ignored) {}
                }

                // 2. 창 표시
                if (savedWasMaximized) {
                    User32.INSTANCE.ShowWindow(hwnd, 3 /* SW_SHOWMAXIMIZED */);
                } else {
                    User32.INSTANCE.ShowWindow(hwnd, WinUser.SW_SHOWNORMAL);
                }

                // 3. 포그라운드 활성화 (중복 SWP_SHOWWINDOW 리페인트 제거로 번쩍임 방지)
                User32.INSTANCE.SetWindowPos(
                        hwnd,
                        new HWND(com.sun.jna.Pointer.createConstant(0)) /* HWND_TOP */,
                        0, 0, 0, 0,
                        WinUser.SWP_NOMOVE | WinUser.SWP_NOSIZE
                );
                User32.INSTANCE.BringWindowToTop(hwnd);
                User32.INSTANCE.SetForegroundWindow(hwnd);
                User32.INSTANCE.SetFocus(hwnd);

                log.info("[AppSystemTray] App window restored to foreground (maximized={}, size={}x{}).",
                        savedWasMaximized, savedWidth, savedHeight);
                return true;
            } else {
                log.info("[AppSystemTray] Window not found, launching new window with remembered state...");
                cachedAppHwnd = null;
                AppWindowLauncher.launchStandaloneWindow("http://localhost:" + currentServerPort);
                com.scv.posture.global.common.RootController.onWindowRestored();
                return true;
            }
        } catch (Exception e) {
            log.warn("[AppSystemTray] Error restoring window: {}", e.getMessage());
        }
        return false;
    }

    public static void exitApplication() {
        if (!exitTriggered.compareAndSet(false, true)) {
            return;
        }
        log.info("[AppSystemTray] User requested complete exit from tray.");
        Thread exitThread = new Thread(() -> {
            try {
                runShutdownSyncOnce();
            } catch (Exception e) {
                log.warn("[AppSystemTray] Shutdown sync callback failed: {}", e.getMessage());
            }
            if (cachedAppHwnd != null && User32.INSTANCE.IsWindow(cachedAppHwnd)) {
                saveCurrentWindowState(cachedAppHwnd);
            }
            DesktopToastBanner.dismiss();
            if (trayIcon != null && systemTray != null) {
                try {
                    systemTray.remove(trayIcon);
                } catch (Exception ignored) {}
            }
            VisionProcessManager.stopVisionProcess();
            AppWindowLauncher.terminateBrowserProcess();
            System.exit(0);
        }, "tray-exit-thread");
        exitThread.start();
    }

    public static HWND findAppWindowHwnd() {
        HWND[] visibleTitleCandidate = new HWND[1];
        HWND[] visiblePidCandidate = new HWND[1];
        HWND[] hiddenTitleCandidate = new HWND[1];
        HWND[] hiddenPidCandidate = new HWND[1];
        try {
            long browserPid = AppWindowLauncher.appProcess != null ? AppWindowLauncher.appProcess.pid() : 0;
            User32.INSTANCE.EnumWindows((hwnd, data) -> {
                char[] title = new char[512];
                User32.INSTANCE.GetWindowText(hwnd, title, 512);
                String titleStr = new String(title).trim();

                char[] className = new char[256];
                User32.INSTANCE.GetClassName(hwnd, className, 256);
                String classStr = new String(className).trim();

                com.sun.jna.ptr.IntByReference pidRef = new com.sun.jna.ptr.IntByReference();
                User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef);
                int winPid = pidRef.getValue();

                boolean pidMatch = (browserPid > 0 && winPid == (int) browserPid);
                boolean titleMatch = titleStr.contains("AlignCare") && !titleStr.contains("Command") && !titleStr.contains("PowerShell");
                boolean classMatch = classStr.contains("Chrome_WidgetWin_1");

                if (classMatch && (titleMatch || pidMatch)) {
                    boolean visible = User32.INSTANCE.IsWindowVisible(hwnd);
                    if (visible && titleMatch) {
                        visibleTitleCandidate[0] = hwnd;
                        return false; // 완벽히 일치하는 보이는 창 발견!
                    } else if (!visible && titleMatch && hiddenTitleCandidate[0] == null) {
                        hiddenTitleCandidate[0] = hwnd;
                    } else if (visible && pidMatch && visiblePidCandidate[0] == null) {
                        visiblePidCandidate[0] = hwnd;
                    } else if (pidMatch && hiddenPidCandidate[0] == null) {
                        hiddenPidCandidate[0] = hwnd;
                    }
                }
                return true;
            }, null);
        } catch (Exception e) {
            log.warn("[AppSystemTray] Error enumerating windows: {}", e.getMessage());
        }
        if (visibleTitleCandidate[0] != null) return visibleTitleCandidate[0];
        if (hiddenTitleCandidate[0] != null) return hiddenTitleCandidate[0];
        if (visiblePidCandidate[0] != null) return visiblePidCandidate[0];
        return hiddenPidCandidate[0];
    }

    private static Image createTrayIconImage() {
        int size = 32;
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = image.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        // Circular blue background
        g2.setColor(new Color(37, 99, 235)); // #2563eb
        g2.fillOval(2, 2, size - 4, size - 4);

        // Border ring
        g2.setColor(new Color(96, 165, 250)); // #60a5fa
        g2.setStroke(new BasicStroke(1.8f));
        g2.drawOval(2, 2, size - 4, size - 4);

        // Letter 'A' in center
        g2.setColor(Color.WHITE);
        g2.setFont(new Font("Segoe UI", Font.BOLD, 19));
        FontMetrics fm = g2.getFontMetrics();
        int x = (size - fm.stringWidth("A")) / 2;
        int y = ((size - fm.getHeight()) / 2) + fm.getAscent() - 1;
        g2.drawString("A", x, y);
        g2.dispose();
        return image;
    }
}
