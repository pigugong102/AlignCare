import time
from src.config import *
from src.buffer import PostureConfig, PostureStateBuffer
from src.scorer import PostureScorer

class PostureAnalyzer:
    def __init__(self):
        self.calib_state = 'IDLE'
        self.timer_start = 0.0
        self.calib_samples = []
        self.is_facing_side = False
        
        self.base_face_width = None
        self.base_sh_dist = None
        self.base_neck_drop = None
        self.base_sh_tilt = None
        
        # 1. 민감도 프리셋 관리 (high / medium / low)
        self.config = PostureConfig(
            sensitivity=DEFAULT_SENSITIVITY,
            buffer_duration=DEFAULT_BUFFER_DURATION
        )
        
        # 2. 4대 지표 독립 시간 누적 상태 머신 (기본 3.0초 버퍼)
        self.buffer = PostureStateBuffer(config=self.config)
        
        # 3. 100점 만점 실시간 자세 점수 산출기 (EMA 스무딩 적용)
        self.scorer = PostureScorer(
            alpha=SCORE_SMOOTHING_ALPHA,
            thresholds=self.config.get_all_thresholds()
        )
        
    def set_sensitivity(self, level: str):
        """민감도 실시간 변경 ('high', 'medium', 'low') 및 스코어러 임계치 동기화"""
        self.config.set_sensitivity(level)
        self.scorer.update_thresholds(self.config.get_all_thresholds())
        print(f"[설정 변경] 민감도: {level.upper()} (임계치: {self.config.get_all_thresholds()})")
        
    def set_buffer_duration(self, seconds: float):
        """버퍼 지속 시간 실시간 변경 (1.0 ~ 60.0초)"""
        self.buffer.set_buffer_duration(seconds)
        print(f"[설정 변경] 시간 버퍼: {seconds:.1f}초")
        
    def request_calibration(self):
        """영점 캘리브레이션 요청 (READY -> CALIBRATING -> DONE)"""
        if self.calib_state in ['IDLE', 'DONE']:
            self.calib_state = 'READY'
            self.timer_start = time.time()
            self.buffer.reset()
            self.scorer.reset()
            
    def evaluate(self, landmarks_data):
        curr_time = time.time()
        
        # 추적 예외 처리: 사람 미감지, 가시성 저하, 화면 이탈
        if not landmarks_data:
            self.buffer.reset()
            self.scorer.reset()
            return None, None, False, ["No Person Detected"], (0, 0, 255)
            
        if not landmarks_data.get('is_tracking_ok'):
            self.buffer.reset()
            return None, None, False, ["Adjust Body: Tracking Low"], (0, 165, 255)
            
        if landmarks_data.get('is_out_of_bounds'):
            self.buffer.reset()
            return None, None, False, ["Position: Adjust Cam or Step Back"], (0, 165, 255)
            
        raw = landmarks_data['metrics_raw']
        
        ref_face_width = self.base_face_width if (self.calib_state == 'DONE' and self.base_face_width is not None) else raw['curr_face_width']
        curr_yaw_ratio = abs(raw['nose_x'] - raw['curr_face_center_x']) / max(1e-5, ref_face_width)
        
        status_texts = []
        status_color = (0, 255, 0)
        issues = []
        metrics_dict = None
        
        # 1. 캘리브레이션 준비 단계 (READY, 3초)
        if self.calib_state == 'READY':
            elapsed = curr_time - self.timer_start
            rem = max(0.0, READY_DURATION - elapsed)
            status_color = (0, 255, 255)
            status_texts.append("SCORE: --.- pt (Calibrating)")
            status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
            status_texts.append(f"Get Ready... {rem:.1f}s")
            status_texts.append("Sit Upright & Look Forward")
            if elapsed >= READY_DURATION:
                self.calib_state = 'CALIBRATING'
                self.timer_start = curr_time
                self.calib_samples.clear()
                
        # 2. 영점 데이터 수집 단계 (CALIBRATING, 5초)
        elif self.calib_state == 'CALIBRATING':
            elapsed = curr_time - self.timer_start
            rem = max(0.0, CALIB_DURATION - elapsed)
            self.calib_samples.append((
                raw['curr_face_width'],
                raw['curr_sh_dist'],
                raw['curr_neck_drop'],
                raw['curr_sh_tilt']
            ))
            status_color = (0, 255, 255)
            status_texts.append("SCORE: --.- pt (Calibrating)")
            status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
            status_texts.append(f"Calibrating Zero Point... {rem:.1f}s")
            status_texts.append("Hold Still...")
            
            if elapsed >= CALIB_DURATION:
                self.calib_state = 'DONE'
                self.base_face_width = sum(s[0] for s in self.calib_samples) / len(self.calib_samples)
                self.base_sh_dist = sum(s[1] for s in self.calib_samples) / len(self.calib_samples)
                self.base_neck_drop = sum(s[2] for s in self.calib_samples) / len(self.calib_samples)
                self.base_sh_tilt = sum(s[3] for s in self.calib_samples) / len(self.calib_samples)
                print(f"[완료] 영점 저장 (Face={self.base_face_width:.1f}, Sh={self.base_sh_dist:.1f}, Neck={self.base_neck_drop:.1f}, Tilt={self.base_sh_tilt:.1f})")
                self.buffer.reset()
                self.scorer.reset()
                
        # 3. 실시간 자세 분석 및 평가 단계 (DONE)
        elif self.calib_state == 'DONE':
            neck_diff = ((raw['curr_neck_drop'] / max(1e-5, self.base_neck_drop)) - 1.0) * 100
            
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
                self.buffer.reset()
                status_color = (180, 180, 180)
                status_texts.append("SCORE: --.- pt (Hold)")
                status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
                status_texts.append("STATUS: Facing Side (Hold)")
                status_texts.append("Monitoring Paused (Side Monitor)")
            else:
                # 4대 지표 실시간 편차 계산 (%)
                scale_diff = ((raw['curr_face_width'] / max(1e-5, self.base_face_width)) - 1.0) * 100
                sh_diff = ((raw['curr_sh_dist'] / max(1e-5, self.base_sh_dist)) - 1.0) * 100
                tilt_ratio = (raw['curr_sh_tilt'] / max(1e-5, raw['curr_sh_dist'])) * 100
                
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
                if scale_diff > self.config.get_threshold('trunk_flexion'):
                    raw_detected.append('trunk_flexion')
                if neck_diff < self.config.get_threshold('turtle_neck'):
                    raw_detected.append('turtle_neck')
                if sh_diff < self.config.get_threshold('round_shoulder'):
                    raw_detected.append('round_shoulder')
                if tilt_ratio > self.config.get_threshold('shoulder_asymmetry'):
                    raw_detected.append('shoulder_asymmetry')
                    
                # [적용 1] PostureStateBuffer 시간 누적 상태 갱신 (3초 버퍼 머신)
                buffer_status = self.buffer.update(raw_detected, curr_time=curr_time)
                confirmed_bad = self.buffer.get_confirmed_bad_issues()  # 버퍼 초과 확정 경고
                warning_issues = self.buffer.get_warning_issues()       # 버퍼링 대기 목록
                
                # [적용 2] PostureScorer 100점 만점 실시간 점수 산출 및 EMA 스무딩
                smooth_score, raw_score, deductions = self.scorer.calculate(metrics_dict)
                
                # 전체 상태 타이틀 및 색상 결정 (NORMAL -> WARNING -> BAD)
                buf_dur = self.config.buffer_duration
                if len(confirmed_bad) > 0:
                    status_color = (0, 0, 255)  # 빨강 (3초 이상 지속되어 BAD 확정)
                    status_title = f"STATUS: BAD ({', '.join(confirmed_bad)})"
                elif len(warning_issues) > 0:
                    status_color = (0, 165, 255) # 주황 (3초 미만 버퍼링 WARNING)
                    status_title = "STATUS: WARNING (Buffering)"
                else:
                    status_color = (0, 255, 0)   # 초록 (정상 NORMAL)
                    status_title = "STATUS: NORMAL"
                    
                # HUD 표시 텍스트 조립
                status_texts.append(f"SCORE: {smooth_score:.1f} pt")
                status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {buf_dur:.0f}s")
                status_texts.append(status_title)
                
                # 진행 중인 불량 자세의 실시간 경과 시간 표출
                active_badges = []
                for m_key in ('turtle_neck', 'trunk_flexion', 'shoulder_asymmetry', 'round_shoulder'):
                    if m_key in buffer_status:
                        info = buffer_status[m_key]
                        st = info['state']
                        el = info['elapsed']
                        name = info['display_name']
                        if st == 'BAD':
                            active_badges.append(f"{name}: BAD ({el:.1f}s)")
                        elif st == 'WARNING':
                            active_badges.append(f"{name}: WARN ({el:.1f}s/{buf_dur:.0f}s)")
                        
                if active_badges:
                    status_texts.append(", ".join(active_badges[:2]))
                    
                # 세부 편차 수치 표시
                status_texts.append(f"Neck: {neck_diff:+.1f}% | Shld: {sh_diff:+.1f}%")
                status_texts.append(f"Trunk: {scale_diff:+.1f}% | Tilt: {tilt_ratio:.1f}%")
                
                issues = confirmed_bad
        else:
            status_color = (180, 180, 180)
            status_texts.append("SCORE: --.- pt")
            status_texts.append(f"Sens: {self.config.sensitivity.upper()} | Buf: {self.config.buffer_duration:.0f}s")
            status_texts.append("Press 'c' to Calibrate")
            status_texts.append("Keys: 1(High) 2(Med) 3(Low)")
            
        return issues, metrics_dict, self.is_facing_side, status_texts, status_color
