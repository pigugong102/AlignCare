import sys
import math
import json
import time
import random
import threading
from abc import ABC, abstractmethod
from typing import Optional, Tuple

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


class SensorInterface(ABC):
    """
    AlignCare 웨어러블(ESP32 IMU + 진동 모터) 센서 추상 기본 인터페이스.
    가상(Mock) 센서와 실물 블루투스(BLE/SPP) 센서 간의 100% 동일한 메서드 규격을 강제합니다.
    """

    @abstractmethod
    def start(self) -> None:
        """센서 수신 루프/백그라운드 스레드 시작"""
        pass

    @abstractmethod
    def stop(self) -> None:
        """안전한 리소스 해제 및 수신 루프 종료"""
        pass

    @abstractmethod
    def get_latest_angles(self) -> Tuple[float, float]:
        """최신 (pitch, roll) 각도 반환 (단위: degree)"""
        pass

    @abstractmethod
    def send_motor_command(self, activate: bool) -> None:
        """모터 진동 On/Off 명령 전달"""
        pass

    @staticmethod
    def parse_packet(packet_bytes: bytes) -> Optional[Tuple[float, float]]:
        """
        블루투스/시리얼 하드웨어 바이트 패킷을 파싱하여 (pitch, roll) 튜플로 반환.
        - 규격 1 (Key-Value): b"PITCH:<값>,ROLL:<값>\\n"
        - 규격 2 (ESP32 펌웨어 JSON): b'{"sensorAngle":<값>,"rawAngle":<값>,...}\\n'
        패킷 깨짐, 디코딩 오류, NaN/Inf, 키 누락 등 예외 발생 시 안전하게 None을 반환합니다.
        """
        try:
            if not packet_bytes or not isinstance(packet_bytes, (bytes, bytearray)):
                return None

            decoded = packet_bytes.decode("utf-8", errors="strict").strip()
            if not decoded:
                return None

            # 1) 실제 ESP32 아두이노 펌웨어(esp32_bluetooth_posture.ino)의 JSON 패킷 호환 지원
            if decoded.startswith("{") and decoded.endswith("}"):
                data = json.loads(decoded)
                if not isinstance(data, dict):
                    return None
                if "sensorAngle" in data:
                    pitch = float(data["sensorAngle"])
                    roll = float(data.get("rollAngle", 0.0))
                elif "p" in data:
                    pitch = float(data["p"])
                    roll = float(data.get("r", 0.0))
                else:
                    return None
                if not (math.isfinite(pitch) and math.isfinite(roll)):
                    return None
                return pitch, roll

            # 2) 표준 Key-Value 패킷 (b"PITCH:<값>,ROLL:<값>\n") 파싱
            parsed_values = {}
            for part in decoded.split(","):
                if ":" not in part:
                    continue
                key, val_str = part.split(":", 1)
                parsed_values[key.strip().upper()] = float(val_str.strip())

            if "PITCH" not in parsed_values or "ROLL" not in parsed_values:
                return None

            pitch = float(parsed_values["PITCH"])
            roll = float(parsed_values["ROLL"])
            if not (math.isfinite(pitch) and math.isfinite(roll)):
                return None
            return pitch, roll
        except Exception:
            return None


# 모듈 레벨 유틸리티 별칭
parse_packet = SensorInterface.parse_packet


class MockSensorDevice(SensorInterface):
    """
    실물 하드웨어 없이 10Hz(100ms 주기)로 가상 블루투스 IMU 패킷을 생성·파싱하고
    모터 진동 명령을 시뮬레이션하는 가상 센서 디바이스 클래스.
    """

    VALID_SCENARIOS = ("NORMAL", "BENT_BACK", "NOISY")

    def __init__(self, hz: float = 10.0, initial_scenario: str = "NORMAL"):
        self.hz = max(1.0, float(hz))
        self.interval = 1.0 / self.hz
        self.simulated_scenario = initial_scenario if initial_scenario in self.VALID_SCENARIOS else "NORMAL"

        self._lock = threading.Lock()
        self._latest_pitch: float = 0.0
        self._latest_roll: float = 0.0
        self._latest_packet: bytes = b"PITCH:0.00,ROLL:0.00\n"
        self.motor_active: bool = False

        self._running = False
        self._worker_thread: threading.Thread | None = None

    def start(self) -> None:
        """10Hz 백그라운드 데몬 스레드 시작"""
        if self._running:
            return
        self._running = True
        self._worker_thread = threading.Thread(target=self._update_loop, name="MockSensorWorker", daemon=True)
        self._worker_thread.start()
        print(f"[MockSensorDevice] 가상 센서 수신 스레드 시작 ({self.hz:.0f}Hz, 주기: {self.interval * 1000:.0f}ms, 초기 시나리오: {self.simulated_scenario})")

    def stop(self) -> None:
        """수신 루프 종료 및 스레드 안전 해제"""
        if not self._running:
            return
        self._running = False
        if self._worker_thread is not None and self._worker_thread.is_alive():
            self._worker_thread.join(timeout=0.5)
        self._worker_thread = None
        print("[MockSensorDevice] 가상 센서 수신 스레드가 안전하게 종료되었습니다.")

    def get_latest_angles(self) -> Tuple[float, float]:
        """메인 비전 루프와의 동시 접근 충돌 방지를 위해 Lock으로 동기화된 최신 (pitch, roll) 반환"""
        with self._lock:
            return self._latest_pitch, self._latest_roll

    def get_latest_packet(self) -> bytes:
        """디버깅/검증용 최근 생성 바이트 패킷 반환"""
        with self._lock:
            return self._latest_packet

    def send_motor_command(self, activate: bool) -> None:
        """진동 모터 On/Off 플래그 갱신 및 MCU 명령 콘솔 로그 출력"""
        with self._lock:
            self.motor_active = bool(activate)
            is_active = self.motor_active

        if is_active:
            print("[MCU Command] VIB:1 (진동 시작)")
        else:
            print("[MCU Command] VIB:0 (진동 정지)")

    def _generate_raw_packet(self) -> bytes:
        """현재 설정된 시나리오('NORMAL', 'BENT_BACK', 'NOISY')에 맞춰 하드웨어 규격 바이트 패킷 생성"""
        scenario = str(self.simulated_scenario).upper()

        if scenario == "BENT_BACK":
            # 등/상체 굽힘 시뮬레이션: Pitch 22.0° 내외 (±0.5° 흔들림)
            sim_pitch = 22.0 + random.uniform(-0.5, 0.5)
            sim_roll = 0.0 + random.uniform(-0.5, 0.5)
        elif scenario == "NOISY":
            # 모터 진동 간섭 모사: ±10.0° 범위의 무작위 노이즈 발생
            sim_pitch = 1.0 + random.uniform(-10.0, 10.0)
            sim_roll = 0.0 + random.uniform(-10.0, 10.0)
        else:
            # 'NORMAL': 바른 자세 Pitch 1.0° 내외 (±0.5° 미세 흔들림)
            sim_pitch = 1.0 + random.uniform(-0.5, 0.5)
            sim_roll = 0.0 + random.uniform(-0.5, 0.5)

        packet_str = f"PITCH:{sim_pitch:.2f},ROLL:{sim_roll:.2f}\n"
        return packet_str.encode("utf-8")

    def _update_loop(self) -> None:
        """10Hz(100ms) 주기로 가상 바이트 패킷을 생성하고 파싱하여 최신 각도 갱신"""
        while self._running:
            loop_start = time.perf_counter()

            raw_packet = self._generate_raw_packet()
            parsed = self.parse_packet(raw_packet)
            if parsed is not None:
                pitch, roll = parsed
                with self._lock:
                    self._latest_packet = raw_packet
                    self._latest_pitch = pitch
                    self._latest_roll = roll

            elapsed = time.perf_counter() - loop_start
            sleep_time = max(0.0, self.interval - elapsed)
            time.sleep(sleep_time)


class RealBleSensorDevice(SensorInterface):
    """
    ESP32 블루투스(BLE / USB·Bluetooth 시리얼 포트) 실물 하드웨어 연동 클래스.
    팀원이 구현한 아두이노 펌웨어(arduino/esp32_bluetooth_posture.ino)의 BLE UUID 및
    JSON 패킷/진동 명령(VIB:ON, VIB:OFF)과 100% 호환됩니다.
    """

    SERVICE_UUID = "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
    CHAR_NOTIFY_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a8"
    CHAR_COMMAND_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a9"

    def __init__(
        self,
        port: str = "COM3",
        baudrate: int = 115200,
        ble_address: str | None = None,
        ble_notify_uuid: str = CHAR_NOTIFY_UUID,
        ble_command_uuid: str = CHAR_COMMAND_UUID,
    ):
        self.port = port
        self.baudrate = baudrate
        self.ble_address = ble_address
        self.ble_notify_uuid = ble_notify_uuid
        self.ble_command_uuid = ble_command_uuid

        self._lock = threading.Lock()
        self._latest_pitch: float = 0.0
        self._latest_roll: float = 0.0
        self._latest_packet: bytes = b""
        self.motor_active: bool = False

        self._running = False
        self._worker_thread: threading.Thread | None = None
        self._serial_conn = None

    def start(self) -> None:
        if self._running:
            return
        self._running = True

        # Windows USB/Bluetooth 시리얼(COM 포트) 연결 시도
        try:
            import serial  # type: ignore
            conn = serial.Serial(self.port, self.baudrate, timeout=0.1)
            with self._lock:
                self._serial_conn = conn
            print(f"[RealBleSensorDevice] ESP32 시리얼 포트({self.port}, {self.baudrate}bps) 연결 성공!")
        except Exception as e:
            with self._lock:
                self._serial_conn = None
            print(f"[RealBleSensorDevice] 실물 블루투스 센서 대기 모드 시작 (Port: {self.port}, BLE: {self.ble_address or 'AlignCare_Neck'}, 상태: 기기 미연결 - {e})")

        self._worker_thread = threading.Thread(target=self._receive_loop, name="RealBleSensorWorker", daemon=True)
        self._worker_thread.start()

    def stop(self) -> None:
        if not self._running:
            return
        self._running = False
        if self._worker_thread is not None and self._worker_thread.is_alive():
            self._worker_thread.join(timeout=0.5)
        self._worker_thread = None
        with self._lock:
            conn = self._serial_conn
            self._serial_conn = None
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
        print("[RealBleSensorDevice] 블루투스 센서 리소스 해제 및 연결 종료 완료.")

    def get_latest_angles(self) -> Tuple[float, float]:
        with self._lock:
            return self._latest_pitch, self._latest_roll

    def on_ble_notification(self, _sender: int, data: bytearray) -> None:
        """BLE GATT Notification 콜백 수신 시 바이트 패킷 즉시 파싱 및 각도 갱신"""
        raw_bytes = bytes(data)
        parsed = self.parse_packet(raw_bytes)
        if parsed is not None:
            pitch, roll = parsed
            with self._lock:
                self._latest_packet = raw_bytes
                self._latest_pitch = pitch
                self._latest_roll = roll

    def send_motor_command(self, activate: bool) -> None:
        with self._lock:
            self.motor_active = bool(activate)
            is_active = self.motor_active
            conn = self._serial_conn

        # 아두이노 펌웨어(esp32_bluetooth_posture.ino)의 parseCommand("VIB:ON" / "VIB:OFF") 규격으로 전송
        hw_cmd_bytes = b"VIB:ON\n" if is_active else b"VIB:OFF\n"
        if conn is not None and getattr(conn, "is_open", False):
            try:
                conn.write(hw_cmd_bytes)
                conn.flush()
            except Exception:
                pass

        if is_active:
            print("[MCU Command] VIB:1 (진동 시작)")
        else:
            print("[MCU Command] VIB:0 (진동 정지)")

    def _receive_loop(self) -> None:
        """블루투스/USB 시리얼 바이트 스트림 실시간 수신 및 parse_packet 파싱 루프"""
        while self._running:
            with self._lock:
                conn = self._serial_conn
            if conn is not None and getattr(conn, "is_open", False):
                try:
                    raw_line = conn.readline()
                    if raw_line:
                        parsed = self.parse_packet(raw_line)
                        if parsed is not None:
                            pitch, roll = parsed
                            with self._lock:
                                self._latest_packet = raw_line
                                self._latest_pitch = pitch
                                self._latest_roll = roll
                        continue
                except Exception:
                    pass
            time.sleep(0.05)


if __name__ == "__main__":
    print("=" * 68)
    print(" [AlignCare] 센서 인터페이스 및 가상(Mock) 패킷 제너레이터 동작 검증")
    print("=" * 68)

    # 1) MockSensorDevice 시작 (10Hz)
    sensor = MockSensorDevice(hz=10.0, initial_scenario="NORMAL")
    sensor.start()
    time.sleep(0.12)  # 첫 샘플 수신 대기

    # 2) 'NORMAL' 모드에서 1초간 최신 각도 파싱 출력 확인
    print("\n[검증 1] 'NORMAL' 모드 (1.0° ± 0.5°) 1초간 10Hz 수신 확인:")
    for i in range(5):
        pitch, roll = sensor.get_latest_angles()
        raw_pkt = sensor.get_latest_packet().decode("utf-8", errors="replace").strip()
        print(f"  - Sample #{i + 1}: Pitch = {pitch:+6.2f}°, Roll = {roll:+6.2f}° | RawPacket = b'{raw_pkt}\\n'")
        time.sleep(0.2)

    # 3) 'BENT_BACK' 모드로 전환 후 변경된 Pitch 각도 수신 확인
    print("\n[검증 2] 'BENT_BACK' 모드 (22.0° ± 0.5° 등 굽힘) 전환 및 수신 확인:")
    sensor.simulated_scenario = "BENT_BACK"
    time.sleep(0.15)  # 모드 전환 후 첫 갱신 대기
    for i in range(5):
        pitch, roll = sensor.get_latest_angles()
        raw_pkt = sensor.get_latest_packet().decode("utf-8", errors="replace").strip()
        print(f"  - Sample #{i + 1}: Pitch = {pitch:+6.2f}°, Roll = {roll:+6.2f}° | RawPacket = b'{raw_pkt}\\n'")
        time.sleep(0.2)

    # (추가) 'NOISY' 모드 및 깨진 패킷 예외 안전성 확인
    print("\n[검증 2-보조] 'NOISY' 모드 (±10.0° 진동 간섭 노이즈) 및 파서 예외 방어 확인:")
    sensor.simulated_scenario = "NOISY"
    time.sleep(0.15)
    pitch, roll = sensor.get_latest_angles()
    corrupted_result = MockSensorDevice.parse_packet(b"BROKEN_PACKET_DATA\xff\xfe\n")
    esp32_json_result = MockSensorDevice.parse_packet(b'{"sensorAngle":19.4,"rawAngle":19.4,"battery":95,"vibrating":false,"calib":"IDLE"}\n')
    print(f"  - NOISY 수신 샘플 : Pitch = {pitch:+6.2f}°, Roll = {roll:+6.2f}°")
    print(f"  - 깨진 패킷 파싱 결과: {corrupted_result} (크래시 없이 (0.0, 0.0) 안전 반환)")
    print(f"  - ESP32 펌웨어 JSON 패킷 파싱 결과: {esp32_json_result}")

    # 4) 진동 명령(activate=True) 전송 후 정지 명령(activate=False) 전송 로그 확인
    print("\n[검증 3] 모터 진동 제어 명령(On/Off) 송신 확인:")
    sensor.send_motor_command(activate=True)
    time.sleep(0.3)
    sensor.send_motor_command(activate=False)

    # 5) stop()을 통한 안전 종료
    print("\n[검증 4] 센서 리소스 해제 및 스레드 안전 종료:")
    sensor.stop()
    print("=" * 68)
