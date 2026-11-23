import os
import sys
import types
import time
import math
import shutil
import threading
import cv2

# MediaPipe(drawing_utils.py)가 사용하지 않는 3D 차트 함수(plot_landmarks) 때문에
# 최상단에서 matplotlib.pyplot을 강제 import하는 현상 우회 (메모리 절약 및 PyInstaller 경량화 호환)
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))

import mediapipe as mp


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
    ONE_EURO_MIN_CUTOFF,
    ONE_EURO_BETA,
    ONE_EURO_D_CUTOFF,
)

class HybridTracker:
    _POSE_NOSE = 0
    _POSE_LEFT_EAR = 7
    _POSE_RIGHT_EAR = 8
    _POSE_LEFT_SHOULDER = 11
    _POSE_RIGHT_SHOULDER = 12

    def __init__(self, filter_method=FILTER_METHOD, alpha=SMOOTHING_ALPHA):
        self._lock = threading.RLock()
        self.mp_pose = mp.solutions.pose
        self.mp_face_mesh = mp.solutions.face_mesh
        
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
            min_detection_confidence=0.5,
            min_tracking_confidence=0.5,
        )
        
        # 랜드마크 노이즈 및 Jitter 방지용 스무딩 필터 초기화
        self.landmark_filter = LandmarkFilter(
            method=filter_method,
            alpha=alpha,
            min_cutoff=ONE_EURO_MIN_CUTOFF,
            beta=ONE_EURO_BETA,
            d_cutoff=ONE_EURO_D_CUTOFF
        )

        # 주 사용자 공간 락온(Spatial Lock) 및 타인 진입 시 관절점 점프 방지 상태
        self.prev_neck_anchor = None
        self.prev_nose = None
        self.prev_sh_dist = None
        self.prev_face_width = None
        self.calib_anchor = None
        self.calib_sh_dist = None
        self.last_valid_output = None
        self.last_valid_time = 0.0
        self.intruder_reject_count = 0
        
    def reset_filter(self):
        """필터 버퍼 초기화"""
        with self._lock:
            self.landmark_filter.reset()

    def reset_person_lock(self):
        """주 사용자 공간 락온 및 필터 전체 초기화 (영점 초기화 또는 카메라 변경 시 호출)"""
        with self._lock:
            self.landmark_filter.reset()
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            self.prev_face_width = None
            self.calib_anchor = None
            self.calib_sh_dist = None
            self.last_valid_output = None
            self.last_valid_time = 0.0
            self.intruder_reject_count = 0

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

        # 장시간(1.5초 이상) 주 사용자가 사라진 경우: 영점 사용자 포함 연속 추적 히스토리 해제하여 재인식 허용
        if self.intruder_reject_count > 45:
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            self.landmark_filter.reset()
        return {'is_tracking_ok': False}
        
    def process(self, frame):
        with self._lock:
            return self._process_locked(frame)

    def _process_locked(self, frame):
        h, w, _ = frame.shape
        curr_time = time.monotonic()

        # MediaPipe 추론 최적화
        frame.flags.writeable = False
        frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        
        results_pose = self.pose.process(frame_rgb)
        results_face = self.face_mesh.process(frame_rgb)
        frame.flags.writeable = True
        
        # 1. 몸통(Pose) 감지 실패 시: 카메라 화각에 사람 몸통 자체가 완전히 사라진 상태 -> None 반환
        if not results_pose.pose_landmarks:
            self.landmark_filter.reset()
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            return None
            
        pose_lms = results_pose.pose_landmarks.landmark
        nose_lm = pose_lms[self._POSE_NOSE]
        sh_l_lm = pose_lms[self._POSE_LEFT_SHOULDER]
        sh_r_lm = pose_lms[self._POSE_RIGHT_SHOULDER]

        # 양쪽 어깨의 가시성 및 화면 내 존재 여부 확인 (몸통 완전 이탈 vs 착석 중 고개 숙임 구분)
        shoulders_in_frame = (
            sh_l_lm.visibility > 0.35 and -0.1 <= sh_l_lm.x <= 1.1 and -0.1 <= sh_l_lm.y <= 1.15
            and sh_r_lm.visibility > 0.35 and -0.1 <= sh_r_lm.x <= 1.1 and -0.1 <= sh_r_lm.y <= 1.15
        )
        if not shoulders_in_frame:
            # 어깨/몸통까지 화면에서 완전히 벗어난 경우 -> 자리 비움 카운트를 위해 None 반환
            self.landmark_filter.reset()
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            return None

        is_tracking_ok = (nose_lm.visibility > 0.30 and sh_l_lm.visibility > 0.30 and sh_r_lm.visibility > 0.30)
        if not is_tracking_ok:
            self.landmark_filter.reset()
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            return {'is_tracking_ok': False, 'is_body_present': True}
            
        raw_pt11 = (float(sh_l_lm.x * w), float(sh_l_lm.y * h), float(sh_l_lm.z * w))   # Pose 좌측 어깨
        raw_pt12 = (float(sh_r_lm.x * w), float(sh_r_lm.y * h), float(sh_r_lm.z * w))  # Pose 우측 어깨
        raw_pose_nose = (float(nose_lm.x * w), float(nose_lm.y * h), float(nose_lm.z * w))  # Pose 코

        raw_neck_anchor = (
            (raw_pt11[0] + raw_pt12[0]) / 2.0,
            (raw_pt11[1] + raw_pt12[1]) / 2.0,
            (raw_pt11[2] + raw_pt12[2]) / 2.0,
        )
        raw_sh_dist = math.hypot(raw_pt11[0] - raw_pt12[0], raw_pt11[1] - raw_pt12[1])
        if raw_sh_dist < 20.0:
            return None

        # 어깨(몸통)는 정상 감지되었으나 고개를 푹 숙여 얼굴(FaceMesh)만 가려진 경우:
        # Pose 코와 귀(또는 이전 얼굴 너비 기반 가상 귀)로 폴백하여 추적을 유지한다.
        if not results_face.multi_face_landmarks:
            if nose_lm.visibility <= 0.35:
                self.landmark_filter.reset()
                self.prev_neck_anchor = None
                self.prev_nose = None
                self.prev_sh_dist = None
                return {
                    'is_tracking_ok': False,
                    'is_body_present': True,
                    'is_head_bowed_down': True
                }
            raw_pt1 = raw_pose_nose
            ear_l_lm = pose_lms[self._POSE_LEFT_EAR]
            ear_r_lm = pose_lms[self._POSE_RIGHT_EAR]
            if ear_l_lm.visibility > 0.25 and ear_r_lm.visibility > 0.25:
                raw_pt234 = (float(ear_l_lm.x * w), float(ear_l_lm.y * h), float(ear_l_lm.z * w))
                raw_pt454 = (float(ear_r_lm.x * w), float(ear_r_lm.y * h), float(ear_r_lm.z * w))
            else:
                half_w = (
                    (self.prev_face_width * 0.5)
                    if (self.prev_face_width is not None and self.prev_face_width > 20.0)
                    else (raw_sh_dist * 0.22)
                )
                raw_pt234 = (raw_pose_nose[0] - half_w, raw_pose_nose[1], raw_pose_nose[2])
                raw_pt454 = (raw_pose_nose[0] + half_w, raw_pose_nose[1], raw_pose_nose[2])
        else:
            # 2. 다중 얼굴 중 주 사용자(Pose 코 및 이전 추적 위치)와 가장 일치하는 얼굴 선택
            best_face_lms = None
            best_face_score = float('inf')
            for candidate_face in results_face.multi_face_landmarks:
                c_nose = candidate_face.landmark[1]
                c_nose_x = float(c_nose.x * w)
                c_nose_y = float(c_nose.y * h)
                dist_to_pose = math.hypot(c_nose_x - raw_pose_nose[0], c_nose_y - raw_pose_nose[1])
                if self.prev_nose is not None:
                    dist_to_prev = math.hypot(c_nose_x - self.prev_nose[0], c_nose_y - self.prev_nose[1])
                    score = dist_to_pose * 0.5 + dist_to_prev * 0.5
                else:
                    score = dist_to_pose
                if score < best_face_score:
                    best_face_score = score
                    best_face_lms = candidate_face.landmark

            if best_face_lms is None:
                return None

            # 원시(raw) 3D 좌표 추출 (핵심 사용 랜드마크만 추출)
            f_lm1 = best_face_lms[1]
            f_lm234 = best_face_lms[234]
            f_lm454 = best_face_lms[454]
            raw_pt1 = (float(f_lm1.x * w), float(f_lm1.y * h), float(f_lm1.z * w))          # FaceMesh 코끝
            raw_pt234 = (float(f_lm234.x * w), float(f_lm234.y * h), float(f_lm234.z * w))  # FaceMesh 좌측 귀/볼
            raw_pt454 = (float(f_lm454.x * w), float(f_lm454.y * h), float(f_lm454.z * w))  # FaceMesh 우측 귀/볼

        # 3. [타인 진입 방어 1단계] FaceMesh 얼굴과 Pose 상체의 동일 인물 정합성 검증
        # 다른 사람이 앵글에 들어와 FaceMesh와 Pose가 서로 다른 사람을 잡은 경우 즉시 차단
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

        # 4. [타인 진입 방어 2단계] 프레임 간 공간 연속성 및 영점 사용자 영역 이탈(점프) 검증
        if self.prev_neck_anchor is not None and self.prev_nose is not None and self.prev_sh_dist is not None:
            anchor_jump = math.hypot(
                raw_neck_anchor[0] - self.prev_neck_anchor[0],
                raw_neck_anchor[1] - self.prev_neck_anchor[1]
            )
            sh_scale_jump = abs(raw_sh_dist - self.prev_sh_dist) / max(1e-5, self.prev_sh_dist)
            max_allowed_jump = max(w * 0.16, self.prev_sh_dist * 0.60)

            if anchor_jump > max_allowed_jump or sh_scale_jump > 0.42:
                return self._hold_or_reject_on_intruder(curr_time)

        if self.calib_anchor is not None and self.calib_sh_dist is not None:
            dist_from_calib = math.hypot(
                raw_neck_anchor[0] - self.calib_anchor[0],
                raw_neck_anchor[1] - self.calib_anchor[1]
            )
            calib_scale_diff = abs(raw_sh_dist - self.calib_sh_dist) / max(1e-5, self.calib_sh_dist)
            # 영점 보정된 주 사용자의 좌석 영역을 크게 벗어난 다른 사람의 관절점은 무시
            if dist_from_calib > max(w * 0.30, self.calib_sh_dist * 1.15) or calib_scale_diff > 0.55:
                return self._hold_or_reject_on_intruder(curr_time)
        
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
            self.landmark_filter.reset()
            self.prev_neck_anchor = None
            self.prev_nose = None
            self.prev_sh_dist = None
            return {'is_tracking_ok': True, 'is_out_of_bounds': True, 'is_body_present': True}
            
        # 5. 정상 주 사용자 확인 완료 -> 공간 락온 상태 갱신 및 스무딩 필터 적용
        self.intruder_reject_count = 0
        self.prev_neck_anchor = (raw_neck_anchor[0], raw_neck_anchor[1])
        self.prev_nose = (raw_pt1[0], raw_pt1[1])
        self.prev_sh_dist = raw_sh_dist

        sm_pt1 = self.landmark_filter.filter_point('pt1', raw_pt1, curr_time)
        sm_pt234 = self.landmark_filter.filter_point('pt234', raw_pt234, curr_time)
        sm_pt454 = self.landmark_filter.filter_point('pt454', raw_pt454, curr_time)
        sm_pt11 = self.landmark_filter.filter_point('pt11', raw_pt11, curr_time)
        sm_pt12 = self.landmark_filter.filter_point('pt12', raw_pt12, curr_time)
        sm_pose_nose = self.landmark_filter.filter_point('pose_nose', raw_pose_nose, curr_time)

        # 가상 목 기저 좌표(Virtual Neck Anchor): 이미 스무딩된 좌우 어깨의 중점으로 즉시 합성 (중복 필터링 제거)
        sm_neck_anchor = (
            (sm_pt11[0] + sm_pt12[0]) / 2.0,
            (sm_pt11[1] + sm_pt12[1]) / 2.0,
            (sm_pt11[2] + sm_pt12[2]) / 2.0,
        )
        # 좌우 반전(거울 모드) 영상에서 화면 좌측(사용자 실제 왼쪽 어깨)과 화면 우측(사용자 실제 오른쪽 어깨) 분리
        left_screen_sh = sm_pt11 if sm_pt11[0] <= sm_pt12[0] else sm_pt12
        right_screen_sh = sm_pt12 if sm_pt11[0] <= sm_pt12[0] else sm_pt11
        
        output = {
            'is_tracking_ok': True,
            'is_out_of_bounds': False,
            'is_intruder_rejected': False,
            # 렌더링용 정수형 2D 좌표
            'points': {
                'pt1': (int(round(sm_pt1[0])), int(round(sm_pt1[1]))),
                'pt2': (int(round(sm_neck_anchor[0])), int(round(sm_neck_anchor[1]))),
                'pt234': (int(round(sm_pt234[0])), int(round(sm_pt234[1]))),
                'pt454': (int(round(sm_pt454[0])), int(round(sm_pt454[1]))),
                'pt11': (int(round(sm_pt11[0])), int(round(sm_pt11[1]))),
                'pt12': (int(round(sm_pt12[0])), int(round(sm_pt12[1]))),
                'pose_nose': (int(round(sm_pose_nose[0])), int(round(sm_pose_nose[1]))),
                'neck_anchor': (int(round(sm_neck_anchor[0])), int(round(sm_neck_anchor[1]))),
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
                'nose_z': sm_pt1[2],
                'pose_nose_z': sm_pose_nose[2],
                'sh_center_z': sm_neck_anchor[2],
                'neck_z_forward': sm_neck_anchor[2] - sm_pose_nose[2],
            }
        }
        self.prev_face_width = output['metrics_raw']['curr_face_width']
        self.last_valid_output = output
        self.last_valid_time = curr_time
        return output
        
    def close(self):
        with self._lock:
            self.pose.close()
            self.face_mesh.close()
            self.reset_person_lock()
