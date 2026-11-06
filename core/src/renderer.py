import cv2
import numpy as np

class DualViewRenderer:
    """
    유저 전용 실시간 자세 모니터링 렌더러.
    - 단일 CAM 뷰(웹캠 실사 화면) 기본 지원
    - 관절 포인트(스켈레톤 선 및 포인트) On/Off 토글 지원
    - 대형 자세 점수 및 버퍼 카운트다운 HUD 표출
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
        pitch_threshold=15.0
    ):
        h, w, c = frame.shape
        
        # 뷰 모드에 따른 캔버스 생성 (기본: CAM 웹캠 실사 화면)
        if view_mode == "SKELETON":
            canvas = np.zeros((h, w, c), dtype=np.uint8)
            title = "ANALYSIS & PRIVACY VIEW"
        elif view_mode == "DUAL":
            cam_canvas = frame.copy()
            skel_canvas = np.zeros((h, w, c), dtype=np.uint8)
            # DUAL 모드 호환 지원
            if show_landmarks and landmarks_data and landmarks_data.get('points'):
                self._draw_skeleton(cam_canvas, landmarks_data['points'])
                self._draw_skeleton(skel_canvas, landmarks_data['points'])
            self._draw_hud(skel_canvas, status_texts, status_color, show_landmarks, pitch_threshold)
            cv2.putText(cam_canvas, "CAM VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
            cv2.putText(skel_canvas, "SKELETON VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
            return cv2.hconcat([cam_canvas, skel_canvas])
        else:
            # 뷰모드 2번: 단일 CAM 웹캠 뷰 (유저 친화적 기본 모드 - 불필요한 복사 제거로 메모리/CPU 절감)
            canvas = frame
            title = "SCV-CORE Posture Monitor"

        # 상단 타이틀 표출
        cv2.putText(canvas, title, (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
        
        # 1. 관절 포인트 및 스켈레톤 선 렌더링 (show_landmarks=True 일 때만)
        if show_landmarks and landmarks_data and landmarks_data.get('points'):
            self._draw_skeleton(canvas, landmarks_data['points'])
                
        # 2. HUD 정보창 렌더링 (자세 점수, 상태, 버퍼 카운트다운, 실시간 각도)
        self._draw_hud(canvas, status_texts, status_color, show_landmarks, pitch_threshold)

        # 3. 영상 외곽 테두리에 현재 상태 색상(초록: 정상 / 주황: 주의 버퍼링 / 빨강: 불량 확정) 표시 (미보정 회색일 때는 생략)
        if status_color != (180, 180, 180):
            border_thickness = 10
            cv2.rectangle(canvas, (0, 0), (w - 1, h - 1), status_color, border_thickness)
        
        return canvas

    def _draw_skeleton(self, canvas, points):
        """실제 감지된 관절 포인트(코, 귀, 어깨) 및 스켈레톤 연결선 렌더링"""
        pt1, pt234, pt454 = points['pt1'], points['pt234'], points['pt454']
        pt11, pt12 = points['pt11'], points['pt12']
        
        lines = [
            (pt234, pt1, (0, 255, 255), 2),
            (pt1, pt454, (0, 255, 255), 2),
            (pt1, pt11, (255, 255, 255), 2),
            (pt1, pt12, (255, 255, 255), 2),
            (pt11, pt12, (255, 255, 255), 2)
        ]
        
        for p1, p2, color, thick in lines:
            cv2.line(canvas, p1, p2, color, thick)
        for pt in [pt1, pt234, pt454, pt11, pt12]:
            cv2.circle(canvas, pt, 4, (0, 0, 255), -1)

    def _draw_hud(self, canvas, status_texts, status_color, show_landmarks, pitch_threshold=15.0):
        """HUD 정보창 렌더링"""
        text_list = [status_texts] if isinstance(status_texts, str) else (status_texts or []).copy()
        
        # 관절 포인트 On/Off 상태 가이드 라인 추가
        pts_label = "ON" if show_landmarks else "OFF"
        text_list.append(f"Joint Points: {pts_label} (Toggle: 's')")
        
        box_h = max(200, 50 + len(text_list) * 25 + 12)
        cv2.rectangle(canvas, (10, 45), (320, box_h), (25, 25, 25), -1)
        cv2.rectangle(canvas, (10, 45), (320, box_h), status_color, 2)
        
        y_pos = 75
        for i, text in enumerate(text_list):
            if text.startswith("SCORE:"):
                # 점수 대형 폰트 강조
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.75, status_color, 2, cv2.LINE_AA)
                y_pos += 30
            elif text.startswith("Sensor Angle:"):
                # 실시간 각도(Sensor Angle) 강조 색상 표출 (정상: 에메랄드, 임계 초과: 레드, 미연결: 중립 회색)
                angle_color = (195, 195, 195)
                if "--.-" not in text:
                    try:
                        num_str = text.replace("Sensor Angle:", "").replace("deg", "").strip()
                        angle_val = float(num_str)
                        th = float(pitch_threshold) if pitch_threshold else 15.0
                        angle_color = (90, 90, 255) if abs(angle_val) >= th else (110, 240, 130)
                    except (ValueError, TypeError):
                        angle_color = (220, 220, 220)
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.47, angle_color, 1, cv2.LINE_AA)
                y_pos += 24
            elif "Joint Points:" in text:
                # 관절 포인트 상태 표시
                badge_color = (0, 255, 128) if show_landmarks else (180, 180, 180)
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.43, badge_color, 1, cv2.LINE_AA)
                y_pos += 22
            else:
                line_color = status_color if i <= 2 else (210, 210, 210)
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.45, line_color, 1, cv2.LINE_AA)
                y_pos += 24
