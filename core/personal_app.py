import os
import sys
import json
import types

# MediaPipe(drawing_utils.py)가 사용하지 않는 matplotlib.pyplot을 강제 import하는 현상 우회
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))

# Windows 콘솔 UTF-8 입출력 인코딩 보장 및 PyInstaller --windowed 모드(stdout=None) 안전 처리
_devnull_out = None
_devnull_err = None
if sys.stdout is None:
    _devnull_out = open(os.devnull, "w", encoding="utf-8", errors="replace")
    sys.stdout = _devnull_out
elif hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)
    except Exception:
        pass

if sys.stderr is None:
    _devnull_err = open(os.devnull, "w", encoding="utf-8", errors="replace")
    sys.stderr = _devnull_err
elif hasattr(sys.stderr, "reconfigure"):
    try:
        sys.stderr.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)
    except Exception:
        pass


def enumerate_cameras():
    """
    Windows DirectShow(ICreateDevEnum)를 통해 연결된 카메라 목록([{index, name}, ...])을
    카메라 LED 점등 없이 즉시 조회합니다.
    """
    cameras = []
    if sys.platform.startswith("win"):
        try:
            import ctypes

            class GUID(ctypes.Structure):
                _fields_ = [
                    ("Data1", ctypes.c_uint32),
                    ("Data2", ctypes.c_uint16),
                    ("Data3", ctypes.c_uint16),
                    ("Data4", ctypes.c_ubyte * 8),
                ]

            class VARIANT_U(ctypes.Union):
                _fields_ = [
                    ("bstrVal", ctypes.c_void_p),
                    ("llVal", ctypes.c_int64),
                    ("pad", ctypes.c_ubyte * 16),
                ]

            class VARIANT(ctypes.Structure):
                _fields_ = [
                    ("vt", ctypes.c_uint16),
                    ("r1", ctypes.c_uint16),
                    ("r2", ctypes.c_uint16),
                    ("r3", ctypes.c_uint16),
                    ("u", VARIANT_U),
                ]

            CLSID_SystemDeviceEnum = GUID(
                0x62BE5D10, 0x60EB, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86),
            )
            IID_ICreateDevEnum = GUID(
                0x29840822, 0x5B84, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86),
            )
            CLSID_VideoInputDeviceCategory = GUID(
                0x860BB310, 0x5D01, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86),
            )
            IID_IPropertyBag = GUID(
                0x55272A00, 0x42CB, 0x11CE,
                (ctypes.c_ubyte * 8)(0x81, 0x35, 0x00, 0xAA, 0x00, 0x4B, 0xB8, 0x51),
            )

            ole32 = ctypes.windll.ole32
            oleaut32 = ctypes.windll.oleaut32
            hr_init = ole32.CoInitializeEx(None, 0)
            need_uninit = hr_init in (0, 1)

            try:
                pDevEnum = ctypes.c_void_p()
                hr = ole32.CoCreateInstance(
                    ctypes.byref(CLSID_SystemDeviceEnum),
                    None,
                    1,
                    ctypes.byref(IID_ICreateDevEnum),
                    ctypes.byref(pDevEnum),
                )
                if hr == 0 and pDevEnum:
                    vtbl = ctypes.cast(ctypes.cast(pDevEnum, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
                    CreateClassEnumerator = ctypes.WINFUNCTYPE(
                        ctypes.c_int32, ctypes.c_void_p, ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p), ctypes.c_uint32
                    )(vtbl[3])
                    ReleaseDev = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(vtbl[2])

                    try:
                        pEnum = ctypes.c_void_p()
                        if CreateClassEnumerator(pDevEnum, ctypes.byref(CLSID_VideoInputDeviceCategory), ctypes.byref(pEnum), 0) == 0 and pEnum:
                            evtbl = ctypes.cast(ctypes.cast(pEnum, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
                            Next = ctypes.WINFUNCTYPE(
                                ctypes.c_int32, ctypes.c_void_p, ctypes.c_uint32, ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ctypes.c_uint32)
                            )(evtbl[3])
                            ReleaseEnum = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(evtbl[2])

                            try:
                                pMoniker = ctypes.c_void_p()
                                fetched = ctypes.c_uint32()
                                idx = 0
                                while Next(pEnum, 1, ctypes.byref(pMoniker), ctypes.byref(fetched)) == 0 and pMoniker:
                                    mvtbl = ctypes.cast(ctypes.cast(pMoniker, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
                                    BindToStorage = ctypes.WINFUNCTYPE(
                                        ctypes.c_int32, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p)
                                    )(mvtbl[9])
                                    ReleaseM = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(mvtbl[2])

                                    try:
                                        cam_name = f"카메라 {idx}"
                                        pBag = ctypes.c_void_p()
                                        if BindToStorage(pMoniker, None, None, ctypes.byref(IID_IPropertyBag), ctypes.byref(pBag)) == 0 and pBag:
                                            bvtbl = ctypes.cast(ctypes.cast(pBag, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
                                            Read = ctypes.WINFUNCTYPE(
                                                ctypes.c_int32, ctypes.c_void_p, ctypes.c_wchar_p, ctypes.POINTER(VARIANT), ctypes.c_void_p
                                            )(bvtbl[3])
                                            ReleaseB = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(bvtbl[2])
                                            try:
                                                var = VARIANT()
                                                var.vt = 8
                                                if Read(pBag, "FriendlyName", ctypes.byref(var), None) == 0 and var.u.bstrVal:
                                                    cam_name = ctypes.wstring_at(var.u.bstrVal).strip() or cam_name
                                                    oleaut32.SysFreeString(ctypes.c_void_p(var.u.bstrVal))
                                            finally:
                                                ReleaseB(pBag)
                                        cameras.append({"index": idx, "name": cam_name})
                                        idx += 1
                                    finally:
                                        ReleaseM(pMoniker)
                                        pMoniker = ctypes.c_void_p()
                            finally:
                                ReleaseEnum(pEnum)
                    finally:
                        ReleaseDev(pDevEnum)
            finally:
                if need_uninit:
                    ole32.CoUninitialize()
        except Exception:
            pass
    return cameras


if "--list-cameras" in sys.argv or "--list-cameras-out" in sys.argv:
    cam_result = {"cameras": enumerate_cameras()}
    if "--list-cameras-out" in sys.argv:
        try:
            out_idx = sys.argv.index("--list-cameras-out") + 1
            if out_idx < len(sys.argv):
                with open(sys.argv[out_idx], "w", encoding="utf-8") as f_out:
                    json.dump(cam_result, f_out, ensure_ascii=False)
        except Exception:
            pass
    try:
        if sys.stdout is not None:
            print(json.dumps(cam_result, ensure_ascii=False))
    except Exception:
        pass
    sys.exit(0)


if "--self-test" not in sys.argv:
    from src.tray_toast import activate_existing_instance
    if activate_existing_instance():
        sys.exit(0)


os.environ["TF_CPP_MIN_LOG_LEVEL"] = "3"
os.environ["GLOG_minloglevel"] = "3"
os.environ["ABSL_LOG_LEVEL"] = "error"

import warnings
warnings.filterwarnings("ignore")

import ctypes
import gc
import queue
import threading
import time
import cv2
cv2.setNumThreads(1)
import numpy as np
import tkinter as tk
from tkinter import ttk

from src.face_posture import FacePostureTracker, PersonalPostureAnalyzer
from src.tray_toast import (
    DesktopToastManager,
    Win32SystemTray,
    activate_existing_instance,
    resolve_icon_path,
)


def _set_below_normal_priority():
    try:
        if sys.platform.startswith("win"):
            from ctypes import wintypes
            k32 = ctypes.windll.kernel32
            k32.GetCurrentProcess.restype = wintypes.HANDLE
            k32.SetPriorityClass.argtypes = [wintypes.HANDLE, wintypes.DWORD]
            k32.SetPriorityClass.restype = wintypes.BOOL
            k32.SetPriorityClass(k32.GetCurrentProcess(), 0x00004000)  # BELOW_NORMAL_PRIORITY_CLASS
    except Exception:
        pass


def _trim_working_set():
    try:
        gc.collect()
        if sys.platform.startswith("win"):
            k32 = ctypes.windll.kernel32
            k32.GetCurrentProcess.restype = ctypes.c_void_p
            k32.K32EmptyWorkingSet.argtypes = [ctypes.c_void_p]
            k32.K32EmptyWorkingSet.restype = ctypes.c_int
            k32.K32EmptyWorkingSet(k32.GetCurrentProcess())
    except Exception:
        pass


def run_self_test() -> int:
    tracker = FacePostureTracker()
    blank_res = tracker.process(np.zeros((360, 640, 3), dtype=np.uint8))
    tracker.close()

    analyzer = PersonalPostureAnalyzer(sensitivity="medium", buffer_duration=2.0)

    def make_ld(face_w, face_h, nose_y, pitch_ratio=0.50, yaw_ratio=0.0, face_pitch_deg=0.0):
        face_scale = 0.65 * face_w + 0.35 * face_h
        return {
            "is_tracking_ok": True,
            "is_out_of_bounds": False,
            "metrics_raw": {
                "face_width": float(face_w),
                "face_height": float(face_h),
                "face_scale": float(face_scale),
                "nose_x": 320.0,
                "nose_y": float(nose_y),
                "face_center_x": 320.0,
                "yaw_ratio": float(yaw_ratio),
                "pitch_ratio": float(pitch_ratio),
                "face_pitch_deg": float(face_pitch_deg),
            },
        }

    t0 = 1000.0
    analyzer.request_calibration(curr_time=t0)
    analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + 0.2)
    analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + 1.6)
    for dt in (1.7, 2.1, 2.5, 2.9, 3.3, 3.7, 4.1, 4.7):
        calib_snap = analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + dt)

    calib_ok = analyzer.calib_state == "DONE"

    # Normal posture
    norm_snap = analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + 5.2)
    norm_ok = norm_snap["overall_state"] == "NORMAL"

    # Turtle neck: head forward & drops +28px
    analyzer.evaluate(make_ld(127.0, 148.0, 208.0, 0.56), curr_time=t0 + 6.0)
    tn_snap = analyzer.evaluate(make_ld(127.0, 148.0, 208.0, 0.56), curr_time=t0 + 8.5)
    turtle_ok = "TURTLE_NECK" in tn_snap["confirmed_issues"]

    # Back to normal
    analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + 9.0)

    # Trunk flexion: leaning close (+20% face_scale)
    analyzer.evaluate(make_ld(144.0, 168.0, 182.0), curr_time=t0 + 10.0)
    tf_snap = analyzer.evaluate(make_ld(144.0, 168.0, 182.0), curr_time=t0 + 12.5)
    trunk_ok = "TRUNK_FLEXION" in tf_snap["confirmed_issues"]

    # Back to normal
    analyzer.evaluate(make_ld(120.0, 140.0, 180.0), curr_time=t0 + 13.0)

    # Reclining back (face shrinks 0.86x, nose drops +25px) -> must NOT falsely trigger turtle neck
    analyzer.evaluate(make_ld(103.0, 120.0, 205.0, 0.54), curr_time=t0 + 14.0)
    rec_snap = analyzer.evaluate(make_ld(103.0, 120.0, 205.0, 0.54), curr_time=t0 + 16.5)
    recline_ok = rec_snap["overall_state"] == "NORMAL"

    # Low-angle (upward-looking) camera auto-detection & compensation test
    la_analyzer = PersonalPostureAnalyzer(sensitivity="medium", buffer_duration=2.0)
    lt0 = 2000.0
    la_analyzer.request_calibration(curr_time=lt0)
    la_analyzer.evaluate(make_ld(120.0, 140.0, 170.0, pitch_ratio=0.42, face_pitch_deg=24.0), curr_time=lt0 + 0.2)
    la_analyzer.evaluate(make_ld(120.0, 140.0, 170.0, pitch_ratio=0.42, face_pitch_deg=24.0), curr_time=lt0 + 1.6)
    for dt in (1.7, 2.1, 2.5, 2.9, 3.3, 3.7, 4.1, 4.7):
        la_analyzer.evaluate(make_ld(120.0, 140.0, 170.0, pitch_ratio=0.42, face_pitch_deg=24.0), curr_time=lt0 + dt)

    la_factor_ok = la_analyzer.calib_state == "DONE" and la_analyzer.low_angle_factor >= 0.7

    # Low-angle modest turtle neck (only +6px nose drop due to perspective cancellation, +7% scale, pitch drops 24->15 deg)
    la_analyzer.evaluate(make_ld(128.4, 149.8, 176.0, pitch_ratio=0.48, face_pitch_deg=15.0), curr_time=lt0 + 5.5)
    la_tn_snap = la_analyzer.evaluate(make_ld(128.4, 149.8, 176.0, pitch_ratio=0.48, face_pitch_deg=15.0), curr_time=lt0 + 8.0)
    la_turtle_ok = "TURTLE_NECK" in la_tn_snap["confirmed_issues"]

    la_analyzer.evaluate(make_ld(120.0, 140.0, 170.0, pitch_ratio=0.42, face_pitch_deg=24.0), curr_time=lt0 + 8.5)

    # Low-angle modest forward lean (+11% scale, pitch drops 24->17 deg)
    la_analyzer.evaluate(make_ld(133.2, 155.4, 172.0, pitch_ratio=0.46, face_pitch_deg=17.0), curr_time=lt0 + 9.5)
    la_tf_snap = la_analyzer.evaluate(make_ld(133.2, 155.4, 172.0, pitch_ratio=0.46, face_pitch_deg=17.0), curr_time=lt0 + 12.0)
    la_trunk_ok = "TRUNK_FLEXION" in la_tf_snap["confirmed_issues"]

    la_analyzer.evaluate(make_ld(120.0, 140.0, 170.0, pitch_ratio=0.42, face_pitch_deg=24.0), curr_time=lt0 + 12.5)

    # Low-angle reclining back (face shrinks 0.86x, nose drops +20px) -> must NOT falsely trigger
    la_analyzer.evaluate(make_ld(103.0, 120.0, 190.0, pitch_ratio=0.46, face_pitch_deg=20.0), curr_time=lt0 + 13.5)
    la_rec_snap = la_analyzer.evaluate(make_ld(103.0, 120.0, 190.0, pitch_ratio=0.46, face_pitch_deg=20.0), curr_time=lt0 + 16.0)
    la_recline_ok = la_rec_snap["overall_state"] == "NORMAL"

    all_ok = bool(
        blank_res.get("is_tracking_ok") is False
        and calib_ok
        and norm_ok
        and turtle_ok
        and trunk_ok
        and recline_ok
        and la_factor_ok
        and la_turtle_ok
        and la_trunk_ok
        and la_recline_ok
    )
    out = {
        "ok": all_ok,
        "mode": "personal-facemesh",
        "checks": {
            "blankFrameRejected": blank_res.get("is_tracking_ok") is False,
            "calibrationDone": calib_ok,
            "normalOk": norm_ok,
            "turtleNeckDetected": turtle_ok,
            "trunkFlexionDetected": trunk_ok,
            "reclineGuarded": recline_ok,
            "turtleNeckPct": tn_snap.get("neck_diff"),
            "trunkFlexionPct": tf_snap.get("trunk_diff"),
            "lowAngleFactorOk": la_factor_ok,
            "lowAngleFactor": la_tn_snap.get("low_angle_factor"),
            "lowAngleTurtleNeckDetected": la_turtle_ok,
            "lowAngleTrunkFlexionDetected": la_trunk_ok,
            "lowAngleReclineGuarded": la_recline_ok,
            "lowAngleTurtleNeckPct": la_tn_snap.get("neck_diff"),
            "lowAngleTrunkFlexionPct": la_tf_snap.get("trunk_diff"),
        },
    }
    try:
        if sys.stdout is not None:
            print(json.dumps(out, ensure_ascii=False))
    except Exception:
        pass
    return 0 if all_ok else 1


if "--self-test" in sys.argv:
    sys.exit(run_self_test())


def open_personal_camera(cam_index: int, width: int = 640, height: int = 360, fps: int = 15):
    mjpg = cv2.VideoWriter_fourcc(*"MJPG")
    if sys.platform.startswith("win"):
        candidates = [
            ("DSHOW", cv2.CAP_DSHOW, True),
            ("MSMF", cv2.CAP_MSMF, False),
            ("AUTO", cv2.CAP_ANY, False),
        ]
    else:
        candidates = [("AUTO", cv2.CAP_ANY, False)]

    for _, flag, set_fourcc_after in candidates:
        cap = cv2.VideoCapture(cam_index) if flag == cv2.CAP_ANY else cv2.VideoCapture(cam_index, flag)
        if cap is None or not cap.isOpened():
            if cap is not None:
                cap.release()
            continue
        if not set_fourcc_after:
            cap.set(cv2.CAP_PROP_FOURCC, mjpg)
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, int(width))
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, int(height))
        cap.set(cv2.CAP_PROP_FPS, int(fps))
        if set_fourcc_after:
            cap.set(cv2.CAP_PROP_FOURCC, mjpg)
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)

        if int(cap.get(cv2.CAP_PROP_FRAME_WIDTH) or 0) > 0:
            return cap
        cap.release()
    return None


class PersonalPostureApp:
    CAM_W = 640
    CAM_H = 360
    PREVIEW_FPS = 10.0
    UNFOCUSED_PREVIEW_FPS = 3.0
    BG_FPS = 6.0
    ALERT_COOLDOWN_SEC = 20.0
    ALERT_RECOVERY_SEC = 1.5

    STATE_LABELS = {
        "IDLE": ("영점 미설정", "#475569"),
        "READY": ("준비 중", "#0284c7"),
        "CALIBRATING": ("영점 측정 중", "#0284c7"),
        "NORMAL": ("정상 자세", "#16a34a"),
        "WARNING": ("자세 주의", "#d97706"),
        "BAD": ("불량 감지", "#e11d48"),
        "SIDE": ("측면 시선", "#475569"),
        "UNDETECTED": ("미인식 / 자리비움", "#475569"),
        "PAUSED": ("일시정지", "#475569"),
    }

    def __init__(self):
        self.root = tk.Tk()
        self.root.title("AlignCare Personal")
        self.root.configure(bg="#0f1117")
        self.root.resizable(False, False)

        ico = resolve_icon_path()
        if ico:
            try:
                self.root.iconbitmap(ico)
            except Exception:
                pass

        self.cameras = enumerate_cameras() or [{"index": 0, "name": "기본 카메라 (0)"}]
        self.camera_index = self.cameras[0]["index"]
        self.paused = False
        self.window_visible = True
        self.window_focused = True
        self.window_minimized = False
        self.show_landmarks = True
        self.sound_enabled = False
        self.sensitivity = "medium"
        self.buffer_sec = 3.0
        self._first_hide_notified = False
        self._stop_event = threading.Event()

        self.cmd_queue = queue.Queue()
        self.state_lock = threading.Lock()
        self._latest_ppm = None
        self._pending_flip = None
        self._pending_reset_orientation = False
        self._latest_snapshot = {
            "overall_state": "IDLE",
            "confirmed_issues": [],
            "warning_issues": [],
            "neck_diff": None,
            "trunk_diff": None,
            "calib_remaining": 0.0,
            "calib_motion_std": 0.0,
            "calib_fail_reason": None,
            "low_angle_factor": 0.0,
            "is_upside_down": False,
        }
        self._last_alert_time = 0.0
        self._normal_since = None
        self._last_calib_fail_shown = None
        self._prev_overall_state = "IDLE"
        self._photo_ref = None
        self._photo_attached = False
        self._last_badge_key = None
        self._last_metric_txt = None
        self._last_preview_paused = None
        self._close_dialog = None

        self.tracker = FacePostureTracker()
        self.analyzer = PersonalPostureAnalyzer(sensitivity=self.sensitivity, buffer_duration=self.buffer_sec)
        self.toast_mgr = DesktopToastManager(self.root)
        self.tray = Win32SystemTray(self.cmd_queue, self._get_tray_state)

        self._build_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close_requested)
        self.root.bind("<FocusIn>", self._on_root_focus_in)
        self.root.bind("<FocusOut>", self._on_root_focus_out)
        self.root.bind("<Map>", self._on_root_map_unmap)
        self.root.bind("<Unmap>", self._on_root_map_unmap)

        self._worker = threading.Thread(target=self._vision_loop, name="aligncare-vision", daemon=True)
        self._worker.start()

        self.root.after(100, self._poll_loop)

    def _get_tray_state(self):
        with self.state_lock:
            return {
                "window_visible": self.window_visible,
                "paused": self.paused,
                "sensitivity": self.sensitivity,
                "sound_enabled": self.sound_enabled,
            }

    def _build_ui(self):
        bg = "#0f1117"
        card = "#161a23"
        border = "#272d3b"

        outer = tk.Frame(self.root, bg=bg, padx=14, pady=12)
        outer.pack(fill="both", expand=True)

        # 16:9 640x360 zero-crop preview
        cam_frame = tk.Frame(outer, bg="#000000", highlightbackground=border, highlightthickness=1)
        cam_frame.pack()
        self.preview_label = tk.Label(
            cam_frame,
            width=self.CAM_W,
            height=self.CAM_H,
            bg="#0b0d13",
            fg="#64748b",
            text="카메라 연결 중...",
            font=("Malgun Gothic", 11),
            compound="center",
        )
        # Keep exact 640x360 pixel box regardless of text vs image
        cam_frame.pack_propagate(False)
        cam_frame.configure(width=self.CAM_W + 2, height=self.CAM_H + 2)
        self.preview_label.pack(fill="both", expand=True)
        self._photo_ref = tk.PhotoImage(width=self.CAM_W, height=self.CAM_H)

        # Status strip
        status_row = tk.Frame(outer, bg=card, highlightbackground=border, highlightthickness=1, padx=12, pady=8)
        status_row.pack(fill="x", pady=(10, 8))

        self.status_badge = tk.Label(
            status_row,
            text="영점 미설정",
            bg="#475569",
            fg="#ffffff",
            font=("Malgun Gothic", 10, "bold"),
            padx=10,
            pady=3,
        )
        self.status_badge.pack(side="left")

        self.metric_label = tk.Label(
            status_row,
            text="거북목: --.-%   |   허리굽힘: --.-%",
            bg=card,
            fg="#e2e8f0",
            font=("Malgun Gothic", 10),
        )
        self.metric_label.pack(side="right")

        # Main action buttons
        btn_row = tk.Frame(outer, bg=bg)
        btn_row.pack(fill="x", pady=(0, 8))

        self.btn_calib = tk.Button(
            btn_row,
            text="영점 설정 (3초)",
            bg="#7c3aed",
            fg="#ffffff",
            activebackground="#6d28d9",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9, "bold"),
            padx=11,
            pady=6,
            cursor="hand2",
            command=lambda: self.cmd_queue.put(("calibrate", None)),
        )
        self.btn_calib.pack(side="left", padx=(0, 5))

        self.btn_reset_calib = tk.Button(
            btn_row,
            text="영점 초기화",
            bg="#1e2430",
            fg="#e2e8f0",
            activebackground="#2d3546",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9),
            padx=9,
            pady=6,
            cursor="hand2",
            command=lambda: self.cmd_queue.put(("reset_calibration", None)),
        )
        self.btn_reset_calib.pack(side="left", padx=(0, 5))

        self.btn_pause = tk.Button(
            btn_row,
            text="일시정지",
            bg="#1e2430",
            fg="#e2e8f0",
            activebackground="#2d3546",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9),
            padx=9,
            pady=6,
            cursor="hand2",
            command=lambda: self.cmd_queue.put(("toggle_pause", None)),
        )
        self.btn_pause.pack(side="left", padx=(0, 5))

        btn_hide = tk.Button(
            btn_row,
            text="트레이 숨김",
            bg="#1e2430",
            fg="#cbd5e1",
            activebackground="#2d3546",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9),
            padx=9,
            pady=6,
            cursor="hand2",
            command=self.hide_to_tray,
        )
        btn_hide.pack(side="left")

        self.var_landmarks = tk.BooleanVar(value=self.show_landmarks)
        chk_lm = tk.Checkbutton(
            btn_row,
            text="랜드마크",
            variable=self.var_landmarks,
            bg=bg,
            fg="#cbd5e1",
            selectcolor=card,
            activebackground=bg,
            activeforeground="#ffffff",
            font=("Malgun Gothic", 9),
            command=self._on_toggle_landmarks,
        )
        chk_lm.pack(side="right", padx=(4, 0))

        self.var_sound = tk.BooleanVar(value=self.sound_enabled)
        chk_snd = tk.Checkbutton(
            btn_row,
            text="알림음",
            variable=self.var_sound,
            bg=bg,
            fg="#cbd5e1",
            selectcolor=card,
            activebackground=bg,
            activeforeground="#ffffff",
            font=("Malgun Gothic", 9),
            command=self._on_toggle_sound,
        )
        chk_snd.pack(side="right", padx=(4, 0))

        self.var_upside_down = tk.BooleanVar(value=False)
        chk_flip = tk.Checkbutton(
            btn_row,
            text="상하 반전",
            variable=self.var_upside_down,
            bg=bg,
            fg="#cbd5e1",
            selectcolor=card,
            activebackground=bg,
            activeforeground="#ffffff",
            font=("Malgun Gothic", 9),
            command=self._on_toggle_upside_down,
        )
        chk_flip.pack(side="right")

        # Settings strip: sensitivity, buffer, camera selector
        cfg_row = tk.Frame(outer, bg=card, highlightbackground=border, highlightthickness=1, padx=10, pady=7)
        cfg_row.pack(fill="x")

        tk.Label(cfg_row, text="민감도", bg=card, fg="#94a3b8", font=("Malgun Gothic", 9)).pack(side="left", padx=(0, 4))
        self.sens_buttons = {}
        for key, label in (("high", "높음"), ("medium", "보통"), ("low", "낮음")):
            b = tk.Button(
                cfg_row,
                text=label,
                relief="flat",
                font=("Malgun Gothic", 9),
                padx=8,
                pady=2,
                cursor="hand2",
                command=lambda k=key: self.cmd_queue.put(("sensitivity", k)),
            )
            b.pack(side="left", padx=2)
            self.sens_buttons[key] = b

        tk.Label(cfg_row, text="  지연", bg=card, fg="#94a3b8", font=("Malgun Gothic", 9)).pack(side="left", padx=(8, 4))
        self.buf_buttons = {}
        for sec in (2.0, 3.0, 5.0):
            b = tk.Button(
                cfg_row,
                text=f"{int(sec)}초",
                relief="flat",
                font=("Malgun Gothic", 9),
                padx=7,
                pady=2,
                cursor="hand2",
                command=lambda s=sec: self.cmd_queue.put(("buffer", s)),
            )
            b.pack(side="left", padx=2)
            self.buf_buttons[sec] = b

        style = ttk.Style()
        try:
            style.theme_use("clam")
            style.configure(
                "Dark.TCombobox",
                fieldbackground="#0f1117",
                background="#1e2430",
                foreground="#f8fafc",
                selectbackground="#0f1117",
                selectforeground="#f8fafc",
                bordercolor=border,
                arrowcolor="#e2e8f0",
            )
            style.map(
                "Dark.TCombobox",
                fieldbackground=[("readonly", "#0f1117"), ("active", "#161a23"), ("disabled", "#0f1117")],
                background=[("readonly", "#1e2430"), ("active", "#2d3546")],
                foreground=[("readonly", "#f8fafc"), ("active", "#ffffff"), ("disabled", "#64748b")],
                selectbackground=[("readonly", "#0f1117")],
                selectforeground=[("readonly", "#f8fafc")],
            )
            self.root.option_add("*TCombobox*Listbox.background", "#161a23")
            self.root.option_add("*TCombobox*Listbox.foreground", "#f8fafc")
            self.root.option_add("*TCombobox*Listbox.selectBackground", "#7c3aed")
            self.root.option_add("*TCombobox*Listbox.selectForeground", "#ffffff")
        except Exception:
            pass

        cam_labels = [f"{c['index']}: {c['name']}" for c in self.cameras]
        self.var_cam = tk.StringVar(value=cam_labels[0])
        self.cam_combo = ttk.Combobox(
            cfg_row,
            textvariable=self.var_cam,
            values=cam_labels,
            state="readonly",
            width=22,
            style="Dark.TCombobox",
        )
        self.cam_combo.pack(side="right")
        self.cam_combo.bind("<<ComboboxSelected>>", self._on_camera_selected)

        self._refresh_option_styles()

    def _refresh_option_styles(self):
        for k, b in self.sens_buttons.items():
            active = (k == self.sensitivity)
            b.configure(
                bg="#7c3aed" if active else "#1e2430",
                fg="#ffffff" if active else "#94a3b8",
            )
        for s, b in self.buf_buttons.items():
            active = (abs(s - self.buffer_sec) < 0.1)
            b.configure(
                bg="#7c3aed" if active else "#1e2430",
                fg="#ffffff" if active else "#94a3b8",
            )
        self.btn_pause.configure(
            text="모니터링 재개" if self.paused else "일시정지",
            bg="#0284c7" if self.paused else "#1e2430",
            fg="#ffffff" if self.paused else "#e2e8f0",
        )
        self.var_sound.set(self.sound_enabled)

    def _on_toggle_landmarks(self):
        with self.state_lock:
            self.show_landmarks = bool(self.var_landmarks.get())

    def _on_toggle_sound(self):
        with self.state_lock:
            self.sound_enabled = bool(self.var_sound.get())

    def _on_toggle_upside_down(self):
        self.cmd_queue.put(("set_upside_down", bool(self.var_upside_down.get())))

    def _on_camera_selected(self, _evt=None):
        sel = self.var_cam.get()
        try:
            self.cam_combo.selection_clear()
            self.root.focus_set()
        except Exception:
            pass
        try:
            idx = int(sel.split(":", 1)[0].strip())
        except Exception:
            return
        self.cmd_queue.put(("switch_camera", idx))

    def _on_root_focus_in(self, evt=None):
        if evt is not None and evt.widget is not self.root:
            return
        with self.state_lock:
            self.window_focused = True
            self.window_minimized = False

    def _on_root_focus_out(self, evt=None):
        if evt is not None and evt.widget is not self.root:
            return
        with self.state_lock:
            self.window_focused = False

    def _on_root_map_unmap(self, evt=None):
        if evt is not None and evt.widget is not self.root:
            return
        try:
            is_min = self.root.state() != "normal"
        except Exception:
            is_min = False
        with self.state_lock:
            self.window_minimized = is_min
            if is_min:
                self._latest_ppm = None

    def show_window(self):
        with self.state_lock:
            self.window_visible = True
            self.window_minimized = False
            self.window_focused = True
        self.root.deiconify()
        self.root.lift()
        try:
            self.root.attributes("-topmost", True)
            self.root.attributes("-topmost", False)
            self.root.focus_force()
        except Exception:
            pass

    def hide_to_tray(self):
        with self.state_lock:
            self.window_visible = False
            self.window_focused = False
            self._latest_ppm = None
        self._photo_attached = False
        self._last_preview_paused = None
        if self._photo_ref is not None:
            try:
                self._photo_ref.blank()
            except Exception:
                pass
        try:
            self.preview_label.configure(image="", text="")
        except Exception:
            pass
        self.root.withdraw()
        self.root.after(150, _trim_working_set)
        if not self._first_hide_notified:
            self._first_hide_notified = True
            self.toast_mgr.show(
                "백그라운드 실행 중",
                "우측 하단 트레이 아이콘에서 창을 다시 열거나 종료할 수 있습니다.",
                is_warning=False,
                duration_ms=3200,
                play_sound=False,
            )

    @staticmethod
    def _draw_preview_overlay(frame, ld, snap, show_landmarks: bool, mirror_x: bool = True):
        out = frame
        h, w = out.shape[:2]
        if show_landmarks and ld and ld.get("is_tracking_ok") and "points" in ld:
            pts = ld["points"]
            def _pt(key):
                px = ((w - 1) - pts[key][0]) if mirror_x else pts[key][0]
                return (int(round(px)), int(round(pts[key][1])))

            p_nose = _pt("nose")
            p_le = _pt("left_ear")
            p_re = _pt("right_ear")
            p_fh = _pt("forehead")
            p_ch = _pt("chin")

            cv2.line(out, p_le, p_re, (0, 230, 255), 2)
            cv2.line(out, p_fh, p_ch, (0, 230, 255), 2)
            for p in (p_le, p_re, p_fh, p_ch):
                cv2.circle(out, p, 3, (255, 255, 255), -1)
            cv2.circle(out, p_nose, 4, (60, 60, 245), -1)

        border_bgr = snap.get("border_bgr", (180, 180, 180))
        if border_bgr != (180, 180, 180):
            cv2.rectangle(out, (0, 0), (w - 1, h - 1), border_bgr, 6)

        st = snap.get("overall_state")
        if st in ("READY", "CALIBRATING"):
            rem = snap.get("calib_remaining", 0.0)
            txt = f"READY {rem:.1f}s" if st == "READY" else f"CALIBRATING {rem:.1f}s"
            cv2.putText(out, txt, (18, 36), cv2.FONT_HERSHEY_SIMPLEX, 0.85, (0, 240, 255), 2, cv2.LINE_AA)
        return out

    def _handle_alert_logic(self, snap, now: float):
        confirmed = snap.get("confirmed_issues") or []
        if confirmed:
            self._normal_since = None
            should_alert = (self._last_alert_time <= 0.0) or ((now - self._last_alert_time) >= self.ALERT_COOLDOWN_SEC)
            if should_alert:
                self._last_alert_time = now
                names = []
                if "TURTLE_NECK" in confirmed:
                    names.append("거북목")
                if "TRUNK_FLEXION" in confirmed:
                    names.append("허리 굽힘")
                joined = " · ".join(names)
                neck_v = snap.get("neck_diff")
                trunk_v = snap.get("trunk_diff")
                detail = []
                if "TURTLE_NECK" in confirmed and neck_v is not None:
                    detail.append(f"거북목 {neck_v:+.1f}%")
                if "TRUNK_FLEXION" in confirmed and trunk_v is not None:
                    detail.append(f"허리굽힘 {trunk_v:+.1f}%")
                msg = f"{joined} 자세가 감지되었습니다. ({', '.join(detail)})" if detail else f"{joined} 자세를 바로잡아 주세요."
                self.cmd_queue.put(("toast", ("자세 교정 알림", msg, True)))
        else:
            if self._normal_since is None:
                self._normal_since = now
            elif (now - self._normal_since) >= self.ALERT_RECOVERY_SEC:
                self._last_alert_time = 0.0

    def _vision_loop(self):
        cap = None
        opened_cam_idx = None
        last_infer = 0.0
        last_preview_emit = 0.0
        fail_count = 0

        try:
            while not self._stop_event.is_set():
                with self.state_lock:
                    paused = self.paused
                    win_vis = self.window_visible
                    win_foc = self.window_focused
                    win_min = self.window_minimized
                    target_cam = self.camera_index
                    show_lm = self.show_landmarks
                    pending_flip = self._pending_flip
                    self._pending_flip = None
                    pending_reset_orient = self._pending_reset_orientation
                    self._pending_reset_orientation = False

                if pending_reset_orient:
                    self.tracker.reset_orientation()
                if pending_flip is not None:
                    self.tracker.set_upside_down(pending_flip[0], lock=pending_flip[1])

                if paused:
                    if cap is not None:
                        cap.release()
                        cap = None
                        opened_cam_idx = None
                        self.tracker.reset_filter()
                    with self.state_lock:
                        self._latest_ppm = None
                        self._latest_snapshot = {
                            "overall_state": "PAUSED",
                            "confirmed_issues": [],
                            "warning_issues": [],
                            "neck_diff": None,
                            "trunk_diff": None,
                            "calib_remaining": 0.0,
                            "calib_motion_std": 0.0,
                            "calib_fail_reason": None,
                            "low_angle_factor": 0.0,
                            "is_upside_down": self.tracker.is_upside_down,
                        }
                    time.sleep(0.15)
                    continue

                if cap is None or opened_cam_idx != target_cam:
                    if cap is not None:
                        cap.release()
                        cap = None
                    cap = open_personal_camera(target_cam, self.CAM_W, self.CAM_H, 15)
                    opened_cam_idx = target_cam
                    self.tracker.reset_orientation()
                    last_infer = 0.0
                    last_preview_emit = 0.0
                    fail_count = 0
                    if cap is None:
                        time.sleep(0.8)
                        continue

                should_render = win_vis and (not win_min)
                with self.analyzer._lock:
                    is_idle_bg = (not should_render) and (self.analyzer.calib_state == "IDLE")

                # Grab frame without heavy MJPG decode when idling between background intervals
                ok_grab = cap.grab()
                if is_idle_bg:
                    if not ok_grab:
                        fail_count += 1
                        if fail_count >= 30:
                            cap.release()
                            cap = None
                            fail_count = 0
                    else:
                        fail_count = 0
                    time.sleep(0.08)
                    continue

                now = time.perf_counter()
                ai_fps = self.PREVIEW_FPS if (should_render and win_foc) else self.BG_FPS
                target_interval = 1.0 / ai_fps
                if (now - last_infer) < target_interval:
                    time.sleep(0.018 if (should_render and win_foc) else 0.045)
                    continue

                if not ok_grab:
                    fail_count += 1
                    if fail_count >= 30:
                        cap.release()
                        cap = None
                        fail_count = 0
                    time.sleep(0.03)
                    continue

                ok_ret, raw_frame = cap.retrieve()
                if not ok_ret or raw_frame is None:
                    fail_count += 1
                    time.sleep(0.02)
                    continue

                fail_count = 0
                last_infer = now
                ld = self.tracker.process(raw_frame)
                if ld.get("orientation_changed"):
                    with self.analyzer._lock:
                        had_calib = self.analyzer.calib_state == "DONE"
                    if had_calib:
                        self.analyzer.reset_calibration()
                    if ld.get("is_upside_down"):
                        self.cmd_queue.put(("toast", ("카메라 자동 회전", "뒤집힌 카메라를 감지해 화면을 180° 자동 보정했습니다.", False)))
                    else:
                        self.cmd_queue.put(("toast", ("카메라 방향 복귀", "정상 방향 카메라를 감지해 화면 회전을 해제했습니다.", False)))
                snap = self.analyzer.evaluate(ld, curr_time=time.time())
                snap["is_upside_down"] = bool(ld.get("is_upside_down", False))
                self._handle_alert_logic(snap, now)

                ppm_bytes = None
                if should_render:
                    emit_due = win_foc or ((now - last_preview_emit) >= (1.0 / self.UNFOCUSED_PREVIEW_FPS))
                    if emit_due:
                        last_preview_emit = now
                        flip_code = 0 if ld.get("is_upside_down") else 1
                        flipped = cv2.flip(raw_frame, flip_code)
                        vis_bgr = self._draw_preview_overlay(flipped, ld, snap, show_lm, mirror_x=True)
                        vis_rgb = cv2.cvtColor(vis_bgr, cv2.COLOR_BGR2RGB)
                        vh, vw = vis_rgb.shape[:2]
                        ppm_bytes = f"P6\n{vw} {vh}\n255\n".encode("ascii") + vis_rgb.tobytes()

                with self.state_lock:
                    self._latest_snapshot = snap
                    if ppm_bytes is not None:
                        self._latest_ppm = ppm_bytes
                    elif not should_render:
                        self._latest_ppm = None
        finally:
            if cap is not None:
                cap.release()
            self.tracker.close()

    def _process_commands(self):
        while True:
            try:
                cmd, payload = self.cmd_queue.get_nowait()
            except queue.Empty:
                break

            if cmd == "show_window":
                self.show_window()
            elif cmd == "toggle_window":
                with self.state_lock:
                    currently_vis = self.window_visible
                if currently_vis:
                    self.hide_to_tray()
                else:
                    self.show_window()
            elif cmd == "calibrate":
                with self.state_lock:
                    if self.paused:
                        self.paused = False
                self._refresh_option_styles()
                self._last_calib_fail_shown = None
                self.analyzer.request_calibration()
            elif cmd == "reset_calibration":
                self.analyzer.reset_calibration()
                self._last_alert_time = 0.0
                self._normal_since = None
                self._last_calib_fail_shown = None
                self.toast_mgr.show(
                    "영점 초기화",
                    "자세 기준값이 초기화되었습니다.",
                    is_warning=False,
                    duration_ms=2600,
                    play_sound=False,
                )
            elif cmd == "set_upside_down":
                enabled = bool(payload)
                with self.state_lock:
                    self._pending_flip = (enabled, True)
                with self.analyzer._lock:
                    had_calib = self.analyzer.calib_state == "DONE"
                if had_calib:
                    self.analyzer.reset_calibration()
                self._last_alert_time = 0.0
                self._normal_since = None
            elif cmd == "toggle_pause":
                with self.state_lock:
                    self.paused = not self.paused
                    is_p = self.paused
                self._refresh_option_styles()
                if is_p:
                    self._last_alert_time = 0.0
                    self.tray.update_tooltip("AlignCare Personal - 일시정지")
                else:
                    self.tray.update_tooltip("AlignCare Personal - 자세 알림 실행 중")
            elif cmd == "sensitivity":
                with self.state_lock:
                    self.sensitivity = str(payload)
                self.analyzer.set_sensitivity(self.sensitivity)
                self._refresh_option_styles()
            elif cmd == "buffer":
                with self.state_lock:
                    self.buffer_sec = float(payload)
                self.analyzer.set_buffer_duration(self.buffer_sec)
                self._refresh_option_styles()
            elif cmd == "toggle_sound":
                with self.state_lock:
                    self.sound_enabled = not self.sound_enabled
                self._refresh_option_styles()
            elif cmd == "switch_camera":
                with self.state_lock:
                    self.camera_index = int(payload)
                    self._pending_reset_orientation = True
                self.analyzer.reset_calibration()
            elif cmd == "toast":
                title, msg, is_warn = payload
                with self.state_lock:
                    snd = self.sound_enabled
                self.toast_mgr.show(title, msg, is_warning=is_warn, duration_ms=4500, play_sound=bool(is_warn and snd))
            elif cmd == "exit":
                self._shutdown()
                return

    def _poll_loop(self):
        delay_ms = 120
        try:
            self._process_commands()
            if self._stop_event.is_set():
                return

            with self.state_lock:
                win_vis = self.window_visible
                win_foc = self.window_focused
                win_min = self.window_minimized
                paused = self.paused
                snap = dict(self._latest_snapshot)
                ppm_bytes = self._latest_ppm
                self._latest_ppm = None

            ui_active = win_vis and (not win_min)
            if ui_active:
                delay_ms = 100 if win_foc else 180
            else:
                delay_ms = 250

            st = snap.get("overall_state", "IDLE")
            fail_reason = snap.get("calib_fail_reason")
            if fail_reason and fail_reason != self._last_calib_fail_shown:
                self._last_calib_fail_shown = fail_reason
                self.toast_mgr.show("영점 설정 실패", fail_reason, is_warning=True, duration_ms=4000, play_sound=False)
            elif self._prev_overall_state == "CALIBRATING" and st in ("DONE", "NORMAL") and not fail_reason:
                if float(snap.get("low_angle_factor", 0.0) or 0.0) >= 0.35:
                    self.toast_mgr.show(
                        "영점 설정 완료",
                        "하단(로우앵글) 카메라 각도를 감지해 자동 보정을 적용했습니다.",
                        is_warning=False,
                        duration_ms=3500,
                        play_sound=False,
                    )
                else:
                    self.toast_mgr.show(
                        "영점 설정 완료",
                        "바른 자세 기준이 저장되었습니다.",
                        is_warning=False,
                        duration_ms=2800,
                        play_sound=False,
                    )
            self._prev_overall_state = st

            if ui_active:
                is_flipped = bool(snap.get("is_upside_down", False))
                if bool(self.var_upside_down.get()) != is_flipped:
                    self.var_upside_down.set(is_flipped)

                label_txt, badge_bg = self.STATE_LABELS.get(st, ("대기", "#475569"))
                if st == "READY":
                    label_txt = f"준비 중 ({snap.get('calib_remaining', 0.0):.1f}s)"
                elif st == "CALIBRATING":
                    label_txt = f"영점 측정 ({snap.get('calib_remaining', 0.0):.1f}s)"
                badge_key = (label_txt, badge_bg)
                if badge_key != self._last_badge_key:
                    self._last_badge_key = badge_key
                    self.status_badge.configure(text=label_txt, bg=badge_bg)

                nd = snap.get("neck_diff")
                td = snap.get("trunk_diff")
                nd_s = f"{nd:+.1f}%" if nd is not None else "--.-%"
                td_s = f"{td:+.1f}%" if td is not None else "--.-%"
                metric_txt = f"거북목: {nd_s}   |   허리굽힘: {td_s}"
                if metric_txt != self._last_metric_txt:
                    self._last_metric_txt = metric_txt
                    self.metric_label.configure(text=metric_txt)

                if paused:
                    if self._last_preview_paused is not True:
                        self._last_preview_paused = True
                        self._photo_attached = False
                        self.preview_label.configure(image="", text="모니터링 일시정지됨 (카메라 OFF)")
                elif ppm_bytes is not None and self._photo_ref is not None:
                    self._last_preview_paused = False
                    self._photo_ref.configure(data=ppm_bytes)
                    if not self._photo_attached:
                        self.preview_label.configure(image=self._photo_ref, text="")
                        self._photo_attached = True
        except Exception:
            pass
        finally:
            if not self._stop_event.is_set():
                try:
                    self.root.after(delay_ms, self._poll_loop)
                except Exception:
                    pass

    def _dismiss_close_dialog(self):
        dlg = self._close_dialog
        self._close_dialog = None
        if dlg is not None:
            try:
                dlg.grab_release()
            except Exception:
                pass
            try:
                dlg.destroy()
            except Exception:
                pass

    def _on_close_requested(self):
        if self._close_dialog is not None:
            try:
                if self._close_dialog.winfo_exists():
                    self._close_dialog.lift()
                    self._close_dialog.focus_force()
                    return
            except Exception:
                self._close_dialog = None

        bg = "#0f1117"
        card = "#161a23"
        border = "#272d3b"

        dlg = tk.Toplevel(self.root)
        self._close_dialog = dlg
        dlg.title("AlignCare Personal")
        dlg.configure(bg=border)
        dlg.resizable(False, False)
        dlg.transient(self.root)

        ico = resolve_icon_path()
        if ico:
            try:
                dlg.iconbitmap(ico)
            except Exception:
                pass

        inner = tk.Frame(dlg, bg=bg, padx=18, pady=14)
        inner.pack(fill="both", expand=True, padx=1, pady=1)

        tk.Label(
            inner,
            text="창을 닫으면 어떻게 할까요?",
            bg=bg,
            fg="#f8fafc",
            font=("Malgun Gothic", 11, "bold"),
            anchor="w",
        ).pack(fill="x")

        tk.Label(
            inner,
            text="트레이로 숨기면 백그라운드에서 자세 알림을 계속 받습니다.",
            bg=bg,
            fg="#94a3b8",
            font=("Malgun Gothic", 9),
            anchor="w",
        ).pack(fill="x", pady=(4, 14))

        btn_row = tk.Frame(inner, bg=bg)
        btn_row.pack(fill="x")

        def _choose_hide():
            self._dismiss_close_dialog()
            self.hide_to_tray()

        def _choose_exit():
            self._dismiss_close_dialog()
            self._shutdown()

        def _choose_cancel(_evt=None):
            self._dismiss_close_dialog()

        tk.Button(
            btn_row,
            text="트레이로 숨기기",
            bg="#7c3aed",
            fg="#ffffff",
            activebackground="#6d28d9",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9, "bold"),
            padx=12,
            pady=6,
            cursor="hand2",
            command=_choose_hide,
        ).pack(side="left", padx=(0, 6))

        tk.Button(
            btn_row,
            text="완전 종료",
            bg="#e11d48",
            fg="#ffffff",
            activebackground="#be123c",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9, "bold"),
            padx=12,
            pady=6,
            cursor="hand2",
            command=_choose_exit,
        ).pack(side="left", padx=(0, 6))

        tk.Button(
            btn_row,
            text="취소",
            bg=card,
            fg="#cbd5e1",
            activebackground="#272d3b",
            activeforeground="#ffffff",
            relief="flat",
            font=("Malgun Gothic", 9),
            padx=12,
            pady=6,
            cursor="hand2",
            command=_choose_cancel,
        ).pack(side="right")

        dlg.protocol("WM_DELETE_WINDOW", _choose_cancel)
        dlg.bind("<Escape>", _choose_cancel)

        dlg.update_idletasks()
        self.root.update_idletasks()
        dw = dlg.winfo_reqwidth()
        dh = dlg.winfo_reqheight()
        rx = self.root.winfo_rootx()
        ry = self.root.winfo_rooty()
        rw = self.root.winfo_width()
        rh = self.root.winfo_height()
        x = rx + max(0, (rw - dw) // 2)
        y = ry + max(0, (rh - dh) // 2)
        dlg.geometry(f"+{x}+{y}")
        dlg.grab_set()
        dlg.focus_force()

    def _shutdown(self):
        self._stop_event.set()
        if getattr(self, "_worker", None) is not None and self._worker.is_alive():
            try:
                self._worker.join(timeout=1.5)
            except Exception:
                pass
        self._dismiss_close_dialog()
        try:
            self.toast_mgr.dismiss()
        except Exception:
            pass
        try:
            self.tray.stop()
        except Exception:
            pass
        try:
            self.root.quit()
            self.root.destroy()
        except Exception:
            pass

    def run(self):
        self.root.mainloop()


def acquire_single_instance_mutex():
    if not sys.platform.startswith("win"):
        return None
    if activate_existing_instance():
        return None
    try:
        from ctypes import wintypes
        k32 = ctypes.windll.kernel32
        k32.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
        k32.CreateMutexW.restype = wintypes.HANDLE
        handle = k32.CreateMutexW(None, False, "Local\\AlignCarePersonalAppMutexV2")
        if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
            if handle:
                k32.CloseHandle(wintypes.HANDLE(handle))
            time.sleep(0.15)
            if activate_existing_instance():
                return None
            return True
        return handle or True
    except Exception:
        return True


def main():
    mutex = acquire_single_instance_mutex()
    if mutex is None:
        sys.exit(0)
    _set_below_normal_priority()
    app = PersonalPostureApp()
    try:
        app.run()
    finally:
        if sys.platform.startswith("win") and isinstance(mutex, int) and not isinstance(mutex, bool) and mutex > 0:
            try:
                from ctypes import wintypes
                k32 = ctypes.windll.kernel32
                k32.CloseHandle.argtypes = [wintypes.HANDLE]
                k32.CloseHandle(wintypes.HANDLE(mutex))
            except Exception:
                pass
        os._exit(0)


if __name__ == "__main__":
    main()
