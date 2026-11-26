import time
from typing import Dict, List, Set, Union, Optional, Tuple

class PostureConfig:
    """
    상체 4대 자세 지표(거북목, 화면 밀착, 어깨 비대칭, 라운드숄더)의
    민감도 단계(강/중/약) 프리셋 및 임계값을 관리하는 클래스.
    """
    # 3단계 민감도 프리셋 (임계값 딕셔너리)
    PRESETS: Dict[str, Dict[str, float]] = {
        'high': {
            'turtle_neck': -8.0,          # 거북목 (%) - 민감 (미세한 고개 숙임도 감지)
            'trunk_flexion': 10.0,        # 허리 굽힘 / 상체 숙임 (%) - 민감 (약간의 전진/숙임도 감지)
            'shoulder_asymmetry': 6.0,    # 어깨 비대칭 (%) - 민감 (미세한 비대칭 감지)
            'round_shoulder': -3.5,       # 라운드숄더 (%) - 민감 (미세한 어깨 말림 감지)
        },
        'medium': {
            'turtle_neck': -12.0,         # 거북목 (%) - 기본 권장치
            'trunk_flexion': 15.0,        # 허리 굽힘 / 상체 숙임 (%) - 기본 권장치
            'shoulder_asymmetry': 8.5,    # 어깨 비대칭 (%) - 기본 권장치
            'round_shoulder': -5.0,       # 라운드숄더 (%) - 기본 권장치
        },
        'low': {
            'turtle_neck': -18.0,         # 거북목 (%) - 둔감 (확실한 불량 자세만 감지)
            'trunk_flexion': 22.0,        # 허리 굽힘 / 상체 숙임 (%) - 둔감 (크게 상체를 숙일 때만 감지)
            'shoulder_asymmetry': 12.0,   # 어깨 비대칭 (%) - 둔감 (명확한 어깨 기울기만 감지)
            'round_shoulder': -8.0,       # 라운드숄더 (%) - 둔감 (명확히 어깨가 굽었을 때만 감지)
        }
    }

    # 지표 명칭 매핑 (대소문자, 띄어쓰기 및 구 명칭 호환)
    KEY_ALIAS_MAP = {
        # 거북목
        'turtleneck': 'turtle_neck',
        'turtle_neck': 'turtle_neck',
        'turtle neck': 'turtle_neck',
        'neck_diff': 'turtle_neck',
        # 허리 굽힘 / 상체 숙임 (구 화면 밀착 호환)
        'trunk_flexion': 'trunk_flexion',
        'trunkflexion': 'trunk_flexion',
        'trunk flexion': 'trunk_flexion',
        'flexion': 'trunk_flexion',
        'screenclose': 'trunk_flexion',
        'screen_close': 'trunk_flexion',
        'screen close': 'trunk_flexion',
        'scale_diff': 'trunk_flexion',
        # 어깨 비대칭 (구 어깨 기울기 호환)
        'shoulderasymmetry': 'shoulder_asymmetry',
        'shoulder_asymmetry': 'shoulder_asymmetry',
        'shoulder asymmetry': 'shoulder_asymmetry',
        'asymmetry': 'shoulder_asymmetry',
        'shouldertilt': 'shoulder_asymmetry',
        'shoulder_tilt': 'shoulder_asymmetry',
        'shoulder tilt': 'shoulder_asymmetry',
        'tilt_ratio': 'shoulder_asymmetry',
        'tilt': 'shoulder_asymmetry',
        # 라운드숄더
        'roundshoulder': 'round_shoulder',
        'round_shoulder': 'round_shoulder',
        'round shoulder': 'round_shoulder',
        'sh_diff': 'round_shoulder',
    }

    def __init__(self, sensitivity: str = 'medium', buffer_duration: float = 3.0):
        self.sensitivity: str = 'medium'
        self.buffer_duration: float = 3.0
        self.thresholds: Dict[str, float] = {}

        self.set_sensitivity(sensitivity)
        self.set_buffer_duration(buffer_duration)

    @classmethod
    def normalize_metric_name(cls, metric: str) -> str:
        """지표명을 표준 snake_case 형식으로 정규화"""
        cleaned = str(metric).strip().lower()
        return cls.KEY_ALIAS_MAP.get(cleaned, cleaned)

    def set_sensitivity(self, level: str) -> None:
        """
        민감도 프리셋 변경 ('high', 'medium', 'low')
        기본값: 'medium'
        """
        lvl = str(level).strip().lower()
        if lvl not in self.PRESETS:
            raise ValueError(f"지원하지 않는 민감도입니다: '{level}'. ('high', 'medium', 'low' 중 선택)")
        self.sensitivity = lvl
        self.thresholds = self.PRESETS[lvl].copy()
        # 구 키 하위 호환 동기화
        self.thresholds['screen_close'] = self.thresholds['trunk_flexion']
        self.thresholds['shoulder_tilt'] = self.thresholds['shoulder_asymmetry']

    def set_custom_threshold(self, metric: str, value: float) -> None:
        """개별 지표 임계값 오버라이드"""
        norm_key = self.normalize_metric_name(metric)
        if norm_key not in self.thresholds:
            raise KeyError(f"존재하지 않는 지표명입니다: '{metric}'. 허용 지표: {list(self.thresholds.keys())}")
        self.thresholds[norm_key] = float(value)
        if norm_key == 'trunk_flexion':
            self.thresholds['screen_close'] = float(value)
        elif norm_key == 'shoulder_asymmetry':
            self.thresholds['shoulder_tilt'] = float(value)

    def set_buffer_duration(self, seconds: float) -> None:
        """
        불량 자세 유지 시간 버퍼 설정 (1.0초 ~ 60.0초)
        기본값: 3.0초
        """
        val = float(seconds)
        if not (1.0 <= val <= 60.0):
            raise ValueError(f"버퍼 시간은 1.0초에서 60.0초 사이여야 합니다: {val}초 입력됨")
        self.buffer_duration = val

    def get_threshold(self, metric: str) -> Optional[float]:
        """특정 지표의 현재 임계값 반환"""
        norm_key = self.normalize_metric_name(metric)
        return self.thresholds.get(norm_key)

    def get_all_thresholds(self) -> Dict[str, float]:
        """현재 적용 중인 전체 임계값 딕셔너리 반환"""
        return self.thresholds.copy()


class PostureStateBuffer:
    """
    4대 자세 지표별 독립 타이머를 유지하여 시간 누적 상태를 관리하는 상태 머신 클래스.
    - time.time() 기반으로 FPS와 무관하게 정확한 초(second) 단위 측정.
    - 3단계 상태 머신: 'NORMAL'(정상), 'WARNING'(버퍼링 대기), 'BAD'(경고 확정)
    - 지정된 버퍼 시간(기본 3.0초) 동안 지속되면 'BAD' 확정 반환.
    - 정상 자세로 복귀 시 즉시 타이머 리셋 및 'NORMAL' 복귀.
    """
    METRICS = ('turtle_neck', 'trunk_flexion', 'shoulder_asymmetry', 'round_shoulder')

    # UI 및 로깅용 표시 명칭
    DISPLAY_NAMES = {
        'turtle_neck': 'Turtle Neck',
        'trunk_flexion': 'Trunk Flexion',
        'shoulder_asymmetry': 'Shoulder Asymmetry',
        'round_shoulder': 'Round Shoulder'
    }

    # 대문자 코드명 매핑 (로그, 백엔드 DTO 및 시스템 식별자)
    CODE_NAMES = {
        'turtle_neck': 'TURTLE_NECK',
        'trunk_flexion': 'TRUNK_FLEXION',
        'shoulder_asymmetry': 'SHOULDER_ASYMMETRY',
        'round_shoulder': 'ROUND_SHOULDER'
    }

    STATE_NORMAL = 'NORMAL'
    STATE_WARNING = 'WARNING'
    STATE_BAD = 'BAD'
    ABSENCE_RESET_TIMEOUT = 5.0  # 몸통까지 완전히 화면에서 사라진 후 자리비움(불량 판정 해제)까지 대기 시간 (5.0초)

    def __init__(self, config: Optional[PostureConfig] = None, buffer_duration: float = 3.0):
        self.config: PostureConfig = config if config is not None else PostureConfig(buffer_duration=buffer_duration)
        if config is None:
            self.config.set_buffer_duration(buffer_duration)
        
        # 각 지표별 시작 시각, 누적 시간, 상태 버퍼 ('NORMAL' 초기화)
        self.timers: Dict[str, Optional[float]] = {m: None for m in self.METRICS}
        self.elapsed: Dict[str, float] = {m: 0.0 for m in self.METRICS}
        self.states: Dict[str, str] = {m: 'NORMAL' for m in self.METRICS}
        # BAD 상태에서 화면 밖(UNDETECTED)으로 나갔다 돌아왔을 때 WARNING으로 강등되지 않도록 지표별로 보존하는 맵
        self._was_bad_before_undetected: Dict[str, bool] = {m: False for m in self.METRICS}
        # 몸통까지 완전히 사라진 시점 타임스탬프 및 5초 경과 자리비움(Away) 확정 플래그
        self.body_absent_since: Optional[float] = None
        self.is_user_away: bool = False

    @property
    def buffer_duration(self) -> float:
        return self.config.buffer_duration

    @buffer_duration.setter
    def buffer_duration(self, seconds: float) -> None:
        self.config.set_buffer_duration(seconds)

    @property
    def was_bad_before_undetected(self) -> bool:
        return any(self._was_bad_before_undetected.values())

    def set_buffer_duration(self, seconds: float) -> None:
        """버퍼 지속 시간 설정 (1.0 ~ 60.0초)"""
        self.config.set_buffer_duration(seconds)

    def reset(self) -> None:
        """모든 지표의 타이머 및 상태를 초기 정상 상태('NORMAL')로 완전 리셋"""
        for m in self.METRICS:
            self.timers[m] = None
            self.elapsed[m] = 0.0
            self.states[m] = 'NORMAL'
            self._was_bad_before_undetected[m] = False
        self.body_absent_since = None
        self.is_user_away = False

    def reset_on_undetected(self, is_body_present: bool = False, curr_time: Optional[float] = None) -> bool:
        """
        화면 미인식(UNDETECTED) 또는 이탈 시 호출:
        - is_body_present=True (어깨/몸통은 화면에 있으나 고개를 푹 숙여 얼굴만 안 보이거나 화면 경계에 걸친 경우):
          자리비움 타이머를 작동시키지 않고 기존 BAD 상태를 계속 유지.
        - is_body_present=False (몸통/어깨까지 카메라에서 완전히 사라진 경우):
          5.0초(ABSENCE_RESET_TIMEOUT) 동안 연속으로 몸통이 감지되지 않으면 자리비움(is_user_away=True)으로 판단하여
          이전 BAD 상태를 완전히 초기화하고 대기 상태로 전환.
        """
        now = time.time() if curr_time is None else curr_time

        for m in self.METRICS:
            if self.states[m] == 'BAD':
                self._was_bad_before_undetected[m] = True

        if is_body_present:
            # 몸통(어깨)이 여전히 카메라에 잡혀 있으면 자리비움이 아님 -> 자리비움 타이머 리셋 및 BAD 유지
            self.body_absent_since = None
            self.is_user_away = False
        else:
            # 몸통까지 완전히 사라진 경우 5초 타이머 측정
            if self.body_absent_since is None:
                self.body_absent_since = now
            absent_elapsed = max(0.0, now - self.body_absent_since)
            if absent_elapsed >= self.ABSENCE_RESET_TIMEOUT:
                # 5초 이상 몸통 완전 미감지 -> 자리비움(이석) 확정 및 불량 상태 완전 해제
                for m in self.METRICS:
                    self.timers[m] = None
                    self.elapsed[m] = 0.0
                    self.states[m] = 'NORMAL'
                    self._was_bad_before_undetected[m] = False
                self.is_user_away = True
                return True

        for m in self.METRICS:
            if self.states[m] == 'BAD':
                # 이미 BAD였던 지표는 BAD 상태와 최소 버퍼 시간을 유지 (타이머 기준점만 정지 상태로 보존)
                self.elapsed[m] = max(self.elapsed[m], self.buffer_duration)
                self.timers[m] = None
            else:
                self.timers[m] = None
                self.elapsed[m] = 0.0
                self.states[m] = 'NORMAL'
        return False

    def update(
        self,
        detected_issues: Union[List[str], Set[str], Dict[str, bool]],
        curr_time: Optional[float] = None
    ) -> Dict[str, Dict[str, Union[str, float]]]:
        """
        현재 프레임에서 감지된 불량 지표 목록을 받아 각 지표별 상태 머신을 갱신.
        
        :param detected_issues: 감지된 불량 지표 목록 (예: ['Turtle Neck', 'trunk_flexion'] 또는 {'turtle_neck': True})
        :param curr_time: 현재 시각 타임스탬프 (미입력 시 time.time() 자동 사용)
        :return: 각 지표별 상태 딕셔너리 {'state': 'NORMAL'|'WARNING'|'BAD', 'elapsed': 초, 'display_name': 이름, 'code': 코드}
        """
        if curr_time is None:
            curr_time = time.time()

        # 정상 추적 재개 시 자리비움 타이머 및 플래그 해제
        self.body_absent_since = None
        self.is_user_away = False

        # 입력된 지표명을 표준 키(snake_case) 집합으로 변환
        active_set: Set[str] = set()
        if isinstance(detected_issues, dict):
            for k, is_bad in detected_issues.items():
                if is_bad:
                    active_set.add(PostureConfig.normalize_metric_name(k))
        else:
            for item in detected_issues:
                active_set.add(PostureConfig.normalize_metric_name(item))

        results: Dict[str, Dict[str, Union[str, float]]] = {}
        duration_threshold = self.buffer_duration

        for metric in self.METRICS:
            is_active = metric in active_set

            if is_active:
                # 불량 자세 감지됨
                if self.states[metric] == 'BAD' or self._was_bad_before_undetected.get(metric, False):
                    # 이전에 이미 BAD 상태였다가 화면 밖으로 나갔다 돌아왔는데 여전히 불량 자세인 경우 -> 즉시 BAD 유지
                    if self.timers[metric] is None:
                        self.elapsed[metric] = max(self.elapsed[metric], duration_threshold)
                        self.timers[metric] = curr_time - self.elapsed[metric]
                    else:
                        self.elapsed[metric] = max(duration_threshold, curr_time - self.timers[metric])
                    self.states[metric] = 'BAD'
                else:
                    if self.timers[metric] is None:
                        # 최초 불량 감지 시점 기록
                        self.timers[metric] = curr_time
                        self.elapsed[metric] = 0.0
                    else:
                        self.elapsed[metric] = max(0.0, curr_time - self.timers[metric])

                    # 버퍼 시간 초과 여부에 따라 3단계 상태 전이 (NORMAL -> WARNING -> BAD)
                    if self.elapsed[metric] >= duration_threshold:
                        self.states[metric] = 'BAD'
                    else:
                        self.states[metric] = 'WARNING'
            else:
                # 정자세로 복귀 -> 즉시 타이머 리셋 및 'NORMAL' 복귀
                self.timers[metric] = None
                self.elapsed[metric] = 0.0
                self.states[metric] = 'NORMAL'

            self._was_bad_before_undetected[metric] = False

            results[metric] = {
                'state': self.states[metric],
                'elapsed': round(self.elapsed[metric], 2),
                'display_name': self.DISPLAY_NAMES.get(metric, metric),
                'code': self.CODE_NAMES.get(metric, metric)
            }

        # 구 키 하위 호환 매핑
        results['screen_close'] = results['trunk_flexion']
        results['shoulder_tilt'] = results['shoulder_asymmetry']

        return results

    def get_confirmed_bad_issues(self) -> List[str]:
        """버퍼 시간을 초과하여 'BAD'로 확정된 불량 자세 지표 표시명 목록 반환"""
        return [self.DISPLAY_NAMES[m] for m in self.METRICS if self.states[m] == 'BAD']

    def get_confirmed_bad_codes(self) -> List[str]:
        """버퍼 시간을 초과하여 'BAD'로 확정된 불량 자세 지표 코드(예: TRUNK_FLEXION) 목록 반환"""
        return [self.CODE_NAMES[m] for m in self.METRICS if self.states[m] == 'BAD']

    def get_warning_issues(self) -> List[str]:
        """버퍼 시간 동안 지속 중인 'WARNING' 상태의 지표 표시명 목록 반환"""
        return [self.DISPLAY_NAMES[m] for m in self.METRICS if self.states[m] == 'WARNING']

    def get_warning_codes(self) -> List[str]:
        """버퍼 시간 동안 지속 중인 'WARNING' 상태의 지표 코드 목록 반환"""
        return [self.CODE_NAMES[m] for m in self.METRICS if self.states[m] == 'WARNING']

    def get_metric_state(self, metric: str) -> Tuple[str, float]:
        """특정 지표의 현재 (상태, 누적시간) 반환"""
        norm_key = PostureConfig.normalize_metric_name(metric)
        return self.states.get(norm_key, 'NORMAL'), self.elapsed.get(norm_key, 0.0)

    def is_any_bad(self) -> bool:
        """하나라도 'BAD' 확정 상태가 있는지 여부"""
        return any(s == 'BAD' for s in self.states.values())


# =====================================================================
# 가상 프레임 루프 테스트 실행 블록
# 캠 없이도 가상의 프레임 루프(정상 -> 불량 3초 유지 -> 복귀)를 시뮬레이션
# =====================================================================
if __name__ == '__main__':
    import sys
    if hasattr(sys.stdout, 'reconfigure'):
        sys.stdout.reconfigure(encoding='utf-8')

    print("=" * 70)
    print("  [테스트 1] PostureConfig 민감도 프리셋 및 커스텀 기능 검증")
    print("=" * 70)

    cfg = PostureConfig()
    print(f"1. 기본 민감도: '{cfg.sensitivity}', 버퍼 시간: {cfg.buffer_duration}초")
    print(f"   기본 임계값: {cfg.get_all_thresholds()}")

    cfg.set_sensitivity('high')
    print(f"2. 'high' 민감도 변경: {cfg.get_all_thresholds()}")

    cfg.set_sensitivity('low')
    print(f"3. 'low' 민감도 변경: {cfg.get_all_thresholds()}")

    cfg.set_sensitivity('medium')
    cfg.set_custom_threshold('turtle_neck', -10.5)
    cfg.set_buffer_duration(3.0)
    print(f"4. 'medium' 복귀 후 거북목 임계값 커스텀(-10.5%): {cfg.get_threshold('turtle_neck')}%")

    print("\n" + "=" * 70)
    print("  [테스트 2] PostureStateBuffer 시간 누적 상태 머신 시뮬레이션")
    print("  시나리오: 정상(1.0초) -> 거북목 3.5초 지속(경고 확정) -> 정자세 복귀(1.0초)")
    print("  설정된 버퍼 시간: 3.0초")
    print("=" * 70)

    buffer = PostureStateBuffer(config=cfg, buffer_duration=3.0)
    
    # 가상 시뮬레이션 타임스탬프 (0.5초 간격)
    simulated_timeline = [
        # (시뮬레이션 경과 초, 감지된 불량 자세 리스트, 설명)
        (0.0, [], "정상 자세 유지 중"),
        (0.5, [], "정상 자세 유지 중"),
        (1.0, ["Turtle Neck"], "거북목 최초 감지 (버퍼 타이머 작동 시작)"),
        (1.5, ["Turtle Neck"], "거북목 0.5초 지속 중"),
        (2.0, ["Turtle Neck"], "거북목 1.0초 지속 중"),
        (2.5, ["Turtle Neck"], "거북목 1.5초 지속 중"),
        (3.0, ["Turtle Neck"], "거북목 2.0초 지속 중"),
        (3.5, ["Turtle Neck"], "거북목 2.5초 지속 중 (임계 3.0초 미만)"),
        (4.0, ["Turtle Neck"], "거북목 3.0초 도달 -> [BAD] 최종 경고 확정!"),
        (4.5, ["Turtle Neck"], "거북목 3.5초 지속 -> [BAD] 상태 유지"),
        (5.0, [], "정상 자세로 복귀 -> 즉시 타이머 리셋 및 [GOOD] 복귀"),
        (5.5, [], "정상 자세 유지 중"),
    ]

    base_time = 1000.0  # 임의 기준 타임스탬프

    for sim_sec, issues, desc in simulated_timeline:
        curr_t = base_time + sim_sec
        status = buffer.update(issues, curr_time=curr_t)
        
        tn_info = status['turtle_neck']
        confirmed = buffer.get_confirmed_bad_issues()
        warnings = buffer.get_warning_issues()
        
        state_str = tn_info['state']
        elapsed_str = f"{tn_info['elapsed']:.1f}s"
        
        print(f"[{sim_sec:4.1f}s] 감지: {str(issues):15s} | 상태: {state_str:7s} (누적: {elapsed_str}) "
              f"| 확정경고: {str(confirmed):15s} | {desc}")

    print("\n" + "=" * 70)
    print("  [테스트 3] 다중 지표 독립 타이머 간섭 배제 테스트")
    print("  시나리오: 거북목(0.0s 시작) + 라운드숄더(1.5s 시작)")
    print("=" * 70)

    buffer.reset()
    multi_timeline = [
        (0.0, ["Turtle Neck"]),
        (1.5, ["Turtle Neck", "Round Shoulder"]),
        (3.0, ["Turtle Neck", "Round Shoulder"]),  # Turtle Neck은 3.0초 도달(BAD), Round Shoulder는 1.5초(WARNING)
        (3.5, ["Round Shoulder"]),                 # Turtle Neck은 정자세 복귀(GOOD), Round Shoulder는 계속 진행
        (4.5, ["Round Shoulder"]),                 # Round Shoulder 3.0초 도달(BAD)
        (5.0, [])                                  # 전원 정자세 복귀(GOOD)
    ]

    for sim_sec, issues in multi_timeline:
        curr_t = base_time + sim_sec
        buffer.update(issues, curr_time=curr_t)
        tn_st, tn_el = buffer.get_metric_state('turtle_neck')
        rs_st, rs_el = buffer.get_metric_state('round_shoulder')
        print(f"[{sim_sec:4.1f}s] 거북목: {tn_st}({tn_el:.1f}s) | "
              f"라운드숄더: {rs_st}({rs_el:.1f}s) | 확정목록: {buffer.get_confirmed_bad_issues()}")

    print("=" * 70)
    print("  모든 테스트가 성공적으로 완료되었습니다!")
    print("=" * 70)
