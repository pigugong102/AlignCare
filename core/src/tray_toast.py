import ctypes
import os
import sys
import threading
import time
import tkinter as tk
import winsound
from ctypes import wintypes


def resolve_icon_path():
    """PyInstaller 번들(_MEIPASS / exe 폴더) 및 개발 루트에서 icon.ico 탐색"""
    candidates = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(os.path.join(meipass, "icon.ico"))
    candidates.append(os.path.join(os.path.dirname(os.path.abspath(sys.executable)), "icon.ico"))
    core_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    candidates.append(os.path.join(core_dir, "icon.ico"))
    candidates.append(os.path.join(os.path.dirname(core_dir), "icon.ico"))
    for p in candidates:
        if p and os.path.isfile(p):
            return p
    return None


class DesktopToastManager:
    """
    포커스를 빼앗지 않고 화면 우측 하단에 표시되는 다크 테마 데스크톱 토스트 배너.
    (메인 Tkinter 스레드에서 호출)
    """

    WIDTH = 420
    HEIGHT = 112
    TICK_MS = 50

    WS_EX_TOPMOST = 0x00000008
    WS_EX_TOOLWINDOW = 0x00000080
    WS_EX_NOACTIVATE = 0x08000000
    GWL_EXSTYLE = -20
    HWND_TOPMOST = ctypes.c_void_p(-1)
    SWP_NOACTIVATE = 0x0010
    SWP_SHOWWINDOW = 0x0040
    SW_SHOWNOACTIVATE = 4
    SPI_GETWORKAREA = 0x0030

    def __init__(self, root: tk.Tk):
        self.root = root
        self._win = None
        self._after_id = None
        self._progress_canvas = None
        self._progress_bar_id = None
        self._shown_at = 0.0
        self._duration_ms = 4500

    def dismiss(self):
        if self._after_id is not None:
            try:
                self.root.after_cancel(self._after_id)
            except Exception:
                pass
            self._after_id = None
        self._progress_canvas = None
        self._progress_bar_id = None
        if self._win is not None:
            try:
                self._win.destroy()
            except Exception:
                pass
            self._win = None

    @staticmethod
    def _get_work_area():
        rect = wintypes.RECT()
        try:
            ok = ctypes.windll.user32.SystemParametersInfoW(
                DesktopToastManager.SPI_GETWORKAREA, 0, ctypes.byref(rect), 0
            )
            if ok:
                return rect.left, rect.top, rect.right, rect.bottom
        except Exception:
            pass
        sw = ctypes.windll.user32.GetSystemMetrics(0)
        sh = ctypes.windll.user32.GetSystemMetrics(1)
        return 0, 0, sw, sh

    @classmethod
    def _apply_noactivate(cls, hwnd: int, x: int, y: int, w: int, h: int):
        try:
            u32 = ctypes.windll.user32
            get_ptr = getattr(u32, "GetWindowLongPtrW", u32.GetWindowLongW)
            set_ptr = getattr(u32, "SetWindowLongPtrW", u32.SetWindowLongW)
            get_ptr.argtypes = [wintypes.HWND, ctypes.c_int]
            get_ptr.restype = ctypes.c_ssize_t
            set_ptr.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_ssize_t]
            set_ptr.restype = ctypes.c_ssize_t

            u32.SetWindowPos.argtypes = [
                wintypes.HWND, wintypes.HWND,
                ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                wintypes.UINT,
            ]
            u32.SetWindowPos.restype = wintypes.BOOL
            u32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
            u32.ShowWindow.restype = wintypes.BOOL

            style = get_ptr(hwnd, cls.GWL_EXSTYLE)
            new_style = style | cls.WS_EX_NOACTIVATE | cls.WS_EX_TOOLWINDOW | cls.WS_EX_TOPMOST
            set_ptr(hwnd, cls.GWL_EXSTYLE, new_style)
            u32.SetWindowPos(
                hwnd,
                cls.HWND_TOPMOST,
                int(x),
                int(y),
                int(w),
                int(h),
                cls.SWP_NOACTIVATE | cls.SWP_SHOWWINDOW,
            )
            u32.ShowWindow(hwnd, cls.SW_SHOWNOACTIVATE)
        except Exception:
            pass

    def show(self, title: str, message: str, is_warning: bool = True, duration_ms: int = 4500, play_sound: bool = False):
        self.dismiss()
        if play_sound:
            try:
                winsound.MessageBeep(winsound.MB_ICONEXCLAMATION)
            except Exception:
                pass

        self._duration_ms = max(1200, int(duration_ms))
        accent = "#f43f5e" if is_warning else "#8b5cf6"
        bg = "#0f1117"
        border = "#272d3b"
        track = "#1e293b"
        badge_txt = "!" if is_warning else "A"

        _, _, right, bottom = self._get_work_area()
        x = right - self.WIDTH - 20
        y = bottom - self.HEIGHT - 20

        win = tk.Toplevel(self.root)
        win.withdraw()
        win.overrideredirect(True)
        win.configure(bg=border)
        win.attributes("-topmost", True)
        win.geometry(f"{self.WIDTH}x{self.HEIGHT}+{x}+{y}")

        inner = tk.Frame(win, bg=bg)
        inner.place(x=1, y=1, width=self.WIDTH - 2, height=self.HEIGHT - 2)

        strip = tk.Frame(inner, bg=accent)
        strip.place(x=0, y=0, width=5, height=self.HEIGHT - 2)

        badge_cv = tk.Canvas(inner, width=42, height=42, bg=bg, highlightthickness=0, bd=0)
        badge_cv.place(x=18, y=24)
        badge_cv.create_oval(2, 2, 40, 40, fill=accent, outline="")
        badge_cv.create_text(21, 21, text=badge_txt, fill="#ffffff", font=("Segoe UI", 16, "bold"))

        lbl_title = tk.Label(
            inner,
            text=title or "AlignCare 알림",
            bg=bg,
            fg="#f8fafc",
            font=("Malgun Gothic", 11, "bold"),
            anchor="w",
        )
        lbl_title.place(x=72, y=18, width=self.WIDTH - 116)

        lbl_msg = tk.Label(
            inner,
            text=message or "",
            bg=bg,
            fg="#cbd5e1",
            font=("Malgun Gothic", 10),
            anchor="nw",
            justify="left",
            wraplength=self.WIDTH - 96,
        )
        lbl_msg.place(x=72, y=46, width=self.WIDTH - 92, height=44)

        btn_close = tk.Label(
            inner,
            text="✕",
            bg=bg,
            fg="#94a3b8",
            font=("Segoe UI", 11, "bold"),
            cursor="hand2",
        )
        btn_close.place(x=self.WIDTH - 34, y=10, width=22, height=22)

        p_w = self.WIDTH - 24
        p_cv = tk.Canvas(inner, width=p_w, height=4, bg=track, highlightthickness=0, bd=0)
        p_cv.place(x=12, y=self.HEIGHT - 10)
        p_bar = p_cv.create_rectangle(0, 0, p_w, 4, fill=accent, outline="")

        def _on_close(_evt=None):
            self.dismiss()

        for widget in (inner, badge_cv, lbl_title, lbl_msg, btn_close):
            widget.bind("<Button-1>", _on_close)

        btn_close.bind("<Enter>", lambda _e: btn_close.configure(fg="#f8fafc"))
        btn_close.bind("<Leave>", lambda _e: btn_close.configure(fg="#94a3b8"))

        win.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(win.winfo_id()) or win.winfo_id()
        win.deiconify()
        self._apply_noactivate(hwnd, x, y, self.WIDTH, self.HEIGHT)

        self._win = win
        self._progress_canvas = p_cv
        self._progress_bar_id = p_bar
        self._shown_at = time.perf_counter()

        def _tick():
            if self._win is None or self._progress_canvas is None:
                return
            elapsed_ms = (time.perf_counter() - self._shown_at) * 1000.0
            rem = max(0.0, 1.0 - elapsed_ms / self._duration_ms)
            if rem <= 0.0:
                self.dismiss()
                return
            try:
                self._progress_canvas.coords(self._progress_bar_id, 0, 0, int(round(p_w * rem)), 4)
            except Exception:
                self.dismiss()
                return
            self._after_id = self.root.after(self.TICK_MS, _tick)

        self._after_id = self.root.after(self.TICK_MS, _tick)


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", wintypes.DWORD),
        ("Data2", wintypes.WORD),
        ("Data3", wintypes.WORD),
        ("Data4", ctypes.c_ubyte * 8),
    ]


class _NOTIFYICONDATAW(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.DWORD),
        ("hWnd", wintypes.HWND),
        ("uID", wintypes.UINT),
        ("uFlags", wintypes.UINT),
        ("uCallbackMessage", wintypes.UINT),
        ("hIcon", wintypes.HICON),
        ("szTip", wintypes.WCHAR * 128),
        ("dwState", wintypes.DWORD),
        ("dwStateMask", wintypes.DWORD),
        ("szInfo", wintypes.WCHAR * 256),
        ("uVersion", wintypes.UINT),
        ("szInfoTitle", wintypes.WCHAR * 64),
        ("dwInfoFlags", wintypes.DWORD),
        ("guidItem", _GUID),
        ("hBalloonIcon", wintypes.HICON),
    ]


_WNDPROC = ctypes.WINFUNCTYPE(
    ctypes.c_ssize_t, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM
)


class _WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ("style", wintypes.UINT),
        ("lpfnWndProc", _WNDPROC),
        ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int),
        ("hInstance", wintypes.HINSTANCE),
        ("hIcon", wintypes.HICON),
        ("hCursor", wintypes.HANDLE),
        ("hbrBackground", wintypes.HBRUSH),
        ("lpszMenuName", wintypes.LPCWSTR),
        ("lpszClassName", wintypes.LPCWSTR),
    ]


class Win32SystemTray:
    """
    외부 패키지(pystray) 없이 순수 Win32 Shell_NotifyIconW로 동작하는 경량 시스템 트레이 아이콘.
    """

    WM_DESTROY = 0x0002
    WM_CLOSE = 0x0010
    WM_NULL = 0x0000
    WM_LBUTTONUP = 0x0202
    WM_LBUTTONDBLCLK = 0x0203
    WM_RBUTTONUP = 0x0205
    WM_USER_TRAY = 0x0400 + 20
    WM_USER_SHOW_WINDOW = 0x0400 + 21
    TRAY_WINDOW_CLASS = "AlignCarePersonalTrayWindow"

    NIM_ADD = 0x00000000
    NIM_MODIFY = 0x00000001
    NIM_DELETE = 0x00000002
    NIF_MESSAGE = 0x00000001
    NIF_ICON = 0x00000002
    NIF_TIP = 0x00000004

    IMAGE_ICON = 1
    LR_LOADFROMFILE = 0x00000010
    LR_DEFAULTSIZE = 0x00000040
    IDI_APPLICATION = 32512

    MF_STRING = 0x00000000
    MF_SEPARATOR = 0x00000800
    MF_CHECKED = 0x00000008
    MF_UNCHECKED = 0x00000000
    TPM_RIGHTBUTTON = 0x0002
    TPM_NONOTIFY = 0x0080
    TPM_RETURNCMD = 0x0100

    ID_TOGGLE_WIN = 1001
    ID_CALIBRATE = 1002
    ID_TOGGLE_PAUSE = 1003
    ID_RESET_CALIB = 1004
    ID_SENS_HIGH = 1011
    ID_SENS_MED = 1012
    ID_SENS_LOW = 1013
    ID_TOGGLE_SOUND = 1020
    ID_EXIT = 1099

    def __init__(self, command_queue, state_provider):
        self.command_queue = command_queue
        self.state_provider = state_provider
        self._hwnd = None
        self._hicon = None
        self._wndproc_ref = None
        self._nid = None
        self._ready = threading.Event()
        self._thread = threading.Thread(target=self._run, name="aligncare-tray", daemon=True)
        self._thread.start()
        self._ready.wait(timeout=2.0)

    def _setup_api_signatures(self):
        u32 = ctypes.windll.user32
        k32 = ctypes.windll.kernel32
        s32 = ctypes.windll.shell32

        k32.GetModuleHandleW.argtypes = [wintypes.LPCWSTR]
        k32.GetModuleHandleW.restype = wintypes.HINSTANCE

        u32.RegisterClassW.argtypes = [ctypes.POINTER(_WNDCLASSW)]
        u32.RegisterClassW.restype = wintypes.ATOM
        u32.CreateWindowExW.argtypes = [
            wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR, wintypes.DWORD,
            ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
            wintypes.HWND, wintypes.HMENU, wintypes.HINSTANCE, wintypes.LPVOID,
        ]
        u32.CreateWindowExW.restype = wintypes.HWND
        u32.DefWindowProcW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        u32.DefWindowProcW.restype = ctypes.c_ssize_t
        u32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        u32.PostMessageW.restype = wintypes.BOOL
        u32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        u32.SendMessageW.restype = ctypes.c_ssize_t
        u32.GetMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT]
        u32.GetMessageW.restype = wintypes.BOOL
        u32.TranslateMessage.argtypes = [ctypes.POINTER(wintypes.MSG)]
        u32.DispatchMessageW.argtypes = [ctypes.POINTER(wintypes.MSG)]
        u32.PostQuitMessage.argtypes = [ctypes.c_int]
        u32.DestroyWindow.argtypes = [wintypes.HWND]
        u32.LoadImageW.argtypes = [
            wintypes.HINSTANCE, wintypes.LPCWSTR, wintypes.UINT,
            ctypes.c_int, ctypes.c_int, wintypes.UINT,
        ]
        u32.LoadImageW.restype = wintypes.HANDLE
        u32.LoadIconW.argtypes = [wintypes.HINSTANCE, wintypes.LPCWSTR]
        u32.LoadIconW.restype = wintypes.HICON
        u32.CreatePopupMenu.argtypes = []
        u32.CreatePopupMenu.restype = wintypes.HMENU
        u32.AppendMenuW.argtypes = [wintypes.HMENU, wintypes.UINT, ctypes.c_size_t, wintypes.LPCWSTR]
        u32.AppendMenuW.restype = wintypes.BOOL
        u32.DestroyMenu.argtypes = [wintypes.HMENU]
        u32.GetCursorPos.argtypes = [ctypes.POINTER(wintypes.POINT)]
        u32.SetForegroundWindow.argtypes = [wintypes.HWND]
        u32.TrackPopupMenu.argtypes = [
            wintypes.HMENU, wintypes.UINT, ctypes.c_int, ctypes.c_int,
            ctypes.c_int, wintypes.HWND, wintypes.LPVOID,
        ]
        u32.TrackPopupMenu.restype = ctypes.c_int
        s32.Shell_NotifyIconW.argtypes = [wintypes.DWORD, ctypes.POINTER(_NOTIFYICONDATAW)]
        s32.Shell_NotifyIconW.restype = wintypes.BOOL

    def _load_tray_icon(self):
        u32 = ctypes.windll.user32
        icon_path = resolve_icon_path()
        if icon_path:
            hicon = u32.LoadImageW(
                None, icon_path, self.IMAGE_ICON, 16, 16, self.LR_LOADFROMFILE | self.LR_DEFAULTSIZE
            )
            if hicon:
                return hicon
        return u32.LoadIconW(None, ctypes.cast(self.IDI_APPLICATION, wintypes.LPCWSTR))

    def _show_menu(self):
        u32 = ctypes.windll.user32
        st = self.state_provider() if callable(self.state_provider) else {}
        win_vis = bool(st.get("window_visible", False))
        paused = bool(st.get("paused", False))
        sens = str(st.get("sensitivity", "medium"))
        sound_on = bool(st.get("sound_enabled", False))

        hmenu = u32.CreatePopupMenu()
        if not hmenu:
            return
        try:
            u32.AppendMenuW(hmenu, self.MF_STRING, self.ID_TOGGLE_WIN, "창 숨기기" if win_vis else "창 열기")
            u32.AppendMenuW(hmenu, self.MF_STRING, self.ID_CALIBRATE, "영점 설정 (3초)")
            u32.AppendMenuW(hmenu, self.MF_STRING, self.ID_RESET_CALIB, "영점 초기화")
            u32.AppendMenuW(hmenu, self.MF_STRING, self.ID_TOGGLE_PAUSE, "모니터링 재개" if paused else "모니터링 일시정지")
            u32.AppendMenuW(hmenu, self.MF_SEPARATOR, 0, None)
            u32.AppendMenuW(hmenu, self.MF_STRING | (self.MF_CHECKED if sens == "high" else 0), self.ID_SENS_HIGH, "민감도: 높음")
            u32.AppendMenuW(hmenu, self.MF_STRING | (self.MF_CHECKED if sens == "medium" else 0), self.ID_SENS_MED, "민감도: 보통")
            u32.AppendMenuW(hmenu, self.MF_STRING | (self.MF_CHECKED if sens == "low" else 0), self.ID_SENS_LOW, "민감도: 낮음")
            u32.AppendMenuW(hmenu, self.MF_STRING | (self.MF_CHECKED if sound_on else 0), self.ID_TOGGLE_SOUND, "알림음")
            u32.AppendMenuW(hmenu, self.MF_SEPARATOR, 0, None)
            u32.AppendMenuW(hmenu, self.MF_STRING, self.ID_EXIT, "종료")

            pt = wintypes.POINT()
            u32.GetCursorPos(ctypes.byref(pt))
            u32.SetForegroundWindow(self._hwnd)
            cmd = u32.TrackPopupMenu(
                hmenu,
                self.TPM_RIGHTBUTTON | self.TPM_RETURNCMD | self.TPM_NONOTIFY,
                pt.x,
                pt.y,
                0,
                self._hwnd,
                None,
            )
            u32.PostMessageW(self._hwnd, self.WM_NULL, 0, 0)
            if cmd == self.ID_TOGGLE_WIN:
                self.command_queue.put(("toggle_window", None))
            elif cmd == self.ID_CALIBRATE:
                self.command_queue.put(("calibrate", None))
            elif cmd == self.ID_RESET_CALIB:
                self.command_queue.put(("reset_calibration", None))
            elif cmd == self.ID_TOGGLE_PAUSE:
                self.command_queue.put(("toggle_pause", None))
            elif cmd == self.ID_SENS_HIGH:
                self.command_queue.put(("sensitivity", "high"))
            elif cmd == self.ID_SENS_MED:
                self.command_queue.put(("sensitivity", "medium"))
            elif cmd == self.ID_SENS_LOW:
                self.command_queue.put(("sensitivity", "low"))
            elif cmd == self.ID_TOGGLE_SOUND:
                self.command_queue.put(("toggle_sound", None))
            elif cmd == self.ID_EXIT:
                self.command_queue.put(("exit", None))
        finally:
            u32.DestroyMenu(hmenu)

    def _run(self):
        self._setup_api_signatures()
        u32 = ctypes.windll.user32
        k32 = ctypes.windll.kernel32
        s32 = ctypes.windll.shell32

        hinst = k32.GetModuleHandleW(None)
        class_name = self.TRAY_WINDOW_CLASS

        def _wnd_proc(hwnd, msg, wparam, lparam):
            if msg == self.WM_USER_TRAY:
                ev = lparam & 0xFFFF
                if ev in (self.WM_LBUTTONUP, self.WM_LBUTTONDBLCLK):
                    self.command_queue.put(("toggle_window", None))
                    return 0
                if ev == self.WM_RBUTTONUP:
                    self._show_menu()
                    return 0
            elif msg == self.WM_USER_SHOW_WINDOW:
                self.command_queue.put(("show_window", None))
                return 0
            elif msg == self.WM_CLOSE:
                u32.DestroyWindow(hwnd)
                return 0
            elif msg == self.WM_DESTROY:
                u32.PostQuitMessage(0)
                return 0
            return u32.DefWindowProcW(hwnd, msg, wparam, lparam)

        self._wndproc_ref = _WNDPROC(_wnd_proc)
        wc = _WNDCLASSW()
        wc.lpfnWndProc = self._wndproc_ref
        wc.hInstance = hinst
        wc.lpszClassName = class_name
        u32.RegisterClassW(ctypes.byref(wc))

        self._hwnd = u32.CreateWindowExW(
            0, class_name, class_name, 0, 0, 0, 0, 0, None, None, hinst, None
        )
        self._hicon = self._load_tray_icon()

        nid = _NOTIFYICONDATAW()
        nid.cbSize = ctypes.sizeof(_NOTIFYICONDATAW)
        nid.hWnd = self._hwnd
        nid.uID = 1
        nid.uFlags = self.NIF_MESSAGE | self.NIF_ICON | self.NIF_TIP
        nid.uCallbackMessage = self.WM_USER_TRAY
        nid.hIcon = self._hicon
        nid.szTip = "AlignCare Personal - 자세 알림 실행 중"
        self._nid = nid
        s32.Shell_NotifyIconW(self.NIM_ADD, ctypes.byref(self._nid))
        self._ready.set()

        msg = wintypes.MSG()
        while u32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            u32.TranslateMessage(ctypes.byref(msg))
            u32.DispatchMessageW(ctypes.byref(msg))

        try:
            s32.Shell_NotifyIconW(self.NIM_DELETE, ctypes.byref(self._nid))
        except Exception:
            pass

    def update_tooltip(self, text: str):
        if self._nid is None or self._hwnd is None:
            return
        try:
            self._nid.uFlags = self.NIF_TIP
            self._nid.szTip = (text or "AlignCare Personal")[:127]
            ctypes.windll.shell32.Shell_NotifyIconW(self.NIM_MODIFY, ctypes.byref(self._nid))
        except Exception:
            pass

    def stop(self):
        if self._hwnd is not None:
            try:
                ctypes.windll.user32.PostMessageW(self._hwnd, self.WM_CLOSE, 0, 0)
            except Exception:
                pass
        if self._thread.is_alive():
            self._thread.join(timeout=1.5)


def activate_existing_instance() -> bool:
    """이미 실행 중인 AlignCare Personal의 트레이 윈도우가 있으면 창 복원을 요청하고 True를 반환합니다."""
    if not sys.platform.startswith("win"):
        return False
    try:
        u32 = ctypes.windll.user32
        u32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
        u32.FindWindowW.restype = wintypes.HWND
        u32.IsWindow.argtypes = [wintypes.HWND]
        u32.IsWindow.restype = wintypes.BOOL
        u32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        u32.PostMessageW.restype = wintypes.BOOL

        hwnd = u32.FindWindowW(Win32SystemTray.TRAY_WINDOW_CLASS, None)
        if hwnd and u32.IsWindow(hwnd):
            u32.PostMessageW(hwnd, Win32SystemTray.WM_USER_SHOW_WINDOW, 0, 0)
            return True
    except Exception:
        pass
    return False
