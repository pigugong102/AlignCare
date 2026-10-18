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

        # 상단 타이틀 표출
        cv2.putText(canvas, title, (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (255, 255, 255), 2, cv2.LINE_AA)
        
        # 1. 관절 포인트 및 스켈레톤 선 렌더링 (show_landmarks=True 일 때만)
        if show_landmarks and landmarks_data and landmarks_data.get('points'):
            self._draw_skeleton(canvas, landmarks_data['points'])
                
        # 2. HUD 정보창 렌더링 (자세 점수, 상태, 버퍼 카운트다운)
        self._draw_hud(canvas, status_texts, status_color, show_landmarks)
        
        return canvas

    def _draw_skeleton(self, canvas, points):
        """관절 포인트(코, 귀, 어깨, 목 기저 앵커) 및 스켈레톤 연결선 렌더링"""
        pt1, pt234, pt454 = points['pt1'], points['pt234'], points['pt454']
        pt11, pt12 = points['pt11'], points['pt12']
        neck_anchor = points.get('neck_anchor')
        
        lines = [
            (pt234, pt1, (0, 255, 255), 2),
            (pt1, pt454, (0, 255, 255), 2),
            (pt1, pt11, (255, 255, 255), 2),
            (pt1, pt12, (255, 255, 255), 2),
            (pt11, pt12, (255, 255, 255), 2)
        ]
        if neck_anchor:
            # 코 -> 가상 목 기저 앵커 보조선
            lines.append((pt1, neck_anchor, (0, 215, 255), 1))
        
        for p1, p2, color, thick in lines:
            cv2.line(canvas, p1, p2, color, thick)
        for pt in [pt1, pt234, pt454, pt11, pt12]:
            cv2.circle(canvas, pt, 4, (0, 0, 255), -1)
        if neck_anchor:
            # 가상 목 기저 좌표 앵커 포인트 (하늘색 강조)
            cv2.circle(canvas, neck_anchor, 5, (255, 200, 0), -1)

    def _draw_hud(self, canvas, status_texts, status_color, show_landmarks):
        """HUD 정보창 렌더링"""
        text_list = [status_texts] if isinstance(status_texts, str) else (status_texts or []).copy()
        
        # 관절 포인트 On/Off 상태 가이드 라인 추가
        pts_label = "ON" if show_landmarks else "OFF"
        text_list.append(f"Joint Points: {pts_label} (Toggle: 's')")
        
        box_h = max(200, 50 + len(text_list) * 25 + 10)
        cv2.rectangle(canvas, (10, 45), (320, box_h), (25, 25, 25), -1)
        cv2.rectangle(canvas, (10, 45), (320, box_h), status_color, 2)
        
        y_pos = 75
        for i, text in enumerate(text_list):
            if text.startswith("SCORE:"):
                # 점수 대형 폰트 강조
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.75, status_color, 2, cv2.LINE_AA)
                y_pos += 30
            elif "Joint Points:" in text:
                # 관절 포인트 상태 표시
                badge_color = (0, 255, 128) if show_landmarks else (180, 180, 180)
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.43, badge_color, 1, cv2.LINE_AA)
                y_pos += 22
            else:
                line_color = status_color if i <= 2 else (210, 210, 210)
                cv2.putText(canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.45, line_color, 1, cv2.LINE_AA)
                y_pos += 24
