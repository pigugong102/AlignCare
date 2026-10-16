import cv2
import numpy as np

class DualViewRenderer:
    def __init__(self):
        pass
        
    def render(self, frame, view_mode, landmarks_data, status_texts, status_color):
        h, w, c = frame.shape
        cam_canvas = frame.copy()
        skeleton_canvas = np.zeros((h, w, c), dtype=np.uint8)
        
        # 뷰 헤더 타이틀
        cv2.putText(cam_canvas, "CAM VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 2, cv2.LINE_AA)
        cv2.putText(skeleton_canvas, "ANALYSIS & PRIVACY VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 2, cv2.LINE_AA)
        
        # 스켈레톤 및 랜드마크 포인트 렌더링
        if landmarks_data and landmarks_data.get('points'):
            pts = landmarks_data['points']
            pt1, pt234, pt454 = pts['pt1'], pts['pt234'], pts['pt454']
            pt11, pt12 = pts['pt11'], pts['pt12']
            
            lines = [
                (pt234, pt1, (0, 255, 255), 2),
                (pt1, pt454, (0, 255, 255), 2),
                (pt1, pt11, (255, 255, 255), 2),
                (pt1, pt12, (255, 255, 255), 2),
                (pt11, pt12, (255, 255, 255), 2)
            ]
            
            for canvas_img in [cam_canvas, skeleton_canvas]:
                for p1, p2, color, thick in lines:
                    cv2.line(canvas_img, p1, p2, color, thick)
                for pt in [pt1, pt234, pt454, pt11, pt12]:
                    cv2.circle(canvas_img, pt, 4, (0, 0, 255), -1)
                    
        # HUD 정보창 렌더링 대상 캔버스 결정
        target_hud_canvas = cam_canvas if view_mode == "CAM" else skeleton_canvas
        
        # 텍스트 라인 수에 따른 가변 높이 HUD 박스
        text_list = [status_texts] if isinstance(status_texts, str) else (status_texts or [])
        box_h = max(200, 50 + len(text_list) * 26 + 10)
        
        cv2.rectangle(target_hud_canvas, (10, 45), (320, box_h), (25, 25, 25), -1)
        cv2.rectangle(target_hud_canvas, (10, 45), (320, box_h), status_color, 2)
        
        y_pos = 75
        for i, text in enumerate(text_list):
            if text.startswith("SCORE:"):
                # 점수 강조 폰트 (크기 0.75, 두께 2)
                cv2.putText(target_hud_canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.75, status_color, 2, cv2.LINE_AA)
                y_pos += 30
            else:
                line_color = status_color if i <= 2 else (210, 210, 210)
                cv2.putText(target_hud_canvas, text, (20, y_pos), cv2.FONT_HERSHEY_SIMPLEX, 0.45, line_color, 1, cv2.LINE_AA)
                y_pos += 24
                
        # 뷰 모드 반환
        if view_mode == "CAM":
            return cam_canvas
        elif view_mode == "SKELETON":
            return skeleton_canvas
        else:
            return cv2.hconcat([cam_canvas, skeleton_canvas])
