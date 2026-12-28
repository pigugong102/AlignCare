import os
import sys
import json
import types
import threading

# MediaPipe(drawing_utils.py)가 최상단에서 matplotlib.pyplot을 강제 import하는 현상 우회
# (PyInstaller 실행 시 pyi_rth_mplconfig 훅 및 불필요한 matplotlib 의존성 로드 방지)
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))

# Windows 콘솔 UTF-8 입출력 인코딩 보장 및 PyInstaller --windowed 모드(stdout=None) 안전 처리
# (주의: TextIOWrapper 재할당 시 기존 래퍼가 GC되면서 하위 buffer가 닫히는 'I/O operation on closed file' 방지)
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


def enumerate_cameras(active_cam_index: int = None):
    """
    Windows DirectShow(ICreateDevEnum)를 통해 OpenCV CAP_DSHOW 인덱스와 100% 동일한 순서로
    연결된 카메라 목록([{index, name}, ...])을 카메라 LED 점등 없이 즉시 조회합니다.
    """
    cameras = []
    if sys.platform.startswith('win'):
        try:
            import ctypes

            class GUID(ctypes.Structure):
                _fields_ = [
                    ('Data1', ctypes.c_uint32),
                    ('Data2', ctypes.c_uint16),
                    ('Data3', ctypes.c_uint16),
                    ('Data4', ctypes.c_ubyte * 8)
                ]

            class VARIANT_U(ctypes.Union):
                _fields_ = [
                    ('bstrVal', ctypes.c_void_p),
                    ('llVal', ctypes.c_int64),
                    ('pad', ctypes.c_ubyte * 16)
                ]

            class VARIANT(ctypes.Structure):
                _fields_ = [
                    ('vt', ctypes.c_uint16),
                    ('r1', ctypes.c_uint16),
                    ('r2', ctypes.c_uint16),
                    ('r3', ctypes.c_uint16),
                    ('u', VARIANT_U)
                ]

            CLSID_SystemDeviceEnum = GUID(
                0x62BE5D10, 0x60EB, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86)
            )
            IID_ICreateDevEnum = GUID(
                0x29840822, 0x5B84, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86)
            )
            CLSID_VideoInputDeviceCategory = GUID(
                0x860BB310, 0x5D01, 0x11D0,
                (ctypes.c_ubyte * 8)(0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86)
            )
            IID_IPropertyBag = GUID(
                0x55272A00, 0x42CB, 0x11CE,
                (ctypes.c_ubyte * 8)(0x81, 0x35, 0x00, 0xAA, 0x00, 0x4B, 0xB8, 0x51)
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
                    ctypes.byref(pDevEnum)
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
                                                var.vt = 8  # VT_BSTR
                                                if Read(pBag, 'FriendlyName', ctypes.byref(var), None) == 0 and var.u.bstrVal:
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

    if not cameras:
        try:
            import cv2 as _cv2
            for idx in range(4):
                if active_cam_index is not None and idx == active_cam_index:
                    cameras.append({"index": idx, "name": f"카메라 {idx}"})
                    continue
                cap = _cv2.VideoCapture(idx, _cv2.CAP_DSHOW) if sys.platform.startswith('win') else _cv2.VideoCapture(idx)
                try:
                    if cap is None or not cap.isOpened():
                        if cap is not None:
                            cap.release()
                        cap = _cv2.VideoCapture(idx)
                    if cap is not None and cap.isOpened():
                        cameras.append({"index": idx, "name": f"카메라 {idx}"})
                finally:
                    if cap is not None:
                        cap.release()
        except Exception:
            pass

    return cameras


# MediaPipe/OpenCV 무거운 모듈 로드 전 초고속 카메라 목록 조회 CLI 처리 (--windowed exe 호환 포함)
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


# TensorFlow Lite 및 MediaPipe / absl C++ 불필요 콘솔 경고 음소거
os.environ['TF_CPP_MIN_LOG_LEVEL'] = '3'
os.environ['GLOG_minloglevel'] = '3'
os.environ['ABSL_LOG_LEVEL'] = 'error'

import warnings
warnings.filterwarnings('ignore')

import argparse
import time
import cv2
from src.config import CAM_WIDTH, CAM_HEIGHT, CAM_FPS, CAM_FOURCC
from src.tracker import HybridTracker
from src.analyzer import PostureAnalyzer
from src.renderer import DualViewRenderer
from src.sender import PostureLogSender
from src.streamer import VideoStreamServer


def parse_args():
    parser = argparse.ArgumentParser(description="SCV-CORE 실시간 자세 모니터링 엔진")
    parser.add_argument("--port", type=int, default=18080, help="Spring Boot 백엔드 서버 포트 (기본값: 18080)")
    parser.add_argument("--stream-port", type=int, default=28080, help="Flask MJPEG 스트리밍 서버 포트 (기본값: 28080)")
    parser.add_argument("--camera", type=int, default=0, help="초기 연결할 카메라 디바이스 인덱스 (기본값: 0)")
    parser.add_argument("--width", type=int, default=CAM_WIDTH, help=f"카메라 가로 해상도 (기본값: {CAM_WIDTH}, QHD: 2560)")
    parser.add_argument("--height", type=int, default=CAM_HEIGHT, help=f"카메라 세로 해상도 (기본값: {CAM_HEIGHT}, QHD: 1440)")
    parser.add_argument("--fps", type=int, default=CAM_FPS, help=f"목표 FPS (기본값: {CAM_FPS})")
    parser.add_argument("--user-id", type=str, default=None, help="측정 대상 사용자 식별자 (미지정 시 활성 세션 자동 연동)")
    parser.add_argument("--no-sender", action="store_true", help="백엔드 API 로그 전송 비활성화")
    parser.add_argument("--no-stream", action="store_true", help="Flask MJPEG 스트리밍 비활성화")
    parser.add_argument("--headless", action="store_true", help="OpenCV 자체 창(imshow) 비활성화 (HTML 웹 스트리밍 전용)")
    parser.add_argument("--self-test", action="store_true", help="PoseLandmarker 다중 포즈 및 트래커 초기화 자가 검증 후 종료")
    return parser.parse_args()


def _decode_fourcc_str(cap) -> str:
    try:
        fc = int(cap.get(cv2.CAP_PROP_FOURCC))
        chars = [chr((fc >> (8 * i)) & 0xFF) for i in range(4)]
        s = "".join(chars).strip("\x00 ")
        if len(s) == 4 and s.isprintable() and s.isalnum():
            return s
    except Exception:
        pass
    return CAM_FOURCC or "MJPG"


def open_camera_device(cam_index: int, width: int = CAM_WIDTH, height: int = CAM_HEIGHT, fps: int = CAM_FPS):
    req_w = max(320, int(width))
    req_h = max(240, int(height))
    req_fps = max(15, int(fps))
    fourcc_code = cv2.VideoWriter_fourcc(*(CAM_FOURCC or "MJPG"))

    if sys.platform.startswith('win'):
        # Windows에서는 DirectShow(CAP_DSHOW)가 enumerate_cameras() 인덱스와 100% 일치하고
        # Logitech Brio 100 등 UVC 웹캠에서 MSMF 30초 지연/블랙스크린 없이 즉시 열림
        candidates = [
            ("DSHOW", cv2.CAP_DSHOW, True),
            ("MSMF", cv2.CAP_MSMF, False),
            ("AUTO", cv2.CAP_ANY, False),
        ]
    else:
        candidates = [("AUTO", cv2.CAP_ANY, False)]

    for backend_name, backend_flag, set_fourcc_after in candidates:
        cap = cv2.VideoCapture(cam_index) if backend_flag == cv2.CAP_ANY else cv2.VideoCapture(cam_index, backend_flag)
        if cap is None or not cap.isOpened():
            if cap is not None:
                cap.release()
            continue

        if not set_fourcc_after:
            cap.set(cv2.CAP_PROP_FOURCC, fourcc_code)
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, req_w)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, req_h)
        cap.set(cv2.CAP_PROP_FPS, req_fps)
        if set_fourcc_after:
            cap.set(cv2.CAP_PROP_FOURCC, fourcc_code)
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)

        actual_w = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH) or 0)
        actual_h = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT) or 0)
        if req_w == 960 and req_h == 720 and actual_w < 720:
            # 960x720 미지원 웹캠에서 640x480으로 떨어지면 1280x720 HD로 상향 재시도
            cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
            cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
            if set_fourcc_after:
                cap.set(cv2.CAP_PROP_FOURCC, fourcc_code)
            actual_w = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH) or 0)
            actual_h = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT) or 0)
        actual_fps = float(cap.get(cv2.CAP_PROP_FPS) or 0.0)
        if actual_w <= 0 or actual_h <= 0:
            cap.release()
            continue

        return cap, {
            "width": actual_w,
            "height": actual_h,
            "fps": round(actual_fps, 1) if actual_fps > 0 else float(req_fps),
            "backend": backend_name,
            "fourcc": _decode_fourcc_str(cap),
        }

    return None, {
        "width": req_w,
        "height": req_h,
        "fps": float(req_fps),
        "backend": "NONE",
        "fourcc": CAM_FOURCC or "MJPG",
    }


def main():
    args = parse_args()
    if args.self_test:
        import numpy as np
        test_tracker = HybridTracker()
        test_tracker.process(np.zeros((args.height, args.width, 3), dtype=np.uint8))
        rtm_loaded = (test_tracker.rtmpose_session is not None) or (test_tracker.rtmpose_net is not None)
        res = {
            "ok": True,
            "multiPose": bool(test_tracker.use_multi_pose),
            "modelLoaded": (test_tracker.pose_landmarker is not None) or rtm_loaded,
            "modelName": test_tracker.pose_model_name,
            "rtmposeLoaded": rtm_loaded,
            "rtmposeModel": test_tracker.rtmpose_model_name,
            "rtmposeBackend": test_tracker.rtmpose_backend,
            "width": args.width,
            "height": args.height,
        }
        test_tracker.close()
        try:
            if sys.stdout is not None:
                print(json.dumps(res, ensure_ascii=False))
        except Exception:
            pass
        sys.exit(0)

    tracker = HybridTracker()
    analyzer = PostureAnalyzer()
    renderer = DualViewRenderer()
    
    # 유저 화면 모드: 단일 웹캠 뷰(CAM 뷰), 관절 포인트 On/Off 상태 및 선택된 카메라 인덱스
    view_mode = "CAM"
    cam_switch_lock = threading.Lock()
    state = {
        "show_landmarks": True,
        "camera_index": max(0, int(args.camera)),
        "pending_camera_index": None,
        "camera_opened": False,
        "camera_width": int(args.width),
        "camera_height": int(args.height),
        "camera_fps": float(args.fps),
        "camera_backend": "NONE",
        "camera_fourcc": CAM_FOURCC or "MJPG",
        "is_upside_down": False,
    }
    
    # 1. Spring Boot 백엔드(/api/posture/log) 1초 주기 로그 전송 워커
    sender = None
    if not args.no_sender:
        sender = PostureLogSender(base_url=f"http://127.0.0.1:{args.port}", interval=1.0, user_id=args.user_id)
    
    def get_engine_state():
        with cam_switch_lock:
            show_lm = state["show_landmarks"]
            cam_idx = state["camera_index"]
            cam_w = state["camera_width"]
            cam_h = state["camera_height"]
            cam_fps = state["camera_fps"]
            cam_backend = state["camera_backend"]
            cam_fourcc = state["camera_fourcc"]
            is_upside_down = bool(state.get("is_upside_down", False))
        with analyzer._lock:
            return {
                "showLandmarks": show_lm,
                "isUpsideDown": is_upside_down,
                "cameraIndex": cam_idx,
                "cameraWidth": cam_w,
                "cameraHeight": cam_h,
                "cameraFps": round(float(cam_fps), 1),
                "cameraBackend": cam_backend,
                "cameraFourcc": cam_fourcc,
                "calibState": analyzer.calib_state,
                "isCalibrated": (analyzer.calib_state == 'DONE'),
                "calibFailed": bool(analyzer.last_calib_failed),
                "calibMotionStd": round(float(analyzer.last_calib_motion_std), 1),
                "sensitivity": analyzer.config.sensitivity,
                "bufferDuration": analyzer.config.buffer_duration,
                "vibrationLevel": sender.default_vibration_level if sender else 3,
                "visionProtruded": analyzer.latest_vision_protruded,
                "visionAngle": round(analyzer.latest_vision_angle, 1),
                "crossVerifiedPosture": analyzer.latest_cross_verified_posture,
                "rawDetectedIssues": list(analyzer.latest_raw_detected),
                "detailedIssues": list(analyzer.latest_detailed_confirmed),
                "confirmedIssues": analyzer.buffer.get_confirmed_bad_issues(),
                "isUserAway": bool(analyzer.buffer.is_user_away),
                "isUndetected": bool(getattr(analyzer, "latest_is_undetected", False)),
                "isFacingSide": bool(analyzer.is_facing_side),
                "liveMetrics": dict(analyzer.latest_metrics) if analyzer.latest_metrics else None,
                "bufferStatus": dict(analyzer.latest_buffer_status) if analyzer.latest_buffer_status else None,
                "warningIssues": analyzer.buffer.get_warning_issues()
            }

    def get_cameras_snapshot():
        with cam_switch_lock:
            active_idx = state["camera_index"] if state["camera_opened"] else None
        return enumerate_cameras(active_idx)

    def handle_web_control(data: dict):
        action = data.get("action", "")
        if action == "calibrate":
            tracker.reset_person_lock()
            analyzer.request_calibration()
        elif action in ("confirm_calibration", "finish_calibration"):
            analyzer.confirm_calibration()
            with analyzer._lock:
                is_done = (analyzer.calib_state == 'DONE')
                neck_anchor = analyzer.base_neck_anchor
                sh_dist = analyzer.base_sh_dist
            if is_done:
                tracker.lock_calibrated_user(neck_anchor, sh_dist)
        elif action == "reset_calibration":
            tracker.reset_person_lock()
            analyzer.reset_calibration()
        elif action in ("set_upside_down", "toggle_upside_down"):
            if action == "toggle_upside_down":
                target_flip = not tracker.is_upside_down
            else:
                target_flip = bool(data.get("upsideDown", data.get("enabled", False)))
            lock_manual = bool(data.get("lock", True))
            tracker.set_upside_down(target_flip, lock=lock_manual)
            with cam_switch_lock:
                state["is_upside_down"] = bool(tracker.is_upside_down)
            if analyzer.calib_state in ("READY", "CALIBRATING"):
                analyzer.reset_calibration()
            print(f"[SCV-CORE] 카메라 상하 반전 설정: {'ON' if tracker.is_upside_down else 'OFF'} (manual_lock={lock_manual})")
        elif action == "toggle_landmarks":
            with cam_switch_lock:
                if "showLandmarks" in data and data["showLandmarks"] is not None:
                    state["show_landmarks"] = bool(data["showLandmarks"])
                else:
                    state["show_landmarks"] = not state["show_landmarks"]
                curr_show = state["show_landmarks"]
            print(f"[관절 포인트] {'ON (표시)' if curr_show else 'OFF (숨김)'} (웹 제어)")
        elif action == "set_config":
            if "sensitivity" in data and data["sensitivity"]:
                try:
                    analyzer.set_sensitivity(str(data["sensitivity"]).lower())
                except ValueError:
                    pass
            if "pitchThreshold" in data and data["pitchThreshold"] is not None:
                analyzer.update_external_sensor(None, data["pitchThreshold"])
            if "bufferDuration" in data and data["bufferDuration"] is not None:
                try:
                    bd = max(0.5, min(30.0, float(data["bufferDuration"])))
                    analyzer.set_buffer_duration(bd)
                except (ValueError, TypeError):
                    pass
            if "vibrationLevel" in data and data["vibrationLevel"] is not None and sender is not None:
                try:
                    vl = max(1, min(5, int(data["vibrationLevel"])))
                    sender.set_vibration_level(vl)
                except (ValueError, TypeError):
                    pass
            if "userId" in data and data["userId"] and sender is not None:
                sender.set_user_id(str(data["userId"]))
        elif action == "sensor_update":
            if "sensorPitch" in data and data.get("sensorPitch") is None:
                analyzer.clear_external_sensor()
                if "pitchThreshold" in data and data["pitchThreshold"] is not None:
                    analyzer.update_external_sensor(None, data["pitchThreshold"])
            else:
                analyzer.update_external_sensor(
                    data.get("sensorPitch"),
                    data.get("pitchThreshold")
                )
        elif action == "sensor_clear":
            analyzer.clear_external_sensor()
        elif action in ("switch_camera", "select_camera"):
            try:
                target_cam = int(data.get("cameraIndex", 0))
                if target_cam < 0 or target_cam > 15:
                    return get_engine_state()
                with cam_switch_lock:
                    if target_cam != state["camera_index"]:
                        state["pending_camera_index"] = target_cam
                    else:
                        state["pending_camera_index"] = None
                print(f"[SCV-CORE] 카메라 전환 요청 수신 -> 인덱스 #{target_cam}")
            except (ValueError, TypeError):
                pass
        return get_engine_state()

    # 2. 웹 앱(index.html) 실시간 화면 표출 및 원격 제어를 위한 Flask MJPEG 스트리밍 서버 (포트 28080)
    streamer = None
    if not args.no_stream:
        streamer = VideoStreamServer(
            port=args.stream_port,
            control_handler=handle_web_control,
            state_provider=get_engine_state,
            cameras_provider=get_cameras_snapshot
        )
        streamer.start()

    def _apply_cam_meta(meta: dict, opened: bool):
        with cam_switch_lock:
            state["camera_opened"] = opened
            if meta:
                state["camera_width"] = int(meta.get("width", args.width))
                state["camera_height"] = int(meta.get("height", args.height))
                state["camera_fps"] = float(meta.get("fps", args.fps))
                state["camera_backend"] = str(meta.get("backend", "NONE"))
                state["camera_fourcc"] = str(meta.get("fourcc", CAM_FOURCC or "MJPG"))

    cap, cam_meta = open_camera_device(state["camera_index"], args.width, args.height, args.fps)
    _apply_cam_meta(cam_meta, bool(cap is not None and cap.isOpened()))
    
    print("=" * 68)
    print(" [SCV-CORE] 실시간 자세 교정 모니터링 엔진 시작")
    print(f" - 선택 카메라  : #{state['camera_index']} ({cam_meta['width']}x{cam_meta['height']}@{cam_meta['fps']:.0f}fps, {cam_meta['backend']}/{cam_meta['fourcc']})")
    print(f" - 데이터 백엔드: http://127.0.0.1:{args.port}/api/posture/log")
    print(f" - 웹캠 스트리밍: http://127.0.0.1:{args.stream_port}/video_feed")
    print("=" * 68)
    
    consecutive_failures = 0
    max_consecutive_failures = 60  # 약 2초간 프레임 수신 실패 시 재연결
    fps_win_start = time.perf_counter()
    fps_win_frames = 0

    class LatestCameraGrabber:
        """드라이버 버퍼 지연을 없애기 위해 항상 최신 프레임 1장만 유지하는 경량 카메라 리더"""
        def __init__(self, cap_init):
            self._lock = threading.Lock()
            self._cond = threading.Condition(self._lock)
            self._cap_io_lock = threading.Lock()
            self._cap = cap_init
            self._paused = False
            self._stopped = False
            self._latest_frame = None
            self._seq = 0
            self._fail_count = 0
            self._thread = threading.Thread(target=self._run, name="scv-cam-grabber", daemon=True)
            self._thread.start()

        def _run(self):
            while True:
                with self._lock:
                    if self._stopped:
                        break
                    cap_cur = None if self._paused else self._cap
                if cap_cur is None:
                    time.sleep(0.02)
                    continue
                ret, frm = False, None
                with self._cap_io_lock:
                    with self._lock:
                        still_valid = (not self._stopped and not self._paused and cap_cur is self._cap)
                    if still_valid and cap_cur.isOpened():
                        try:
                            ret, frm = cap_cur.read()
                        except Exception:
                            ret, frm = False, None
                with self._lock:
                    if self._stopped:
                        break
                    if cap_cur is not self._cap or self._paused:
                        continue
                    if ret and frm is not None:
                        self._latest_frame = frm
                        self._seq += 1
                        self._fail_count = 0
                        self._cond.notify_all()
                    else:
                        self._fail_count += 1
                        self._cond.notify_all()
                if not ret or frm is None:
                    time.sleep(0.008)

        def release_and_pause(self):
            with self._lock:
                self._paused = True
                old_cap = self._cap
                self._cap = None
                self._latest_frame = None
                self._fail_count = 0
                self._cond.notify_all()
            with self._cap_io_lock:
                if old_cap is not None:
                    try:
                        old_cap.release()
                    except Exception:
                        pass

        def replace_cap(self, new_cap):
            with self._lock:
                self._cap = new_cap
                self._latest_frame = None
                self._fail_count = 0
                self._paused = False
                self._cond.notify_all()

        def read_latest(self, last_seq: int, timeout: float = 0.08):
            with self._lock:
                if self._seq == last_seq and not self._stopped:
                    self._cond.wait(timeout=timeout)
                return self._seq, self._latest_frame, self._fail_count, (self._cap is not None and self._cap.isOpened())

        def stop(self):
            with self._lock:
                self._stopped = True
                self._cond.notify_all()
            if self._thread.is_alive():
                self._thread.join(timeout=1.0)

    grabber = LatestCameraGrabber(cap)
    last_seq = 0
    prev_calib_state = analyzer.calib_state

    try:
        while True:
            # 런타임 카메라 전환 요청 처리
            switch_target = None
            with cam_switch_lock:
                if state["pending_camera_index"] is not None:
                    switch_target = state["pending_camera_index"]
                    state["pending_camera_index"] = None

            if switch_target is not None:
                with cam_switch_lock:
                    prev_cam = state["camera_index"]
                    state["camera_opened"] = False
                print(f"[SCV-CORE] 카메라 #{prev_cam} -> #{switch_target} 전환 중...")
                grabber.release_and_pause()
                time.sleep(0.15)
                new_cap, cam_meta = open_camera_device(switch_target, args.width, args.height, args.fps)
                with cam_switch_lock:
                    state["camera_index"] = switch_target
                _apply_cam_meta(cam_meta, bool(new_cap is not None and new_cap.isOpened()))
                print(f"[SCV-CORE] 카메라 #{switch_target} 연결 ({cam_meta['width']}x{cam_meta['height']}@{cam_meta['fps']:.0f}fps, {cam_meta['backend']}/{cam_meta['fourcc']})")
                cap = new_cap
                grabber.replace_cap(cap)
                last_seq = 0
                tracker.reset_orientation()
                with cam_switch_lock:
                    state["is_upside_down"] = False
                analyzer.reset_calibration()
                prev_calib_state = analyzer.calib_state
                consecutive_failures = 0
                fps_win_start = time.perf_counter()
                fps_win_frames = 0
                continue

            seq, raw_frame, grab_fails, cap_is_open = grabber.read_latest(last_seq, timeout=0.08)
            if not cap_is_open:
                with cam_switch_lock:
                    state["camera_opened"] = False
                    curr_cam_idx = state["camera_index"]
                print(f"[SCV-CORE] 카메라 #{curr_cam_idx}가 열려있지 않습니다. 재연결 시도 중...")
                grabber.release_and_pause()
                cap = None
                time.sleep(1.0)
                cap, cam_meta = open_camera_device(curr_cam_idx, args.width, args.height, args.fps)
                _apply_cam_meta(cam_meta, bool(cap is not None and cap.isOpened()))
                grabber.replace_cap(cap)
                last_seq = 0
                continue

            if seq == last_seq or raw_frame is None:
                consecutive_failures = grab_fails if grab_fails > 0 else (consecutive_failures + 1)
                if consecutive_failures >= max_consecutive_failures:
                    print(f"[SCV-CORE] 카메라 #{state['camera_index']} 프레임 수신 실패가 지속되었습니다 ({consecutive_failures}회). 카메라 재시작 시도 중...")
                    grabber.release_and_pause()
                    cap = None
                    time.sleep(0.5)
                    cap, cam_meta = open_camera_device(state["camera_index"], args.width, args.height, args.fps)
                    _apply_cam_meta(cam_meta, bool(cap is not None and cap.isOpened()))
                    grabber.replace_cap(cap)
                    last_seq = 0
                    consecutive_failures = 0
                continue

            last_seq = seq
            consecutive_failures = 0
            fps_win_frames += 1
            now_perf = time.perf_counter()
            if (now_perf - fps_win_start) >= 0.5:
                measured_fps = fps_win_frames / (now_perf - fps_win_start)
                fh, fw = raw_frame.shape[:2]
                with cam_switch_lock:
                    state["camera_width"] = int(fw)
                    state["camera_height"] = int(fh)
                    state["camera_fps"] = round(float(measured_fps), 1)
                fps_win_start = now_perf
                fps_win_frames = 0

            try:
                frame = cv2.flip(raw_frame, 0) if tracker.is_upside_down else cv2.flip(raw_frame, 1)

                # 프레임 동기 AI 추론 -> 평가 -> 렌더링 (관절점 지연 제로화)
                landmarks_data = tracker.process(frame)
                with cam_switch_lock:
                    state["is_upside_down"] = bool(tracker.is_upside_down)
                if isinstance(landmarks_data, dict) and landmarks_data.get("orientation_changed"):
                    if analyzer.calib_state in ("READY", "CALIBRATING"):
                        analyzer.reset_calibration()
                issues, metrics, is_facing_side, status_texts, status_color = analyzer.evaluate(landmarks_data)

                with analyzer._lock:
                    curr_calib_state = analyzer.calib_state
                    curr_neck_anchor = analyzer.base_neck_anchor
                    curr_sh_dist = analyzer.base_sh_dist
                    curr_pitch_threshold = analyzer.back_pitch_threshold
                    is_ext_active = analyzer.is_external_sensor_active()
                    active_sensor_angle = analyzer.external_sensor_pitch if is_ext_active else 0.0
                    detailed_issues_snapshot = list(analyzer.latest_detailed_confirmed)

                if curr_calib_state == 'DONE' and prev_calib_state != 'DONE':
                    tracker.lock_calibrated_user(curr_neck_anchor, curr_sh_dist)
                elif curr_calib_state != 'DONE' and prev_calib_state == 'DONE':
                    tracker.reset_person_lock()
                prev_calib_state = curr_calib_state

                if sender is not None:
                    sender.send_posture_evaluation(
                        landmarks_data,
                        issues,
                        metrics,
                        is_facing_side,
                        is_calibrated=(curr_calib_state == 'DONE'),
                        sensor_angle=active_sensor_angle,
                        detailed_issues=detailed_issues_snapshot,
                        sensor_connected=is_ext_active
                    )

                with cam_switch_lock:
                    show_lm = state["show_landmarks"]

                # 3. Renderer 렌더링 (단일 CAM 뷰 + 동기 랜드마크 오버레이)
                output_frame = renderer.render(
                    frame=frame,
                    view_mode=view_mode,
                    landmarks_data=landmarks_data,
                    status_texts=status_texts,
                    status_color=status_color,
                    show_landmarks=show_lm,
                    pitch_threshold=curr_pitch_threshold
                )

                # 4. 앱(HTML <img>) 스트리밍 프레임 갱신 (포트 28080)
                if streamer is not None:
                    streamer.update_frame(output_frame)

            except Exception as proc_err:
                print(f"[SCV-CORE] 프레임 렌더링 중 일시적 오류 발생 (계속 진행): {proc_err}")
                time.sleep(0.01)
                continue
            
            # 6. 로컬 데스크톱 창 표출 (headless 모드가 아닐 때)
            if not args.headless:
                cv2.imshow("SCV-CORE Posture Monitor", output_frame)
                key = cv2.waitKey(1) & 0xFF
                if key == ord('q'):
                    break

    except KeyboardInterrupt:
        print("\n[SCV-CORE] 사용자에 의해 종료 요청됨.")
    except Exception as main_err:
        print(f"\n[SCV-CORE] 비전 루프 오류: {main_err}")
    finally:
        grabber.stop()
        grabber.release_and_pause()
        if not args.headless:
            try:
                cv2.destroyAllWindows()
            except Exception:
                pass
        tracker.close()
        if sender is not None:
            sender.close()
        if streamer is not None:
            streamer.stop()
        print("[SCV-CORE] 프로그램 정상 종료 완료.")

if __name__ == "__main__":
    main()
