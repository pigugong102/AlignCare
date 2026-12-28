import os
import sys
import types
import time
import math
import shutil
import threading
import cv2
import numpy as np

# MediaPipe(drawing_utils.py)가 사용하지 않는 3D 차트 함수(plot_landmarks) 때문에
# 최상단에서 matplotlib.pyplot을 강제 import하는 현상 우회 (메모리 절약 및 PyInstaller 경량화 호환)
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))

import mediapipe as mp


def _resolve_pose_task_model_path():
    """번들(_MEIPASS / exe 폴더) 및 개발(core/models) 경로에서 pose_landmarker_full.task 탐색"""
    candidates = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(os.path.join(meipass, "models", "pose_landmarker_full.task"))
    candidates.append(os.path.join(os.path.dirname(os.path.abspath(sys.executable)), "models", "pose_landmarker_full.task"))
    candidates.append(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "models", "pose_landmarker_full.task"))
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def _resolve_rtmpose_model_path():
    """번들(_MEIPASS / exe 폴더) 및 개발(core/models) 경로에서 rtmpose_s_halpe26_256x192.onnx 탐색"""
    candidates = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(os.path.join(meipass, "models", "rtmpose_s_halpe26_256x192.onnx"))
    candidates.append(os.path.join(os.path.dirname(os.path.abspath(sys.executable)), "models", "rtmpose_s_halpe26_256x192.onnx"))
    candidates.append(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "models", "rtmpose_s_halpe26_256x192.onnx"))
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def _ensure_ascii_mediapipe_modules():
    """Windows 환경에서 한글/유니코드 경로(예: 바탕 화면, 한글 사용자명)에 압축 해제 시
    MediaPipe C++ 그래프 로더가 비-ASCII 경로의 .binarypb / .tflite 파일을 열지 못하는 문제를 우회합니다."""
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
            os.path.join(os.environ.get("PROGRAMDATA", "C:\\ProgramData"), "AlignCare", "mp_cache"),
            "C:\\Users\\Public\\AlignCare\\mp_cache",
            "C:\\Temp\\AlignCare\\mp_cache",
        ]
        for base in ascii_candidates:
            if not base.isascii():
                continue
            try:
                dst_mp = os.path.join(base, "mediapipe")
                dst_modules = os.path.join(dst_mp, "modules")
                dst_py = os.path.join(dst_mp, "python")
                os.makedirs(dst_py, exist_ok=True)
                marker = os.path.join(dst_modules, "pose_landmark", "pose_landmark_cpu.binarypb")
                marker_tflite = os.path.join(dst_modules, "pose_landmark", "pose_landmark_full.tflite")
                done_flag = os.path.join(dst_modules, ".copy_complete")
                if not (os.path.isfile(marker) and os.path.isfile(marker_tflite) and os.path.isfile(done_flag)):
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
from src.filter import LandmarkFilter
from src.config import (
    FILTER_METHOD,
    SMOOTHING_ALPHA,
    TRACKER_INFER_MAX_WIDTH,
)

class HybridTracker:
    _POSE_NOSE = 0
    _POSE_LEFT_EAR = 7
    _POSE_RIGHT_EAR = 8
    _POSE_LEFT_SHOULDER = 11
    _POSE_RIGHT_SHOULDER = 12

    FLIP_MISS_DELAY_SEC = 0.8
    FLIP_PROBE_INTERVAL_SEC = 0.8
    FLIP_INVERTED_BODY_DELAY_SEC = 0.6
    INVERTED_NECK_DROP_THRESHOLD = -15.0
    ORIENTATION_COOLDOWN_SEC = 4.0

    def __init__(self, filter_method=FILTER_METHOD, alpha=SMOOTHING_ALPHA):
        self._lock = threading.RLock()
        self.mp_pose = mp.solutions.pose
        self.mp_face_mesh = mp.solutions.face_mesh

        # [메인 1순위] Top-Down RTMPose-s (Body7-Halpe26 256x192, ONNX Runtime CPU, 저점유율 튜닝)
        self.rtmpose_session = None
        self.rtmpose_net = None
        self.rtmpose_in_name = "input"
        self.rtmpose_out_names = None
        self.rtmpose_model_name = None
        self.rtmpose_backend = None
        self._rtmpose_mean = np.array([123.675, 116.28, 103.53], dtype=np.float32)
        self._rtmpose_std = np.array([58.395, 57.12, 57.375], dtype=np.float32)

        rtm_path = _resolve_rtmpose_model_path()
        if rtm_path:
            try:
                with open(rtm_path, "rb") as f:
                    rtm_bytes = f.read()
                try:
                    import onnxruntime as ort
                    so = ort.SessionOptions()
                    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
                    so.intra_op_num_threads = min(2, os.cpu_count() or 2)
                    so.inter_op_num_threads = 1
                    so.add_session_config_entry("session.intra_op.allow_spinning", "0")
                    self.rtmpose_session = ort.InferenceSession(
                        rtm_bytes, so, providers=["CPUExecutionProvider"]
                    )
                    self.rtmpose_in_name = self.rtmpose_session.get_inputs()[0].name
                    self.rtmpose_out_names = [o.name for o in self.rtmpose_session.get_outputs()]
                    self.rtmpose_model_name = os.path.basename(rtm_path)
                    self.rtmpose_backend = "onnxruntime"
                except Exception as ort_err:
                    print(f"[SCV-CORE] ONNXRuntime 초기화 실패, OpenCV DNN 폴백 시도: {ort_err}")
                    try:
                        self.rtmpose_net = cv2.dnn.readNetFromONNX(bytearray(rtm_bytes))
                    except Exception:
                        self.rtmpose_net = cv2.dnn.readNetFromONNX(rtm_path)
                    self.rtmpose_net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
                    self.rtmpose_net.setPreferableTarget(cv2.dnn.DNN_TARGET_CPU)
                    self.rtmpose_out_names = self.rtmpose_net.getUnconnectedOutLayersNames()
                    self.rtmpose_model_name = os.path.basename(rtm_path)
                    self.rtmpose_backend = "opencv"
            except Exception as e:
                print(f"[SCV-CORE] RTMPose-s ONNX 로드 실패, MediaPipe 폴백 사용: {e}")
                self.rtmpose_session = None
                self.rtmpose_net = None
                self.rtmpose_out_names = None
                self.rtmpose_model_name = None
                self.rtmpose_backend = None

        # [폴백 엔진] 고개 숙임 등 FaceMesh 미감지 시에만 사용하는 MediaPipe PoseLandmarker (num_poses=1)
        self.use_multi_pose = False
        self.pose_landmarker = None
        self._masked_pose_landmarker = None
        self._pose_model_bytes = None
        self.pose_model_name = None
        self._last_pose_ts_ms = 0
        self.pose = None

        model_path = _resolve_pose_task_model_path()
        if model_path:
            try:
                from mediapipe.tasks.python import BaseOptions, vision
                with open(model_path, "rb") as f:
                    self._pose_model_bytes = f.read()
                options = vision.PoseLandmarkerOptions(
                    base_options=BaseOptions(model_asset_buffer=self._pose_model_bytes),
                    running_mode=vision.RunningMode.VIDEO,
                    num_poses=1,
                    min_pose_detection_confidence=0.5,
                    min_pose_presence_confidence=0.5,
                    min_tracking_confidence=0.5,
                    output_segmentation_masks=False,
                )
                self.pose_landmarker = vision.PoseLandmarker.create_from_options(options)
                self.use_multi_pose = True
                self.pose_model_name = os.path.basename(model_path)
            except Exception as e:
                print(f"[SCV-CORE] PoseLandmarker 초기화 실패, 단일 Pose 폴백 사용: {e}")
                self._pose_model_bytes = None
                self.pose_landmarker = None
                self.pose_model_name = None
                self.use_multi_pose = False

        if not self.use_multi_pose:
            self.pose = self.mp_pose.Pose(
                static_image_mode=False,
                model_complexity=1,
                smooth_landmarks=True,
                enable_segmentation=False,
                min_detection_confidence=0.5,
                min_tracking_confidence=0.5,
            )

        # 다중 인물 진입 시에도 주 사용자의 얼굴을 놓치지 않도록 max_num_faces=3 설정
        self.face_mesh = self.mp_face_mesh.FaceMesh(
            max_num_faces=3,
            refine_landmarks=False,
            min_detection_confidence=0.45,
            min_tracking_confidence=0.45,
        )

        # 랜드마크 노이즈 및 Jitter 방지용 스무딩 필터 (30Hz 동기화 기반 미세 떨림만 제거)
        self.landmark_filter = LandmarkFilter(
            method="ONE_EURO",
            alpha=alpha,
            min_cutoff=2.4,
            beta=0.07,
            d_cutoff=1.0,
        )
        self.pose_landmark_filter = LandmarkFilter(
            method="ONE_EURO",
            alpha=alpha,
            min_cutoff=2.2,
            beta=0.07,
            d_cutoff=1.0,
        )

        # 주 사용자 공간 락온(Spatial Lock) 및 타인 진입·배경 움직임(손 흔들림 등) 시 관절점 점프·끌림 방지 상태
        self.prev_neck_anchor = None
        self.prev_nose = None
        self.prev_sh_dist = None
        self.prev_face_width = None
        self.prev_pt11 = None
        self.prev_pt12 = None
        self.prev_left_half = None
        self.prev_right_half = None
        self._prev_small_gray = None
        self._bg_disturb_until_left = 0.0
        self._bg_disturb_until_right = 0.0
        self.calib_anchor = None
        self.calib_sh_dist = None
        self.last_valid_output = None
        self.last_valid_time = 0.0
        self.intruder_reject_count = 0

        # 180도 뒤집힌 카메라 자동 감지 및 수동 잠금 상태
        self.is_upside_down = False
        self.manual_flip_locked = False
        self._flip_miss_since = None
        self._inverted_body_since = None
        self._last_flip_probe_time = 0.0
        self._last_flip_time = -999.0

    def _get_masked_pose_landmarker(self):
        """밀착 타인 마스킹 재추론 시에만 지연 생성되는 IMAGE 모드 PoseLandmarker(num_poses=1)"""
        if self._masked_pose_landmarker is None and self._pose_model_bytes:
            try:
                from mediapipe.tasks.python import BaseOptions, vision
                opt = vision.PoseLandmarkerOptions(
                    base_options=BaseOptions(model_asset_buffer=self._pose_model_bytes),
                    running_mode=vision.RunningMode.IMAGE,
                    num_poses=1,
                    min_pose_detection_confidence=0.5,
                    min_pose_presence_confidence=0.5,
                    min_tracking_confidence=0.5,
                    output_segmentation_masks=False,
                )
                self._masked_pose_landmarker = vision.PoseLandmarker.create_from_options(opt)
            except Exception as e:
                print(f"[SCV-CORE] 마스킹 보조 PoseLandmarker 초기화 실패: {e}")
                self._masked_pose_landmarker = None
        return self._masked_pose_landmarker

    def _clear_tracking_history(self):
        self.landmark_filter.reset()
        self.pose_landmark_filter.reset()
        self.prev_neck_anchor = None
        self.prev_nose = None
        self.prev_sh_dist = None
        self.prev_pt11 = None
        self.prev_pt12 = None
        self.prev_left_half = None
        self.prev_right_half = None
        self._bg_disturb_until_left = 0.0
        self._bg_disturb_until_right = 0.0

    def reset_filter(self):
        """필터 버퍼 초기화"""
        with self._lock:
            self.landmark_filter.reset()
            self.pose_landmark_filter.reset()

    def reset_person_lock(self):
        """주 사용자 공간 락온 및 필터 전체 초기화 (영점 초기화 또는 카메라 변경 시 호출)"""
        with self._lock:
            self._clear_tracking_history()
            self._prev_small_gray = None
            self.prev_face_width = None
            self.calib_anchor = None
            self.calib_sh_dist = None
            self.last_valid_output = None
            self.last_valid_time = 0.0
            self.intruder_reject_count = 0

    def set_upside_down(self, enabled: bool, lock: bool = True):
        """카메라 상하(180도) 반전 상태 수동 설정"""
        with self._lock:
            self.is_upside_down = bool(enabled)
            self.manual_flip_locked = bool(lock)
            self._flip_miss_since = None
            self._inverted_body_since = None
            self._last_flip_probe_time = 0.0
            self.reset_person_lock()

    def reset_orientation(self):
        """카메라 전환 시 방향 자동 감지 상태 초기화"""
        with self._lock:
            self.is_upside_down = False
            self.manual_flip_locked = False
            self._flip_miss_since = None
            self._inverted_body_since = None
            self._last_flip_probe_time = 0.0
            self._last_flip_time = -999.0
            self.reset_person_lock()

    def _trigger_orientation_flip(self, curr_time: float, reason: str):
        self.is_upside_down = not self.is_upside_down
        self._last_flip_time = curr_time
        self._flip_miss_since = None
        self._inverted_body_since = None
        self.reset_person_lock()
        if hasattr(self.face_mesh, "reset"):
            self.face_mesh.reset()
        if self.is_upside_down:
            print(f"[SCV-CORE] 카메라 방향 자동 전환 ({reason}): 180도 뒤집힘 감지 -> 상하 반전 보정 적용")
        else:
            print(f"[SCV-CORE] 카메라 방향 자동 전환 ({reason}): 정상 방향 복귀")

    @staticmethod
    def _has_valid_upright_face(results_face) -> bool:
        """이마(#10) < 코(#1) < 턱(#152) 수직 순서 및 최소 크기로 정상 방향 얼굴 여부 판정"""
        if not results_face or not results_face.multi_face_landmarks:
            return False
        for face_obj in results_face.multi_face_landmarks:
            fl = face_obj.landmark
            if (
                fl is not None
                and fl[10].y < fl[1].y < fl[152].y
                and (fl[152].y - fl[10].y) >= 0.045
                and abs(fl[454].x - fl[234].x) >= 0.03
            ):
                return True
        return False

    def _maybe_probe_upside_down(self, frame_rgb, curr_time: float) -> bool:
        """일정 시간 미감지 시 180도 회전 프레임으로 FaceMesh를 1회 탐색해 즉시 방향 전환"""
        if self._flip_miss_since is None:
            self._flip_miss_since = curr_time
            return False

        if (
            not self.manual_flip_locked
            and (curr_time - self._flip_miss_since) >= self.FLIP_MISS_DELAY_SEC
            and (curr_time - self._last_flip_probe_time) >= self.FLIP_PROBE_INTERVAL_SEC
            and (curr_time - self._last_flip_time) >= self.ORIENTATION_COOLDOWN_SEC
        ):
            self._last_flip_probe_time = curr_time
            alt_rgb = np.ascontiguousarray(cv2.rotate(frame_rgb, cv2.ROTATE_180))
            if hasattr(self.face_mesh, "reset"):
                self.face_mesh.reset()
            alt_res = self.face_mesh.process(alt_rgb)
            if self._has_valid_upright_face(alt_res):
                self._trigger_orientation_flip(curr_time, "얼굴 180도 탐색")
                return True
            if hasattr(self.face_mesh, "reset"):
                self.face_mesh.reset()
        return False

    def lock_calibrated_user(self, neck_anchor, sh_dist):
        """영점 캘리브레이션 완료 시 주 사용자의 기준 위치 및 어깨 스케일 고정"""
        with self._lock:
            if neck_anchor is not None and sh_dist is not None and sh_dist > 10.0:
                self.calib_anchor = (float(neck_anchor[0]), float(neck_anchor[1]))
                self.calib_sh_dist = float(sh_dist)

    def _hold_or_reject_on_intruder(self, curr_time):
        """
        타인이 카메라 화각에 들어와 관절점이 급격히 튀거나 랜드마크가 불일치할 때
        관절점이 다른 사람에게 옮겨가지 않도록 직전 유효 좌표를 유지(Hold)
        """
        self.intruder_reject_count += 1
        if (
            self.last_valid_output is not None
            and (curr_time - self.last_valid_time) < 2.0
            and self.intruder_reject_count <= 45
        ):
            held = dict(self.last_valid_output)
            held['is_intruder_rejected'] = True
            return held

        # 장시간(1.5초 이상) 주 사용자가 사라진 경우: 연속 추적 히스토리 해제하여 재인식 허용
        if self.intruder_reject_count > 45:
            self._clear_tracking_history()
        return {'is_tracking_ok': False}

    @staticmethod
    def _lm_vis(lm) -> float:
        vis = getattr(lm, "visibility", None)
        return 1.0 if vis is None else float(vis)

    def _extract_faces(self, results_face, w: int, h: int):
        faces = []
        if not results_face or not results_face.multi_face_landmarks:
            return faces
        for candidate_face in results_face.multi_face_landmarks:
            lms = candidate_face.landmark
            if lms[10].y >= lms[152].y:
                continue
            f_lm1 = lms[1]
            f_lm234 = lms[234]
            f_lm454 = lms[454]
            nose = (float(f_lm1.x * w), float(f_lm1.y * h), float(f_lm1.z * w))
            pt234 = (float(f_lm234.x * w), float(f_lm234.y * h), float(f_lm234.z * w))
            pt454 = (float(f_lm454.x * w), float(f_lm454.y * h), float(f_lm454.z * w))
            if pt234[0] > pt454[0]:
                pt234, pt454 = pt454, pt234
            cx = (pt234[0] + pt454[0]) / 2.0
            width = math.hypot(pt234[0] - pt454[0], pt234[1] - pt454[1])
            faces.append({
                'lms': lms,
                'nose': nose,
                'pt234': pt234,
                'pt454': pt454,
                'cx': cx,
                'width': width,
            })
        return faces

    def _split_primary_and_intruder_faces(self, faces, w: int, h: int):
        if not faces:
            return None, []

        has_anchor = (self.prev_nose is not None) or (self.calib_anchor is not None)
        ref_pos = self.prev_nose if self.prev_nose is not None else self.calib_anchor
        ref_sh = self.calib_sh_dist or self.prev_sh_dist or 150.0
        max_face_dist = max(ref_sh * 0.90, float(w) * 0.25)

        primary = None
        best_score = float('inf')
        for f in faces:
            if has_anchor and ref_pos is not None:
                dist = math.hypot(f['nose'][0] - ref_pos[0], f['nose'][1] - ref_pos[1])
                if dist > max_face_dist:
                    continue
                if (
                    self.prev_face_width is not None
                    and self.prev_face_width > 20.0
                    and f['width'] > 20.0
                    and abs((f['width'] / self.prev_face_width) - 1.0) > 0.55
                ):
                    continue
                score = dist
            else:
                score = abs(f['nose'][0] - (w * 0.5)) - f['width'] * 1.2
            if score < best_score:
                best_score = score
                primary = f

        if primary is None:
            return None, list(faces)

        min_sep = max(25.0, primary['width'] * 0.5)
        intruders = [
            f for f in faces
            if f is not primary
            and math.hypot(f['nose'][0] - primary['nose'][0], f['nose'][1] - primary['nose'][1]) > min_sep
        ]
        return primary, intruders

    def _get_primary_reference(self, primary_face):
        if self.prev_neck_anchor is not None:
            ref_x = float(self.prev_neck_anchor[0])
        elif self.calib_anchor is not None:
            ref_x = float(self.calib_anchor[0])
        elif primary_face is not None:
            ref_x = float(primary_face['nose'][0])
        else:
            ref_x = None

        if self.prev_sh_dist is not None and self.prev_sh_dist > 20.0:
            ref_sh = float(self.prev_sh_dist)
        elif self.calib_sh_dist is not None and self.calib_sh_dist > 20.0:
            ref_sh = float(self.calib_sh_dist)
        elif primary_face is not None and primary_face['width'] > 20.0:
            ref_sh = float(primary_face['width']) * 2.2
        else:
            ref_sh = 160.0
        return ref_x, ref_sh

    def _extract_pose_candidate(self, pose_lms, w: int, h: int):
        nose_lm = pose_lms[self._POSE_NOSE]
        sh_l_lm = pose_lms[self._POSE_LEFT_SHOULDER]
        sh_r_lm = pose_lms[self._POSE_RIGHT_SHOULDER]

        nose_vis = self._lm_vis(nose_lm)
        sh_l_vis = self._lm_vis(sh_l_lm)
        sh_r_vis = self._lm_vis(sh_r_lm)

        shoulders_in_frame = (
            sh_l_vis > 0.35 and -0.1 <= sh_l_lm.x <= 1.1 and -0.1 <= sh_l_lm.y <= 1.15
            and sh_r_vis > 0.35 and -0.1 <= sh_r_lm.x <= 1.1 and -0.1 <= sh_r_lm.y <= 1.15
        )
        is_tracking_ok = (nose_vis > 0.30 and sh_l_vis > 0.30 and sh_r_vis > 0.30)

        raw_pt11 = (float(sh_l_lm.x * w), float(sh_l_lm.y * h), float(sh_l_lm.z * w))
        raw_pt12 = (float(sh_r_lm.x * w), float(sh_r_lm.y * h), float(sh_r_lm.z * w))
        raw_pose_nose = (float(nose_lm.x * w), float(nose_lm.y * h), float(nose_lm.z * w))
        raw_neck_anchor = (
            (raw_pt11[0] + raw_pt12[0]) / 2.0,
            (raw_pt11[1] + raw_pt12[1]) / 2.0,
            (raw_pt11[2] + raw_pt12[2]) / 2.0,
        )
        raw_sh_dist = math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])

        return {
            'pose_lms': pose_lms,
            'raw_pt11': raw_pt11,
            'raw_pt12': raw_pt12,
            'raw_pose_nose': raw_pose_nose,
            'raw_neck_anchor': raw_neck_anchor,
            'raw_sh_dist': raw_sh_dist,
            'shoulders_in_frame': shoulders_in_frame,
            'is_tracking_ok': is_tracking_ok,
            'nose_vis': nose_vis,
        }

    def _select_primary_pose(self, candidates, primary_face, w: int, h: int):
        any_body_present = any(c['shoulders_in_frame'] for c in candidates)
        valid = [
            c for c in candidates
            if c['shoulders_in_frame'] and c['is_tracking_ok'] and c['raw_sh_dist'] >= 20.0
        ]
        if not valid:
            return None, False, any_body_present

        best_pose = None
        best_score = float('inf')
        rejected_any = False

        for c in valid:
            nx, ny, _ = c['raw_neck_anchor']
            sh_dist = c['raw_sh_dist']

            if primary_face is not None:
                pose_face_dist = math.hypot(
                    c['raw_pose_nose'][0] - primary_face['nose'][0],
                    c['raw_pose_nose'][1] - primary_face['nose'][1],
                )
                if pose_face_dist > max(38.0, sh_dist * 0.45):
                    rejected_any = True
                    continue

            if self.calib_anchor is not None and self.calib_sh_dist is not None:
                dist_from_calib = math.hypot(nx - self.calib_anchor[0], ny - self.calib_anchor[1])
                calib_scale_diff = abs(sh_dist - self.calib_sh_dist) / max(1e-5, self.calib_sh_dist)
                if dist_from_calib > max(w * 0.30, self.calib_sh_dist * 1.15) or calib_scale_diff > 0.55:
                    rejected_any = True
                    continue
                score = dist_from_calib + calib_scale_diff * 120.0
                if self.prev_neck_anchor is not None:
                    score += 0.5 * math.hypot(nx - self.prev_neck_anchor[0], ny - self.prev_neck_anchor[1])
                if primary_face is not None:
                    score += 0.8 * math.hypot(
                        c['raw_pose_nose'][0] - primary_face['nose'][0],
                        c['raw_pose_nose'][1] - primary_face['nose'][1],
                    )
            elif self.prev_neck_anchor is not None and self.prev_sh_dist is not None:
                anchor_jump = math.hypot(nx - self.prev_neck_anchor[0], ny - self.prev_neck_anchor[1])
                sh_scale_jump = abs(sh_dist - self.prev_sh_dist) / max(1e-5, self.prev_sh_dist)
                max_allowed_jump = max(w * 0.16, self.prev_sh_dist * 0.60)
                if anchor_jump > max_allowed_jump or sh_scale_jump > 0.42:
                    rejected_any = True
                    continue
                score = anchor_jump + sh_scale_jump * 120.0
                if primary_face is not None:
                    score += 0.8 * math.hypot(
                        c['raw_pose_nose'][0] - primary_face['nose'][0],
                        c['raw_pose_nose'][1] - primary_face['nose'][1],
                    )
            else:
                center_penalty = abs(nx - (w * 0.5)) * 0.35
                score = center_penalty - sh_dist * 0.8
                if primary_face is not None:
                    face_dist = math.hypot(
                        c['raw_pose_nose'][0] - primary_face['nose'][0],
                        c['raw_pose_nose'][1] - primary_face['nose'][1],
                    )
                    score = face_dist + abs(nx - (w * 0.5)) * 0.2 - sh_dist * 0.5

            if score < best_score:
                best_score = score
                best_pose = c

        return best_pose, (best_pose is None and rejected_any), any_body_present

    def _is_shoulder_pulled_toward_intruder(self, cand, primary_ref_x: float, primary_face, intruder_faces) -> bool:
        if not intruder_faces or cand is None:
            return False

        center_x = primary_face['nose'][0] if primary_face is not None else cand['raw_pose_nose'][0]
        left_x = min(cand['raw_pt11'][0], cand['raw_pt12'][0])
        right_x = max(cand['raw_pt11'][0], cand['raw_pt12'][0])
        left_half = max(0.0, center_x - left_x)
        right_half = max(0.0, right_x - center_x)

        base_sh = self.calib_sh_dist or self.prev_sh_dist or cand['raw_sh_dist']
        base_half = base_sh * 0.5

        for intr in intruder_faces:
            intr_x = float(intr['nose'][0])
            if intr_x < primary_ref_x and self.prev_left_half is not None:
                if left_half > max(self.prev_left_half * 1.25, base_half * 1.32):
                    return True
            elif intr_x > primary_ref_x and self.prev_right_half is not None:
                if right_half > max(self.prev_right_half * 1.25, base_half * 1.32):
                    return True

        if self.prev_sh_dist is not None and cand['raw_sh_dist'] > self.prev_sh_dist * 1.18:
            face_growth = 1.0
            if primary_face is not None and self.prev_face_width is not None and self.prev_face_width > 20.0:
                face_growth = primary_face['width'] / self.prev_face_width
            if face_growth < 1.10:
                return True

        return False

    def _mask_intruder_half_planes(self, frame_rgb, primary_ref_x: float, ref_sh: float, intruder_faces, coord_w: int = None):
        h, w, _ = frame_rgb.shape
        sx = (float(w) / float(coord_w)) if (coord_w and coord_w > 0) else 1.0
        scaled_ref_x = float(primary_ref_x) * sx
        scaled_ref_sh = float(ref_sh) * sx
        masked = frame_rgb.copy()
        for intr in intruder_faces:
            intr_x = float(intr['nose'][0]) * sx
            intr_fw = max(20.0 * sx, float(intr['width']) * sx)
            mid_x = (scaled_ref_x + intr_x) * 0.5
            if intr_x > scaled_ref_x:
                cut_x = int(min(intr_x - intr_fw * 0.35, max(mid_x, scaled_ref_x + scaled_ref_sh * 0.55)))
                cut_x = max(int(scaled_ref_x + scaled_ref_sh * 0.45), min(w, cut_x))
                if cut_x < w:
                    masked[:, cut_x:w] = 0
            elif intr_x < scaled_ref_x:
                cut_x = int(max(intr_x + intr_fw * 0.35, min(mid_x, scaled_ref_x - scaled_ref_sh * 0.55)))
                cut_x = max(0, min(int(scaled_ref_x - scaled_ref_sh * 0.45), cut_x))
                if cut_x > 0:
                    masked[:, 0:cut_x] = 0
        return np.ascontiguousarray(masked)

    def _suppress_single_shoulder_pull(self, raw_pt11, raw_pt12, raw_pt1, raw_face_width: float):
        adj_pt11 = raw_pt11
        adj_pt12 = raw_pt12

        if self.prev_pt11 is not None and self.prev_pt12 is not None and self.prev_nose is not None:
            ref_sh = self.prev_sh_dist or self.calib_sh_dist or math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])
            dx_nose = raw_pt1[0] - self.prev_nose[0]
            dy_nose = raw_pt1[1] - self.prev_nose[1]
            nose_move = math.hypot(dx_nose, dy_nose)
            j11 = math.hypot(raw_pt11[0] - self.prev_pt11[0], raw_pt11[1] - self.prev_pt11[1])
            j12 = math.hypot(raw_pt12[0] - self.prev_pt12[0], raw_pt12[1] - self.prev_pt12[1])
            jump_th = max(30.0, ref_sh * 0.24)
            stable_th = max(18.0, ref_sh * 0.12)

            if nose_move < stable_th:
                if j11 > jump_th and j12 < stable_th:
                    adj_pt11 = (self.prev_pt11[0] + dx_nose, self.prev_pt11[1] + dy_nose, self.prev_pt11[2])
                if j12 > jump_th and j11 < stable_th:
                    adj_pt12 = (self.prev_pt12[0] + dx_nose, self.prev_pt12[1] + dy_nose, self.prev_pt12[2])

        if (
            self.prev_face_width is not None and self.prev_face_width > 20.0
            and raw_face_width > 20.0
            and self.prev_left_half is not None and self.prev_right_half is not None
            and abs((raw_face_width / self.prev_face_width) - 1.0) < 0.12
        ):
            nose_x = raw_pt1[0]
            left_is_11 = (adj_pt11[0] <= adj_pt12[0])
            left_pt = adj_pt11 if left_is_11 else adj_pt12
            right_pt = adj_pt12 if left_is_11 else adj_pt11
            prev_l_pt = self.prev_pt11 if left_is_11 else self.prev_pt12
            prev_r_pt = self.prev_pt12 if left_is_11 else self.prev_pt11

            left_half = max(0.0, nose_x - left_pt[0])
            right_half = max(0.0, right_pt[0] - nose_x)
            ref_sh = self.calib_sh_dist if (self.calib_sh_dist and self.calib_sh_dist > 20.0) else (self.prev_sh_dist or math.hypot(adj_pt11[0] - adj_pt12[0], adj_pt11[1] - adj_pt12[1]))
            base_half = ref_sh * 0.5
            cap_y = max(18.0, ref_sh * 0.20)

            if (
                left_half > max(self.prev_left_half * 1.30, base_half * 1.38)
                and right_half <= max(self.prev_right_half * 1.15, base_half * 1.18)
            ):
                clamped_x = nose_x - min(self.prev_left_half * 1.10, base_half * 1.18)
                clamped_y = left_pt[1]
                if prev_l_pt is not None:
                    dy = left_pt[1] - prev_l_pt[1]
                    if abs(dy) > cap_y:
                        clamped_y = prev_l_pt[1] + math.copysign(cap_y, dy)
                left_pt = (clamped_x, clamped_y, left_pt[2])

            elif (
                right_half > max(self.prev_right_half * 1.30, base_half * 1.38)
                and left_half <= max(self.prev_left_half * 1.15, base_half * 1.18)
            ):
                clamped_x = nose_x + min(self.prev_right_half * 1.10, base_half * 1.18)
                clamped_y = right_pt[1]
                if prev_r_pt is not None:
                    dy = right_pt[1] - prev_r_pt[1]
                    if abs(dy) > cap_y:
                        clamped_y = prev_r_pt[1] + math.copysign(cap_y, dy)
                right_pt = (clamped_x, clamped_y, right_pt[2])

            adj_pt11 = left_pt if left_is_11 else right_pt
            adj_pt12 = right_pt if left_is_11 else left_pt

        return adj_pt11, adj_pt12

    def _update_background_motion(self, frame_bgr, w: int, h: int, curr_time: float, primary_face):
        """얼굴·상체는 정지해 있는데 어깨 바깥쪽 배경에서 손 흔들림 등 국소 움직임이 발생하는지 감지"""
        sw, sh = 160, 120
        small_gray = cv2.cvtColor(
            cv2.resize(frame_bgr, (sw, sh), interpolation=cv2.INTER_AREA),
            cv2.COLOR_BGR2GRAY,
        )
        small_gray = cv2.GaussianBlur(small_gray, (5, 5), 0)

        if self._prev_small_gray is None or self._prev_small_gray.shape != small_gray.shape:
            self._prev_small_gray = small_gray
            return (
                curr_time < self._bg_disturb_until_left,
                curr_time < self._bg_disturb_until_right,
            )

        diff = cv2.absdiff(self._prev_small_gray, small_gray)
        self._prev_small_gray = small_gray

        if (
            self.prev_pt11 is not None
            and self.prev_pt12 is not None
            and self.prev_nose is not None
            and self.prev_sh_dist is not None
            and w > 0 and h > 0
        ):
            sx = sw / float(w)
            sy = sh / float(h)
            sh_w = max(20.0, float(self.prev_sh_dist))
            fw = (
                float(self.prev_face_width)
                if (self.prev_face_width is not None and self.prev_face_width > 20.0)
                else (sh_w * 0.45)
            )

            # 본인 고개 회전·표정 변화를 배경 움직임으로 오인하지 않도록 얼굴 영역 제외
            fx0 = max(0, int(round((self.prev_nose[0] - fw * 0.75) * sx)))
            fx1 = min(sw, int(round((self.prev_nose[0] + fw * 0.75) * sx)))
            fy0 = max(0, int(round((self.prev_nose[1] - fw * 0.90) * sy)))
            fy1 = min(sh, int(round((self.prev_nose[1] + fw * 0.75) * sy)))
            if fx1 > fx0 and fy1 > fy0:
                diff[fy0:fy1, fx0:fx1] = 0

            if self.prev_pt11[0] <= self.prev_pt12[0]:
                lx, ly = float(self.prev_pt11[0]), float(self.prev_pt11[1])
                rx, ry = float(self.prev_pt12[0]), float(self.prev_pt12[1])
            else:
                lx, ly = float(self.prev_pt12[0]), float(self.prev_pt12[1])
                rx, ry = float(self.prev_pt11[0]), float(self.prev_pt11[1])
            nose_y = float(self.prev_nose[1])

            def _roi_ratio(px0, py0, px1, py1):
                ix0 = max(0, min(sw, int(round(px0 * sx))))
                ix1 = max(0, min(sw, int(round(px1 * sx))))
                iy0 = max(0, min(sh, int(round(py0 * sy))))
                iy1 = max(0, min(sh, int(round(py1 * sy))))
                if ix1 <= ix0 or iy1 <= iy0:
                    return 0.0
                patch = diff[iy0:iy1, ix0:ix1]
                return float(np.count_nonzero(patch > 22)) / float(patch.size)

            left_ratio = _roi_ratio(
                lx - 1.15 * sh_w, min(ly, nose_y) - 0.45 * sh_w,
                lx - 0.38 * sh_w, ly + 0.25 * sh_w,
            )
            right_ratio = _roi_ratio(
                rx + 0.38 * sh_w, min(ry, nose_y) - 0.45 * sh_w,
                rx + 1.15 * sh_w, ry + 0.25 * sh_w,
            )
            torso_ratio = _roi_ratio(
                lx + 0.20 * sh_w, min(ly, ry) + 0.05 * sh_w,
                rx - 0.20 * sh_w, max(ly, ry) + 0.55 * sh_w,
            )

            head_ok = True
            if primary_face is not None:
                nose_move = math.hypot(
                    primary_face['nose'][0] - self.prev_nose[0],
                    primary_face['nose'][1] - self.prev_nose[1],
                )
                head_ok = nose_move < max(4.5, sh_w * 0.03)

            if head_ok and torso_ratio < 0.14:
                if left_ratio > 0.045 and (left_ratio > torso_ratio * 1.6 or torso_ratio < 0.04):
                    self._bg_disturb_until_left = max(self._bg_disturb_until_left, curr_time + 0.65)
                if right_ratio > 0.045 and (right_ratio > torso_ratio * 1.6 or torso_ratio < 0.04):
                    self._bg_disturb_until_right = max(self._bg_disturb_until_right, curr_time + 0.65)

        return (
            curr_time < self._bg_disturb_until_left,
            curr_time < self._bg_disturb_until_right,
        )

    def _soften_disturbed_outer_bg(self, frame_rgb, left_disturbed: bool, right_disturbed: bool, coord_w: int = None):
        """배경 움직임이 감지된 쪽 어깨 바깥 영역만 강하게 흐려 CNN 에지 간섭 완화"""
        if (
            not (left_disturbed or right_disturbed)
            or self.prev_pt11 is None
            or self.prev_pt12 is None
            or self.prev_sh_dist is None
        ):
            return frame_rgb

        h, w, _ = frame_rgb.shape
        sx = (float(w) / float(coord_w)) if (coord_w and coord_w > 0) else 1.0
        lx = min(float(self.prev_pt11[0]), float(self.prev_pt12[0])) * sx
        rx = max(float(self.prev_pt11[0]), float(self.prev_pt12[0])) * sx
        sh_w = max(20.0 * sx, float(self.prev_sh_dist) * sx)
        softened = None

        def _blur_band(src, x0, x1):
            band = src[:, x0:x1]
            bw = x1 - x0
            dw = max(2, bw // 16)
            dh = max(2, h // 16)
            tiny = cv2.resize(band, (dw, dh), interpolation=cv2.INTER_AREA)
            return cv2.resize(tiny, (bw, h), interpolation=cv2.INTER_LINEAR)

        if left_disturbed:
            cut_l = max(0, min(w, int(round(lx - sh_w * 0.35))))
            if cut_l > 8:
                if softened is None:
                    softened = frame_rgb.copy()
                softened[:, 0:cut_l] = _blur_band(softened, 0, cut_l)

        if right_disturbed:
            cut_r = max(0, min(w, int(round(rx + sh_w * 0.35))))
            if cut_r < (w - 8):
                if softened is None:
                    softened = frame_rgb.copy()
                softened[:, cut_r:w] = _blur_band(softened, cut_r, w)

        return np.ascontiguousarray(softened) if softened is not None else frame_rgb

    def _stabilize_shoulders_under_bg_motion(
        self,
        raw_pt11,
        raw_pt12,
        raw_pt1,
        raw_face_width: float,
        left_disturbed: bool,
        right_disturbed: bool,
        intruder_faces,
        used_rtmpose: bool = False,
    ):
        """타인/배경 간섭 시 어깨 떨림 억제 (RTMPose 단독 주행·양어깨 동시 수축/으쓱은 감쇠 면제)"""
        if used_rtmpose and not intruder_faces:
            return raw_pt11, raw_pt12

        if self.prev_pt11 is None or self.prev_pt12 is None or self.prev_nose is None:
            return raw_pt11, raw_pt12

        dx_nose = raw_pt1[0] - self.prev_nose[0]
        dy_nose = raw_pt1[1] - self.prev_nose[1]
        nose_delta = math.hypot(dx_nose, dy_nose)
        ref_sh = self.prev_sh_dist or self.calib_sh_dist or math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])

        face_w_ratio = 0.0
        if self.prev_face_width is not None and self.prev_face_width > 20.0 and raw_face_width > 20.0:
            face_w_ratio = abs((raw_face_width / self.prev_face_width) - 1.0)

        head_steady = (nose_delta < max(4.5, ref_sh * 0.03)) and (face_w_ratio < 0.055)
        if not head_steady:
            return raw_pt11, raw_pt12

        left_is_11 = (raw_pt11[0] <= raw_pt12[0])
        left_pt = raw_pt11 if left_is_11 else raw_pt12
        right_pt = raw_pt12 if left_is_11 else raw_pt11
        prev_l_pt = self.prev_pt11 if left_is_11 else self.prev_pt12
        prev_r_pt = self.prev_pt12 if left_is_11 else self.prev_pt11

        inward_l = left_pt[0] - (prev_l_pt[0] + dx_nose)
        inward_r = (prev_r_pt[0] + dx_nose) - right_pt[0]
        both_inward = (inward_l > max(1.5, ref_sh * 0.010)) and (inward_r > max(1.5, ref_sh * 0.010))
        vert_l = left_pt[1] - (prev_l_pt[1] + dy_nose)
        vert_r = right_pt[1] - (prev_r_pt[1] + dy_nose)
        both_vertical = (abs(vert_l) > max(2.0, ref_sh * 0.012)) and (abs(vert_r) > max(2.0, ref_sh * 0.012)) and ((vert_l * vert_r) > 0.0)
        if not intruder_faces and (both_inward or both_vertical):
            return raw_pt11, raw_pt12

        l_dist = bool(left_disturbed)
        r_dist = bool(right_disturbed)
        for intr in (intruder_faces or ()):
            if intr['nose'][0] < raw_pt1[0]:
                l_dist = True
            elif intr['nose'][0] > raw_pt1[0]:
                r_dist = True

        move_l = math.hypot(left_pt[0] - (prev_l_pt[0] + dx_nose), left_pt[1] - (prev_l_pt[1] + dy_nose))
        move_r = math.hypot(right_pt[0] - (prev_r_pt[0] + dx_nose), right_pt[1] - (prev_r_pt[1] + dy_nose))
        asym_move_th = max(5.0, ref_sh * 0.035)
        asym_quiet_th = max(3.5, ref_sh * 0.025)
        if move_l > asym_move_th and move_r < asym_quiet_th:
            l_dist = True
        if move_r > asym_move_th and move_l < asym_quiet_th:
            r_dist = True

        if not (l_dist or r_dist):
            return raw_pt11, raw_pt12

        deadzone = max(7.0, ref_sh * 0.055)
        damp_alpha = 0.10
        max_step = max(2.0, ref_sh * 0.015)

        def _damp_side(curr_pt, prev_pt):
            anchor_x = prev_pt[0] + dx_nose
            anchor_y = prev_pt[1] + dy_nose
            anchor_z = prev_pt[2]
            vx = curr_pt[0] - anchor_x
            vy = curr_pt[1] - anchor_y
            delta = math.hypot(vx, vy)
            if delta < deadzone:
                return (anchor_x, anchor_y, anchor_z)
            step_x = vx * damp_alpha
            step_y = vy * damp_alpha
            step_len = math.hypot(step_x, step_y)
            if step_len > max_step and step_len > 1e-6:
                scale = max_step / step_len
                step_x *= scale
                step_y *= scale
            new_z = anchor_z + (curr_pt[2] - anchor_z) * damp_alpha
            return (anchor_x + step_x, anchor_y + step_y, new_z)

        if l_dist:
            left_pt = _damp_side(left_pt, prev_l_pt)
        if r_dist:
            right_pt = _damp_side(right_pt, prev_r_pt)

        adj_pt11 = left_pt if left_is_11 else right_pt
        adj_pt12 = right_pt if left_is_11 else left_pt
        return adj_pt11, adj_pt12

    @staticmethod
    def _decode_simcc_1d(vec: np.ndarray):
        idx = int(np.argmax(vec))
        conf = float(vec[idx])
        if 0 < idx < (vec.shape[0] - 1):
            v_l = max(0.0, float(vec[idx - 1]))
            v_c = max(1e-6, float(vec[idx]))
            v_r = max(0.0, float(vec[idx + 1]))
            denom = 2.0 * (2.0 * v_c - v_l - v_r)
            if denom > 1e-6:
                offset = max(-0.5, min(0.5, (v_r - v_l) / denom))
                return (float(idx) + offset) * 0.5, conf
        return float(idx) * 0.5, conf

    def _run_rtmpose_upper_body(self, infer_bgr, primary_face, intruder_faces, w: int, h: int):
        """OpenMMLab bbox_xyxy2cs(padding=1.25) + top_down_affine 상반신 크롭 기반 RTMPose-s Halpe26 정밀 추정"""
        if (self.rtmpose_session is None and self.rtmpose_net is None) or primary_face is None:
            return None

        ih, iw = infer_bgr.shape[:2]
        if iw <= 0 or ih <= 0 or w <= 0 or h <= 0:
            return None

        cx_face = float(primary_face['cx'])
        ny = float(primary_face['nose'][1])
        fw = max(24.0, float(primary_face['width']))

        # OpenMMLab TopDownGetBboxCenterScale(padding=1.25) + aspect ratio (192/256)
        half_body_w = fw * 2.35
        x1 = max(0.0, cx_face - half_body_w)
        x2 = min(float(w), cx_face + half_body_w)
        y1 = max(0.0, ny - fw * 1.15)
        y2 = min(float(h), ny + fw * 4.2)
        if x2 <= x1 or y2 <= y1:
            return None

        center_x = (x1 + x2) * 0.5
        center_y = (y1 + y2) * 0.5
        scale_w = max(120.0, (x2 - x1) * 1.25)
        scale_h = max(160.0, (y2 - y1) * 1.25)
        aspect = 192.0 / 256.0
        if scale_w > scale_h * aspect:
            scale_h = scale_w * (256.0 / 192.0)
        else:
            scale_w = scale_h * aspect

        x1_c = center_x - scale_w * 0.5
        y1_c = center_y - scale_h * 0.5
        x2_c = center_x + scale_w * 0.5

        sx = float(iw) / float(w)
        sy = float(ih) / float(h)
        src = np.float32([
            [x1_c * sx, y1_c * sy],
            [x2_c * sx, y1_c * sy],
            [x1_c * sx, (y1_c + scale_h) * sy],
        ])
        dst = np.float32([[0.0, 0.0], [192.0, 0.0], [0.0, 256.0]])
        M = cv2.getAffineTransform(src, dst)
        crop = cv2.warpAffine(
            infer_bgr, M, (192, 256),
            flags=cv2.INTER_LINEAR,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=(114, 114, 114),
        )

        # 근접한 타인 얼굴 바깥 영역은 중립 회색(114, 114, 114)으로 마스킹
        for intr in (intruder_faces or ()):
            intr_x = float(intr['cx'])
            intr_fw = max(20.0, float(intr['width']))
            mid_x = (cx_face + intr_x) * 0.5
            if intr_x > cx_face:
                bound_c = max(cx_face + fw * 1.75, min(intr_x - intr_fw * 0.35, mid_x))
                cut_px = int(round((bound_c - x1_c) * (192.0 / scale_w)))
                if 0 <= cut_px < 192:
                    crop[:, cut_px:192] = (114, 114, 114)
            elif intr_x < cx_face:
                bound_c = min(cx_face - fw * 1.75, max(intr_x + intr_fw * 0.35, mid_x))
                cut_px = int(round((bound_c - x1_c) * (192.0 / scale_w)))
                if 0 < cut_px <= 192:
                    crop[:, 0:cut_px] = (114, 114, 114)

        crop_rgb = cv2.cvtColor(crop, cv2.COLOR_BGR2RGB).astype(np.float32)
        crop_rgb -= self._rtmpose_mean
        crop_rgb /= self._rtmpose_std
        blob = np.ascontiguousarray(crop_rgb.transpose(2, 0, 1)[None, ...])

        if self.rtmpose_session is not None:
            simcc_x, simcc_y = self.rtmpose_session.run(
                self.rtmpose_out_names, {self.rtmpose_in_name: blob}
            )
        else:
            self.rtmpose_net.setInput(blob)
            simcc_x, simcc_y = self.rtmpose_net.forward(self.rtmpose_out_names)

        sx_vec = simcc_x[0]
        sy_vec = simcc_y[0]

        # Halpe-26 앞 17개 키포인트는 COCO 표준과 동일: 0=nose, 5=left_shoulder, 6=right_shoulder
        nx_k, n_cx = self._decode_simcc_1d(sx_vec[0])
        ny_k, n_cy = self._decode_simcc_1d(sy_vec[0])
        l_xk, l_cx = self._decode_simcc_1d(sx_vec[5])
        l_yk, l_cy = self._decode_simcc_1d(sy_vec[5])
        r_xk, r_cx = self._decode_simcc_1d(sx_vec[6])
        r_yk, r_cy = self._decode_simcc_1d(sy_vec[6])

        nose_conf = min(n_cx, n_cy)
        sh_l_conf = min(l_cx, l_cy)
        sh_r_conf = min(r_cx, r_cy)

        inv_scale_x = scale_w / 192.0
        inv_scale_y = scale_h / 256.0
        nose_z = float(primary_face['nose'][2])

        raw_pose_nose = (x1_c + nx_k * inv_scale_x, y1_c + ny_k * inv_scale_y, nose_z)
        raw_pt11 = (x1_c + l_xk * inv_scale_x, y1_c + l_yk * inv_scale_y, 0.0)
        raw_pt12 = (x1_c + r_xk * inv_scale_x, y1_c + r_yk * inv_scale_y, 0.0)
        raw_neck_anchor = (
            (raw_pt11[0] + raw_pt12[0]) * 0.5,
            (raw_pt11[1] + raw_pt12[1]) * 0.5,
            0.0,
        )
        raw_sh_dist = math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])

        shoulders_in_frame = (
            sh_l_conf >= 0.25 and (-0.1 * w) <= raw_pt11[0] <= (1.1 * w) and (-0.1 * h) <= raw_pt11[1] <= (1.15 * h)
            and sh_r_conf >= 0.25 and (-0.1 * w) <= raw_pt12[0] <= (1.1 * w) and (-0.1 * h) <= raw_pt12[1] <= (1.15 * h)
        )
        is_tracking_ok = (nose_conf >= 0.22 and sh_l_conf >= 0.25 and sh_r_conf >= 0.25)

        return {
            'pose_lms': None,
            'raw_pt11': raw_pt11,
            'raw_pt12': raw_pt12,
            'raw_pose_nose': raw_pose_nose,
            'raw_neck_anchor': raw_neck_anchor,
            'raw_sh_dist': raw_sh_dist,
            'shoulders_in_frame': shoulders_in_frame,
            'is_tracking_ok': is_tracking_ok,
            'nose_vis': float(nose_conf),
            'is_rtmpose': True,
        }

    def process(self, frame):
        with self._lock:
            return self._process_locked(frame)

    def _process_locked(self, frame):
        orig_h, orig_w, _ = frame.shape
        curr_time = time.monotonic()

        # 고해상도(FHD/QHD) 입력 시 AI 추론용 프레임을 적정 폭(기본 960px)으로 리사이즈하여 30fps 유지
        if orig_w > TRACKER_INFER_MAX_WIDTH and TRACKER_INFER_MAX_WIDTH > 0:
            infer_w = int(TRACKER_INFER_MAX_WIDTH)
            infer_h = max(1, int(round(orig_h * (float(infer_w) / float(orig_w)))))
            infer_bgr = cv2.resize(frame, (infer_w, infer_h), interpolation=cv2.INTER_AREA)
        else:
            infer_bgr = frame

        # 내부 추적·필터·임계치 연산은 기존 640px 정규화 좌표계(w, h)를 유지해 해상도와 무관하게 일관 동작
        w = 640
        h = max(1, int(round(640.0 * float(orig_h) / float(orig_w)))) if orig_w > 0 else 480

        # MediaPipe 추론 (display/AI 스레드 간 공유 프레임 읽기 전용 유지)
        frame_rgb = np.ascontiguousarray(cv2.cvtColor(infer_bgr, cv2.COLOR_BGR2RGB))

        results_face = self.face_mesh.process(frame_rgb)
        result = self._process_locked_body(infer_bgr, frame_rgb, results_face, orig_w, orig_h, w, h, curr_time)

        # Tier 1: 상체 기하 역전 판정 (코 y > 어깨 중점 y -> 물리적 180도 뒤집힘 100% 확정)
        # 단, 타인 진입 보류(is_intruder_rejected=True) 프레임은 이전 정상 좌표의 캐시이므로 제외
        if (
            isinstance(result, dict)
            and result.get('is_tracking_ok', False)
            and not result.get('is_intruder_rejected', False)
            and 'metrics_raw' in result
        ):
            neck_drop = float(result['metrics_raw'].get('curr_neck_drop', 0.0))
            if neck_drop < self.INVERTED_NECK_DROP_THRESHOLD:
                if self._inverted_body_since is None:
                    self._inverted_body_since = curr_time
                if self._flip_miss_since is None:
                    self._flip_miss_since = curr_time
                if (
                    not self.manual_flip_locked
                    and (curr_time - self._inverted_body_since) >= self.FLIP_INVERTED_BODY_DELAY_SEC
                    and (curr_time - self._last_flip_time) >= self.ORIENTATION_COOLDOWN_SEC
                ):
                    self._trigger_orientation_flip(curr_time, "상체 역전 감지")
                    return {
                        'is_tracking_ok': False,
                        'is_upside_down': self.is_upside_down,
                        'orientation_changed': True,
                    }
                return {
                    'is_tracking_ok': False,
                    'is_upside_down': self.is_upside_down,
                    'orientation_changed': False,
                }
            else:
                self._inverted_body_since = None
                self._flip_miss_since = None
                result['is_upside_down'] = self.is_upside_down
                result.setdefault('orientation_changed', False)
                return result

        # 경계 이탈 또는 단순 고개 숙임 상태에서는 방향 오탐 방지를 위해 역전 타이머 초기화
        if isinstance(result, dict) and (result.get('is_out_of_bounds', False) or result.get('is_head_bowed_down', False)):
            self._inverted_body_since = None
            self._flip_miss_since = None
            result['is_upside_down'] = self.is_upside_down
            result.setdefault('orientation_changed', False)
            return result

        # Tier 2: 상체 미감지 시 (FaceMesh가 뒤집힌 얼굴을 오탐해도 차단되지 않도록) 180도 회전 탐색 폴백
        # 상호 타이머 리셋(livelock) 방지를 위해 _inverted_body_since는 유지
        if self._maybe_probe_upside_down(frame_rgb, curr_time):
            return {
                'is_tracking_ok': False,
                'is_upside_down': self.is_upside_down,
                'orientation_changed': True,
            }

        if isinstance(result, dict):
            result['is_upside_down'] = self.is_upside_down
            result.setdefault('orientation_changed', False)
        return result

    def _process_locked_body(self, infer_bgr, frame_rgb, results_face, orig_w, orig_h, w, h, curr_time):
        faces = self._extract_faces(results_face, w, h)
        primary_face, intruder_faces = self._split_primary_and_intruder_faces(faces, w, h)
        primary_ref_x, ref_sh = self._get_primary_reference(primary_face)
        left_disturbed, right_disturbed = self._update_background_motion(infer_bgr, w, h, curr_time, primary_face)

        head_steady_pre = False
        if self.prev_nose is not None and self.prev_sh_dist is not None and primary_face is not None:
            nose_delta_pre = math.hypot(
                primary_face['nose'][0] - self.prev_nose[0],
                primary_face['nose'][1] - self.prev_nose[1],
            )
            face_w_ratio_pre = 0.0
            if self.prev_face_width is not None and self.prev_face_width > 20.0 and primary_face['width'] > 20.0:
                face_w_ratio_pre = abs((primary_face['width'] / self.prev_face_width) - 1.0)
            head_steady_pre = (nose_delta_pre < max(4.5, self.prev_sh_dist * 0.03)) and (face_w_ratio_pre < 0.055)

        candidates = []
        best_pose = None
        had_rejected_pose = False
        any_body_present = False

        # 1. [메인 1순위] RTMPose-s Halpe26 Top-Down (주 사용자 FaceMesh 크롭 기반 고정밀 어깨 추정)
        if (self.rtmpose_session is not None or self.rtmpose_net is not None) and primary_face is not None:
            rtm_cand = self._run_rtmpose_upper_body(infer_bgr, primary_face, intruder_faces, w, h)
            if rtm_cand is not None:
                candidates = [rtm_cand]
                best_pose, had_rejected_pose, any_body_present = self._select_primary_pose(candidates, primary_face, w, h)

        # 2. [폴백] 고개 푹 숙임·초기 진입 등으로 FaceMesh/RTMPose 미획득 시에만 MediaPipe Pose 실행
        if best_pose is None and not had_rejected_pose:
            pose_frame_rgb = frame_rgb
            if head_steady_pre and (left_disturbed or right_disturbed):
                pose_frame_rgb = self._soften_disturbed_outer_bg(frame_rgb, left_disturbed, right_disturbed, coord_w=w)

            raw_pose_lists = []
            if self.use_multi_pose and self.pose_landmarker is not None:
                ts_ms = int(curr_time * 1000.0)
                if ts_ms <= self._last_pose_ts_ms:
                    ts_ms = self._last_pose_ts_ms + 1
                self._last_pose_ts_ms = ts_ms
                mp_image = mp.Image(image_format=mp.ImageFormat.SRGB, data=pose_frame_rgb)
                pose_result = self.pose_landmarker.detect_for_video(mp_image, ts_ms)
                if pose_result and pose_result.pose_landmarks:
                    raw_pose_lists = pose_result.pose_landmarks
            elif self.pose is not None:
                pose_input = pose_frame_rgb
                if intruder_faces and primary_ref_x is not None:
                    pose_input = self._mask_intruder_half_planes(pose_frame_rgb, primary_ref_x, ref_sh, intruder_faces, coord_w=w)
                results_pose = self.pose.process(pose_input)
                if results_pose.pose_landmarks:
                    raw_pose_lists = [results_pose.pose_landmarks.landmark]

            candidates = [self._extract_pose_candidate(pl, w, h) for pl in raw_pose_lists if pl]
            best_pose, mp_rejected, mp_body = self._select_primary_pose(candidates, primary_face, w, h)
            had_rejected_pose = had_rejected_pose or mp_rejected
            any_body_present = any_body_present or mp_body

            # [밀착 보강] 타인 얼굴 인접 상태에서 분리 실패/어깨 끌림 감지 시 타인 반평면 마스킹 재추론
            if self.use_multi_pose and intruder_faces and primary_ref_x is not None:
                need_rescue = (best_pose is None) or (
                    len(candidates) == 1
                    and self._is_shoulder_pulled_toward_intruder(best_pose, primary_ref_x, primary_face, intruder_faces)
                )
                if need_rescue:
                    masked_lm = self._get_masked_pose_landmarker()
                    if masked_lm is not None:
                        masked_rgb = self._mask_intruder_half_planes(frame_rgb, primary_ref_x, ref_sh, intruder_faces, coord_w=w)
                        masked_img = mp.Image(image_format=mp.ImageFormat.SRGB, data=masked_rgb)
                        masked_res = masked_lm.detect(masked_img)
                        masked_lists = masked_res.pose_landmarks if (masked_res and masked_res.pose_landmarks) else []
                        masked_cands = [self._extract_pose_candidate(pl, w, h) for pl in masked_lists if pl]
                        masked_best, masked_rejected, masked_body = self._select_primary_pose(masked_cands, primary_face, w, h)
                        had_rejected_pose = had_rejected_pose or masked_rejected
                        any_body_present = any_body_present or masked_body
                        if masked_best is not None:
                            if best_pose is None:
                                best_pose = masked_best
                            else:
                                masked_pulled = self._is_shoulder_pulled_toward_intruder(
                                    masked_best, primary_ref_x, primary_face, intruder_faces
                                )
                                if (not masked_pulled) or (masked_best['raw_sh_dist'] <= best_pose['raw_sh_dist']):
                                    best_pose = masked_best

        # 3. 몸통 감지 실패 / 이탈 / 타인 거부 상태 분기
        if best_pose is None:
            if had_rejected_pose:
                return self._hold_or_reject_on_intruder(curr_time)
            self._clear_tracking_history()
            if any_body_present:
                if not faces and any(c['shoulders_in_frame'] and c['nose_vis'] <= 0.35 for c in candidates):
                    return {
                        'is_tracking_ok': False,
                        'is_body_present': True,
                        'is_head_bowed_down': True
                    }
                return {'is_tracking_ok': False, 'is_body_present': True}
            return None

        pose_lms = best_pose['pose_lms']
        raw_pt11 = best_pose['raw_pt11']
        raw_pt12 = best_pose['raw_pt12']
        raw_pose_nose = best_pose['raw_pose_nose']
        raw_sh_dist = best_pose['raw_sh_dist']

        ear_clamped = False
        # 어깨(몸통)는 정상 감지되었으나 주 사용자 얼굴(FaceMesh)이 가려지거나 타인 얼굴만 감지된 경우:
        # 타인 얼굴을 차용하지 않고 주 사용자 Pose 코와 가상 귀로 폴백하여 추적을 유지한다.
        if primary_face is None:
            nose_vis = best_pose['nose_vis']
            if nose_vis <= 0.35:
                self._clear_tracking_history()
                return {
                    'is_tracking_ok': False,
                    'is_body_present': True,
                    'is_head_bowed_down': True
                }
            raw_pt1 = raw_pose_nose
            half_w = (
                (self.prev_face_width * 0.5)
                if (self.prev_face_width is not None and self.prev_face_width > 20.0)
                else (raw_sh_dist * 0.22)
            )
            ear_y = raw_pose_nose[1]
            if pose_lms is not None:
                ear_l_lm = pose_lms[self._POSE_LEFT_EAR]
                ear_r_lm = pose_lms[self._POSE_RIGHT_EAR]
                if self._lm_vis(ear_l_lm) > 0.50 and self._lm_vis(ear_r_lm) > 0.50:
                    ex1 = float(ear_l_lm.x * w)
                    ex2 = float(ear_r_lm.x * w)
                    if min(ex1, ex2) < raw_pose_nose[0] < max(ex1, ex2) and abs(ex1 - ex2) > half_w * 0.5:
                        ear_y = (float(ear_l_lm.y * h) + float(ear_r_lm.y * h)) * 0.5
            # 거울 반전 영상에서 Pose 좌/우 귀 인덱스와 FaceMesh 234/454가 교차 스왑되며 박수 치듯 흔들리는 현상 방지
            raw_pt234 = (raw_pose_nose[0] - half_w, ear_y, raw_pose_nose[2])
            raw_pt454 = (raw_pose_nose[0] + half_w, ear_y, raw_pose_nose[2])
        else:
            best_face = primary_face
            raw_pt1 = best_face['nose']
            raw_pt234 = best_face['pt234']
            raw_pt454 = best_face['pt454']
            if raw_pt234[0] > raw_pt454[0]:
                raw_pt234, raw_pt454 = raw_pt454, raw_pt234
            # 정면 주시 중 한쪽 또는 양쪽 귀가 가려져 코 쪽으로 급격히 오므라드는 단일 프레임 폭 붕괴 방어
            if (
                self.prev_face_width is not None and self.prev_face_width > 20.0
                and self.prev_sh_dist is not None and self.prev_sh_dist > 20.0
                and abs((raw_sh_dist / self.prev_sh_dist) - 1.0) < 0.12
            ):
                left_span = raw_pt1[0] - raw_pt234[0]
                right_span = raw_pt454[0] - raw_pt1[0]
                if max(left_span, right_span) < (self.prev_face_width * 0.52):
                    min_half = self.prev_face_width * 0.42
                    if left_span < (self.prev_face_width * 0.34):
                        raw_pt234 = (raw_pt1[0] - min_half, raw_pt234[1], raw_pt234[2])
                        ear_clamped = True
                    if right_span < (self.prev_face_width * 0.34):
                        raw_pt454 = (raw_pt1[0] + min_half, raw_pt454[1], raw_pt454[2])
                        ear_clamped = True

        # 4. [타인 진입 방어] FaceMesh 얼굴과 Pose 상체의 동일 인물 정합성 검증
        face_pose_nose_dist = math.hypot(raw_pt1[0] - raw_pose_nose[0], raw_pt1[1] - raw_pose_nose[1])
        min_sh_x = min(raw_pt11[0], raw_pt12[0]) - raw_sh_dist * 0.30
        max_sh_x = max(raw_pt11[0], raw_pt12[0]) + raw_sh_dist * 0.30
        raw_face_cx = (raw_pt234[0] + raw_pt454[0]) / 2.0
        is_face_aligned_with_body = (
            face_pose_nose_dist <= max(42.0, raw_sh_dist * 0.48)
            and (min_sh_x <= raw_face_cx <= max_sh_x)
        )
        if not is_face_aligned_with_body:
            return self._hold_or_reject_on_intruder(curr_time)

        # 5. [밀착 타인 + 배경 움직임 방어] 한쪽 어깨 끌림 및 배경 간섭(손 흔들림 등) 흔들림 억제
        raw_face_width = math.hypot(raw_pt234[0] - raw_pt454[0], raw_pt234[1] - raw_pt454[1])
        raw_pt11, raw_pt12 = self._suppress_single_shoulder_pull(raw_pt11, raw_pt12, raw_pt1, raw_face_width)
        raw_pt11, raw_pt12 = self._stabilize_shoulders_under_bg_motion(
            raw_pt11, raw_pt12, raw_pt1, raw_face_width,
            left_disturbed, right_disturbed, intruder_faces,
            used_rtmpose=bool(best_pose.get('is_rtmpose', False)),
        )
        raw_neck_anchor = (
            (raw_pt11[0] + raw_pt12[0]) / 2.0,
            (raw_pt11[1] + raw_pt12[1]) / 2.0,
            (raw_pt11[2] + raw_pt12[2]) / 2.0,
        )
        raw_sh_dist = math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])
        if raw_sh_dist < 20.0:
            return None

        # 화면 이탈 판정 (코/얼굴이 화면 경계를 벗어나거나 어깨가 프레임 하단 밖으로 완전히 내려간 경우만 이탈 처리)
        margin_x, margin_y = int(w * 0.02), int(h * 0.02)
        is_out_of_bounds = (
            raw_pt1[1] < margin_y
            or raw_pt1[1] > int(h * 0.93)
            or raw_pt1[0] < margin_x
            or raw_pt1[0] > (w - margin_x)
            or min(raw_pt11[1], raw_pt12[1]) > int(h * 1.05)
        )
        if is_out_of_bounds:
            self._clear_tracking_history()
            return {'is_tracking_ok': True, 'is_out_of_bounds': True, 'is_body_present': True}

        # 6. 정상 주 사용자 확인 완료 -> 공간 락온 상태 갱신 및 스무딩 필터 적용
        self.intruder_reject_count = 0
        self.prev_neck_anchor = (raw_neck_anchor[0], raw_neck_anchor[1])
        self.prev_nose = (raw_pt1[0], raw_pt1[1])
        self.prev_sh_dist = raw_sh_dist
        self.prev_pt11 = raw_pt11
        self.prev_pt12 = raw_pt12
        left_x = min(raw_pt11[0], raw_pt12[0])
        right_x = max(raw_pt11[0], raw_pt12[0])
        self.prev_left_half = max(0.0, raw_pt1[0] - left_x)
        self.prev_right_half = max(0.0, right_x - raw_pt1[0])

        sm_pt1 = self.landmark_filter.filter_point('pt1', raw_pt1, curr_time)
        sm_pt234 = self.landmark_filter.filter_point('pt234', raw_pt234, curr_time)
        sm_pt454 = self.landmark_filter.filter_point('pt454', raw_pt454, curr_time)
        sm_pt11 = self.pose_landmark_filter.filter_point('pt11', raw_pt11, curr_time)
        sm_pt12 = self.pose_landmark_filter.filter_point('pt12', raw_pt12, curr_time)
        sm_pose_nose = self.pose_landmark_filter.filter_point('pose_nose', raw_pose_nose, curr_time)

        # 가상 목 기저 좌표(Virtual Neck Anchor): 이미 스무딩된 좌우 어깨의 중점으로 즉시 합성 (중복 필터링 제거)
        sm_neck_anchor = (
            (sm_pt11[0] + sm_pt12[0]) / 2.0,
            (sm_pt11[1] + sm_pt12[1]) / 2.0,
            (sm_pt11[2] + sm_pt12[2]) / 2.0,
        )
        # 좌우 반전(거울 모드) 영상에서 화면 좌측(사용자 실제 왼쪽 어깨)과 화면 우측(사용자 실제 오른쪽 어깨) 분리
        left_screen_sh = sm_pt11 if sm_pt11[0] <= sm_pt12[0] else sm_pt12
        right_screen_sh = sm_pt12 if sm_pt11[0] <= sm_pt12[0] else sm_pt11

        out_sx = (float(orig_w) / float(w)) if w > 0 else 1.0
        out_sy = (float(orig_h) / float(h)) if h > 0 else 1.0
        def _to_out_pt(p):
            return (int(round(p[0] * out_sx)), int(round(p[1] * out_sy)))

        output = {
            'is_tracking_ok': True,
            'is_out_of_bounds': False,
            'is_intruder_rejected': False,
            # 렌더링용 정수형 2D 좌표 (원본 프레임 해상도로 스케일링)
            'points': {
                'pt1': _to_out_pt(sm_pt1),
                'pt2': _to_out_pt(sm_neck_anchor),
                'pt234': _to_out_pt(sm_pt234),
                'pt454': _to_out_pt(sm_pt454),
                'pt11': _to_out_pt(sm_pt11),
                'pt12': _to_out_pt(sm_pt12),
                'pose_nose': _to_out_pt(sm_pose_nose),
                'neck_anchor': _to_out_pt(sm_neck_anchor),
            },
            # 정밀 3D 좌표 (추가 분석 및 확장용)
            'points_3d': {
                'pt1': sm_pt1,
                'pt234': sm_pt234,
                'pt454': sm_pt454,
                'pt11': sm_pt11,
                'pt12': sm_pt12,
                'pose_nose': sm_pose_nose,
                'neck_anchor': sm_neck_anchor,
            },
            # 스무딩된 좌표 기반 자세 평가 지표 (가상 목 기저 앵커 상대 기하 편차 산출)
            'metrics_raw': {
                'curr_face_width': math.hypot(sm_pt234[0] - sm_pt454[0], sm_pt234[1] - sm_pt454[1]),
                'curr_face_center_x': (sm_pt234[0] + sm_pt454[0]) / 2.0,
                'curr_sh_dist': math.hypot(sm_pt11[0] - sm_pt12[0], sm_pt11[1] - sm_pt12[1]),
                'curr_neck_drop': sm_neck_anchor[1] - sm_pose_nose[1],
                'curr_sh_tilt': abs(left_screen_sh[1] - right_screen_sh[1]),
                'curr_sh_tilt_signed': left_screen_sh[1] - right_screen_sh[1],
                'neck_anchor_x': sm_neck_anchor[0],
                'neck_anchor_y': sm_neck_anchor[1],
                'neck_anchor_z': sm_neck_anchor[2],
                'nose_x': sm_pt1[0],
                'nose_y': sm_pt1[1],
                'nose_z': sm_pt1[2],
                'pose_nose_z': sm_pose_nose[2],
                'sh_center_z': sm_neck_anchor[2],
                'neck_z_forward': sm_neck_anchor[2] - sm_pose_nose[2],
            }
        }
        if primary_face is not None and not ear_clamped:
            curr_fw = output['metrics_raw']['curr_face_width']
            curr_fcx = output['metrics_raw']['curr_face_center_x']
            if curr_fw > 20.0 and abs(sm_pt1[0] - curr_fcx) <= (curr_fw * 0.18):
                if self.prev_face_width is not None and self.prev_face_width > 20.0:
                    self.prev_face_width = self.prev_face_width * 0.82 + curr_fw * 0.18
                else:
                    self.prev_face_width = curr_fw
        self.last_valid_output = output
        self.last_valid_time = curr_time
        return output

    def close(self):
        with self._lock:
            self.rtmpose_session = None
            self.rtmpose_net = None
            self.rtmpose_out_names = None
            for attr in ('pose_landmarker', '_masked_pose_landmarker', 'pose', 'face_mesh'):
                obj = getattr(self, attr, None)
                if obj is not None:
                    try:
                        obj.close()
                    except Exception:
                        pass
                    setattr(self, attr, None)
            self.reset_person_lock()
