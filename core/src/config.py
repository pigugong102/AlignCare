# ==========================================
# 0. 판정 임계치 및 설정값 관리 모듈
# ==========================================

# 카메라 해상도 및 FPS 설정
CAM_WIDTH = 640
CAM_HEIGHT = 480
CAM_FPS = 30

# 랜드마크 스무딩 필터 설정 (Jitter 및 미세 떨림 억제, 지연 대폭 완화)
FILTER_METHOD = 'EMA'  # 'EMA' 또는 'ONE_EURO'
SMOOTHING_ALPHA = 0.70  # EMA 평활화 계수 (0.0 < alpha <= 1.0, 반응성 우선 튜닝: 0.70)
ONE_EURO_MIN_CUTOFF = 1.2   # 1€ 필터: 최소 차단 주파수 (Hz) - 정지 시 떨림 억제
ONE_EURO_BETA = 0.05        # 1€ 필터: 속도 계수 - 움직임 시 지연(Lag) 제거
ONE_EURO_D_CUTOFF = 1.0     # 1€ 필터: 미분 차단 주파수 (Hz)

# 기본 판정 임계치 설정 (기본값)
TH_TRUNK_FLEXION = 15.0  # 허리 굽힘 / 상체 숙임: 기준치 대비 +15% 이상 증가 (안전 마진)
TH_SCREEN_CLOSE = TH_TRUNK_FLEXION  # 기존 명칭 하위 호환
TH_TURTLE_NECK = -12.0  # 거북목: 코-목 기저 높이 기준치 대비 -12% 이하 감소 (강화됨)
TH_ROUND_SHOULDER = -5.0  # 라운드숄더: 어깨 너비 기준치 대비 -5.0% 이하 감소 (현실화)
TH_SHOULDER_TILT = 8.5  # 어깨 비대칭: 좌우 기울기 비율 8.5% 이상 차이 (완화됨)
Z_FORWARD_OFFSET = -0.05  # 거북목 깊이 판정: 3D Z축 돌출 허용 오차

# 민감도 단계 및 시간 버퍼 설정값 (PostureConfig / PostureStateBuffer 연동)
DEFAULT_SENSITIVITY = 'medium'  # 'high', 'medium', 'low'
DEFAULT_BUFFER_DURATION = 3.0   # 불량 자세 지속 시 경고 확정 시간 (초)

from src.buffer import PostureConfig, PostureStateBuffer

# 실시간 자세 점수 산출(PostureScorer) 기본 설정 (100점 만점 기준 감점 배점 확립)
SCORE_SMOOTHING_ALPHA = 0.25  # 점수 EMA 계수 (0.2 ~ 0.3 권장, 반응성 유지)
SCORE_WEIGHT_TURTLE_NECK = 30.0         # 거북목: 최대 -30점
SCORE_WEIGHT_ROUND_SHOULDER = 30.0      # 라운드숄더: 최대 -30점
SCORE_WEIGHT_TRUNK_FLEXION = 20.0       # 허리 굽힘 / 상체 숙임: 최대 -20점
SCORE_WEIGHT_SCREEN_CLOSE = SCORE_WEIGHT_TRUNK_FLEXION  # 기존 명칭 하위 호환
SCORE_WEIGHT_SHOULDER_ASYMMETRY = 20.0  # 어깨 비대칭: 최대 -20점

from src.scorer import PostureScorer

# 영점 캘리브레이션 시퀀스 및 안정성 검증 설정
READY_DURATION = 1.5   # 준비 카운트다운 (1.5초)
CALIB_DURATION = 5.0   # 영점 수집 지속 시간 (5.0초)
CALIB_MOTION_THRESHOLD = 20.0  # 움직임/떨림 허용 표준편차 임계치 (픽셀 단위, 초과 시 롤백)
MOTION_THRESHOLD = CALIB_MOTION_THRESHOLD

# 듀얼 모니터 및 고개 회전(Yaw) 히스테리시스 설정
TH_YAW_ENTER = 0.25  # 고개 돌림 상태 진입 기준 (기존보다 완화)
TH_YAW_EXIT = 0.18   # 정면 복귀 기준
YAW_PITCH_COMP_RATIO = 1.5  # 고개를 숙였을 때 Yaw 임계치를 완화하는 배율
PITCH_DROP_THRESHOLD = -10.0 # 목 숙임 판단 기준 (영점 대비 -10% 이상 하강)
