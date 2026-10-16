# ==========================================
# 0. 판정 임계치 및 설정값 관리 모듈
# ==========================================

# 카메라 해상도 및 FPS 설정 (AlignCare 16:9 와이드 화면비 적용)
CAM_WIDTH = 1280
CAM_HEIGHT = 720
CAM_FPS = 30

# 랜드마크 스무딩 필터 설정 (Jitter 및 미세 떨림 억제)
FILTER_METHOD = 'EMA'  # 'EMA' 또는 'ONE_EURO'
SMOOTHING_ALPHA = 0.5  # EMA 평활화 계수 (0.0 < alpha <= 1.0, 0.5 권장)
ONE_EURO_MIN_CUTOFF = 1.0   # 1€ 필터: 최소 차단 주파수 (Hz) - 정지 시 떨림 억제
ONE_EURO_BETA = 0.007       # 1€ 필터: 속도 계수 - 움직임 시 지연 억제
ONE_EURO_D_CUTOFF = 1.0     # 1€ 필터: 미분 차단 주파수 (Hz)

# 기본 판정 임계치 설정 (기본값)
TH_SCREEN_CLOSE = 15.0  # 화면 밀착: 귀 거리 기준치 대비 +15% 이상 증가
TH_TURTLE_NECK = -12.0  # 거북목: 코-어깨 높이 기준치 대비 -12% 이하 감소 (강화됨)
TH_ROUND_SHOULDER = -5.0  # 라운드숄더: 어깨 너비 기준치 대비 -5.0% 이하 감소 (현실화)
TH_SHOULDER_TILT = 8.5  # 어깨 비대칭: 좌우 기울기 비율 8.5% 이상 차이 (완화됨)
Z_FORWARD_OFFSET = -0.05  # 거북목 깊이 판정: 3D Z축 돌출 허용 오차

# 민감도 단계 및 시간 버퍼 설정값 (PostureConfig / PostureStateBuffer 연동)
DEFAULT_SENSITIVITY = 'medium'  # 'high', 'medium', 'low'
DEFAULT_BUFFER_DURATION = 3.0   # 불량 자세 지속 시 경고 확정 시간 (초)

from src.buffer import PostureConfig, PostureStateBuffer

# 실시간 자세 점수 산출(PostureScorer) 기본 설정
SCORE_SMOOTHING_ALPHA = 0.25  # 점수 EMA 계수 (0.2 ~ 0.3 권장)
SCORE_WEIGHT_TURTLE_NECK = 30.0
SCORE_WEIGHT_ROUND_SHOULDER = 30.0
SCORE_WEIGHT_SCREEN_CLOSE = 20.0
SCORE_WEIGHT_SHOULDER_ASYMMETRY = 20.0

from src.scorer import PostureScorer

# 타이머 설정
READY_DURATION = 3.0  # 준비 카운트다운 (3초)
CALIB_DURATION = 5.0  # 영점 수집 지속 시간 (5초)

# 듀얼 모니터 및 고개 회전(Yaw) 히스테리시스 설정
TH_YAW_ENTER = 0.25  # 고개 돌림 상태 진입 기준 (기존보다 완화)
TH_YAW_EXIT = 0.18   # 정면 복귀 기준
YAW_PITCH_COMP_RATIO = 1.5  # 고개를 숙였을 때 Yaw 임계치를 완화하는 배율
PITCH_DROP_THRESHOLD = -10.0 # 목 숙임 판단 기준 (영점 대비 -10% 이상 하강)
