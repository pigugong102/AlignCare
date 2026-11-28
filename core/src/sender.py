import math
import time
import threading
import requests
from datetime import datetime

class PostureLogSender:
    """
    Spring Boot 백엔드(/api/posture/log)로 실시간 자세 측정 로그를
    비동기(백그라운드 스레드)로 전송하는 모듈 (사용자 분리 및 캘리브레이션/진동 세기 지원)
    """
    def __init__(self, base_url="http://127.0.0.1:18080", interval=1.0, user_id=None, default_vibration_level=3):
        self.endpoint = f"{base_url.rstrip('/')}/api/posture/log"
        self.interval = interval
        self.user_id = user_id
        self.default_vibration_level = default_vibration_level
        self.last_sent_time = 0.0
        self.lock = threading.Lock()
        self._wake_event = threading.Event()
        self._pending_payload = None
        self._running = True
        self._session = requests.Session()

        # 전송 전용 워커 스레드 (카메라 영상 렌더링에 딜레이가 발생하지 않도록 비동기 처리)
        self.worker_thread = threading.Thread(target=self._worker_loop, daemon=True)
        self.worker_thread.start()
        print(f"[SCV-CORE] PostureLogSender 초기화 완료 (엔드포인트: {self.endpoint}, 전송 주기: {self.interval}초, 사용자: {self.user_id or '활성 세션 자동'})")

    def update_base_url(self, base_url):
        self.endpoint = f"{base_url.rstrip('/')}/api/posture/log"

    def set_user_id(self, user_id):
        self.user_id = user_id

    def set_vibration_level(self, level: int):
        try:
            self.default_vibration_level = max(1, min(5, int(level)))
            print(f"[설정 변경] 기본 진동 세기: {self.default_vibration_level}단계")
        except (ValueError, TypeError):
            pass

    def send_posture_evaluation(self, landmarks_data, issues, metrics, is_facing_side, is_calibrated=True, sensor_angle=0.0, detailed_issues=None, sensor_connected=False):
        """
        Analyzer의 판정 결과를 받아 1초 주기마다 백엔드로 전송 대기열에 등록
        (영점 캘리브레이션이 완료된 상태일 때만 DB 적재 수행)
        """
        if not is_calibrated:
            return

        curr_time = time.time()
        if curr_time - self.last_sent_time < self.interval:
            return  # 1초 주기 스로틀링

        self.last_sent_time = curr_time

        # 1. 상태 판정 (미인식·화면이탈·측면회전·지표부재 시 절대 GOOD으로 집계하지 않고 UNDETECTED로 기록)
        if (
                landmarks_data is None
                or not landmarks_data.get('is_tracking_ok', True)
                or landmarks_data.get('is_out_of_bounds', False)
                or landmarks_data.get('is_intruder_rejected', False)
                or is_facing_side
                or metrics is None
        ):
            posture_status = "UNDETECTED"
            vision_angle = 0.0
            vibration_triggered = False
            vibration_level = 0
        elif issues and len(issues) > 0:
            posture_status = "BAD"
            vibration_triggered = bool(sensor_connected)
            if not vibration_triggered:
                vibration_level = 0
            elif self.default_vibration_level is not None:
                vibration_level = max(1, min(5, int(self.default_vibration_level)))
            else:
                vibration_level = min(5, max(1, len(issues) * 2))

            # 4대 지표(거북목, 허리 굽힘, 어깨 비대칭, 라운드숄더) 발생 편차를 대표 비전 각도/편차(-180 ~ 180도)로 매핑
            vision_angle = 0.0
            issue_str = " ".join(str(x).upper() for x in issues)
            if 'TURTLE' in issue_str and metrics and 'neck_diff' in metrics:
                vision_angle = max(-180.0, min(180.0, float(metrics['neck_diff'])))
            elif ('TRUNK' in issue_str or 'FLEXION' in issue_str) and metrics:
                val = metrics.get('trunk_flexion', metrics.get('scale_diff', 0.0))
                vision_angle = max(-180.0, min(180.0, float(val)))
            elif ('ASYMMETRY' in issue_str or 'TILT' in issue_str) and metrics and 'tilt_ratio' in metrics:
                vision_angle = max(-180.0, min(180.0, float(metrics['tilt_ratio'])))
            elif 'ROUND' in issue_str and metrics and 'sh_diff' in metrics:
                vision_angle = max(-180.0, min(180.0, float(metrics['sh_diff'])))
            elif metrics and 'neck_diff' in metrics:
                vision_angle = max(-180.0, min(180.0, float(metrics['neck_diff'])))
        else:
            posture_status = "GOOD"
            vibration_triggered = False
            vibration_level = 0
            vision_angle = 0.0
            if metrics and 'neck_diff' in metrics:
                vision_angle = max(-180.0, min(180.0, float(metrics['neck_diff'])))

        posture_types_str = None
        if posture_status == "BAD":
            if detailed_issues and len(detailed_issues) > 0:
                posture_types_str = ",".join(str(x).strip() for x in detailed_issues if x)
            elif issues and len(issues) > 0:
                mapped = []
                for item in issues:
                    up = str(item).upper()
                    if "TURTLE" in up:
                        mapped.append("TURTLE_NECK")
                    elif "TRUNK" in up or "FLEXION" in up:
                        mapped.append("TRUNK_FLEXION")
                    elif "ROUND" in up:
                        mapped.append("ROUND_SHOULDER")
                    elif "ASYMMETRY" in up or "SHOULDER" in up:
                        mapped.append("LEFT_SHOULDER")
                if mapped:
                    posture_types_str = ",".join(mapped)

        safe_sensor_angle = 0.0
        if sensor_angle is not None:
            try:
                val = float(sensor_angle)
                if math.isfinite(val):
                    safe_sensor_angle = round(max(-180.0, min(180.0, val)), 2)
            except (ValueError, TypeError):
                safe_sensor_angle = 0.0

        clean_user_id = str(self.user_id).strip() if (self.user_id is not None and str(self.user_id).strip()) else None

        payload = {
            "timestamp": datetime.now().strftime("%Y-%m-%dT%H:%M:%S"),
            "visionAngle": round(vision_angle, 2),
            "sensorAngle": safe_sensor_angle,
            "postureStatus": posture_status,
            "postureTypes": posture_types_str,
            "vibrationTriggered": vibration_triggered,
            "vibrationLevel": vibration_level,
            "userId": clean_user_id
        }

        with self.lock:
            self._pending_payload = payload
        self._wake_event.set()

    def _worker_loop(self):
        while self._running:
            self._wake_event.wait(timeout=0.5)
            self._wake_event.clear()

            if not self._running:
                break

            payload = None
            with self.lock:
                if self._pending_payload is not None:
                    payload = self._pending_payload
                    self._pending_payload = None

            if payload:
                try:
                    self._session.post(self.endpoint, json=payload, timeout=0.8)
                except Exception:
                    # 백엔드 서버가 아직 켜지지 않았거나 일시적 통신 불가 시 조용히 대기 (카메라 중단 방지)
                    pass

    def close(self):
        self._running = False
        self._wake_event.set()
        if self.worker_thread is not None and self.worker_thread.is_alive():
            self.worker_thread.join(timeout=1.0)
        try:
            self._session.close()
        except Exception:
            pass
