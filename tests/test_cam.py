import math
import time
import cv2
import mediapipe as mp
import numpy as np

# 1. MediaPipe Lite 모델 초기화
mp_pose = mp.solutions.pose
mp_drawing = mp.solutions.drawing_utils
mp_drawing_styles = mp.solutions.drawing_styles

pose = mp_pose.Pose(
    static_image_mode=False,
    model_complexity=0,
    enable_segmentation=False,
    min_detection_confidence=0.5,
    min_tracking_confidence=0.5,
)

# 2. 카메라 초기화 (640x480)
cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
if not cap.isOpened():
    cap = cv2.VideoCapture(0)

cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
cap.set(cv2.CAP_PROP_FPS, 30)

prev_time = 0

print("HUD 모드 실행 (종료: 'q')")

while cap.isOpened():
    ret, frame = cap.read()
    if not ret:
        break

    # 좌우 반전 (거울 모드)
    frame = cv2.flip(frame, 1)
    h, w, _ = frame.shape

    # MediaPipe 추론 최적화
    frame.flags.writeable = False
    frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
    results = pose.process(frame_rgb)
    frame.flags.writeable = True

    # 텍스트 정보 표시용 반투명 HUD 패널 배경 (좌측 상단 박스)
    overlay = frame.copy()
    cv2.rectangle(
        overlay, (10, 10), (320, 260), (20, 20, 20), -1
    )  # 반투명 어두운 배경
    cv2.addWeighted(overlay, 0.6, frame, 0.4, 0, frame)

    if results.pose_landmarks:
        # 스켈레톤 선 그리기
        mp_drawing.draw_landmarks(
            frame,
            results.pose_landmarks,
            mp_pose.POSE_CONNECTIONS,
            landmark_drawing_spec=mp_drawing_styles.get_default_pose_landmarks_style(),
        )

        landmarks = results.pose_landmarks.landmark

        # 1. 핵심 랜드마크 픽셀 좌표 추출 (0~1 정규화값 -> 실제 픽셀 변환)
        def get_coords(landmark_id):
            lm = landmarks[landmark_id.value]
            return int(lm.x * w), int(lm.y * h)

        nose_x, nose_y = get_coords(mp_pose.PoseLandmark.NOSE)
        l_ear_x, l_ear_y = get_coords(mp_pose.PoseLandmark.LEFT_EAR)
        r_ear_x, r_ear_y = get_coords(mp_pose.PoseLandmark.RIGHT_EAR)
        l_sh_x, l_sh_y = get_coords(mp_pose.PoseLandmark.LEFT_SHOULDER)
        r_sh_x, r_sh_y = get_coords(mp_pose.PoseLandmark.RIGHT_SHOULDER)

        # 2. 자세 분석 기초 지표 계산
        # (1) 귀 사이 거리 (모니터 밀착도 기준)
        ear_dist = int(math.hypot(l_ear_x - r_ear_x, l_ear_y - r_ear_y))
        # (2) 어깨 너비 (말림/자세 기준)
        shoulder_width = int(math.hypot(l_sh_x - r_sh_x, l_sh_y - r_sh_y))
        # (3) 어깨 중심점 대비 코의 수직 낙하 거리 (거북목 기준)
        sh_center_y = (l_sh_y + r_sh_y) // 2
        neck_drop = sh_center_y - nose_y

        # 3. 중요 관절에 강조 원 그리기
        for pt, col in [
            ((nose_x, nose_y), (0, 255, 255)),
            ((l_ear_x, l_ear_y), (255, 0, 255)),
            ((r_ear_x, r_ear_y), (255, 0, 255)),
            ((l_sh_x, l_sh_y), (0, 255, 0)),
            ((r_sh_x, r_sh_y), (0, 255, 0)),
        ]:
            cv2.circle(frame, pt, 6, col, -1)

        # 4. HUD 텍스트 출력
        hud_texts = [
            f"Nose: ({nose_x}, {nose_y})",
            f"L_Ear: ({l_ear_x}, {l_ear_y})",
            f"R_Ear: ({r_ear_x}, {r_ear_y})",
            f"L_Shoulder: ({l_sh_x}, {l_sh_y})",
            f"R_Shoulder: ({r_sh_x}, {r_sh_y})",
            "---------------------",
            f"Ear Distance (Z): {ear_dist} px",
            f"Shoulder Width  : {shoulder_width} px",
            f"Neck Drop (Y)   : {neck_drop} px",
        ]

        y_offset = 35
        for text in hud_texts:
            cv2.putText(
                frame,
                text,
                (20, y_offset),
                cv2.FONT_HERSHEY_SIMPLEX,
                0.45,
                (255, 255, 255),
                1,
                cv2.LINE_AA,
            )
            y_offset += 24

    else:
        cv2.putText(
            frame,
            "Tracking Target Lost",
            (20, 40),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.6,
            (0, 0, 255),
            2,
        )

    # FPS 출력 (우측 상단)
    curr_time = time.time()
    fps = int(1 / (curr_time - prev_time)) if (curr_time - prev_time) > 0 else 0
    prev_time = curr_time
    cv2.putText(
        frame,
        f"FPS: {fps}",
        (w - 100, 30),
        cv2.FONT_HERSHEY_SIMPLEX,
        0.6,
        (0, 255, 0),
        2,
    )

    cv2.imshow("Posture Coordinate HUD", frame)

    if cv2.waitKey(1) & 0xFF == ord("q"):
        break

cap.release()
cv2.destroyAllWindows()
pose.close()