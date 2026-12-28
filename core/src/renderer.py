import cv2
import numpy as np

class DualViewRenderer:
    """
    유저 전용 실시간 자세 모니터링 렌더러.
    - 단일 CAM 뷰(웹캠 실사 화면) 기본 지원
    - 관절 포인트(스켈레톤 선 및 포인트) On/Off 토글 지원
    - 화면 상단 타이틀 및 HUD 텍스트 오버레이 미표출 (자세 상태 테두리만 유지)
    - 가로 오토 센터링 (줌 인/아웃·세로 이동 없이 고정 배율에서 좌우 팬만 수행)
    """
    def __init__(self):
        self._smooth_cx = None
        self._missing_frames = 0
        self._fixed_scale = 1.18

    def _update_framing(self, w: int, h: int, landmarks_data):
        points = (
            landmarks_data.get('points')
            if isinstance(landmarks_data, dict) and landmarks_data.get('is_tracking_ok')
            else None
        )
        has_user = isinstance(points, dict) and ('pt1' in points) and (('neck_anchor' in points) or ('pt2' in points))

        was_uninitialized = (self._smooth_cx is None)

        if has_user:
            nose_pt = points['pt1']
            neck_pt = points.get('neck_anchor') or points.get('pt2') or nose_pt
            target_cx = 0.65 * float(neck_pt[0]) + 0.35 * float(nose_pt[0])
            self._missing_frames = 0

            if was_uninitialized:
                self._smooth_cx = target_cx
            else:
                dx = target_cx - self._smooth_cx
                deadzone_px = 10.0 * (float(w) / 640.0) if w > 0 else 10.0
                alpha_x = 0.008 if abs(dx) <= deadzone_px else 0.06
                self._smooth_cx += dx * alpha_x
        else:
            self._missing_frames += 1
            if was_uninitialized:
                self._smooth_cx = w * 0.5
            elif self._missing_frames > 45:
                self._smooth_cx += (w * 0.5 - self._smooth_cx) * 0.04

        scale = self._fixed_scale
        crop_w = float(w) / scale
        crop_h = float(h) / scale
        x0 = max(0.0, min(float(w) - crop_w, self._smooth_cx - crop_w * 0.5))
        y0 = (float(h) - crop_h) * 0.5
        return x0, y0, scale

    @staticmethod
    def _warp_frame(frame, x0: float, y0: float, scale: float, w: int, h: int):
        M = np.float32([[scale, 0.0, -x0 * scale], [0.0, scale, -y0 * scale]])
        return cv2.warpAffine(frame, M, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)

    @staticmethod
    def _transform_points(points: dict, x0: float, y0: float, scale: float):
        transformed = {}
        for k, pt in points.items():
            if isinstance(pt, (tuple, list)) and len(pt) >= 2:
                transformed[k] = (
                    int(round((float(pt[0]) - x0) * scale)),
                    int(round((float(pt[1]) - y0) * scale)),
                )
        return transformed

    def render(
        self,
        frame,
        view_mode="CAM",
        landmarks_data=None,
        status_texts=None,
        status_color=(0, 255, 0),
        show_landmarks=True,
        pitch_threshold=9.0
    ):
        h, w, c = frame.shape
        x0, y0, scale = self._update_framing(w, h, landmarks_data)
        raw_pts = landmarks_data.get('points') if isinstance(landmarks_data, dict) else None
        pts = self._transform_points(raw_pts, x0, y0, scale) if isinstance(raw_pts, dict) else None

        # 뷰 모드에 따른 캔버스 생성 (기본: CAM 웹캠 실사 화면 + 스마트 오토 센터링)
        if view_mode == "SKELETON":
            canvas = np.zeros((h, w, c), dtype=np.uint8)
        elif view_mode == "DUAL":
            cam_canvas = self._warp_frame(frame, x0, y0, scale, w, h)
            skel_canvas = np.zeros((h, w, c), dtype=np.uint8)
            if show_landmarks and pts:
                self._draw_skeleton(cam_canvas, pts)
                self._draw_skeleton(skel_canvas, pts)
            return cv2.hconcat([cam_canvas, skel_canvas])
        else:
            # 뷰모드 2번: 단일 CAM 웹캠 뷰
            canvas = self._warp_frame(frame, x0, y0, scale, w, h)

        # 1. 관절 포인트 및 스켈레톤 선 렌더링 (show_landmarks=True 일 때만)
        if show_landmarks and pts:
            self._draw_skeleton(canvas, pts)

        # 2. 영상 외곽 테두리에 현재 상태 색상(초록: 정상 / 주황: 주의 버퍼링 / 빨강: 불량 확정) 표시 (미보정 회색일 때는 생략)
        if status_color != (180, 180, 180):
            border_thickness = max(10, int(round(10 * (float(w) / 640.0))))
            cv2.rectangle(canvas, (0, 0), (w - 1, h - 1), status_color, border_thickness)

        return canvas

    def _draw_skeleton(self, canvas, points):
        """실제 감지된 관절 포인트(코, 귀, 어깨) 및 스켈레톤 연결선 렌더링"""
        pt1, pt234, pt454 = points['pt1'], points['pt234'], points['pt454']
        pt11, pt12 = points['pt11'], points['pt12']
        scale_ratio = float(canvas.shape[1]) / 640.0 if canvas.shape[1] > 0 else 1.0
        line_thick = max(2, int(round(2 * scale_ratio)))
        pt_radius = max(4, int(round(4 * scale_ratio)))
        
        lines = (
            (pt234, pt1, (0, 255, 255), line_thick),
            (pt1, pt454, (0, 255, 255), line_thick),
            (pt1, pt11, (255, 255, 255), line_thick),
            (pt1, pt12, (255, 255, 255), line_thick),
            (pt11, pt12, (255, 255, 255), line_thick),
        )
        
        for p1, p2, color, thick in lines:
            cv2.line(canvas, p1, p2, color, thick)
        for pt in (pt1, pt234, pt454, pt11, pt12):
            cv2.circle(canvas, pt, pt_radius, (0, 0, 255), -1)
