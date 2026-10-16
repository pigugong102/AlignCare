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
        show_landmarks=True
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
            self._draw_hud(skel_canvas, status_texts, status_color, show_landmarks)
            cv2.putText(cam_canvas, "CAM VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
            cv2.putText(skel_canvas, "SKELETON VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
            return cv2.hconcat([cam_canvas, skel_canvas])
        else:
            # 뷰모드 2번: 단일 CAM 웹캠 뷰 (유저 친화적 기본 모드)
            canvas = frame.copy()
            title = "SCV-CORE Posture Monitor"

        h, w = canvas.shape[:2]
        is_hd = w >= 900

        # 상단 타이틀 표출
        title_scale = 0.7 if is_hd else 0.52
        title_y = 32 if is_hd else 22
        cv2.putText(canvas, title, (15, title_y), cv2.FONT_HERSHEY_SIMPLEX, title_scale, (255, 255, 255), 2, cv2.LINE_AA)
        
        # 1. 관절 포인트 및 스켈레톤 선 렌더링 (show_landmarks=True 일 때만)
        if show_landmarks and landmarks_data and landmarks_data.get('points'):
            self._draw_skeleton(canvas, landmarks_data['points'], is_hd=is_hd)
                
        # 2. HUD 정보창 렌더링 (자세 점수, 상태, 버퍼 카운트다운)
        self._draw_hud(canvas, status_texts, status_color, show_landmarks, is_hd=is_hd)
        
        return canvas

    def _draw_skeleton(self, canvas, points, is_hd=True):
        """관절 포인트(코, 귀, 어깨) 및 스켈레톤 연결선 렌더링"""
        pt1, pt234, pt454 = points['pt1'], points['pt234'], points['pt454']
        pt11, pt12 = points['pt11'], points['pt12']
        
        radius = 5 if is_hd else 4
        thick = 2
        lines = [
            (pt234, pt1, (0, 255, 255), thick),
            (pt1, pt454, (0, 255, 255), thick),
            (pt1, pt11, (255, 255, 255), thick),
            (pt1, pt12, (255, 255, 255), thick),
            (pt11, pt12, (255, 255, 255), thick)
        ]
        
        for p1, p2, color, t in lines:
            cv2.line(canvas, p1, p2, color, t)
        for pt in [pt1, pt234, pt454, pt11, pt12]:
            cv2.circle(canvas, pt, radius, (0, 0, 255), -1)

    def _draw_hud(self, canvas, status_texts, status_color, show_landmarks, is_hd=True):
        """HUD 정보창 렌더링 (해상도 반응형)"""
        text_list = [status_texts] if isinstance(status_texts, str) else (status_texts or []).copy()
        
        # 관절 포인트 On/Off 상태 가이드 라인 추가
        pts_label = "ON" if show_landmarks else "OFF"
        text_list.append(f"Joint Points: {pts_label} (Toggle: 's')")
        
        box_w = 380 if is_hd else 260
        box_x = 15 if is_hd else 10
        box_y = 50 if is_hd else 32
        line_step = 26 if is_hd else 19
        box_h = max(220 if is_hd else 160, box_y + 10 + len(text_list) * line_step + 6)
        
        cv2.rectangle(canvas, (box_x, box_y), (box_x + box_w, box_h), (25, 25, 25), -1)
        cv2.rectangle(canvas, (box_x, box_y), (box_x + box_w, box_h), status_color, 2)
        
        y_pos = box_y + (32 if is_hd else 22)
        score_scale = 0.8 if is_hd else 0.60
        sub_scale = 0.48 if is_hd else 0.38
        body_scale = 0.50 if is_hd else 0.40
        
        for i, text in enumerate(text_list):
            if text.startswith("SCORE:"):
                # 점수 대형 폰트 강조
                cv2.putText(canvas, text, (box_x + 10, y_pos), cv2.FONT_HERSHEY_SIMPLEX, score_scale, status_color, 2, cv2.LINE_AA)
                y_pos += (32 if is_hd else 22)
            elif "Joint Points:" in text:
                # 관절 포인트 상태 표시
                badge_color = (0, 255, 128) if show_landmarks else (180, 180, 180)
                cv2.putText(canvas, text, (box_x + 10, y_pos), cv2.FONT_HERSHEY_SIMPLEX, sub_scale, badge_color, 1, cv2.LINE_AA)
                y_pos += (24 if is_hd else 17)
            else:
                line_color = status_color if i <= 2 else (210, 210, 210)
                cv2.putText(canvas, text, (box_x + 10, y_pos), cv2.FONT_HERSHEY_SIMPLEX, body_scale, line_color, 1, cv2.LINE_AA)
                y_pos += (26 if is_hd else 18)
