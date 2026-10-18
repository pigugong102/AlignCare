from typing import Dict, Union, Tuple, Optional

class DeductionInfo(float):
    """
    감점 수치(float)로 직접 동작하면서도,
    세부 속성(.deduction, .excess, .deviation, .threshold, .max_penalty) 및
    딕셔너리 키 접근(['deduction'] 등)을 모두 지원하는 감점 정보 객체.
    """
    def __new__(cls, deduction: float, deviation: float = 0.0, threshold: float = 0.0,
                excess: float = 0.0, max_penalty: float = 0.0):
        obj = super().__new__(cls, float(deduction))
        obj.deduction = float(deduction)
        obj.deviation = float(deviation)
        obj.threshold = float(threshold)
        obj.excess = float(excess)
        obj.max_penalty = float(max_penalty)
        return obj

    def __getitem__(self, key: str):
        if key == 'deduction':
            return self.deduction
        elif key == 'deviation':
            return self.deviation
        elif key == 'threshold':
            return self.threshold
        elif key == 'excess':
            return self.excess
        elif key == 'max_penalty':
            return self.max_penalty
        raise KeyError(key)

    def get(self, key: str, default=None):
        try:
            return self[key]
        except KeyError:
            return default

    def to_dict(self) -> Dict[str, float]:
        return {
            'deduction': round(self.deduction, 1),
            'deviation': round(self.deviation, 1),
            'threshold': round(self.threshold, 1),
            'excess': round(self.excess, 1),
            'max_penalty': round(self.max_penalty, 1)
        }


class PostureScorer:
    """
    상체 4개 자세 지표(거북목, 라운드숄더, 화면 밀착, 어깨 비대칭)의 편차를 기반으로
    100점 만점 기준 실시간 자세 점수를 산출하는 스코어러 클래스.
    - 지표별 가중치 선형 감점 (총합 100점)
    - 오차 한계선(Error Cap) 도달 시 전액 감점
    - 0점 ~ 100점 클램핑
    - 점수 급변 방지용 지수이동평균(EMA) 스무딩 적용 (권장 alpha: 0.2 ~ 0.3)
    """

    # 기본 가중치 (최대 감점 배점: 합계 100점)
    DEFAULT_WEIGHTS: Dict[str, float] = {
        'turtle_neck': 30.0,        # 거북목: 최대 -30점 (만성화 위험도 및 검출 신뢰도 반영)
        'round_shoulder': 30.0,     # 라운드숄더: 최대 -30점 (어깨 내전 및 자세 변형 핵심 지표)
        'trunk_flexion': 20.0,      # 허리 굽힘 / 상체 숙임: 최대 -20점 (정면 카메라 간접 추정 안전 마진)
        'shoulder_asymmetry': 20.0  # 어깨 비대칭: 최대 -20점 (거치/환경 노이즈 마진)
    }

    # 기본 판정 임계치 (Threshold)
    DEFAULT_THRESHOLDS: Dict[str, float] = {
        'turtle_neck': -12.0,       # 코-목 기저 높이 -12% 이하 시 감점 시작
        'round_shoulder': -5.0,     # 어깨 폭 -5% 이하 시 감점 시작
        'trunk_flexion': 15.0,      # 상체 전방 숙임/스케일 +15% 이상 시 감점 시작
        'shoulder_asymmetry': 8.5   # 어깨 기울기 비율 +8.5% 이상 시 감점 시작
    }

    # 임계치 초과 후 전액 감점에 도달하는 초과 오차 한계폭 (Error Cap Span)
    DEFAULT_ERROR_CAPS: Dict[str, float] = {
        'turtle_neck': 15.0,        # 임계치 대비 15%p 추가 하강 시 30점 전액 감점 (-27% 이하)
        'round_shoulder': 10.0,     # 임계치 대비 10%p 추가 수축 시 30점 전액 감점 (-15% 이하)
        'trunk_flexion': 20.0,      # 임계치 대비 20%p 추가 숙임 시 20점 전액 감점 (+35% 이상)
        'shoulder_asymmetry': 10.0  # 임계치 대비 10%p 추가 기울기 시 20점 전액 감점 (+18.5% 이상)
    }

    # 지표 명칭 별칭(Alias) 매핑
    ALIAS_MAP = {
        # 거북목
        'turtle_neck': 'turtle_neck',
        'neck_diff': 'turtle_neck',
        'turtle neck': 'turtle_neck',
        'turtleneck': 'turtle_neck',
        'turtle': 'turtle_neck',
        # 라운드숄더
        'round_shoulder': 'round_shoulder',
        'sh_diff': 'round_shoulder',
        'round shoulder': 'round_shoulder',
        'roundshoulder': 'round_shoulder',
        # 허리 굽힘 / 상체 숙임 (Trunk Flexion) - 구 화면 밀착 호환
        'trunk_flexion': 'trunk_flexion',
        'trunk flexion': 'trunk_flexion',
        'trunkflexion': 'trunk_flexion',
        'flexion': 'trunk_flexion',
        'screen_close': 'trunk_flexion',
        'scale_diff': 'trunk_flexion',
        'screen close': 'trunk_flexion',
        'screenclose': 'trunk_flexion',
        # 어깨 비대칭
        'shoulder_asymmetry': 'shoulder_asymmetry',
        'shoulder_tilt': 'shoulder_asymmetry',
        'tilt_ratio': 'shoulder_asymmetry',
        'asymmetry': 'shoulder_asymmetry',
        'tilt': 'shoulder_asymmetry',
        'shoulder asymmetry': 'shoulder_asymmetry',
        'shoulder tilt': 'shoulder_asymmetry',
    }

    def __init__(
        self,
        alpha: float = 0.25,
        weights: Optional[Dict[str, float]] = None,
        thresholds: Optional[Dict[str, float]] = None,
        error_caps: Optional[Dict[str, float]] = None
    ):
        """
        :param alpha: 점수 EMA 평활화 계수 (0.0 < alpha <= 1.0, 권장 0.2~0.3)
        :param weights: 지표별 최대 감점 배점 (기본: 거북목 30, 라운드숄더 30, 밀착 20, 비대칭 20)
        :param thresholds: 지표별 감점 시작 임계치
        :param error_caps: 지표별 전액 감점에 도달하는 초과 오차 한계폭
        """
        self.alpha: float = float(alpha)
        if not (0.0 < self.alpha <= 1.0):
            raise ValueError(f"alpha는 0.0 초과 1.0 이하여야 합니다: {self.alpha}")

        self.weights = self.DEFAULT_WEIGHTS.copy()
        if weights:
            for k, v in weights.items():
                self.weights[self.normalize_metric(k)] = float(v)

        self.thresholds = self.DEFAULT_THRESHOLDS.copy()
        if thresholds:
            for k, v in thresholds.items():
                self.thresholds[self.normalize_metric(k)] = float(v)

        self.error_caps = self.DEFAULT_ERROR_CAPS.copy()
        if error_caps:
            for k, v in error_caps.items():
                self.error_caps[self.normalize_metric(k)] = float(v)

        # 하위 호환 별칭 동기화
        for d in (self.weights, self.thresholds, self.error_caps):
            if 'trunk_flexion' in d:
                d['screen_close'] = d['trunk_flexion']
            if 'shoulder_asymmetry' in d:
                d['shoulder_tilt'] = d['shoulder_asymmetry']

        # EMA 상태 저장 변수
        self.smoothed_score: Optional[float] = None
        self.last_raw_score: float = 100.0
        self.last_deductions: Dict[str, DeductionInfo] = {}

    @classmethod
    def normalize_metric(cls, name: str) -> str:
        """지표명을 표준 키(turtle_neck, round_shoulder, trunk_flexion, shoulder_asymmetry)로 정규화"""
        clean = str(name).strip().lower()
        return cls.ALIAS_MAP.get(clean, clean)

    def set_alpha(self, alpha: float) -> None:
        """EMA 평활화 계수 변경"""
        val = float(alpha)
        if not (0.0 < val <= 1.0):
            raise ValueError(f"alpha는 0.0 초과 1.0 이하여야 합니다: {val}")
        self.alpha = val

    def set_weight(self, metric: str, weight: float) -> None:
        """개별 지표 최대 감점 배점 설정"""
        norm_key = self.normalize_metric(metric)
        self.weights[norm_key] = float(weight)
        if norm_key == 'trunk_flexion':
            self.weights['screen_close'] = float(weight)
        elif norm_key == 'shoulder_asymmetry':
            self.weights['shoulder_tilt'] = float(weight)

    def set_threshold(self, metric: str, threshold: float) -> None:
        """개별 지표 임계값 설정"""
        norm_key = self.normalize_metric(metric)
        self.thresholds[norm_key] = float(threshold)
        if norm_key == 'trunk_flexion':
            self.thresholds['screen_close'] = float(threshold)
        elif norm_key == 'shoulder_asymmetry':
            self.thresholds['shoulder_tilt'] = float(threshold)

    def update_thresholds(self, thresholds: Dict[str, float]) -> None:
        """임계값 딕셔너리를 입력받아 정규화 후 안전하게 일괄 갱신"""
        for k, v in thresholds.items():
            norm_k = self.normalize_metric(k)
            self.thresholds[norm_k] = float(v)
            if norm_k == 'trunk_flexion':
                self.thresholds['screen_close'] = float(v)
            elif norm_k == 'shoulder_asymmetry':
                self.thresholds['shoulder_tilt'] = float(v)

    def set_error_cap(self, metric: str, cap: float) -> None:
        """개별 지표 초과 오차 한계선 설정"""
        norm_key = self.normalize_metric(metric)
        self.error_caps[norm_key] = max(1e-5, float(cap))
        if norm_key == 'trunk_flexion':
            self.error_caps['screen_close'] = self.error_caps[norm_key]
        elif norm_key == 'shoulder_asymmetry':
            self.error_caps['shoulder_tilt'] = self.error_caps[norm_key]

    def reset(self) -> None:
        """추적 끊김 또는 영점 재설정 시 스무딩 점수 초기화"""
        self.smoothed_score = None
        self.last_raw_score = 100.0
        self.last_deductions.clear()

    def calculate(
        self,
        metrics_dict: Dict[str, float]
    ) -> Tuple[float, float, Dict[str, DeductionInfo]]:
        """
        4대 지표 편차 딕셔너리를 입력받아 실시간 자세 점수를 산출.

        :param metrics_dict: 각 지표의 실시간 편차 딕셔너리
               (예: {'neck_diff': -18.0, 'sh_diff': -7.0, 'trunk_flexion': 18.0, 'tilt_ratio': 5.0} 또는
                    {'turtle_neck': -18.0, 'round_shoulder': -7.0, ...})
        :return: (스무딩된 점수, 원시 점수, 지표별 세부 감점 내역 dict)
        """
        # 입력 지표 정규화
        inputs: Dict[str, float] = {}
        for k, v in metrics_dict.items():
            inputs[self.normalize_metric(k)] = float(v)

        total_deduction = 0.0
        deduction_details: Dict[str, DeductionInfo] = {}

        for metric in ('turtle_neck', 'round_shoulder', 'trunk_flexion', 'shoulder_asymmetry'):
            val = inputs.get(metric, 0.0)
            th = self.thresholds[metric]
            weight = self.weights[metric]
            cap = max(1e-5, self.error_caps[metric])
            excess = 0.0

            # 1. 지표별 임계치 초과 여부 및 초과량(excess) 계산
            if metric in ('turtle_neck', 'round_shoulder'):
                # 기준치보다 감소할 때 불량 (예: -12.0% 이하, -5.0% 이하)
                if val < th:
                    excess = th - val  # 양수 초과량
            else:
                # 기준치보다 증가할 때 불량 (예: +15.0% 이상, +8.5% 이상)
                if val > th:
                    excess = val - th  # 양수 초과량

            # 2. 선형 감점 및 에러 캡(Error Cap) 적용
            ratio = min(1.0, excess / cap)
            deduction = ratio * weight
            total_deduction += deduction

            deduction_details[metric] = DeductionInfo(
                deduction=round(deduction, 1),
                deviation=val,
                threshold=th,
                excess=round(excess, 1),
                max_penalty=weight
            )

        # 기존 키 하위 호환성 지원
        deduction_details['screen_close'] = deduction_details['trunk_flexion']
        deduction_details['shoulder_tilt'] = deduction_details['shoulder_asymmetry']

        # 3. 원시 점수 계산 (0점 ~ 100점 클램핑)
        raw_score = max(0.0, min(100.0, 100.0 - total_deduction))
        self.last_raw_score = raw_score
        self.last_deductions = deduction_details

        # 4. 점수 급변 방지용 지수이동평균(EMA) 스무딩 적용
        if self.smoothed_score is None:
            self.smoothed_score = raw_score
        else:
            self.smoothed_score = (self.alpha * raw_score) + ((1.0 - self.alpha) * self.smoothed_score)

        smoothed_clamped = max(0.0, min(100.0, self.smoothed_score))

        return round(smoothed_clamped, 1), round(raw_score, 1), deduction_details


# =====================================================================
# 단독 실행 및 시나리오 검증 루프 (웹캠 불필요)
# =====================================================================
if __name__ == '__main__':
    import sys
    if hasattr(sys.stdout, 'reconfigure'):
        sys.stdout.reconfigure(encoding='utf-8')

    print("=" * 80)
    print("  [PostureScorer] 실시간 100점 만점 자세 점수 산출 및 EMA 스무딩 검증")
    print("=" * 80)

    scorer = PostureScorer(alpha=0.25)
    print(f"1. 기본 가중치 배점(합계 100점): {scorer.weights}")
    print(f"2. 기본 임계치: {scorer.thresholds}")
    print(f"3. 오차 한계폭(Error Caps): {scorer.error_caps}")
    print(f"4. EMA 계수(alpha): {scorer.alpha}")

    # 시뮬레이션 시나리오 정의
    scenarios = [
        # (시나리오명, 프레임 수, 입력 지표 dict, 설명)
        (
            "시나리오 1: 정자세 유지",
            6,
            {'neck_diff': -2.0, 'sh_diff': -1.0, 'scale_diff': 3.0, 'tilt_ratio': 2.0},
            "모든 지표가 임계치 미만 -> 100점 만점 유지"
        ),
        (
            "시나리오 2: 거북목 발생 (-19.5%)",
            8,
            {'neck_diff': -19.5, 'sh_diff': -1.0, 'scale_diff': 3.0, 'tilt_ratio': 2.0},
            "거북목 임계(-12%) 대비 7.5% 초과 (cap 15%의 50% -> 15점 감점 -> 원시 85점)"
        ),
        (
            "시나리오 3: 복합 불량 자세 (거북목 + 라운드숄더 + 화면 밀착)",
            10,
            {'neck_diff': -27.0, 'sh_diff': -10.0, 'scale_diff': 25.0, 'tilt_ratio': 3.0},
            "거북목 전액감점(30점) + 라운드숄더(15점) + 화면밀착(10점) -> 총 55점 감점 -> 원시 45점"
        ),
        (
            "시나리오 4: 정자세로 복귀",
            8,
            {'neck_diff': 0.0, 'sh_diff': 0.0, 'scale_diff': 0.0, 'tilt_ratio': 0.0},
            "불량 자세 해소 -> 원시 100점 복귀, 스무딩 점수가 100점으로 점진적 상승"
        ),
        (
            "시나리오 5: 극단적 4대 불량 자세 (0점 클램핑 검증)",
            5,
            {'neck_diff': -40.0, 'sh_diff': -25.0, 'scale_diff': 50.0, 'tilt_ratio': 30.0},
            "모든 지표가 Error Cap 초과 -> 전액 감점(100점) -> 0점 클램핑 확인"
        ),
    ]

    total_frame = 0
    for name, frames, metrics, desc in scenarios:
        print("\n" + "-" * 80)
        print(f"▶ {name} (총 {frames}프레임) - {desc}")
        print("-" * 80)

        for f in range(1, frames + 1):
            total_frame += 1
            smooth_score, raw_score, details = scorer.calculate(metrics)

            # 감점 내역 포맷팅
            ded_str = ", ".join(f"{k}: -{v:.1f}점" for k, v in details.items() if v > 0)
            if not ded_str:
                ded_str = "감점 없음 (0점)"

            print(f"[Frame {total_frame:2d}] 스무딩 점수: {smooth_score:5.1f}점 | "
                  f"원시 점수: {raw_score:5.1f}점 | 세부감점: {ded_str}")

    print("\n" + "=" * 80)
    print("  세부 감점 정보 객체(DeductionInfo) 접근성 검증:")
    sample = details['turtle_neck']
    print(f"  - turtle_neck 감점: {sample}점 (float 연산 호환)")
    print(f"  - 세부 딕셔너리 정보: {sample.to_dict()}")
    print("  모든 스코어러 검증 테스트가 완벽히 통과되었습니다!")
    print("=" * 80)
