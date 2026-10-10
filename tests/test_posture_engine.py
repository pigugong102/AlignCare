import math
import time
import cv2
import mediapipe as mp
import numpy as np

# 1. MediaPipe Lite 모델 초기화 (초경량/고속)
mp_pose = mp.solutions.pose
mp_drawing = mp.solutions.drawing_utils
mp_drawing_styles = mp.solutions.drawing_styles

pose = mp_pose.Pose(
    static_image_mode=False,
    model_complexity=0,  # 0: Lite (고속 프레임 유지)
    enable_segmentation=False,
    min_detection_confidence=0.5,
    min_tracking_confidence=0.5,
)

# 2. 웹캠 초기화 (DirectShow 적용, 640x480)
cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
if not cap.isOpened():
    cap = cv2.VideoCapture(1, cv2.CAP_DSHOW)
if not cap.isOpened():
    cap = cv2.VideoCapture(0)

cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
cap.set(cv2.CAP_PROP_FPS, 30)

if not cap.isOpened():
    print("[에러] 웹캠을 열 수 없습니다.")
    exit()

prev_time = 0
print("스켈레톤 HUD 모드 실행 (종료: 'q')")

while cap.isOpened():
    ret, frame = cap.read()
    if not ret:
        break

    # 좌우 반전 (거울 모드)
    frame = cv2.flip(frame, 1)
    h, w, c = frame.shape

    # MediaPipe 추론 최적화
    frame.flags.writeable = False
    frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
    results = pose.process(frame_rgb)
    frame.flags.writeable = True

    # 실제 캠 영상 대신 검은색 도화지 생성
    canvas = np.zeros((h, w, c), dtype=np.uint8)

    if results.pose_landmarks:
        # 검은 캔버스 위에 스켈레톤(점과 선) 그리기
        mp_drawing.draw_landmarks(
            image=canvas,
            landmark_list=results.pose_landmarks,
            connections=mp_pose.POSE_CONNECTIONS,
            landmark_drawing_spec=mp_drawing_styles.get_default_pose_landmarks_style(),
        )

        landmarks = results.pose_landmarks.landmark

        # 핵심 랜드마크 픽셀 좌표 추출 함수
        def get_coords(landmark_id):
            lm = landmarks[landmark_id.value]
            return int(lm.x * w), int(lm.y * h)

        nose_x, nose_y = get_coords(mp_pose.PoseLandmark.NOSE)
        l_ear_x, l_ear_y = get_coords(mp_pose.PoseLandmark.LEFT_EAR)
        r_ear_x, r_ear_y = get_coords(mp_pose.PoseLandmark.RIGHT_EAR)
        l_sh_x, l_sh_y = get_coords(mp_pose.PoseLandmark.LEFT_SHOULDER)
        r_sh_x, r_sh_y = get_coords(mp_pose.PoseLandmark.RIGHT_SHOULDER)

        # 자세 분석 지표 연산
        ear_dist = int(math.hypot(l_ear_x - r_ear_x, l_ear_y - r_ear_y))
        shoulder_width = int(math.hypot(l_sh_x - r_sh_x, l_sh_y - r_sh_y))
        sh_center_y = (l_sh_y + r_sh_y) // 2
        neck_drop = sh_center_y - nose_y

        # 주요 5개 관절에 색상 강조 포인트 그리기
        for pt, col in [
            ((nose_x, nose_y), (0, 255, 255)),  # 노란색 (코)
            ((l_ear_x, l_ear_y), (255, 0, 255)),  # 보라색 (귀)
            ((r_ear_x, r_ear_y), (255, 0, 255)),
            ((l_sh_x, l_sh_y), (0, 255, 0)),  # 초록색 (어깨)
            ((r_sh_x, r_sh_y), (0, 255, 0)),
        ]:
            cv2.circle(canvas, pt, 6, col, -1)

        # 텍스트 정보창 배경 박스 (가로 슬림화: 225px)
        cv2.rectangle(canvas, (10, 10), (225, 230), (25, 25, 25), -1)
        cv2.rectangle(canvas, (10, 10), (225, 230), (80, 80, 80), 1)

        hud_texts = [
            f"Nose : ({nose_x}, {nose_y})",
            f"L_Ear: ({l_ear_x}, {l_ear_y})",
            f"R_Ear: ({r_ear_x}, {r_ear_y})",
            f"L_Sh : ({l_sh_x}, {l_sh_y})",
            f"R_Sh : ({r_sh_x}, {r_sh_y})",
            "-------------------",
            f"Ear Dist (Z): {ear_dist}px",
            f"Sh Width    : {shoulder_width}px",
            f"Neck Drop(Y): {neck_drop}px",
        ]

        y_pos = 32
        for text in hud_texts:
            cv2.putText(
                canvas,
                text,
                (18, y_pos),
                cv2.FONT_HERSHEY_SIMPLEX,
                0.42,
                (0, 255, 0) if "px" in text else (230, 230, 230),
                1,
                cv2.LINE_AA,
            )
            y_pos += 21

    else:
        # 사용자 인식 실패 시
        cv2.putText(
            canvas,
            "Searching for user...",
            (20, 40),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.7,
            (0, 0, 255),
            2,
        )

    # 실시간 FPS 연산 및 출력
    curr_time = time.time()
    fps = int(1 / (curr_time - prev_time)) if (curr_time - prev_time) > 0 else 0
    prev_time = curr_time
    cv2.putText(
        canvas,
        f"FPS: {fps}",
        (w - 100, 30),
        cv2.FONT_HERSHEY_SIMPLEX,
        0.6,
        (0, 255, 0),
        2,
    )

    # 출력
    cv2.imshow("Skeleton HUD View", canvas)

    if cv2.waitKey(1) & 0xFF == ord("q"):
        break

cap.release()
cv2.destroyAllWindows()
pose.close()