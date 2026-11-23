package com.scv.posture.global.config;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser.HHOOK;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.LowLevelKeyboardProc;
import com.sun.jna.platform.win32.WinUser.LowLevelMouseProc;
import com.sun.jna.platform.win32.WinUser.MSG;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.CopyOnWriteArrayList;

@Slf4j
@Component
public class AppWindowCloseInterceptor {

    private static volatile boolean isRunning = false;
    private static volatile int hookThreadId = 0;
    private static HHOOK mouseHook = null;
    private static HHOOK keyboardHook = null;
    private static LowLevelMouseProc mouseProc = null;
    private static LowLevelKeyboardProc keyboardProc = null;
    private static volatile long suppressMouseUpExpiry = 0;

    private static final CopyOnWriteArrayList<Runnable> closeListeners = new CopyOnWriteArrayList<>();

    public interface CustomUser32 extends com.sun.jna.win32.StdCallLibrary {
        CustomUser32 INSTANCE = com.sun.jna.Native.load("user32", CustomUser32.class, com.sun.jna.win32.W32APIOptions.DEFAULT_OPTIONS);
        HWND WindowFromPoint(WinDef.POINT.ByValue pt);
        boolean IsZoomed(HWND hWnd);
        boolean IsIconic(HWND hWnd);
        int GetDpiForWindow(HWND hWnd);
    }

    private static HWND resolveAlignCareRootHwnd(HWND candidate) {
        if (candidate == null) return null;
        try {
            HWND root = User32.INSTANCE.GetAncestor(candidate, 2 /* GA_ROOT */);
            HWND check = (root != null) ? root : candidate;
            if (!User32.INSTANCE.IsWindow(check)) return null;

            char[] className = new char[256];
            User32.INSTANCE.GetClassName(check, className, 256);
            String classStr = new String(className).trim();
            if (!classStr.contains("Chrome_WidgetWin_1")) return null;

            char[] title = new char[512];
            User32.INSTANCE.GetWindowText(check, title, 512);
            String titleStr = new String(title).trim();
            if (titleStr.contains("AlignCare") && !titleStr.contains("Command") && !titleStr.contains("PowerShell")) {
                AppSystemTray.setCachedAppHwnd(check);
                return check;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static volatile HWND lastAppHwnd = null;
    private static volatile int cachedAppPid = 0;

    public static boolean isSameAppWindow(HWND testHwnd, HWND appHwnd) {
        if (testHwnd == null || appHwnd == null) {
            return false;
        }
        if (testHwnd.equals(appHwnd)) {
            return true;
        }
        try {
            HWND root = User32.INSTANCE.GetAncestor(testHwnd, 2 /* GA_ROOT */);
            if (root != null && root.equals(appHwnd)) {
                return true;
            }
            HWND rootOwner = User32.INSTANCE.GetAncestor(testHwnd, 3 /* GA_ROOTOWNER */);
            if (rootOwner != null && rootOwner.equals(appHwnd)) {
                return true;
            }
        } catch (Exception ignored) {}

        try {
            if (!appHwnd.equals(lastAppHwnd)) {
                com.sun.jna.ptr.IntByReference appPid = new com.sun.jna.ptr.IntByReference();
                User32.INSTANCE.GetWindowThreadProcessId(appHwnd, appPid);
                cachedAppPid = appPid.getValue();
                lastAppHwnd = appHwnd;
            }
            if (cachedAppPid != 0) {
                com.sun.jna.ptr.IntByReference testPid = new com.sun.jna.ptr.IntByReference();
                User32.INSTANCE.GetWindowThreadProcessId(testHwnd, testPid);
                if (testPid.getValue() != 0 && testPid.getValue() == cachedAppPid) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    public static void addCloseListener(Runnable listener) {
        closeListeners.add(listener);
    }

    public static void notifyCloseRequested() {
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            log.info("[AppWindowCloseInterceptor] Window close ('X' / Alt+F4) intercepted! Notifying listeners...");
            for (Runnable listener : closeListeners) {
                try {
                    listener.run();
                } catch (Exception e) {
                    log.warn("[AppWindowCloseInterceptor] Listener error: {}", e.getMessage());
                }
            }
        });
    }

    public static synchronized void start() {
        if (isRunning) return;
        isRunning = true;

        Thread hookThread = new Thread(() -> {
            hookThreadId = Kernel32.INSTANCE.GetCurrentThreadId();
            try {
                mouseProc = (nCode, wParam, info) -> {
                    if (nCode >= 0) {
                        int msgType = wParam.intValue();
                        if (msgType == 513) { // WM_LBUTTONDOWN
                            int x = info.pt.x;
                            int y = info.pt.y;
                            HWND targetHwnd = CustomUser32.INSTANCE.WindowFromPoint(new WinDef.POINT.ByValue(x, y));

                            HWND appHwnd = AppSystemTray.getCachedAppHwnd();
                            if (appHwnd == null || !User32.INSTANCE.IsWindow(appHwnd)
                                    || !isSameAppWindow(targetHwnd, appHwnd)) {
                                HWND resolved = resolveAlignCareRootHwnd(targetHwnd);
                                if (resolved != null) {
                                    appHwnd = resolved;
                                }
                            }

                            if (appHwnd != null && User32.INSTANCE.IsWindow(appHwnd) && User32.INSTANCE.IsWindowVisible(appHwnd) && !CustomUser32.INSTANCE.IsIconic(appHwnd)) {
                                // [핵심 해결] 마우스 커서 위치 아래의 윈도우(Z-Order 최상단)만 확인!
                                // 다른 창이 AlignCare 위를 덮고 있는 경우 WindowFromPoint는 다른 창을 반환하므로 가로채지 않습니다.
                                if (isSameAppWindow(targetHwnd, appHwnd)) {
                                    WinDef.RECT rect = new WinDef.RECT();
                                    User32.INSTANCE.GetWindowRect(appHwnd, rect);

                                    // 1. 창 전체 범위 체크
                                    if (x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom) {
                                        double scale = 1.0;
                                        try {
                                            int dpi = CustomUser32.INSTANCE.GetDpiForWindow(appHwnd);
                                            if (dpi > 0) {
                                                scale = dpi / 96.0;
                                            }
                                        } catch (Throwable ignored) {}

                                        // 2. 상단 캡션 버튼 세로 높이 체크 (DPI 배율 및 최대화 여부 반영)
                                        boolean isMaximized = CustomUser32.INSTANCE.IsZoomed(appHwnd) || (rect.top < 0);
                                        int topBound = rect.top;
                                        int bottomBound = rect.top + (int) Math.round((isMaximized ? 44 : 42) * scale);

                                        if (y >= topBound && y <= bottomBound) {
                                            // 3. 캡션 닫기('X') 버튼 가로 폭 (Windows 10/11 투명 리사이즈 테두리 8px + 버튼 폭 47px 반영)
                                            int rightFramePad = (int) Math.round(8 * scale);
                                            int btnWidth = (int) Math.round(47 * scale);
                                            int closeBtnLeft = rect.right - rightFramePad - btnWidth;
                                            int closeBtnRight = rect.right;

                                            if (x >= closeBtnLeft && x <= closeBtnRight) {
                                                log.info("[AppWindowCloseInterceptor] User clicked window 'X' button at ({}, {}). Suppressing close and showing modal.", x, y);
                                                suppressMouseUpExpiry = System.currentTimeMillis() + 450;
                                                User32.INSTANCE.SetForegroundWindow(appHwnd);
                                                notifyCloseRequested();
                                                return new LRESULT(1); // 닫기 마우스 다운만 Edge 전달 차단
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (msgType == 514) { // WM_LBUTTONUP
                            if (suppressMouseUpExpiry > 0 && System.currentTimeMillis() < suppressMouseUpExpiry) {
                                suppressMouseUpExpiry = 0;
                                return new LRESULT(1); // 방금 억제된 닫기 클릭에 대응하는 마우스 업만 억제
                            }
                        }
                    }
                    return User32.INSTANCE.CallNextHookEx(mouseHook, nCode, wParam, new LPARAM(Pointer.nativeValue(info.getPointer())));
                };

                keyboardProc = (nCode, wParam, info) -> {
                    if (nCode >= 0) {
                        int msgType = wParam.intValue();
                        // Alt + F4 (WM_SYSKEYDOWN = 0x0104, WM_KEYDOWN = 0x0100)
                        if ((msgType == 0x0104 || msgType == 0x0100)
                                && info.vkCode == 0x73 /* VK_F4 */
                                && (info.flags & 0x20 /* LLKHF_ALTDOWN */) != 0) {
                            HWND fgHwnd = User32.INSTANCE.GetForegroundWindow();
                            HWND appHwnd = AppSystemTray.getCachedAppHwnd();
                            if (appHwnd == null || !User32.INSTANCE.IsWindow(appHwnd) || !isSameAppWindow(fgHwnd, appHwnd)) {
                                HWND resolved = resolveAlignCareRootHwnd(fgHwnd);
                                if (resolved != null) {
                                    appHwnd = resolved;
                                }
                            }
                            if (appHwnd != null && isSameAppWindow(fgHwnd, appHwnd)) {
                                log.info("[AppWindowCloseInterceptor] User pressed Alt+F4 on AlignCare window. Suppressing close and showing modal.");
                                notifyCloseRequested();
                                return new LRESULT(1); // Suppress Alt+F4 from reaching Edge!
                            }
                        }
                    }
                    return User32.INSTANCE.CallNextHookEx(keyboardHook, nCode, wParam, new LPARAM(Pointer.nativeValue(info.getPointer())));
                };

                WinDef.HMODULE hMod = Kernel32.INSTANCE.GetModuleHandle(null);
                mouseHook = User32.INSTANCE.SetWindowsHookEx(WinUser.WH_MOUSE_LL, mouseProc, hMod, 0);
                keyboardHook = User32.INSTANCE.SetWindowsHookEx(WinUser.WH_KEYBOARD_LL, keyboardProc, hMod, 0);

                if (mouseHook != null) {
                    log.info("[AppWindowCloseInterceptor] Low-level window close hooks installed successfully.");
                } else {
                    log.warn("[AppWindowCloseInterceptor] Failed to install mouse hook.");
                }

                MSG msg = new MSG();
                while (isRunning && User32.INSTANCE.GetMessage(msg, null, 0, 0) > 0) {
                    User32.INSTANCE.TranslateMessage(msg);
                    User32.INSTANCE.DispatchMessage(msg);
                }
            } catch (Exception e) {
                log.warn("[AppWindowCloseInterceptor] Hook loop encountered error: {}", e.getMessage());
            } finally {
                hookThreadId = 0;
                stop();
            }
        }, "window-close-hook-thread");

        hookThread.setDaemon(true);
        hookThread.start();
    }

    public static synchronized void stop() {
        isRunning = false;
        int tid = hookThreadId;
        if (tid != 0) {
            try {
                User32.INSTANCE.PostThreadMessage(tid, 0x0012 /* WM_QUIT */, new WPARAM(0), new LPARAM(0));
            } catch (Exception ignored) {}
        }
        if (mouseHook != null) {
            try {
                User32.INSTANCE.UnhookWindowsHookEx(mouseHook);
            } catch (Exception ignored) {}
            mouseHook = null;
        }
        if (keyboardHook != null) {
            try {
                User32.INSTANCE.UnhookWindowsHookEx(keyboardHook);
            } catch (Exception ignored) {}
            keyboardHook = null;
        }
    }
}
