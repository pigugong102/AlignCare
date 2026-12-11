import math
import os
import shutil
import sys
import threading
import time
import types

# MediaPipe(drawing_utils.py)가 사용하지 않는 matplotlib.pyplot을 강제 import하는 현상 우회
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))


def _ensure_ascii_mediapipe_modules():
    """Windows 비-ASCII(한글 등) 경로에서 MediaPipe C++ 그래프 로더 실패를 우회합니다."""
    try:
        import mediapipe.python.solution_base as sb

        sb_file = os.path.abspath(sb.__file__)
        if sb_file.isascii():
            return
        mp_dir = os.path.dirname(os.path.dirname(sb_file))
        src_modules = os.path.join(mp_dir, "modules")
        if not os.path.isdir(src_modules):
            return

        ascii_candidates = [
            os.path.join(os.environ.get("PROGRAMDATA", "C:\\ProgramData"), "AlignCare", "mp_face_cache"),
            "C:\\Users\\Public\\AlignCare\\mp_face_cache",
            "C:\\Temp\\AlignCare\\mp_face_cache",
        ]
        for base in ascii_candidates:
            if not base.isascii():
                continue
            try:
                dst_mp = os.path.join(base, "mediapipe")
                dst_modules = os.path.join(dst_mp, "modules")
                dst_py = os.path.join(dst_mp, "python")
                os.makedirs(dst_py, exist_ok=True)
                marker_pb = os.path.join(dst_modules, "face_landmark", "face_landmark_front_cpu.binarypb")
                marker_tflite = os.path.join(dst_modules, "face_landmark", "face_landmark.tflite")
                done_flag = os.path.join(dst_modules, ".copy_complete")
                if not (os.path.isfile(marker_pb) and os.path.isfile(marker_tflite) and os.path.isfile(done_flag)):
                    shutil.copytree(src_modules, dst_modules, dirs_exist_ok=True)
                    with open(done_flag, "w", encoding="utf-8") as f:
                        f.write("ok")
                sb.__file__ = os.path.join(dst_py, "solution_base.py")
                return
            except Exception:
                continue
    except Exception:
        pass


_ensure_ascii_mediapipe_modules()

import cv2
cv2.setNumThreads(1)
import mediapipe as mp
from src.filter import LandmarkFilter


class FacePostureTracker:
    """
    개인용 초경량 FaceMesh(max_num_faces=1) 전용 자세 추적기.
    - 거북목(Turtle Neck)과 허리 굽힘(Trunk Flexion) 판정에 필요한 얼굴 5개 랜드마크만 추출.
    - ONNXRuntime/PoseLandmarker 없이 최소 CPU·RAM 점유율 유지.
    """

    FLIP_MISS_DELAY_SEC = 0.8
    FLIP_PROBE_INTERVAL_SEC = 0.8
    ORIENTATION_COOLDOWN_SEC = 4.0

    def __init__(self):
        self._lock = threading.RLock()
        self.face_mesh = mp.solutions.face_mesh.FaceMesh(
            max_num_faces=1,
            refine_landmarks=False,
            min_detection_confidence=0.45,
            min_tracking_confidence=0.45,
        )
        self.landmark_filter = LandmarkFilter(
            method="ONE_EURO",
            min_cutoff=1.8,
            beta=0.05,
            d_cutoff=1.0,
        )
        self.is_upside_down = False
        self.manual_flip_locked = False
        self._miss_since = None
        self._last_probe_time = 0.0
        self._last_flip_time = -999.0

    def reset_filter(self):
        with self._lock:
            self.landmark_filter.reset()

    def set_upside_down(self, enabled: bool, lock: bool = True):
        with self._lock:
            self.is_upside_down = bool(enabled)
            self.manual_flip_locked = bool(lock)
            self._miss_since = None
            self._last_probe_time = 0.0
            self.landmark_filter.reset()

    def reset_orientation(self):
        with self._lock:
            self.is_upside_down = False
            self.manual_flip_locked = False
            self._miss_since = None
            self._last_probe_time = 0.0
            self._last_flip_time = -999.0
            self.landmark_filter.reset()

    @staticmethod
    def _is_valid_upright_face(fl) -> bool:
        return (
            fl is not None
            and fl[10].y < fl[1].y < fl[152].y
            and (fl[152].y - fl[10].y) >= 0.10
            and abs(fl[454].x - fl[234].x) >= 0.06
        )

    def _build_tracking_output(self, fl, w: int, h: int, ts: float, orientation_changed: bool = False):
        raw_pts = {
            "nose": (fl[1].x * w, fl[1].y * h),
            "left_ear": (fl[234].x * w, fl[234].y * h),
            "right_ear": (fl[454].x * w, fl[454].y * h),
            "forehead": (fl[10].x * w, fl[10].y * h),
            "chin": (fl[152].x * w, fl[152].y * h),
        }
        pts = self.landmark_filter.filter_dict(raw_pts, timestamp=ts)
        forehead_z = fl[10].z * w
        chin_z = fl[152].z * w
        dz_fc_smooth = self.landmark_filter.filter_point("dz_fc", forehead_z - chin_z, timestamp=ts)

        nose = pts["nose"]
        left_ear = pts["left_ear"]
        right_ear = pts["right_ear"]
        forehead = pts["forehead"]
        chin = pts["chin"]

        face_width = math.hypot(right_ear[0] - left_ear[0], right_ear[1] - left_ear[1])
        face_height = math.hypot(chin[0] - forehead[0], chin[1] - forehead[1])
        face_scale = 0.65 * face_width + 0.35 * face_height
        face_center_x = 0.5 * (left_ear[0] + right_ear[0])
        yaw_ratio = abs(nose[0] - face_center_x) / max(1e-5, face_width)
        pitch_ratio = (nose[1] - forehead[1]) / max(1e-5, chin[1] - forehead[1])
        dy_fc = max(1e-5, chin[1] - forehead[1])
        face_pitch_deg = math.degrees(math.atan2(dz_fc_smooth, dy_fc))

        margin_x = 0.015 * w
        margin_y = 0.015 * h
        is_out_of_bounds = False
        for px, py in (nose, left_ear, right_ear, forehead):
            if px < margin_x or px > (w - margin_x) or py < margin_y:
                is_out_of_bounds = True
                break

        return {
            "is_tracking_ok": True,
            "is_out_of_bounds": is_out_of_bounds,
            "is_upside_down": self.is_upside_down,
            "orientation_changed": bool(orientation_changed),
            "points": {
                "nose": nose,
                "left_ear": left_ear,
                "right_ear": right_ear,
                "forehead": forehead,
                "chin": chin,
            },
            "metrics_raw": {
                "face_width": float(face_width),
                "face_height": float(face_height),
                "face_scale": float(face_scale),
                "nose_x": float(nose[0]),
                "nose_y": float(nose[1]),
                "face_center_x": float(face_center_x),
                "yaw_ratio": float(yaw_ratio),
                "pitch_ratio": float(pitch_ratio),
                "face_pitch_deg": float(face_pitch_deg),
            },
        }

    def process(self, bgr_frame, now=None):
        if bgr_frame is None:
            return {"is_tracking_ok": False, "is_upside_down": self.is_upside_down, "orientation_changed": False}

        h, w = bgr_frame.shape[:2]
        if w <= 0 or h <= 0:
            return {"is_tracking_ok": False, "is_upside_down": self.is_upside_down, "orientation_changed": False}

        if w > 320:
            infer_h = max(180, int(round(h * 320.0 / w)))
            infer_bgr = cv2.resize(bgr_frame, (320, infer_h), interpolation=cv2.INTER_NEAREST)
        else:
            infer_bgr = bgr_frame

        curr_t = time.monotonic() if now is None else float(now)
        with self._lock:
            if self.is_upside_down:
                infer_bgr = cv2.rotate(infer_bgr, cv2.ROTATE_180)
            rgb = cv2.cvtColor(infer_bgr, cv2.COLOR_BGR2RGB)
            results = self.face_mesh.process(rgb)

            fl = results.multi_face_landmarks[0].landmark if (results and results.multi_face_landmarks) else None
            if self._is_valid_upright_face(fl):
                self._miss_since = None
                return self._build_tracking_output(fl, w, h, curr_t, orientation_changed=False)

            self.landmark_filter.reset()
            if self._miss_since is None:
                self._miss_since = curr_t

            if (
                not self.manual_flip_locked
                and (curr_t - self._miss_since) >= self.FLIP_MISS_DELAY_SEC
                and (curr_t - self._last_probe_time) >= self.FLIP_PROBE_INTERVAL_SEC
                and (curr_t - self._last_flip_time) >= self.ORIENTATION_COOLDOWN_SEC
            ):
                self._last_probe_time = curr_t
                alt_rgb = cv2.rotate(rgb, cv2.ROTATE_180)
                alt_res = self.face_mesh.process(alt_rgb)
                alt_fl = (
                    alt_res.multi_face_landmarks[0].landmark
                    if (alt_res and alt_res.multi_face_landmarks)
                    else None
                )
                if self._is_valid_upright_face(alt_fl):
                    self.is_upside_down = not self.is_upside_down
                    self._last_flip_time = curr_t
                    self._miss_since = None
                    self.landmark_filter.reset()
                    return self._build_tracking_output(
                        alt_fl, w, h, curr_t, orientation_changed=True
                    )

            return {
                "is_tracking_ok": False,
                "is_upside_down": self.is_upside_down,
                "orientation_changed": False,
            }

    def close(self):
        with self._lock:
            if getattr(self, "face_mesh", None) is not None:
                try:
                    self.face_mesh.close()
                except Exception:
                    pass
                self.face_mesh = None


class PersonalPostureAnalyzer:
    """
    거북목(TURTLE_NECK) 및 허리 굽힘(TRUNK_FLEXION) 전용 개인용 자세 분석기.
    - 3초 영점 캘리브레이션 + 3단계 민감도 + 시간 누적 버퍼(기본 3초) + 자리비움/측면시선 가드.
    """

    PRESETS = {
        "high": {"turtle_neck": -12.0, "trunk_flexion": 10.0},
        "medium": {"turtle_neck": -16.0, "trunk_flexion": 15.0},
        "low": {"turtle_neck": -22.0, "trunk_flexion": 22.0},
    }

    READY_DURATION = 1.5
    CALIB_DURATION = 3.0
    CALIB_MOTION_STD_MAX = 18.0
    MIN_CALIB_SAMPLES = 5
    AWAY_RESET_TIMEOUT = 5.0
    TH_YAW_ENTER = 0.25
    TH_YAW_EXIT = 0.18

    COLOR_GRAY = (180, 180, 180)
    COLOR_GREEN = (0, 220, 120)
    COLOR_AMBER = (0, 165, 255)
    COLOR_RED = (60, 60, 245)
    COLOR_CYAN = (0, 235, 235)

    def __init__(self, sensitivity: str = "medium", buffer_duration: float = 3.0):
        self._lock = threading.RLock()
        self.sensitivity = sensitivity if sensitivity in self.PRESETS else "medium"
        self.buffer_duration = max(1.0, min(60.0, float(buffer_duration)))

        self.calib_state = "IDLE"
        self.timer_start = 0.0
        self.calib_samples = []
        self.calib_lost_since = None
        self.calib_motion_std = 0.0
        self.calib_fail_reason = None

        self.base_face_width = None
        self.base_face_height = None
        self.base_face_scale = None
        self.base_nose_y = None
        self.base_pitch_ratio = None
        self.base_neck_ref = None
        self.base_face_pitch_deg = None
        self.low_angle_factor = 0.0

        self.is_facing_side = False
        self._timers = {"turtle_neck": None, "trunk_flexion": None}
        self._elapsed = {"turtle_neck": 0.0, "trunk_flexion": 0.0}
        self._states = {"turtle_neck": "NORMAL", "trunk_flexion": "NORMAL"}
        self._was_bad_before_undetected = {"turtle_neck": False, "trunk_flexion": False}
        self._absent_since = None
        self._is_user_away = False

    def _reset_buffer_locked(self):
        for m in ("turtle_neck", "trunk_flexion"):
            self._timers[m] = None
            self._elapsed[m] = 0.0
            self._states[m] = "NORMAL"
            self._was_bad_before_undetected[m] = False
        self._absent_since = None
        self._is_user_away = False

    def set_sensitivity(self, level: str):
        lvl = str(level).strip().lower()
        if lvl not in self.PRESETS:
            return
        with self._lock:
            self.sensitivity = lvl

    def set_buffer_duration(self, seconds: float):
        with self._lock:
            self.buffer_duration = max(1.0, min(60.0, float(seconds)))

    def request_calibration(self, curr_time=None):
        now = time.time() if curr_time is None else float(curr_time)
        with self._lock:
            self.calib_state = "READY"
            self.timer_start = now
            self.calib_samples.clear()
            self.calib_lost_since = None
            self.calib_motion_std = 0.0
            self.calib_fail_reason = None
            self.is_facing_side = False
            self._reset_buffer_locked()

    def reset_calibration(self):
        with self._lock:
            self.calib_state = "IDLE"
            self.calib_samples.clear()
            self.calib_lost_since = None
            self.calib_motion_std = 0.0
            self.calib_fail_reason = None
            self.base_face_width = None
            self.base_face_height = None
            self.base_face_scale = None
            self.base_nose_y = None
            self.base_pitch_ratio = None
            self.base_neck_ref = None
            self.base_face_pitch_deg = None
            self.low_angle_factor = 0.0
            self.is_facing_side = False
            self._reset_buffer_locked()

    @staticmethod
    def _compute_motion_std(samples):
        n = len(samples)
        if n < 2:
            return 0.0
        nxs = [s["nose_x"] for s in samples]
        nys = [s["nose_y"] for s in samples]
        fws = [s["face_width"] for s in samples]
        mean_nx = sum(nxs) / n
        mean_ny = sum(nys) / n
        mean_fw = sum(fws) / n
        std_nose = math.sqrt(sum((x - mean_nx) ** 2 + (y - mean_ny) ** 2 for x, y in zip(nxs, nys)) / n)
        std_fw = math.sqrt(sum((x - mean_fw) ** 2 for x in fws) / n)
        return 0.7 * std_nose + 0.3 * std_fw

    def _finish_calibration_locked(self):
        n = len(self.calib_samples)
        motion_std = self._compute_motion_std(self.calib_samples) if n >= 2 else 999.0
        self.calib_motion_std = motion_std

        if n >= self.MIN_CALIB_SAMPLES and motion_std <= self.CALIB_MOTION_STD_MAX:
            self.base_face_width = sum(s["face_width"] for s in self.calib_samples) / n
            self.base_face_height = sum(s["face_height"] for s in self.calib_samples) / n
            self.base_face_scale = sum(s["face_scale"] for s in self.calib_samples) / n
            self.base_nose_y = sum(s["nose_y"] for s in self.calib_samples) / n
            self.base_pitch_ratio = sum(s["pitch_ratio"] for s in self.calib_samples) / n
            self.base_neck_ref = max(40.0, self.base_face_height)
            self.base_face_pitch_deg = sum(s["face_pitch_deg"] for s in self.calib_samples) / n
            up_from_3d = max(0.0, min(1.0, (self.base_face_pitch_deg - 8.0) / 20.0))
            up_from_2d = max(0.0, min(1.0, (0.52 - self.base_pitch_ratio) / 0.14))
            self.low_angle_factor = max(up_from_3d, 0.7 * up_from_3d + 0.3 * up_from_2d)
            self.calib_samples.clear()
            self.calib_state = "DONE"
            self.calib_fail_reason = None
            self._reset_buffer_locked()
            return True

        self.calib_samples.clear()
        if n < self.MIN_CALIB_SAMPLES:
            self.calib_fail_reason = "얼굴 샘플이 부족합니다. 정면을 바라보고 다시 시도해 주세요."
        else:
            self.calib_fail_reason = f"움직임이 커서 실패했습니다 ({motion_std:.1f}px > {self.CALIB_MOTION_STD_MAX:.0f}px)."
        self.calib_state = "DONE" if self.base_face_scale is not None else "IDLE"
        self._reset_buffer_locked()
        return False

    def _update_buffer_locked(self, active_metrics, now: float):
        self._absent_since = None
        self._is_user_away = False
        dur = self.buffer_duration
        for m in ("turtle_neck", "trunk_flexion"):
            if m in active_metrics:
                if self._states[m] == "BAD" or self._was_bad_before_undetected[m]:
                    if self._timers[m] is None:
                        self._elapsed[m] = max(self._elapsed[m], dur)
                        self._timers[m] = now - self._elapsed[m]
                    else:
                        self._elapsed[m] = max(dur, now - self._timers[m])
                    self._states[m] = "BAD"
                else:
                    if self._timers[m] is None:
                        self._timers[m] = now
                        self._elapsed[m] = 0.0
                    else:
                        self._elapsed[m] = max(0.0, now - self._timers[m])
                    self._states[m] = "BAD" if self._elapsed[m] >= dur else "WARNING"
            else:
                self._timers[m] = None
                self._elapsed[m] = 0.0
                self._states[m] = "NORMAL"
            self._was_bad_before_undetected[m] = False

    def _handle_undetected_locked(self, now: float):
        for m in ("turtle_neck", "trunk_flexion"):
            if self._states[m] == "BAD":
                self._was_bad_before_undetected[m] = True

        if self._absent_since is None:
            self._absent_since = now
        absent_elapsed = max(0.0, now - self._absent_since)
        if absent_elapsed >= self.AWAY_RESET_TIMEOUT:
            self._reset_buffer_locked()
            self._is_user_away = True
            return

        for m in ("turtle_neck", "trunk_flexion"):
            if self._states[m] == "BAD":
                self._elapsed[m] = max(self._elapsed[m], self.buffer_duration)
                self._timers[m] = None
            else:
                self._timers[m] = None
                self._elapsed[m] = 0.0
                self._states[m] = "NORMAL"

    def _confirmed_list_locked(self):
        out = []
        if self._states["turtle_neck"] == "BAD":
            out.append("TURTLE_NECK")
        if self._states["trunk_flexion"] == "BAD":
            out.append("TRUNK_FLEXION")
        return out

    def _warning_list_locked(self):
        out = []
        if self._states["turtle_neck"] == "WARNING":
            out.append("TURTLE_NECK")
        if self._states["trunk_flexion"] == "WARNING":
            out.append("TRUNK_FLEXION")
        return out

    def evaluate(self, landmarks_data, curr_time=None):
        now = time.time() if curr_time is None else float(curr_time)
        with self._lock:
            valid_track = bool(
                landmarks_data
                and landmarks_data.get("is_tracking_ok")
                and not landmarks_data.get("is_out_of_bounds")
                and "metrics_raw" in landmarks_data
            )

            # 1. 영점 준비 단계
            if self.calib_state == "READY":
                if valid_track:
                    self.calib_lost_since = None
                else:
                    if self.calib_lost_since is None:
                        self.calib_lost_since = now
                    elif (now - self.calib_lost_since) >= 2.0:
                        self.calib_fail_reason = "얼굴이 감지되지 않아 영점 설정을 중단했습니다."
                        self.calib_state = "DONE" if self.base_face_scale is not None else "IDLE"
                        return self._make_snapshot(self.calib_state, None, None, 0.0, self.COLOR_RED)

                elapsed = now - self.timer_start
                rem = max(0.0, self.READY_DURATION - elapsed)
                if elapsed >= self.READY_DURATION:
                    self.calib_state = "CALIBRATING"
                    self.timer_start = now
                    self.calib_samples.clear()
                    self.calib_lost_since = None
                return self._make_snapshot("READY", None, None, rem, self.COLOR_CYAN)

            # 2. 영점 수집 단계
            if self.calib_state == "CALIBRATING":
                if valid_track:
                    self.calib_lost_since = None
                    raw = landmarks_data["metrics_raw"]
                    self.calib_samples.append({
                        "face_width": float(raw["face_width"]),
                        "face_height": float(raw["face_height"]),
                        "face_scale": float(raw["face_scale"]),
                        "nose_x": float(raw["nose_x"]),
                        "nose_y": float(raw["nose_y"]),
                        "pitch_ratio": float(raw["pitch_ratio"]),
                        "face_pitch_deg": float(raw.get("face_pitch_deg", 0.0)),
                    })
                else:
                    if self.calib_lost_since is None:
                        self.calib_lost_since = now
                    elif (now - self.calib_lost_since) >= 2.0:
                        self.calib_samples.clear()
                        self.calib_fail_reason = "영점 설정 중 얼굴이 벗어나 중단되었습니다."
                        self.calib_state = "DONE" if self.base_face_scale is not None else "IDLE"
                        return self._make_snapshot(self.calib_state, None, None, 0.0, self.COLOR_RED)

                self.calib_motion_std = self._compute_motion_std(self.calib_samples)
                elapsed = now - self.timer_start
                rem = max(0.0, self.CALIB_DURATION - elapsed)
                if elapsed >= self.CALIB_DURATION:
                    ok = self._finish_calibration_locked()
                    return self._make_snapshot(
                        self.calib_state,
                        None,
                        None,
                        0.0,
                        self.COLOR_GREEN if ok else self.COLOR_RED,
                    )
                color = self.COLOR_CYAN if self.calib_motion_std <= self.CALIB_MOTION_STD_MAX else self.COLOR_AMBER
                return self._make_snapshot("CALIBRATING", None, None, rem, color)

            # 3. 영점 미설정 상태
            if self.calib_state != "DONE" or self.base_face_scale is None:
                return self._make_snapshot("IDLE", None, None, 0.0, self.COLOR_GRAY)

            # 4. 미인식/이탈 처리 (5초 자리비움 타임아웃)
            if not valid_track:
                self._handle_undetected_locked(now)
                confirmed = self._confirmed_list_locked()
                if confirmed:
                    return self._make_snapshot("BAD", None, None, 0.0, self.COLOR_RED)
                return self._make_snapshot("UNDETECTED", None, None, 0.0, self.COLOR_GRAY)

            # 5. 실시간 거북목 & 허리굽힘 판정 (하단 카메라 로우앵글 자동 보정 포함)
            raw = landmarks_data["metrics_raw"]
            face_scale_ratio = raw["face_scale"] / max(1e-5, self.base_face_scale)
            raw_scale_diff = (face_scale_ratio - 1.0) * 100.0
            curr_face_pitch_deg = float(
                raw.get("face_pitch_deg", self.base_face_pitch_deg if self.base_face_pitch_deg is not None else 0.0)
            )
            base_pitch_deg = self.base_face_pitch_deg if self.base_face_pitch_deg is not None else 0.0
            pitch_drop_deg = max(0.0, base_pitch_deg - curr_face_pitch_deg)
            la = self.low_angle_factor

            scale_gain = 1.0 + 0.45 * la
            trunk_diff = (raw_scale_diff * scale_gain) if raw_scale_diff > 0.0 else raw_scale_diff
            if la > 0.0 and raw_scale_diff > 3.0 and pitch_drop_deg > 3.0:
                trunk_diff += 0.35 * la * (pitch_drop_deg - 3.0)

            nose_drop_px = raw["nose_y"] - self.base_nose_y
            persp_shift_px = max(0.0, face_scale_ratio - 1.0) * self.base_neck_ref * (0.65 * la)
            effective_nose_drop_px = nose_drop_px + persp_shift_px
            effective_nose_drop_pct = (effective_nose_drop_px / max(1e-5, self.base_neck_ref)) * 100.0

            scale_comp = 1.0 + max(0.0, face_scale_ratio - 1.0) * 0.55
            pitch_delta = max(0.0, raw["pitch_ratio"] - self.base_pitch_ratio)
            pitch_2d_px = pitch_delta * self.base_neck_ref * (0.45 + 0.75 * la)
            pitch_3d_px = max(0.0, pitch_drop_deg - 2.5) * (self.base_neck_ref * (0.004 + 0.014 * la))
            virtual_neck_len = (
                self.base_neck_ref
                - effective_nose_drop_px
                - pitch_2d_px
                - pitch_3d_px
            )
            neck_diff = ((virtual_neck_len / scale_comp) / max(1e-5, self.base_neck_ref) - 1.0) * 100.0

            # 듀얼 모니터 고개 회전(Yaw) 히스테리시스
            yaw_ratio = raw["yaw_ratio"]
            if neck_diff < -35.0:
                self.is_facing_side = False
            else:
                mult = 1.4 if neck_diff < -10.0 else 1.0
                enter_th = self.TH_YAW_ENTER * mult
                exit_th = self.TH_YAW_EXIT * mult
                if self.is_facing_side:
                    if yaw_ratio < exit_th:
                        self.is_facing_side = False
                else:
                    if yaw_ratio > enter_th:
                        self.is_facing_side = True

            if self.is_facing_side:
                self._reset_buffer_locked()
                return self._make_snapshot("SIDE", neck_diff, trunk_diff, 0.0, self.COLOR_GRAY)

            th = self.PRESETS[self.sensitivity]
            is_reclining = face_scale_ratio < 0.92
            slump_th = 34.0 - 10.0 * la
            is_trunk_bad = (trunk_diff > th["trunk_flexion"]) or (
                effective_nose_drop_pct > slump_th and face_scale_ratio >= 0.94
            )
            is_neck_bad = (not is_reclining) and (neck_diff < th["turtle_neck"])

            active = set()
            if is_neck_bad:
                active.add("turtle_neck")
            if is_trunk_bad:
                active.add("trunk_flexion")

            self._update_buffer_locked(active, now)
            confirmed = self._confirmed_list_locked()
            warnings = self._warning_list_locked()

            if confirmed:
                overall = "BAD"
                color = self.COLOR_RED
            elif warnings:
                overall = "WARNING"
                color = self.COLOR_AMBER
            else:
                overall = "NORMAL"
                color = self.COLOR_GREEN

            return self._make_snapshot(overall, neck_diff, trunk_diff, 0.0, color)

    def _make_snapshot(self, overall_state, neck_diff, trunk_diff, calib_remaining, border_bgr):
        return {
            "overall_state": overall_state,
            "confirmed_issues": self._confirmed_list_locked(),
            "warning_issues": self._warning_list_locked(),
            "neck_diff": None if neck_diff is None else round(float(neck_diff), 1),
            "trunk_diff": None if trunk_diff is None else round(float(trunk_diff), 1),
            "calib_remaining": round(float(calib_remaining), 1),
            "calib_motion_std": round(float(self.calib_motion_std), 1),
            "calib_fail_reason": self.calib_fail_reason,
            "low_angle_factor": round(float(self.low_angle_factor), 2),
            "border_bgr": border_bgr,
        }
