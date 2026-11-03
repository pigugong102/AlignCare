import os
import sys

# Windows 콘솔 UTF-8 입출력 인코딩 보장 (cp949 문자 깨짐 및 인코딩 오류 방지)
if sys.platform.startswith('win'):
    import io
    if hasattr(sys.stdout, 'buffer'):
        sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8', errors='replace', line_buffering=True)
    if hasattr(sys.stderr, 'buffer'):
        sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding='utf-8', errors='replace', line_buffering=True)

# TensorFlow Lite 및 MediaPipe / absl C++ 불필요 콘솔 경고 음소거
os.environ['TF_CPP_MIN_LOG_LEVEL'] = '3'
os.environ['GLOG_minloglevel'] = '3'
os.environ['ABSL_LOG_LEVEL'] = 'error'

import warnings
warnings.filterwarnings('ignore')

import argparse
import time
import cv2
from src.config import *
from src.tracker import HybridTracker
from src.analyzer import PostureAnalyzer
from src.renderer import DualViewRenderer
from src.sender import PostureLogSender
from src.streamer import VideoStreamServer

def parse_args():
    parser = argparse.ArgumentParser(description="SCV-CORE 실시간 자세 모니터링 엔진")
    parser.add_argument("--port", type=int, default=18080, help="Spring Boot 백엔드 서버 포트 (기본값: 18080)")
    parser.add_argument("--stream-port", type=int, default=28080, help="Flask MJPEG 스트리밍 서버 포트 (기본값: 28080)")
    parser.add_argument("--user-id", type=str, default=None, help="측정 대상 사용자 식별자 (미지정 시 활성 세션 자동 연동)")
    parser.add_argument("--no-sender", action="store_true", help="백엔드 API 로그 전송 비활성화")
    parser.add_argument("--no-stream", action="store_true", help="Flask MJPEG 스트리밍 비활성화")
    parser.add_argument("--headless", action="store_true", help="OpenCV 자체 창(imshow) 비활성화 (HTML 웹 스트리밍 전용)")
    return parser.parse_args()

def main():
    args = parse_args()
    tracker = HybridTracker()
    analyzer = PostureAnalyzer()
    renderer = DualViewRenderer()
    
    # 유저 화면 모드: 단일 웹캠 뷰(CAM 뷰) 및 관절 포인트 On/Off 상태
    view_mode = "CAM"
    state = {
        "show_landmarks": True
    }
    
    # 1. Spring Boot 백엔드(/api/posture/log) 1초 주기 로그 전송 워커
    sender = None
    if not args.no_sender:
        sender = PostureLogSender(base_url=f"http://127.0.0.1:{args.port}", interval=1.0, user_id=args.user_id)
    
    def get_engine_state():
        return {
            "showLandmarks": state["show_landmarks"],
            "calibState": analyzer.calib_state,
            "isCalibrated": (analyzer.calib_state == 'DONE'),
            "sensitivity": analyzer.config.sensitivity,
            "bufferDuration": analyzer.config.buffer_duration,
            "vibrationLevel": sender.default_vibration_level if sender else 3,
            "visionProtruded": analyzer.latest_vision_protruded,
            "visionAngle": round(analyzer.latest_vision_angle, 1),
            "crossVerifiedPosture": analyzer.latest_cross_verified_posture,
            "confirmedIssues": analyzer.buffer.get_confirmed_bad_issues()
        }

    def handle_web_control(data: dict):
        action = data.get("action", "")
        if action == "calibrate":
            analyzer.request_calibration()
        elif action == "reset_calibration":
            analyzer.reset_calibration()
        elif action == "toggle_landmarks":
            if "showLandmarks" in data and data["showLandmarks"] is not None:
                state["show_landmarks"] = bool(data["showLandmarks"])
            else:
                state["show_landmarks"] = not state["show_landmarks"]
            print(f"[관절 포인트] {'ON (표시)' if state['show_landmarks'] else 'OFF (숨김)'} (웹 제어)")
        elif action == "set_config":
            if "sensitivity" in data and data["sensitivity"]:
                analyzer.set_sensitivity(str(data["sensitivity"]).lower())
            if "pitchThreshold" in data and data["pitchThreshold"] is not None:
                analyzer.update_external_sensor(None, data["pitchThreshold"])
            if "bufferDuration" in data and data["bufferDuration"] is not None:
                try:
                    analyzer.set_buffer_duration(float(data["bufferDuration"]))
                except (ValueError, TypeError):
                    pass
            if "vibrationLevel" in data and data["vibrationLevel"] is not None and sender is not None:
                sender.set_vibration_level(data["vibrationLevel"])
            if "userId" in data and data["userId"] and sender is not None:
                sender.set_user_id(str(data["userId"]))
        elif action == "sensor_update":
            analyzer.update_external_sensor(
                data.get("sensorPitch"),
                data.get("pitchThreshold", 15.0)
            )
        return get_engine_state()

    # 2. 웹 앱(index.html) 실시간 화면 표출 및 원격 제어를 위한 Flask MJPEG 스트리밍 서버 (포트 28080)
    streamer = None
    if not args.no_stream:
        streamer = VideoStreamServer(
            port=args.stream_port,
            control_handler=handle_web_control,
            state_provider=get_engine_state
        )
        streamer.start()

    cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
    if not cap.isOpened():
        cap = cv2.VideoCapture(0)
        
    cap.set(cv2.CAP_PROP_FRAME_WIDTH, CAM_WIDTH)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, CAM_HEIGHT)
    cap.set(cv2.CAP_PROP_FPS, CAM_FPS)
    
    print("=" * 68)
    print(" [SCV-CORE] 유저 실시간 자세 교정 모니터링 시작 (단일 CAM 뷰)")
    print(f" - 데이터 백엔드: http://127.0.0.1:{args.port}/api/posture/log")
    print(f" - 웹캠 스트리밍: http://localhost:{args.stream_port}/video_feed")
    print(" - 's' 키       : 관절 포인트(스켈레톤) 표시 On / Off")
    print(" - 'c' 키       : 영점 캘리브레이션 (준비 1.5초 후 5초 수집)")
    print(" - '1' / '2' / '3' 키 : 민감도 [강 / 중 / 약] 실시간 변경")
    print(" - 'q' 키       : 프로그램 종료")
    print("=" * 68)
    
    consecutive_failures = 0
    max_consecutive_failures = 60  # 약 2초간 프레임 수신 실패 시 재연결

    try:
        while True:
            if cap is None or not cap.isOpened():
                print("[SCV-CORE] 카메라가 열려있지 않습니다. 재연결 시도 중...")
                time.sleep(1.0)
                cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
                if not cap.isOpened():
                    cap = cv2.VideoCapture(0)
                continue

            try:
                ret, frame = cap.read()
            except Exception as read_err:
                ret = False
                frame = None

            # 프레임 일시 누락(드롭) 방어: break 하지 않고 재시도
            if not ret or frame is None:
                consecutive_failures += 1
                if consecutive_failures >= max_consecutive_failures:
                    print(f"[SCV-CORE] 카메라 프레임 수신 실패가 지속되었습니다 ({consecutive_failures}회). 카메라 재시작 시도 중...")
                    cap.release()
                    time.sleep(0.5)
                    cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
                    if not cap.isOpened():
                        cap = cv2.VideoCapture(0)
                    consecutive_failures = 0
                time.sleep(0.03)
                continue

            consecutive_failures = 0

            try:
                frame = cv2.flip(frame, 1)
                
                # 1. Tracker 처리 (Jitter 스무딩 필터 적용된 랜드마크 추출)
                landmarks_data = tracker.process(frame)
                
                # 2. Analyzer 연산 (3초 시간 버퍼 판정 및 100점 스코어러 연동)
                issues, metrics, is_facing_side, status_texts, status_color = analyzer.evaluate(landmarks_data)
                
                # 3. Renderer 렌더링 (단일 CAM 뷰 + 관절 포인트 On/Off)
                output_frame = renderer.render(
                    frame=frame,
                    view_mode=view_mode,
                    landmarks_data=landmarks_data,
                    status_texts=status_texts,
                    status_color=status_color,
                    show_landmarks=state["show_landmarks"]
                )
                
                # 4. 앱(HTML <img>) 스트리밍 프레임 갱신 (포트 28080)
                if streamer is not None:
                    streamer.update_frame(output_frame)

                # 5. Spring Boot 백엔드로 1초 주기 판정 로그 전송 (포트 18080, 캘리브레이션 완료 시에만 적재)
                if sender is not None:
                    active_sensor_angle = (
                        analyzer.external_sensor_pitch
                        if (analyzer.external_sensor_pitch is not None and (time.time() - analyzer.external_sensor_updated_at) < 3.0)
                        else 0.0
                    )
                    sender.send_posture_evaluation(
                        landmarks_data,
                        issues,
                        metrics,
                        is_facing_side,
                        is_calibrated=(analyzer.calib_state == 'DONE'),
                        sensor_angle=active_sensor_angle
                    )

            except Exception as proc_err:
                print(f"[SCV-CORE] 프레임 처리 중 일시적 오류 발생 (계속 진행): {proc_err}")
                time.sleep(0.02)
                continue
            
            # 6. 로컬 데스크톱 창 표출 (headless 모드가 아닐 때)
            if not args.headless:
                cv2.imshow("SCV-CORE Posture Monitor", output_frame)
                key = cv2.waitKey(1) & 0xFF
                if key == ord('q'):
                    break
                elif key == ord('c'):
                    analyzer.request_calibration()
                elif key == ord('s'):
                    state["show_landmarks"] = not state["show_landmarks"]
                    print(f"[관절 포인트] {'ON (표시)' if state['show_landmarks'] else 'OFF (숨김)'}")
                elif key == ord('1'):
                    analyzer.set_sensitivity('high')
                elif key == ord('2'):
                    analyzer.set_sensitivity('medium')
                elif key == ord('3'):
                    analyzer.set_sensitivity('low')
            else:
                # headless 모드일 때 CPU 과열 방지 미세 딜레이
                time.sleep(0.01)

    except KeyboardInterrupt:
        print("\n[SCV-CORE] 사용자에 의해 종료 요청됨.")
    except Exception as main_err:
        print(f"\n[SCV-CORE] 비전 루프 오류: {main_err}")
    finally:
        if cap is not None:
            cap.release()
        cv2.destroyAllWindows()
        tracker.close()
        if sender is not None:
            sender.close()
        if streamer is not None:
            streamer.stop()
        print("[SCV-CORE] 프로그램 정상 종료 완료.")

if __name__ == "__main__":
    main()
