import math
import time
import cv2
import mediapipe as mp
import numpy as np

# ==========================================
# 0. 판정 임계치 설정 (src/config.py로 분리)
# ==========================================
from src.config import *

# ==========================================
# 1. MediaPipe & 카메라 초기화
# ==========================================
mp_pose = mp.solutions.pose
mp_drawing = mp.solutions.drawing_utils
mp_drawing_styles = mp.solutions.drawing_styles

pose = mp_pose.Pose(
    static_image_mode=False,
    model_complexity=1,  # CPU 가속을 위한 Lite 모델에서 1로 상향 (떨림 방지)
    smooth_landmarks=True, # 프레임 간 랜드마크 떨림(Jitter) 억제
    enable_segmentation=False,
    min_detection_confidence=0.5,
    min_tracking_confidence=0.5,
)

cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
if not cap.isOpened():
  cap = cv2.VideoCapture(0)

cap.set(cv2.CAP_PROP_FRAME_WIDTH, CAM_WIDTH)
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, CAM_HEIGHT)
cap.set(cv2.CAP_PROP_FPS, CAM_FPS)

# ==========================================
# 2. 상태 관리 변수
# ==========================================
# 캘리브레이션 상태: 'IDLE' -> 'READY' (3초) -> 'CALIBRATING' (5초) -> 'DONE'
calib_state = 'IDLE'
timer_start = 0.0
calib_samples = []
is_facing_side = False  # 고개 회전(Yaw) 히스테리시스 상태 플래그

# 기준 영점 값
base_ear_dist = None
base_neck_drop = None
base_sh_width = None
base_sh_slope = None
base_head_depth = None

print("프로그램 시작: 'c' 키를 누르면 준비(3초) 후 5초간 영점을 잡습니다. (종료: 'q')")

while cap.isOpened():
  ret, frame = cap.read()
  if not ret:
    break

  frame = cv2.flip(frame, 1)  # 거울 모드
  h, w, c = frame.shape

  # MediaPipe 추론 최적화
  frame.flags.writeable = False
  frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
  results = pose.process(frame_rgb)
  frame.flags.writeable = True

  # 좌/우 분할 화면용 캔버스 생성
  cam_canvas = frame.copy()
  skeleton_canvas = np.zeros((h, w, c), dtype=np.uint8)

  # 상단 라벨 텍스트 표출
  cv2.putText(cam_canvas, "CAM VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 2, cv2.LINE_AA)
  cv2.putText(skeleton_canvas, "ANALYSIS & PRIVACY VIEW", (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 2, cv2.LINE_AA)

  status_texts = []
  status_color = (0, 255, 0)
  curr_time = time.time()

  if results.pose_landmarks:
    landmarks = results.pose_landmarks.landmark

    # 주요 랜드마크 신뢰도 확인
    req_lms = [
        landmarks[mp_pose.PoseLandmark.NOSE.value],
        landmarks[mp_pose.PoseLandmark.LEFT_SHOULDER.value],
        landmarks[mp_pose.PoseLandmark.RIGHT_SHOULDER.value],
    ]
    is_tracking_ok = all(lm.visibility > 0.5 for lm in req_lms)

    def get_coords(landmark_id):
      lm = landmarks[landmark_id.value]
      return int(lm.x * w), int(lm.y * h)

    nose_x, nose_y = get_coords(mp_pose.PoseLandmark.NOSE)
    l_ear_x, l_ear_y = get_coords(mp_pose.PoseLandmark.LEFT_EAR)
    r_ear_x, r_ear_y = get_coords(mp_pose.PoseLandmark.RIGHT_EAR)
    l_sh_x, l_sh_y = get_coords(mp_pose.PoseLandmark.LEFT_SHOULDER)
    r_sh_x, r_sh_y = get_coords(mp_pose.PoseLandmark.RIGHT_SHOULDER)

    # 3. 화면 테두리 이탈 가이드 (3번 문제 해결: 상하좌우 5% 여백 체크)
    margin_x, margin_y = int(w * 0.05), int(h * 0.05)
    is_out_of_bounds = (
        nose_y < margin_y
        or l_sh_y > (h - margin_y)
        or r_sh_y > (h - margin_y)
        or l_sh_x < margin_x
        or r_sh_x > (w - margin_x)
    )

    if not is_tracking_ok:
      status_color = (0, 165, 255)
      status_texts.append("Adjust Body: Tracking Low")
    elif is_out_of_bounds:
      status_color = (0, 165, 255)
      status_texts.append("Position: Adjust Cam or Step Back")
    else:
      # 정상 검출 시 스켈레톤 렌더링 (양쪽 뷰 모두 출력)
      mp_drawing.draw_landmarks(
          image=cam_canvas,
          landmark_list=results.pose_landmarks,
          connections=mp_pose.POSE_CONNECTIONS,
          landmark_drawing_spec=mp_drawing_styles.get_default_pose_landmarks_style(),
      )
      mp_drawing.draw_landmarks(
          image=skeleton_canvas,
          landmark_list=results.pose_landmarks,
          connections=mp_pose.POSE_CONNECTIONS,
          landmark_drawing_spec=mp_drawing_styles.get_default_pose_landmarks_style(),
      )

      # 4대 기본 지표 연산
      curr_ear_dist = math.hypot(l_ear_x - r_ear_x, l_ear_y - r_ear_y)
      curr_neck_drop = ((l_sh_y + r_sh_y) / 2.0) - nose_y
      curr_sh_width = math.hypot(l_sh_x - r_sh_x, l_sh_y - r_sh_y)
      dx, dy = r_sh_x - l_sh_x, r_sh_y - l_sh_y
      curr_sh_slope = abs(math.degrees(math.atan2(dy, dx)))

      # 4번 문제 해결: 3D Z축 코 돌출 깊이
      nose_z = landmarks[mp_pose.PoseLandmark.NOSE.value].z
      sh_center_z = (
          landmarks[mp_pose.PoseLandmark.LEFT_SHOULDER.value].z
          + landmarks[mp_pose.PoseLandmark.RIGHT_SHOULDER.value].z
      ) / 2.0
      curr_head_depth = nose_z - sh_center_z

      # 2번 문제 해결: 듀얼 모니터 시선 이동(Yaw) 체크
      ear_center_x = (l_ear_x + r_ear_x) / 2.0
      # 고개 숙임(Pitch) 시 귀 거리가 줄어들어 Yaw가 오탐지되는 현상 방지: 캘리브레이션 완료 후엔 base_ear_dist 고정 사용
      ref_ear_dist = base_ear_dist if (calib_state == 'DONE' and base_ear_dist is not None) else curr_ear_dist
      curr_yaw_ratio = abs(nose_x - ear_center_x) / max(1.0, ref_ear_dist)

      # ----------------------------------------------------
      # [상태 머신 1] 3초 준비 카운트다운 (1번 문제 해결)
      # ----------------------------------------------------
      if calib_state == 'READY':
        elapsed = curr_time - timer_start
        rem = max(0.0, READY_DURATION - elapsed)
        status_color = (0, 255, 255)
        status_texts.append(f"Get Ready... {rem:.1f}s")
        status_texts.append("Sit Upright & Look Forward")

        if elapsed >= READY_DURATION:
          calib_state = 'CALIBRATING'
          timer_start = curr_time
          calib_samples.clear()

      # ----------------------------------------------------
      # [상태 머신 2] 5초 영점 정밀 수집
      # ----------------------------------------------------
      elif calib_state == 'CALIBRATING':
        elapsed = curr_time - timer_start
        rem = max(0.0, CALIB_DURATION - elapsed)
        calib_samples.append((
            curr_ear_dist,
            curr_neck_drop,
            curr_sh_width,
            curr_sh_slope,
            curr_head_depth,
        ))

        status_color = (0, 255, 255)
        status_texts.append(f"Calibrating... {rem:.1f}s")
        status_texts.append("Hold Still...")

        if elapsed >= CALIB_DURATION:
          calib_state = 'DONE'
          base_ear_dist = sum(s[0] for s in calib_samples) / len(calib_samples)
          base_neck_drop = sum(s[1] for s in calib_samples) / len(calib_samples)
          base_sh_width = sum(s[2] for s in calib_samples) / len(calib_samples)
          base_sh_slope = sum(s[3] for s in calib_samples) / len(calib_samples)
          base_head_depth = sum(s[4] for s in calib_samples) / len(
              calib_samples
          )
          print("[완료] 영점 기준값 저장 성공")

      # ----------------------------------------------------
      # [상태 머신 3] 실시간 4대 지표 즉시 판정 모드
      # ----------------------------------------------------
      elif calib_state == 'DONE':
        # 고개 숙임 여부 계산 (동적 임계치를 위해 먼저 수행)
        neck_ratio = (curr_neck_drop / base_neck_drop - 1.0) * 100
        
        # 동적 임계치 적용: 고개를 숙였을 때 Yaw 임계치를 완화
        if neck_ratio < PITCH_DROP_THRESHOLD:
          enter_th = TH_YAW_ENTER * YAW_PITCH_COMP_RATIO
          exit_th = TH_YAW_EXIT * YAW_PITCH_COMP_RATIO
        else:
          enter_th = TH_YAW_ENTER
          exit_th = TH_YAW_EXIT

        # 듀얼모니터/시선 회전 가드 (동적 히스테리시스 적용)
        if is_facing_side:
          if curr_yaw_ratio < exit_th:
            is_facing_side = False
        else:
          if curr_yaw_ratio > enter_th:
            is_facing_side = True

        if is_facing_side:
          status_color = (180, 180, 180)
          status_texts.append("Facing Side (Hold)")
        else:
          # 기준 대비 변화율(%) 계산 (neck_ratio는 위에서 계산됨)
          ear_ratio = (curr_ear_dist / base_ear_dist - 1.0) * 100
          sh_width_ratio = (curr_sh_width / base_sh_width - 1.0) * 100
          slope_diff = abs(curr_sh_slope - base_sh_slope)
          depth_diff = curr_head_depth - base_head_depth

          warnings = []

          # 1. 화면 밀착 감지
          if ear_ratio > TH_SCREEN_CLOSE:
            warnings.append(f"Screen Close (+{int(ear_ratio)}%)")

          # 2. 거북목 감지 (2D 높이 낙하 + 3D 전방 돌출 결합 검증)
          if neck_ratio < TH_TURTLE_NECK and depth_diff < Z_FORWARD_OFFSET:
            warnings.append(f"Turtle Neck ({int(neck_ratio)}%)")

          # 3. 라운드숄더 감지 (어깨 폭 수축 + 뒤로 물러난 착시 제외)
          if sh_width_ratio < TH_ROUND_SHOULDER and ear_ratio > -6.0:
            warnings.append(f"Round Shoulder ({int(sh_width_ratio)}%)")

          # 4. 어깨 비대칭 감지
          if slope_diff > TH_SHOULDER_TILT:
            warnings.append(f"Shoulder Tilt ({slope_diff:.1f}deg)")

          if warnings:
            status_color = (0, 0, 255)  # 빨간색 (즉시 불량 경고)
            status_texts.append("STATUS: BAD")
            status_texts.extend(warnings)
          else:
            status_color = (0, 255, 0)  # 초록색 (정상)
            status_texts.append("STATUS: GOOD")
            status_texts.append(f"Ear: {int(ear_ratio):+d}%")
            status_texts.append(f"Neck: {int(neck_ratio):+d}%")
            status_texts.append(f"Sh-W: {int(sh_width_ratio):+d}%")

      else:
        status_color = (180, 180, 180)
        status_texts.append("Press 'c' to Calibrate")

    # HUD 박스 렌더링 (우측 스켈레톤 뷰에만 표시)
    cv2.rectangle(skeleton_canvas, (10, 50), (280, 200), (25, 25, 25), -1)
    cv2.rectangle(skeleton_canvas, (10, 50), (280, 200), status_color, 2)

    y_pos = 75
    for text in status_texts:
      cv2.putText(
          skeleton_canvas,
          text,
          (20, y_pos),
          cv2.FONT_HERSHEY_SIMPLEX,
          0.45,
          status_color,
          1,
          cv2.LINE_AA,
      )
      y_pos += 24

  else:
    cv2.putText(
        cam_canvas,
        "No Person Detected",
        (20, 60),
        cv2.FONT_HERSHEY_SIMPLEX,
        0.6,
        (0, 0, 255),
        2,
    )
    cv2.putText(
        skeleton_canvas,
        "No Person Detected",
        (20, 60),
        cv2.FONT_HERSHEY_SIMPLEX,
        0.6,
        (0, 0, 255),
        2,
    )

  # 두 캔버스 좌우로 결합 (Dual View)
  combined_frame = cv2.hconcat([cam_canvas, skeleton_canvas])
  cv2.imshow("SCV-CORE Posture Monitor (Dual View)", combined_frame)

  key = cv2.waitKey(1) & 0xFF
  if key == ord("q"):
    break
  elif key == ord("c") and calib_state in ['IDLE', 'DONE']:
    calib_state = 'READY'
    timer_start = time.time()

cap.release()
cv2.destroyAllWindows()
pose.close()