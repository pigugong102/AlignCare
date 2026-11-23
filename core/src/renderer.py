import cv2
import numpy as np

class DualViewRenderer:
    """
    유저 전용 실시간 자세 모니터링 렌더러.
    - 단일 CAM 뷰(웹캠 실사 화면) 기본 지원
    - 관절 포인트(스켈레톤 선 및 포인트) On/Off 토글 지원
    - 화면 상단 타이틀 및 HUD 텍스트 오버레이 미표출 (자세 상태 테두리만 유지)
    """
    def __init__(self):
        pass
        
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
        
        # 뷰 모드에 따른 캔버스 생성 (기본: CAM 웹캠 실사 화면)
        if view_mode == "SKELETON":
            canvas = np.zeros((h, w, c), dtype=np.uint8)
        elif view_mode == "DUAL":
            cam_canvas = frame.copy()
            skel_canvas = np.zeros((h, w, c), dtype=np.uint8)
            # DUAL 모드 호환 지원
            if show_landmarks and landmarks_data and landmarks_data.get('points'):
                self._draw_skeleton(cam_canvas, landmarks_data['points'])
                self._draw_skeleton(skel_canvas, landmarks_data['points'])
            return cv2.hconcat([cam_canvas, skel_canvas])
        else:
            # 뷰모드 2번: 단일 CAM 웹캠 뷰 (유저 친화적 기본 모드 - 불필요한 복사 제거로 메모리/CPU 절감)
            canvas = frame
        
        # 1. 관절 포인트 및 스켈레톤 선 렌더링 (show_landmarks=True 일 때만)
        if show_landmarks and landmarks_data and landmarks_data.get('points'):
            self._draw_skeleton(canvas, landmarks_data['points'])

        # 2. 영상 외곽 테두리에 현재 상태 색상(초록: 정상 / 주황: 주의 버퍼링 / 빨강: 불량 확정) 표시 (미보정 회색일 때는 생략)
        if status_color != (180, 180, 180):
            border_thickness = 10
            cv2.rectangle(canvas, (0, 0), (w - 1, h - 1), status_color, border_thickness)
        
        return canvas

    def _draw_skeleton(self, canvas, points):
        """실제 감지된 관절 포인트(코, 귀, 어깨) 및 스켈레톤 연결선 렌더링"""
        pt1, pt234, pt454 = points['pt1'], points['pt234'], points['pt454']
        pt11, pt12 = points['pt11'], points['pt12']
        
        lines = (
            (pt234, pt1, (0, 255, 255), 2),
            (pt1, pt454, (0, 255, 255), 2),
            (pt1, pt11, (255, 255, 255), 2),
            (pt1, pt12, (255, 255, 255), 2),
            (pt11, pt12, (255, 255, 255), 2),
        )
        
        for p1, p2, color, thick in lines:
            cv2.line(canvas, p1, p2, color, thick)
        for pt in (pt1, pt234, pt454, pt11, pt12):
            cv2.circle(canvas, pt, 4, (0, 0, 255), -1)
