import os
import sys
import time
from dataclasses import dataclass
from typing import Optional

# Windows 콘솔 UTF-8 입출력 인코딩 보장 (단독 실행 시 한글 깨짐 방지)
if sys.platform.startswith("win"):
    if sys.stdout is not None and hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    if sys.stderr is not None and hasattr(sys.stderr, "reconfigure"):
        try:
            sys.stderr.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass

# 단독 실행 및 패키지 임포트 경로 모두 지원
try:
    from core.src.sensor_interface import SensorInterface, MockSensorDevice
except ImportError:
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from sensor_interface import SensorInterface, MockSensorDevice  # type: ignore


@dataclass
class CrossVerificationResult:
    """비전-센서 교차검증 단일 프레임/틱 판정 결과 데이터 클래스"""
    raw_posture: str          # 즉각 교차검증 분류: 'NORMAL' | 'TURTLE_NECK' | 'BENT_BACK'
    state: str                # 버퍼 적용 후 최종 상태: 'NORMAL' | 'BAD'
    confirmed_posture: str    # 확정된 세부 자세: 'NORMAL' | 'TURTLE_NECK' | 'BENT_BACK'
    vision_forward_ratio: float
    sensor_pitch: float
    sensor_roll: float
    accumulated_sec: float
    buffer_limit_sec: float
    penalty_score: int        # 감점 기준: TURTLE_NECK(-30), BENT_BACK(-20), NORMAL(0)
    is_vibrating: bool        # 현재 모터 진동 활성화 여부


class PostureCrossVerifier:
    """
    [AlignCare] 비전(얼굴/어깨 상대 전방 변위) + 웨어러블 IMU 센서(등 Pitch 각도) 교차검증 판정기.

    - 비전 단독 사용 시 상체/허리를 숙였을 때도 거북목으로 오판하는 한계를 해결하기 위해,
      등에 부착된 센서의 Pitch 각도와 교차검증(Cross-Verification)하여
      '순수 거북목(TURTLE_NECK)'과 '허리/등 굽힘(BENT_BACK)'을 정확히 분리 판정합니다.
    - 3.0초 타임버퍼(Time Buffer)와 엣지 트리거(Edge-trigger) 기반 MCU 진동 신호(VIB:1 / VIB:0) 제어를 수행합니다.
    """

    POSTURE_NORMAL = "NORMAL"
    POSTURE_TURTLE_NECK = "TURTLE_NECK"
    POSTURE_BENT_BACK = "BENT_BACK"

    STATE_NORMAL = "NORMAL"
    STATE_BAD = "BAD"

    PENALTY_MAP = {
        POSTURE_NORMAL: 0,
        POSTURE_TURTLE_NECK: -30,
        POSTURE_BENT_BACK: -20,
    }

    def __init__(
        self,
        sensor_interface: SensorInterface,
        vision_threshold: float = 1.2,
        back_pitch_threshold: float = 9.0,
        buffer_limit_sec: float = 3.0,
    ):
        self.sensor = sensor_interface
        self.vision_threshold = float(vision_threshold)
        self.back_pitch_threshold = float(back_pitch_threshold)
        self.buffer_limit_sec = float(buffer_limit_sec)

        # 타임버퍼 및 상태 제어 변수
        self.current_state: str = self.STATE_NORMAL
        self.confirmed_posture: str = self.POSTURE_NORMAL
        self.tracking_bad_posture: Optional[str] = None
        self.accumulated_bad_sec: float = 0.0
        self._last_eval_time: Optional[float] = None

        # MCU 진동 중복 전송 방지용 엣지 트리거 플래그
        self.is_vibrating: bool = False

    def classify_instant_posture(
        self,
        vision_forward_ratio: float,
        sensor_pitch: float,
        vision_threshold: Optional[float] = None,
        back_pitch_threshold: Optional[float] = None,
    ) -> str:
        """
        [비전-센서 교차검증 조건 분기]
        1) 비전 전방 돌출 감지 (vision_forward_ratio >= vision_threshold):
           - 센서 Pitch < back_pitch_threshold  -> 'TURTLE_NECK' (순수 거북목, -30점 대상)
           - 센서 Pitch >= back_pitch_threshold -> 'BENT_BACK'   (허리/등 굽힘으로 인한 전방 이동, -20점 대상)
        2) 비전 정상 수치 유지 (vision_forward_ratio < vision_threshold):
           - 센서 Pitch >= back_pitch_threshold -> 'BENT_BACK'   (등만 굽힌 상태, -20점 대상)
           - 센서 Pitch < back_pitch_threshold  -> 'NORMAL'      (정상 자세, 0점)
        """
        v_thresh = self.vision_threshold if vision_threshold is None else float(vision_threshold)
        p_thresh = self.back_pitch_threshold if back_pitch_threshold is None else float(back_pitch_threshold)

        is_vision_protruded = vision_forward_ratio >= v_thresh
        is_back_bent = sensor_pitch >= p_thresh

        if is_vision_protruded:
            if not is_back_bent:
                return self.POSTURE_TURTLE_NECK
            else:
                return self.POSTURE_BENT_BACK
        else:
            if is_back_bent:
                return self.POSTURE_BENT_BACK
            else:
                return self.POSTURE_NORMAL

    def update(
        self,
        vision_forward_ratio: float,
        dt: Optional[float] = None,
        vision_threshold: Optional[float] = None,
        back_pitch_threshold: Optional[float] = None,
    ) -> CrossVerificationResult:
        """
        최신 센서 각도(Pitch, Roll)를 읽어와 비전 전방 변위 수치와 교차검증하고,
        타임버퍼(기본 3.0초) 누적 및 MCU 모터 진동 제어(엣지 트리거)를 수행합니다.
        """
        now = time.monotonic()
        if dt is None:
            if self._last_eval_time is None:
                elapsed = 0.0
            else:
                elapsed = min(max(0.0, now - self._last_eval_time), 0.5)
        else:
            elapsed = max(0.0, float(dt))
        self._last_eval_time = now

        # 1. 센서 인터페이스에서 최신 (pitch, roll) 각도 수신
        sensor_pitch, sensor_roll = self.sensor.get_latest_angles()

        # 2. 비전-센서 교차검증 즉각 판정
        raw_posture = self.classify_instant_posture(
            vision_forward_ratio=vision_forward_ratio,
            sensor_pitch=sensor_pitch,
            vision_threshold=vision_threshold,
            back_pitch_threshold=back_pitch_threshold,
        )

        # 3. 타임버퍼(Time Buffer) 및 상태 제어
        if raw_posture == self.POSTURE_NORMAL:
            # 정상 자세 회복 시: 누적 버퍼 타이머 즉시 0 리셋 & 상태 즉시 'NORMAL' 복귀
            self.accumulated_bad_sec = 0.0
            self.tracking_bad_posture = None
            self.current_state = self.STATE_NORMAL
            self.confirmed_posture = self.POSTURE_NORMAL

            # 진동 중이었다면 즉시 정지 명령(VIB:0) 1회 전송 (Edge-trigger)
            if self.is_vibrating:
                self.is_vibrating = False
                self.sensor.send_motor_command(False)
        else:
            # 불량 자세('TURTLE_NECK' 또는 'BENT_BACK') 감지 시
            if self.tracking_bad_posture != raw_posture:
                # 불량 자세 유형이 새로 시작되었거나 변경된 경우 해당 유형으로 버퍼 누적 시작
                self.tracking_bad_posture = raw_posture
                self.accumulated_bad_sec = elapsed
            else:
                self.accumulated_bad_sec += elapsed

            # 버퍼 시간(3.0초) 도달 시 'BAD' 상태로 확정 및 모터 진동 시작 명령(VIB:1) 전송
            if self.accumulated_bad_sec + 1e-9 >= self.buffer_limit_sec:
                self.current_state = self.STATE_BAD
                self.confirmed_posture = raw_posture

                # 아직 진동 중이 아닐 때만 1회 진동 시작 명령 전송 (Edge-trigger)
                if not self.is_vibrating:
                    self.is_vibrating = True
                    self.sensor.send_motor_command(True)
            else:
                self.current_state = self.STATE_NORMAL
                self.confirmed_posture = self.POSTURE_NORMAL
                if self.is_vibrating:
                    self.is_vibrating = False
                    self.sensor.send_motor_command(False)

        penalty = self.PENALTY_MAP.get(raw_posture, 0)

        return CrossVerificationResult(
            raw_posture=raw_posture,
            state=self.current_state,
            confirmed_posture=self.confirmed_posture,
            vision_forward_ratio=float(vision_forward_ratio),
            sensor_pitch=sensor_pitch,
            sensor_roll=sensor_roll,
            accumulated_sec=self.accumulated_bad_sec,
            buffer_limit_sec=self.buffer_limit_sec,
            penalty_score=penalty,
            is_vibrating=self.is_vibrating,
        )


if __name__ == "__main__":
    print("=" * 78)
    print(" [AlignCare] 비전-센서 교차검증 판정(거북목/허리굽힘) 및 모터 제어 파이프라인 검증")
    print("=" * 78)

    # MockSensorDevice (10Hz) 생성 및 시작
    mock_sensor = MockSensorDevice(hz=10.0, initial_scenario="NORMAL")
    mock_sensor.start()
    time.sleep(0.15)

    # 교차검증 판정기 초기화 (비전 임계값: 1.2, 등 Pitch 임계값: 15.0°, 타임버퍼: 3.0초)
    verifier = PostureCrossVerifier(
        sensor_interface=mock_sensor,
        vision_threshold=1.2,
        back_pitch_threshold=15.0,
        buffer_limit_sec=3.0,
    )

    # -------------------------------------------------------------------------
    # 시나리오 1) 정자세 유지 (비전 정상 0.95 < 1.2, 센서 Pitch ~1.0° < 15.0°)
    # -------------------------------------------------------------------------
    print("\n[시나리오 1] 정자세 유지 (비전 전방변위: 0.95 [정상], 센서 시나리오: 'NORMAL' [~1.0°])")
    mock_sensor.simulated_scenario = "NORMAL"
    time.sleep(0.15)
    for step in range(1, 4):
        res = verifier.update(vision_forward_ratio=0.95, dt=1.0)
        print(
            f"  - [{step}.0s] 비전={res.vision_forward_ratio:.2f}, 센서Pitch={res.sensor_pitch:+5.2f}° "
            f"-> 분류={res.raw_posture} | 상태={res.state} | 버퍼={res.accumulated_sec:.1f}/{res.buffer_limit_sec:.1f}s "
            f"| 진동={res.is_vibrating}"
        )

    # -------------------------------------------------------------------------
    # 시나리오 2) 순수 거북목 발생 (비전 돌출 1.45 >= 1.2, 센서 Pitch ~1.0° < 15.0°)
    # -------------------------------------------------------------------------
    print("\n[시나리오 2] 순수 거북목 발생 (비전 전방변위: 1.45 [돌출], 센서 시나리오: 'NORMAL' [~1.0° 유지])")
    for step in range(1, 5):
        res = verifier.update(vision_forward_ratio=1.45, dt=1.0)
        print(
            f"  - [{step}.0s] 비전={res.vision_forward_ratio:.2f}, 센서Pitch={res.sensor_pitch:+5.2f}° "
            f"-> 교차검증={res.raw_posture}({res.penalty_score}점) | 버퍼={res.accumulated_sec:.1f}/{res.buffer_limit_sec:.1f}s "
            f"| 상태={res.state} (확정:{res.confirmed_posture}) | 진동={res.is_vibrating}"
        )

    print("\n  [시나리오 2-복구] 사용자가 바른 자세로 복귀 (비전 전방변위: 0.90 [정상]):")
    res_recover = verifier.update(vision_forward_ratio=0.90, dt=1.0)
    print(
        f"  - [복구 직후] 비전={res_recover.vision_forward_ratio:.2f}, 센서Pitch={res_recover.sensor_pitch:+5.2f}° "
        f"-> 교차검증={res_recover.raw_posture} | 버퍼={res_recover.accumulated_sec:.1f}/{res_recover.buffer_limit_sec:.1f}s (즉시 리셋) "
        f"| 상태={res_recover.state} | 진동={res_recover.is_vibrating}"
    )

    # -------------------------------------------------------------------------
    # 시나리오 3) 허리/등 굽힘 발생 (비전 돌출 1.45 >= 1.2, 센서 Pitch ~22.0° >= 15.0°)
    # -------------------------------------------------------------------------
    print("\n[시나리오 3] 허리/등 굽힘 발생 (비전 전방변위: 1.45 [돌출], 센서 시나리오: 'BENT_BACK' [~22.0° 주입])")
    mock_sensor.simulated_scenario = "BENT_BACK"
    time.sleep(0.15)  # 센서 스레드가 22.0° 패킷을 파싱할 시간 확보
    for step in range(1, 5):
        res = verifier.update(vision_forward_ratio=1.45, dt=1.0)
        print(
            f"  - [{step}.0s] 비전={res.vision_forward_ratio:.2f}, 센서Pitch={res.sensor_pitch:+5.2f}° "
            f"-> 교차검증={res.raw_posture}({res.penalty_score}점) | 버퍼={res.accumulated_sec:.1f}/{res.buffer_limit_sec:.1f}s "
            f"| 상태={res.state} (확정:{res.confirmed_posture}) | 진동={res.is_vibrating}"
        )

    print("\n  [시나리오 3-복구] 허리 펴고 정자세 복귀 (비전: 0.92, 센서: 'NORMAL'):")
    mock_sensor.simulated_scenario = "NORMAL"
    time.sleep(0.15)
    res_final = verifier.update(vision_forward_ratio=0.92, dt=1.0)
    print(
        f"  - [복구 직후] 비전={res_final.vision_forward_ratio:.2f}, 센서Pitch={res_final.sensor_pitch:+5.2f}° "
        f"-> 교차검증={res_final.raw_posture} | 버퍼={res_final.accumulated_sec:.1f}/{res_final.buffer_limit_sec:.1f}s "
        f"| 상태={res_final.state} | 진동={res_final.is_vibrating}"
    )

    print("\n[종료] 가상 센서 스레드 안전 종료 중...")
    mock_sensor.stop()
    print("=" * 78)
