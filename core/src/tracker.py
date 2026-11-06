import sys
import types
import time
import math
import cv2

# MediaPipe(drawing_utils.py)가 사용하지 않는 3D 차트 함수(plot_landmarks) 때문에
# 최상단에서 matplotlib.pyplot을 강제 import하는 현상 우회 (메모리 절약 및 PyInstaller 경량화 호환)
sys.modules.setdefault("matplotlib", types.ModuleType("matplotlib"))
sys.modules.setdefault("matplotlib.pyplot", types.ModuleType("matplotlib.pyplot"))

import mediapipe as mp
from src.filter import LandmarkFilter
from src.config import (
    FILTER_METHOD,
    SMOOTHING_ALPHA,
    ONE_EURO_MIN_CUTOFF,
    ONE_EURO_BETA,
    ONE_EURO_D_CUTOFF,
)

class HybridTracker:
    def __init__(self, filter_method=FILTER_METHOD, alpha=SMOOTHING_ALPHA):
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
        
        self.face_mesh = self.mp_face_mesh.FaceMesh(
            max_num_faces=1,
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
        
    def reset_filter(self):
        """필터 버퍼 초기화"""
        self.landmark_filter.reset()
        
    def process(self, frame):
        h, w, c = frame.shape
        # MediaPipe 추론 최적화
        frame.flags.writeable = False
        frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        
        results_pose = self.pose.process(frame_rgb)
        results_face = self.face_mesh.process(frame_rgb)
        frame.flags.writeable = True
        
        # 1. 사람 감지 실패 시 필터 리셋 및 None 반환
        if not results_pose.pose_landmarks or not results_face.multi_face_landmarks:
            self.landmark_filter.reset()
            return None
            
        pose_lms = results_pose.pose_landmarks.landmark
        face_lms = results_face.multi_face_landmarks[0].landmark
        
        req_pose_lms = [
            pose_lms[self.mp_pose.PoseLandmark.LEFT_SHOULDER.value],
            pose_lms[self.mp_pose.PoseLandmark.RIGHT_SHOULDER.value],
        ]
        is_tracking_ok = all(lm.visibility > 0.5 for lm in req_pose_lms)
        if not is_tracking_ok:
            self.landmark_filter.reset()
            return {'is_tracking_ok': False}
            
        def get_pose_coords(landmark_id):
            lm = pose_lms[landmark_id.value]
            return float(lm.x * w), float(lm.y * h), float(lm.z * w)
            
        def get_face_coords(pt_idx):
            lm = face_lms[pt_idx]
            return float(lm.x * w), float(lm.y * h), float(lm.z * w)
            
        # 원시(raw) 3D 좌표 추출 (핵심 사용 랜드마크만 추출)
        raw_pt1 = get_face_coords(1)      # FaceMesh 코끝
        raw_pt234 = get_face_coords(234)  # FaceMesh 좌측 귀/볼
        raw_pt454 = get_face_coords(454)  # FaceMesh 우측 귀/볼
        
        raw_pt11 = get_pose_coords(self.mp_pose.PoseLandmark.LEFT_SHOULDER)   # Pose 좌측 어깨
        raw_pt12 = get_pose_coords(self.mp_pose.PoseLandmark.RIGHT_SHOULDER)  # Pose 우측 어깨
        raw_pose_nose = get_pose_coords(self.mp_pose.PoseLandmark.NOSE)       # Pose 코
        
        # 화면 이탈 판정 (원시 좌표 기준 마진 체크)
        margin_x, margin_y = int(w * 0.05), int(h * 0.05)
        is_out_of_bounds = (
            raw_pt1[1] < margin_y
            or raw_pt11[1] > (h - margin_y)
            or raw_pt12[1] > (h - margin_y)
            or raw_pt11[0] < margin_x
            or raw_pt12[0] > (w - margin_x)
        )
        if is_out_of_bounds:
            self.landmark_filter.reset()
            return {'is_tracking_ok': True, 'is_out_of_bounds': True}
            
        # 2. 좌표 스무딩 필터 적용 (Jitter 및 픽셀 노이즈 제거)
        curr_time = time.time()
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
        
        return {
            'is_tracking_ok': True,
            'is_out_of_bounds': False,
            # 렌더링용 정수형 2D 좌표
            'points': {
                'pt1': (int(round(sm_pt1[0])), int(round(sm_pt1[1]))),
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
        
    def close(self):
        self.pose.close()
        self.face_mesh.close()
        self.landmark_filter.reset()
