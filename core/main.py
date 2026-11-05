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
    parser.add_argument("--camera", type=int, default=-1, help="카메라 장치 인덱스 (기본값: -1 자동 탐색)")
    parser.add_argument("--user-id", type=str, default=None, help="측정 대상 사용자 식별자 (미지정 시 활성 세션 자동 연동)")
    parser.add_argument("--no-sender", action="store_true", help="백엔드 API 로그 전송 비활성화")
    parser.add_argument("--no-stream", action="store_true", help="Flask MJPEG 스트리밍 비활성화")
    parser.add_argument("--headless", action="store_true", help="OpenCV 자체 창(imshow) 비활성화 (HTML 웹 스트리밍 전용)")
    return parser.parse_args()

def open_camera_device(cam_idx: int):
    """지정된 인덱스의 카메라 장치를 열고 해상도/FPS 설정"""
    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
    if not cap.isOpened():
        cap = cv2.VideoCapture(cam_idx)
    if cap.isOpened():
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, CAM_WIDTH)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, CAM_HEIGHT)
        cap.set(cv2.CAP_PROP_FPS, CAM_FPS)
    return cap

def scan_available_cameras(max_check: int = 4, active_idx: int = None, active_cap=None):
    """시스템에 연결된 사용 가능한 카메라 목록 탐색 (1개일 경우 자동 선택 지원)"""
    available = []
    for idx in range(max_check):
        if active_idx is not None and idx == active_idx and active_cap is not None and active_cap.isOpened():
            available.append({"index": idx, "name": f"카메라 {idx + 1} (장치 #{idx})"})
            continue
        test_cap = cv2.VideoCapture(idx, cv2.CAP_DSHOW)
        is_ok = False
        if test_cap.isOpened():
            ret, _ = test_cap.read()
            if ret:
                is_ok = True
            test_cap.release()
        if is_ok:
            available.append({"index": idx, "name": f"카메라 {idx + 1} (장치 #{idx})"})
    return available

def main():
    args = parse_args()
    tracker = HybridTracker()
    analyzer = PostureAnalyzer()
    renderer = DualViewRenderer()

    # 초기 카메라 자동 탐색 (연결된 카메라가 1개면 자동 선택, 여러 개면 첫 번째 유효 카메라 선택 후 웹에서 전환 가능)
    available_cameras = scan_available_cameras(max_check=4)
    if not available_cameras:
        available_cameras = [{"index": 0, "name": "기본 카메라 (장치 #0)"}]

    if args.camera >= 0:
        initial_cam_idx = args.camera
    else:
        initial_cam_idx = available_cameras[0]["index"]
        if len(available_cameras) == 1:
            print(f"[카메라 자동 탐색] 단일 카메라 감지됨 -> '{available_cameras[0]['name']}' 자동 선택 완료.")
        else:
            print(f"[카메라 탐색] 총 {len(available_cameras)}개의 카메라 감지됨 -> 기본 '{available_cameras[0]['name']}' 선택.")

    # 유저 화면 모드: 단일 웹캠 뷰(CAM 뷰), 관절 포인트 On/Off 및 카메라 선택 상태
    view_mode = "CAM"
    state = {
        "show_landmarks": True,
        "current_camera_index": initial_cam_idx,
        "requested_camera_index": None,
        "available_cameras": available_cameras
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
            "confirmedIssues": analyzer.buffer.get_confirmed_bad_issues(),
            "cameraIndex": state["current_camera_index"],
            "availableCameras": state["available_cameras"]
        }

    def handle_web_control(data: dict):
        action = data.get("action", "")
        if action == "calibrate":
            tracker.reset_person_lock()
            analyzer.request_calibration()
        elif action == "reset_calibration":
            tracker.reset_person_lock()
            analyzer.reset_calibration()
        elif action == "select_camera":
            if "cameraIndex" in data and data["cameraIndex"] is not None:
                try:
                    req_idx = int(data["cameraIndex"])
                    if req_idx >= 0 and req_idx != state["current_camera_index"]:
                        state["requested_camera_index"] = req_idx
                        print(f"[카메라 선택] 웹 요청으로 카메라 #{req_idx} 전환 예약됨")
                except (ValueError, TypeError):
                    pass
        elif action == "scan_cameras":
            state["available_cameras"] = scan_available_cameras(
                max_check=4,
                active_idx=state["current_camera_index"],
                active_cap=cap
            )
            if not state["available_cameras"]:
                state["available_cameras"] = [{"index": state["current_camera_index"], "name": f"카메라 {state['current_camera_index'] + 1}"}]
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

    cap = open_camera_device(state["current_camera_index"])
    
    print("=" * 68)
    print(" [SCV-CORE] 유저 실시간 자세 교정 모니터링 시작 (단일 CAM 뷰)")
    print(f" - 현재 카메라  : 장치 #{state['current_camera_index']} (감지된 카메라 {len(state['available_cameras'])}개)")
    print(f" - 데이터 백엔드: http://127.0.0.1:{args.port}/api/posture/log")
    print(f" - 웹캠 스트리밍: http://localhost:{args.stream_port}/video_feed")
    print(" - 's' 키       : 관절 포인트(스켈레톤) 표시 On / Off")
    print(" - 'c' 키       : 영점 캘리브레이션 (준비 1.5초 후 5초 수집)")
    print(" - '1' / '2' / '3' 키 : 민감도 [강 / 중 / 약] 실시간 변경")
    print(" - 'q' 키       : 프로그램 종료")
    print("=" * 68)
    
    consecutive_failures = 0
    max_consecutive_failures = 60  # 약 2초간 프레임 수신 실패 시 재연결
    prev_calib_state = analyzer.calib_state

    try:
        while True:
            # 웹 UI에서 다른 카메라 선택 요청이 들어온 경우 즉시 장치 전환
            if state["requested_camera_index"] is not None:
                target_idx = state["requested_camera_index"]
                state["requested_camera_index"] = None
                print(f"[SCV-CORE] 카메라 장치 전환 중: #{state['current_camera_index']} -> #{target_idx}")
                if cap is not None:
                    cap.release()
                time.sleep(0.25)
                new_cap = open_camera_device(target_idx)
                if new_cap is not None and new_cap.isOpened():
                    cap = new_cap
                    state["current_camera_index"] = target_idx
                    tracker.reset_person_lock()
                    consecutive_failures = 0
                    print(f"[SCV-CORE] 카메라 #{target_idx} 전환 완료.")
                else:
                    print(f"[SCV-CORE] 카메라 #{target_idx} 열기 실패 -> 기존 카메라 #{state['current_camera_index']} 복구")
                    cap = open_camera_device(state["current_camera_index"])

            if cap is None or not cap.isOpened():
                print("[SCV-CORE] 카메라가 열려있지 않습니다. 재연결 시도 중...")
                time.sleep(1.0)
                cap = open_camera_device(state["current_camera_index"])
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
                    cap = open_camera_device(state["current_camera_index"])
                    consecutive_failures = 0
                time.sleep(0.03)
                continue

            consecutive_failures = 0

            try:
                frame = cv2.flip(frame, 1)
                
                # 1. Tracker 처리 (주 사용자 고정 및 제3자 진입 시 관절점 점프 방어 필터 포함)
                landmarks_data = tracker.process(frame)
                
                # 2. Analyzer 연산 (3초 시간 버퍼 판정 및 100점 스코어러 연동)
                issues, metrics, is_facing_side, status_texts, status_color = analyzer.evaluate(landmarks_data)

                # 영점 캘리브레이션이 막 완료(DONE)된 순간 주 사용자의 위치/어깨폭을 Tracker에 잠금
                if prev_calib_state != 'DONE' and analyzer.calib_state == 'DONE':
                    tracker.lock_calibrated_user(analyzer.base_neck_anchor, analyzer.base_sh_dist)
                elif prev_calib_state == 'DONE' and analyzer.calib_state != 'DONE':
                    tracker.reset_person_lock()
                prev_calib_state = analyzer.calib_state
                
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
                    tracker.reset_person_lock()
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
