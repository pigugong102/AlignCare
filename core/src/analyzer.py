import math
import time
import threading
from src.config import *
from src.buffer import PostureConfig, PostureStateBuffer

class PostureAnalyzer:
    def __init__(self):
        self._lock = threading.RLock()
        self.calib_state = 'IDLE'
        self.timer_start = 0.0
        self.calib_samples = []
        self.calib_banner_msg = None
        self.calib_banner_expire = 0.0
        self.calib_banner_color = (0, 255, 255)
        self.is_facing_side = False
        
        self.base_face_width = None
        self.base_sh_dist = None
        self.base_neck_drop = None
        self.base_sh_tilt = None
        self.base_sh_tilt_signed = None
        self.base_neck_anchor = None
        self.base_nose_y = None
        self.base_sh_y = None
        
        # 1. 민감도 프리셋 관리 (high / medium / low)
        self.config = PostureConfig(
            sensitivity=DEFAULT_SENSITIVITY,
            buffer_duration=DEFAULT_BUFFER_DURATION
        )
        
        # 2. 4대 지표 독립 시간 누적 상태 머신 (기본 3.0초 버퍼)
        self.buffer = PostureStateBuffer(config=self.config)

        # 3. 외부 블루투스 센서(등 Pitch 각도) 연동 및 비전-센서 교차검증 상태
        self.external_sensor_pitch = None
        self.external_sensor_updated_at = 0.0
        self.back_pitch_threshold = 9.0
        self.latest_vision_protruded = False
        self.latest_vision_angle = 0.0
        self.latest_cross_verified_posture = 'NORMAL'
        self.latest_shoulder_side = 'LEFT_SHOULDER'
        self.latest_raw_detected = []
        self.latest_detailed_confirmed = []
        self.latest_metrics = None
        self.latest_buffer_status = None
        self.latest_is_undetected = True
        self.calib_tracking_lost_frames = 0
        self.last_calib_failed = False
        self.last_calib_motion_std = 0.0
        
    @staticmethod
    def _check_calibration_stability(samples, threshold=CALIB_MOTION_THRESHOLD):
        """
        수집된 랜드마크 프레임 샘플의 표준편차(Standard Deviation) 및 분산(Variance)을 계산하여
        움직임 안정성 검증 (True: 안정 확정, False: 과도한 움직임으로 실패)
        """
        samples = tuple(samples)
        n = len(samples)
        if n < 5:
            return False, 999.0, {}

        # 1. 안면 코 좌표 (x, y) 분산 및 표준편차
        nose_xs = [s['nose_x'] for s in samples]
        nose_ys = [s['nose_y'] for s in samples]
        mean_nx = sum(nose_xs) / n
        mean_ny = sum(nose_ys) / n
        var_nx = sum((x - mean_nx) ** 2 for x in nose_xs) / n
        var_ny = sum((y - mean_ny) ** 2 for y in nose_ys) / n
        std_nose = math.sqrt(var_nx + var_ny)

        # 2. 어깨 중점(목 기저) 좌표 분산 및 표준편차
        sh_ys = [s['sh_y'] for s in samples]
        mean_shy = sum(sh_ys) / n
        var_shy = sum((y - mean_shy) ** 2 for y in sh_ys) / n
        std_sh_y = math.sqrt(var_shy)

        # 3. 목 높이 편차 (상하 들썩임/끄덕임) 분산 및 표준편차
        neck_drops = [s['neck_drop'] for s in samples]
        mean_nd = sum(neck_drops) / n
        var_nd = sum((x - mean_nd) ** 2 for x in neck_drops) / n
        std_neck = math.sqrt(var_nd)

        # 4. 얼굴 너비 (전방 쏠림/후퇴) 분산 및 표준편차
        fw_list = [s['face_width'] for s in samples]
        mean_fw = sum(fw_list) / n
        var_fw = sum((x - mean_fw) ** 2 for x in fw_list) / n
        std_fw = math.sqrt(var_fw)

        # 5. 어깨 폭 분산 및 표준편차
        sd_list = [s['sh_dist'] for s in samples]
        mean_sd = sum(sd_list) / n
        var_sd = sum((x - mean_sd) ** 2 for x in sd_list) / n
        std_sd = math.sqrt(var_sd)

        # 종합 움직임 표준편차 (픽셀 단위 가중 합성)
        composite_motion_std = (std_nose * 0.35) + (std_neck * 0.30) + (std_sh_y * 0.15) + (std_fw * 0.10) + (std_sd * 0.10)

        details = {
            'composite': composite_motion_std,
            'std_nose': std_nose,
            'std_neck': std_neck,
            'std_sh_y': std_sh_y,
            'std_face_width': std_fw,
            'std_sh_dist': std_sd
        }

        is_stable = composite_motion_std <= threshold
        return is_stable, composite_motion_std, details

    def set_sensitivity(self, level: str):
        """민감도 실시간 변경 ('high', 'medium', 'low')"""
        with self._lock:
            self.config.set_sensitivity(level)
            print(f"[설정 변경] 민감도: {level.upper()} (임계치: {self.config.get_all_thresholds()})")
        
    def set_buffer_duration(self, seconds: float):
        """버퍼 지속 시간 실시간 변경 (1.0 ~ 60.0초)"""
        with self._lock:
            self.buffer.set_buffer_duration(seconds)
            print(f"[설정 변경] 시간 버퍼: {seconds:.1f}초")
        
    def request_calibration(self):
        """영점 캘리브레이션 요청 (READY 1.5초 -> CALIBRATING 5.0초 -> 검증 후 확정/롤백)"""
        with self._lock:
            self.calib_state = 'READY'
            self.timer_start = time.time()
            self.calib_samples.clear()
            self.calib_banner_msg = None
            self.calib_tracking_lost_frames = 0
            self.last_calib_failed = False
            self.last_calib_motion_std = 0.0
            self.latest_vision_protruded = False
            self.latest_cross_verified_posture = 'NORMAL'
            self.latest_raw_detected = []
            self.latest_detailed_confirmed = []
            self.latest_metrics = None
            self.latest_buffer_status = None
            self.buffer.reset()
            print(f"[캘리브레이션] 영점 설정 시작: {READY_DURATION}초 준비 후 {CALIB_DURATION}초간 안정성 검증 데이터를 수집합니다.")

    def update_external_sensor(self, sensor_pitch, pitch_threshold=None):
        """웹 UI(블루투스 BLE)에서 수신된 실시간 등 센서 Pitch 각도 주입"""
        with self._lock:
            if sensor_pitch is not None:
                try:
                    val = float(sensor_pitch)
                    if math.isfinite(val):
                        self.external_sensor_pitch = val
                        self.external_sensor_updated_at = time.time()
                except (ValueError, TypeError):
                    pass
            if pitch_threshold is not None:
                try:
                    th_val = float(pitch_threshold)
                    if math.isfinite(th_val):
                        self.back_pitch_threshold = th_val
                except (ValueError, TypeError):
                    pass

    def clear_external_sensor(self):
        """블루투스 기기 연결 해제 시 외부 센서 각도 즉시 초기화"""
        with self._lock:
            self.external_sensor_pitch = None
            self.external_sensor_updated_at = 0.0

    def is_external_sensor_active(self, curr_time: float = None) -> bool:
        with self._lock:
            now_t = time.time() if curr_time is None else curr_time
            return (
                self.external_sensor_pitch is not None
                and (now_t - self.external_sensor_updated_at) < 15.0
            )

    def _get_sensor_angle_hud_text(self, curr_time: float, allow_vision_fallback: bool = True) -> str:
        """HUD 내 Sensor Angle 실시간 각도 문자열 반환 (블루투스 센서 연결 시 실시간 각도 표출)"""
        if self.is_external_sensor_active(curr_time):
            return f"Sensor Angle: {self.external_sensor_pitch:.1f} deg"
        return "Sensor Angle: --.- deg"

    def reset_calibration(self):
        """영점 기준값 초기화 (IDLE 상태로 복원)"""
        with self._lock:
            self.calib_state = 'IDLE'
            self.calib_samples.clear()
            self.base_face_width = None
            self.base_sh_dist = None
            self.base_neck_drop = None
            self.base_sh_tilt = None
            self.base_sh_tilt_signed = None
            self.base_neck_anchor = None
            self.base_nose_y = None
            self.base_sh_y = None
            self.latest_vision_angle = 0.0
            self.latest_vision_protruded = False
            self.latest_cross_verified_posture = 'NORMAL'
            self.latest_raw_detected = []
            self.latest_detailed_confirmed = []
            self.latest_metrics = None
            self.latest_buffer_status = None
            self.calib_banner_msg = None
            self.calib_banner_expire = 0.0
            self.calib_banner_color = (0, 255, 255)
            self.buffer.reset()
            print("[캘리브레이션] 영점 기준값이 초기화되었습니다.")

    def _abort_calibration_on_undetected(self, curr_time, force=False):
        """캘리브레이션(READY / CALIBRATING) 도중 화면 이탈/미인식 발생 시 즉시 중단 및 기존 영점 롤백"""
        if self.calib_state in ('READY', 'CALIBRATING'):
            if not force:
                self.calib_tracking_lost_frames += 1
                if self.calib_tracking_lost_frames < 30:
                    return
            self.calib_tracking_lost_frames = 0
            self.calib_samples.clear()
            self.last_calib_failed = True
            self.calib_banner_msg = None
            self.calib_banner_expire = curr_time + 4.0
            self.calib_banner_color = (0, 0, 255)
            print("[실패] 캘리브레이션 도중 화면 이탈/미인식이 발생하여 영점 설정을 중단했습니다.")
            if self.base_face_width is not None:
                self.calib_state = 'DONE'
            else:
                self.calib_state = 'IDLE'

    def confirm_calibration(self):
        """웹 UI 완료 시점에 수집된 샘플의 움직임 안정성(표준편차)을 검증한 뒤 영점 확정 또는 롤백"""
        with self._lock:
            if self.calib_state not in ('READY', 'CALIBRATING'):
                return (self.calib_state == 'DONE') and not self.last_calib_failed

            is_final_stable, final_std, _ = self._check_calibration_stability(self.calib_samples)
            has_enough_samples = len(self.calib_samples) >= 5
            self.last_calib_motion_std = final_std

            if is_final_stable and has_enough_samples:
                n_samples = len(self.calib_samples)
                self.base_face_width = sum(s['face_width'] for s in self.calib_samples) / n_samples
                self.base_sh_dist = sum(s['sh_dist'] for s in self.calib_samples) / n_samples
                self.base_neck_drop = sum(s['neck_drop'] for s in self.calib_samples) / n_samples
                self.base_sh_tilt = sum(s['sh_tilt'] for s in self.calib_samples) / n_samples
                self.base_sh_tilt_signed = sum(s.get('sh_tilt_signed', s['sh_tilt']) for s in self.calib_samples) / n_samples
                avg_sh_x = sum(s['sh_x'] for s in self.calib_samples) / n_samples
                avg_sh_y = sum(s['sh_y'] for s in self.calib_samples) / n_samples
                self.base_neck_anchor = (int(avg_sh_x), int(avg_sh_y))
                self.base_nose_y = sum(s['nose_y'] for s in self.calib_samples) / n_samples
                self.base_sh_y = avg_sh_y
                self.calib_samples.clear()
                self.calib_state = 'DONE'
                self.last_calib_failed = False
                self.buffer.reset()
                self.calib_banner_msg = None
                self.calib_banner_expire = time.time() + 3.0
                self.calib_banner_color = (0, 255, 0)
                print(f"[성공] 영점 확정 저장 (Face={self.base_face_width:.1f}, Sh={self.base_sh_dist:.1f}, Neck={self.base_neck_drop:.1f}, Std={final_std:.1f}px)")
                return True
            else:
                self.calib_samples.clear()
                self.last_calib_failed = True
                self.calib_banner_msg = f"Motion Std: {final_std:.1f}px / {CALIB_MOTION_THRESHOLD:.1f}px"
                self.calib_banner_expire = time.time() + 5.0
                self.calib_banner_color = (0, 0, 255)
                print(f"[실패] 움직임이 심해 영점 설정에 실패했습니다 (표준편차: {final_std:.1f}px > 임계치: {CALIB_MOTION_THRESHOLD:.1f}px). 바른 자세 유지 후 다시 시도해주세요.")
                if self.base_face_width is not None:
                    self.calib_state = 'DONE'
                else:
                    self.calib_state = 'IDLE'
                self.buffer.reset()
                return False
            
    def evaluate(self, landmarks_data):
        with self._lock:
            return self._evaluate_locked(landmarks_data)

    def _evaluate_locked(self, landmarks_data):
        curr_time = time.time()
        self.latest_is_undetected = True

        # 0. 캘리브레이션 시퀀스 최우선 처리 (일시적 관절 미인식/경계 프레임이 있어도 타이머와 상태가 멈추지 않도록 보장)
        if self.calib_state == 'READY':
            self.latest_metrics = None
            self.latest_buffer_status = None
            has_valid_ready_frame = bool(
                landmarks_data
                and landmarks_data.get('is_tracking_ok')
                and not landmarks_data.get('is_out_of_bounds')
                and not landmarks_data.get('is_intruder_rejected', False)
                and 'metrics_raw' in landmarks_data
            )
            if has_valid_ready_frame:
                self.calib_tracking_lost_frames = 0
            else:
                self.calib_tracking_lost_frames += 1
                if self.calib_tracking_lost_frames >= 45:
                    self._abort_calibration_on_undetected(curr_time, force=True)
                    status_texts = [
                        f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                        "Neck: --.-% | Shld: --.-%",
                        "Trunk: --.-% | Tilt: --.-%",
                        self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
                    ]
                    return None, None, False, status_texts, (0, 0, 255)

            elapsed = curr_time - self.timer_start
            rem = max(0.0, READY_DURATION - elapsed)
            status_texts = [
                f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                f"Ready Timer: {rem:.1f}s",
                self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
            ]
            if elapsed >= READY_DURATION:
                self.calib_state = 'CALIBRATING'
                self.timer_start = curr_time
                self.calib_samples.clear()
                self.calib_tracking_lost_frames = 0
            return None, None, False, status_texts, (0, 255, 255)

        if self.calib_state == 'CALIBRATING':
            self.latest_metrics = None
            self.latest_buffer_status = None
            elapsed = curr_time - self.timer_start
            rem = max(0.0, CALIB_DURATION - elapsed)
            has_valid_frame = bool(
                landmarks_data
                and landmarks_data.get('is_tracking_ok')
                and not landmarks_data.get('is_out_of_bounds')
                and not landmarks_data.get('is_intruder_rejected', False)
                and 'metrics_raw' in landmarks_data
                and landmarks_data['metrics_raw'].get('curr_neck_drop', 0.0) > 15.0
            )
            if has_valid_frame:
                self.calib_tracking_lost_frames = 0
                raw = landmarks_data['metrics_raw']
                pts = landmarks_data['points']
                pt1 = pts['pt1']
                neck_anchor_pt = pts.get('neck_anchor') or pts.get('pt2') or (0, 0)
                self.calib_samples.append({
                    'face_width': float(raw['curr_face_width']),
                    'sh_dist': float(raw['curr_sh_dist']),
                    'neck_drop': float(raw['curr_neck_drop']),
                    'sh_tilt': float(raw['curr_sh_tilt']),
                    'sh_tilt_signed': float(raw.get('curr_sh_tilt_signed', raw['curr_sh_tilt'])),
                    'nose_x': float(raw['nose_x']),
                    'nose_y': float(raw.get('nose_y', pt1[1])),
                    'sh_x': float(raw.get('neck_anchor_x', neck_anchor_pt[0])),
                    'sh_y': float(raw['neck_anchor_y'])
                })
            else:
                self.calib_tracking_lost_frames += 1
                if self.calib_tracking_lost_frames >= 45:
                    self._abort_calibration_on_undetected(curr_time, force=True)
                    status_texts = [
                        f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                        "Neck: --.-% | Shld: --.-%",
                        "Trunk: --.-% | Tilt: --.-%",
                        self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
                    ]
                    return None, None, False, status_texts, (0, 0, 255)

            is_stable, curr_motion_std, _ = self._check_calibration_stability(self.calib_samples)
            status_color = (0, 255, 255) if is_stable else (0, 140, 255)
            status_texts = [
                f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                f"Calib Timer: {rem:.1f}s",
                f"Motion Std: {curr_motion_std:.1f}px / {CALIB_MOTION_THRESHOLD:.1f}px",
                self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
            ]

            if elapsed >= CALIB_DURATION:
                self.confirm_calibration()

            return None, None, False, status_texts, status_color
        
        # 1. 화면 미인식(UNDETECTED) 안전 처리: 사람 미감지, 가시성 저하, 화면 이탈
        if not landmarks_data:
            self.buffer.reset_on_undetected(is_body_present=False, curr_time=curr_time)
            self.latest_metrics = None
            self.latest_buffer_status = None

            # 불량 자세 상태에서 몸통이 사라진 직후 5초 이내에는 BAD 유지, 5초 경과 시 자리비움(AWAY)으로 불량 해제
            if self.buffer.was_bad_before_undetected and not self.buffer.is_user_away:
                absent_elapsed = (curr_time - self.buffer.body_absent_since) if self.buffer.body_absent_since else 0.0
                rem_away = max(0.0, self.buffer.ABSENCE_RESET_TIMEOUT - absent_elapsed)
                confirmed_now = self.buffer.get_confirmed_bad_issues()
                status_texts = [
                    f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                    f"Away Timer: {rem_away:.1f}s",
                    "Neck: --.-% | Shld: --.-%",
                    "Trunk: --.-% | Tilt: --.-%",
                    self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
                ]
                if self.calib_banner_msg and curr_time < self.calib_banner_expire:
                    status_texts.append(self.calib_banner_msg)
                return confirmed_now, None, False, status_texts, (0, 0, 255)

            self.latest_vision_protruded = False
            self.latest_raw_detected = []
            self.latest_detailed_confirmed = []
            self.latest_cross_verified_posture = 'NORMAL'
            status_texts = [
                f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                "Neck: --.-% | Shld: --.-%",
                "Trunk: --.-% | Tilt: --.-%",
                self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
            ]
            if self.calib_banner_msg and curr_time < self.calib_banner_expire:
                status_texts.append(self.calib_banner_msg)
            return None, None, False, status_texts, (0, 165, 255)
            
        if not landmarks_data.get('is_tracking_ok'):
            is_body_present = bool(landmarks_data.get('is_body_present', False))
            self.buffer.reset_on_undetected(is_body_present=is_body_present, curr_time=curr_time)
            self.latest_metrics = None
            self.latest_buffer_status = None
            if not self.buffer.was_bad_before_undetected:
                self.latest_vision_protruded = False
                self.latest_cross_verified_posture = 'NORMAL'
                self.latest_raw_detected = []
                self.latest_detailed_confirmed = []
            confirmed_now = self.buffer.get_confirmed_bad_issues() if self.buffer.was_bad_before_undetected else None
            undet_color = (0, 0, 255) if self.buffer.was_bad_before_undetected else (0, 165, 255)
            status_texts = [
                f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                "Neck: --.-% | Shld: --.-%",
                "Trunk: --.-% | Tilt: --.-%",
                self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
            ]
            if self.calib_banner_msg and curr_time < self.calib_banner_expire:
                status_texts.append(self.calib_banner_msg)
            return confirmed_now, None, False, status_texts, undet_color
            
        if landmarks_data.get('is_out_of_bounds'):
            is_body_present = bool(landmarks_data.get('is_body_present', True))
            self.buffer.reset_on_undetected(is_body_present=is_body_present, curr_time=curr_time)
            self.latest_metrics = None
            self.latest_buffer_status = None
            if not self.buffer.was_bad_before_undetected:
                self.latest_vision_protruded = False
                self.latest_cross_verified_posture = 'NORMAL'
                self.latest_raw_detected = []
                self.latest_detailed_confirmed = []
            confirmed_now = self.buffer.get_confirmed_bad_issues() if self.buffer.was_bad_before_undetected else None
            undet_color = (0, 0, 255) if self.buffer.was_bad_before_undetected else (0, 165, 255)
            status_texts = [
                f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s",
                "Neck: --.-% | Shld: --.-%",
                "Trunk: --.-% | Tilt: --.-%",
                self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False)
            ]
            if self.calib_banner_msg and curr_time < self.calib_banner_expire:
                status_texts.append(self.calib_banner_msg)
            return confirmed_now, None, False, status_texts, undet_color
            
        raw = landmarks_data['metrics_raw']
        self.calib_tracking_lost_frames = 0
        
        ref_face_width = self.base_face_width if (self.calib_state == 'DONE' and self.base_face_width is not None) else raw['curr_face_width']
        curr_yaw_ratio = abs(raw['nose_x'] - raw['curr_face_center_x']) / max(1e-5, ref_face_width)
        
        status_texts = []
        status_color = (0, 255, 0)
        issues = []
        metrics_dict = None
        
        # 2. 실시간 자세 분석 및 평가 단계 (DONE)
        if self.calib_state == 'DONE':
            # 상체 전방 숙임(카메라 근접) 시 픽셀 스케일 확대에 따른 거북목(neck_drop) 왜곡 보정
            # (과보정으로 인해 얼굴이 조금만 커져도 무조건 거북목으로 오판되는 현상 방지를 위해 45% 완만 보정 적용)
            face_scale_ratio = raw['curr_face_width'] / max(1e-5, self.base_face_width)
            scale_comp = 1.0 + max(0.0, face_scale_ratio - 1.0) * 0.45
            effective_neck_drop = float(raw['curr_neck_drop'])
            if (
                self.base_nose_y is not None
                and self.base_sh_y is not None
                and face_scale_ratio < 1.08
                and 'nose_y' in raw
                and 'neck_anchor_y' in raw
            ):
                # 어깨만 으쓱(neck_anchor_y 상승)하고 머리가 앞으로 튀어나오거나 숙여지지 않은 경우 거북목 오판 방지
                sh_rise = max(0.0, float(self.base_sh_y) - float(raw['neck_anchor_y']))
                nose_rise = max(0.0, float(self.base_nose_y) - float(raw['nose_y']))
                nose_drop = max(0.0, float(raw['nose_y']) - float(self.base_nose_y))
                shrug_only = max(0.0, sh_rise - nose_rise)
                if shrug_only > 0.0 and sh_rise > (nose_drop * 1.2):
                    effective_neck_drop += shrug_only * 0.90
            corrected_neck_drop = effective_neck_drop / scale_comp
            neck_diff = ((corrected_neck_drop / max(1e-5, self.base_neck_drop)) - 1.0) * 100
            
            # 고개 푹 숙임 상태(코가 어깨선에 근접/하강)에서는 원근 왜곡으로 Yaw가 크게 계산되므로 회전 판정을 생략
            if neck_diff < -35.0:
                self.is_facing_side = False
            else:
                # 고개 숙임에 따른 Yaw 임계치 적응형 보정
                if neck_diff < PITCH_DROP_THRESHOLD:
                    enter_th = TH_YAW_ENTER * YAW_PITCH_COMP_RATIO
                    exit_th = TH_YAW_EXIT * YAW_PITCH_COMP_RATIO
                else:
                    enter_th = TH_YAW_ENTER
                    exit_th = TH_YAW_EXIT

                # 듀얼 모니터 회전(Yaw) 히스테리시스 판정
                if self.is_facing_side:
                    if curr_yaw_ratio < exit_th:
                        self.is_facing_side = False
                else:
                    if curr_yaw_ratio > enter_th:
                        self.is_facing_side = True
                    
            if self.is_facing_side:
                self.latest_is_undetected = True
                self.latest_vision_protruded = False
                self.latest_cross_verified_posture = 'NORMAL'
                self.latest_raw_detected = []
                self.latest_detailed_confirmed = []
                self.latest_metrics = None
                self.latest_buffer_status = None
                self.buffer.reset()
                status_color = (180, 180, 180)
                status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
                status_texts.append("Neck: --.-% | Shld: --.-%")
                status_texts.append("Trunk: --.-% | Tilt: --.-%")
                status_texts.append(self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False))
            else:
                is_intruder_rejected = bool(landmarks_data.get('is_intruder_rejected', False))
                self.latest_is_undetected = is_intruder_rejected
                # 4대 지표 실시간 편차 계산 (%)
                scale_diff = (face_scale_ratio - 1.0) * 100
                sh_diff = ((raw['curr_sh_dist'] / max(1e-5, self.base_sh_dist)) - 1.0) * 100
                
                # 어깨 비대칭: 영점(base_sh_tilt) 대비 상대적 기울기 변화율 및 좌·우 방향 산출
                signed_tilt_diff = 0.0
                if 'curr_sh_tilt_signed' in raw and self.base_sh_tilt_signed is not None:
                    curr_tilt_pct = (raw['curr_sh_tilt_signed'] / max(1e-5, raw['curr_sh_dist'])) * 100
                    base_tilt_pct = (self.base_sh_tilt_signed / max(1e-5, self.base_sh_dist)) * 100
                    signed_tilt_diff = curr_tilt_pct - base_tilt_pct
                    tilt_ratio = abs(signed_tilt_diff)
                elif self.base_sh_tilt is not None:
                    curr_tilt_pct = (raw['curr_sh_tilt'] / max(1e-5, raw['curr_sh_dist'])) * 100
                    base_tilt_pct = (self.base_sh_tilt / max(1e-5, self.base_sh_dist)) * 100
                    signed_tilt_diff = curr_tilt_pct - base_tilt_pct
                    tilt_ratio = abs(signed_tilt_diff)
                else:
                    signed_tilt_diff = (raw.get('curr_sh_tilt_signed', raw['curr_sh_tilt']) / max(1e-5, raw['curr_sh_dist'])) * 100
                    tilt_ratio = abs(signed_tilt_diff)

                if tilt_ratio > 1.0:
                    self.latest_shoulder_side = 'LEFT_SHOULDER' if signed_tilt_diff >= 0 else 'RIGHT_SHOULDER'
                
                # 4대 지표 편차 딕셔너리 (표준 키 및 하위 호환 키 동시 지원)
                metrics_dict = {
                    'trunk_flexion': scale_diff,       # 허리 굽힘 / 상체 숙임 (Trunk Flexion)
                    'turtle_neck': neck_diff,           # 거북목 (Turtle Neck)
                    'round_shoulder': sh_diff,          # 라운드숄더 (Round Shoulders)
                    'shoulder_asymmetry': tilt_ratio,   # 어깨 비대칭 (Shoulder Asymmetry)
                    'scale_diff': scale_diff,           # 기존 키 호환
                    'neck_diff': neck_diff,
                    'sh_diff': sh_diff,
                    'tilt_ratio': tilt_ratio
                }
                
                # 민감도 프리셋 임계치를 기준으로 순수 감지 여부 판정
                raw_detected = []
                th_trunk = self.config.get_threshold('trunk_flexion')
                th_neck = self.config.get_threshold('turtle_neck')
                is_vision_trunk = scale_diff > th_trunk
                is_vision_neck = neck_diff < th_neck
                is_vision_protruded = is_vision_trunk or is_vision_neck

                if is_intruder_rejected:
                    self.latest_vision_angle = 0.0
                    self.latest_vision_protruded = False
                    self.latest_cross_verified_posture = 'NORMAL'
                    self.latest_metrics = None
                    buffer_status = self.buffer.update({m: False for m in self.buffer.METRICS}, curr_time=curr_time)
                else:
                    self.latest_vision_angle = max(0.0, float(scale_diff) * 0.8 + max(0.0, -float(neck_diff)) * 0.5)
                    self.latest_metrics = {
                        'turtleNeck': round(float(neck_diff), 1),
                        'roundShoulder': round(float(sh_diff), 1),
                        'trunkFlexion': round(float(scale_diff), 1),
                        'shoulderTilt': round(float(tilt_ratio), 1),
                    }
                    sensor_active = self.is_external_sensor_active(curr_time)

                    if sensor_active:
                        # [비전-센서 교차검증(Cross-Verification) 수정]
                        # 웨어러블 센서는 목/상부 흉추에 부착되어 실제 경추·상체 굴곡 각도를 계측함.
                        # 센서 각도가 정상(예: 0° 부근, 임계치 미만)일 때 카메라 2D 노이즈만으로 무조건 거북목이 뜨지 않도록 교차검증!
                        is_sensor_bent = abs(self.external_sensor_pitch) >= self.back_pitch_threshold
                        if not is_sensor_bent:
                            # 센서가 정상 범위(0도 부근)이면 목/허리 굽힘 오판 차단
                            self.latest_vision_protruded = False
                            self.latest_cross_verified_posture = 'NORMAL'
                        else:
                            # 센서에서 전방 굴곡(임계치 이상)이 감지되었더라도, 카메라(비전)에서도 실제로
                            # 허리 굽힘 또는 거북목이 감지된 경우에만 불량으로 판정 (센서 단독 변화 오판 방지)
                            self.latest_vision_protruded = bool(is_vision_protruded)
                            if is_vision_trunk:
                                raw_detected.append('trunk_flexion')
                            if is_vision_neck:
                                raw_detected.append('turtle_neck')
                            if 'turtle_neck' in raw_detected:
                                self.latest_cross_verified_posture = 'TURTLE_NECK'
                            elif 'trunk_flexion' in raw_detected:
                                self.latest_cross_verified_posture = 'BENT_BACK'
                            else:
                                self.latest_cross_verified_posture = 'NORMAL'
                    else:
                        # 센서 미연결 시 비전 단독 4대 지표 판정 수행 (미세 노이즈 오판 방지를 위해 거북목 단독 임계치 마진 보강)
                        is_vision_neck_effective = neck_diff < (th_neck * 1.35)
                        self.latest_vision_protruded = bool(is_vision_trunk or is_vision_neck_effective)
                        if is_vision_trunk:
                            raw_detected.append('trunk_flexion')
                        if is_vision_neck_effective:
                            raw_detected.append('turtle_neck')
                        if 'turtle_neck' in raw_detected:
                            self.latest_cross_verified_posture = 'TURTLE_NECK'
                        elif 'trunk_flexion' in raw_detected:
                            self.latest_cross_verified_posture = 'BENT_BACK'
                        else:
                            self.latest_cross_verified_posture = 'NORMAL'

                    if sh_diff < self.config.get_threshold('round_shoulder'):
                        raw_detected.append('round_shoulder')
                    if tilt_ratio > self.config.get_threshold('shoulder_asymmetry'):
                        raw_detected.append('shoulder_asymmetry')
                        
                    # [적용 1] PostureStateBuffer 시간 누적 상태 갱신 (설정된 지연 시간 버퍼 머신)
                    buffer_status = self.buffer.update(raw_detected, curr_time=curr_time)

                self.latest_buffer_status = {
                    'turtleNeck': {
                        'state': buffer_status.get('turtle_neck', {}).get('state', 'NORMAL'),
                        'elapsed': round(float(buffer_status.get('turtle_neck', {}).get('elapsed', 0.0)), 1),
                    },
                    'roundShoulder': {
                        'state': buffer_status.get('round_shoulder', {}).get('state', 'NORMAL'),
                        'elapsed': round(float(buffer_status.get('round_shoulder', {}).get('elapsed', 0.0)), 1),
                    },
                    'trunkFlexion': {
                        'state': buffer_status.get('trunk_flexion', {}).get('state', 'NORMAL'),
                        'elapsed': round(float(buffer_status.get('trunk_flexion', {}).get('elapsed', 0.0)), 1),
                    },
                    'shoulderTilt': {
                        'state': buffer_status.get('shoulder_asymmetry', {}).get('state', 'NORMAL'),
                        'elapsed': round(float(buffer_status.get('shoulder_asymmetry', {}).get('elapsed', 0.0)), 1),
                    },
                }

                confirmed_bad = self.buffer.get_confirmed_bad_issues()  # 버퍼 초과 확정 경고
                warning_issues = self.buffer.get_warning_issues()       # 버퍼링 대기 목록

                detailed_raw = []
                for r_key in raw_detected:
                    if r_key == 'turtle_neck':
                        detailed_raw.append('TURTLE_NECK')
                    elif r_key == 'trunk_flexion':
                        detailed_raw.append('TRUNK_FLEXION')
                    elif r_key == 'round_shoulder':
                        detailed_raw.append('ROUND_SHOULDER')
                    elif r_key == 'shoulder_asymmetry':
                        detailed_raw.append(self.latest_shoulder_side)
                self.latest_raw_detected = detailed_raw

                detailed_confirmed = []
                for c_name in confirmed_bad:
                    up = c_name.upper()
                    if 'TURTLE' in up:
                        detailed_confirmed.append('TURTLE_NECK')
                    elif 'TRUNK' in up or 'FLEXION' in up:
                        detailed_confirmed.append('TRUNK_FLEXION')
                    elif 'ROUND' in up:
                        detailed_confirmed.append('ROUND_SHOULDER')
                    elif 'ASYMMETRY' in up or 'SHOULDER' in up:
                        detailed_confirmed.append(self.latest_shoulder_side)
                self.latest_detailed_confirmed = detailed_confirmed
                
                # 전체 상태 색상 결정 (NORMAL -> WARNING -> BAD)
                buf_dur = self.config.buffer_duration
                if len(confirmed_bad) > 0:
                    status_color = (0, 0, 255)  # 빨강 (3초 이상 지속되어 BAD 확정)
                elif len(warning_issues) > 0:
                    status_color = (0, 165, 255) # 주황 (3초 미만 버퍼링 WARNING)
                else:
                    status_color = (0, 255, 0)   # 초록 (정상 NORMAL)
                    
                # 상태 텍스트 조립 (수치만 표출)
                status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {buf_dur:.0f}s")
                
                # 진행 중인 불량 자세의 실시간 경과 시간 수치 표출
                active_badges = []
                for m_key in ('turtle_neck', 'trunk_flexion', 'shoulder_asymmetry', 'round_shoulder'):
                    if m_key in buffer_status:
                        info = buffer_status[m_key]
                        st = info['state']
                        el = info['elapsed']
                        name = info['display_name']
                        if st == 'BAD':
                            active_badges.append(f"{name}: {el:.1f}s")
                        elif st == 'WARNING':
                            active_badges.append(f"{name}: {el:.1f}s/{buf_dur:.0f}s")
                        
                if active_badges:
                    status_texts.append(", ".join(active_badges[:2]))
                    
                # 세부 편차 수치 및 실시간 각도(Sensor Angle) 통합 표시
                status_texts.append(f"Neck: {neck_diff:+.1f}% | Shld: {sh_diff:+.1f}%")
                status_texts.append(f"Trunk: {scale_diff:+.1f}% | Tilt: {tilt_ratio:.1f}%")
                status_texts.append(self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=True))
                
                issues = confirmed_bad
        else:
            self.latest_vision_protruded = False
            self.latest_raw_detected = []
            self.latest_detailed_confirmed = []
            self.latest_metrics = None
            self.latest_buffer_status = None
            status_color = (180, 180, 180)
            status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
            status_texts.append("Neck: --.-% | Shld: --.-%")
            status_texts.append("Trunk: --.-% | Tilt: --.-%")
            status_texts.append(self._get_sensor_angle_hud_text(curr_time, allow_vision_fallback=False))
            
        # 4. 캘리브레이션 결과 수치 배너 표출
        if self.calib_banner_msg and curr_time < self.calib_banner_expire:
            status_texts.append(self.calib_banner_msg)
            if self.calib_banner_color == (0, 0, 255):
                status_color = self.calib_banner_color
            
        return issues, metrics_dict, self.is_facing_side, status_texts, status_color
