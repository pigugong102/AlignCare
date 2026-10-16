import sys
import argparse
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
    parser.add_argument("--no-sender", action="store_true", help="백엔드 API 로그 전송 비활성화")
    parser.add_argument("--no-stream", action="store_true", help="Flask MJPEG 스트리밍 비활성화")
    parser.add_argument("--headless", action="store_true", help="OpenCV 자체 창(imshow) 비활성화 (HTML 웹 스트리밍 전용)")
    return parser.parse_args()

def main():
    args = parse_args()
    tracker = HybridTracker()
    analyzer = PostureAnalyzer()
    renderer = DualViewRenderer()
    
    # 1. Spring Boot 백엔드(/api/posture/log) 1초 주기 로그 전송 워커
    sender = None
    if not args.no_sender:
        sender = PostureLogSender(base_url=f"http://127.0.0.1:{args.port}", interval=1.0)
    
    # 2. 웹 앱(index.html) 실시간 화면 표출을 위한 Flask MJPEG 스트리밍 서버 (포트 28080)
    streamer = None
    if not args.no_stream:
        streamer = VideoStreamServer(port=args.stream_port)
        streamer.start()

    cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
    if not cap.isOpened():
        cap = cv2.VideoCapture(0)
        
    cap.set(cv2.CAP_PROP_FRAME_WIDTH, CAM_WIDTH)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, CAM_HEIGHT)
    cap.set(cv2.CAP_PROP_FPS, CAM_FPS)
    
    # 유저 화면 모드: 단일 웹캠 뷰(CAM 뷰) 및 관절 포인트 On/Off
    view_mode = "CAM"
    show_landmarks = True
    
    print("=" * 68)
    print(" [SCV-CORE] 유저 실시간 자세 교정 모니터링 시작 (단일 CAM 뷰)")
    print(f" - 데이터 백엔드: http://127.0.0.1:{args.port}/api/posture/log")
    print(f" - 웹캠 스트리밍: http://localhost:{args.stream_port}/video_feed")
    print(" - 's' 키       : 관절 포인트(스켈레톤) 표시 On / Off")
    print(" - 'c' 키       : 영점 캘리브레이션 (준비 3초 후 5초 수집)")
    print(" - '1' / '2' / '3' 키 : 민감도 [강 / 중 / 약] 실시간 변경")
    print(" - 'q' 키       : 프로그램 종료")
    print("=" * 68)
    
    try:
        while cap.isOpened():
            ret, frame = cap.read()
            if not ret:
                break
                
            frame = cv2.flip(frame, 1)
            
            # AlignCare 16:9 화면비 보정 (웹캠이 16:9가 아닐 경우 중앙 크롭 및 리사이즈)
            h, w = frame.shape[:2]
            target_ratio = CAM_WIDTH / CAM_HEIGHT  # 16:9 (1.777...)
            actual_ratio = w / h
            if abs(actual_ratio - target_ratio) > 0.05:
                if actual_ratio < target_ratio:
                    new_h = int(w / target_ratio)
                    offset_y = (h - new_h) // 2
                    frame = frame[offset_y:offset_y + new_h, :]
                else:
                    new_w = int(h * target_ratio)
                    offset_x = (w - new_w) // 2
                    frame = frame[:, offset_x:offset_x + new_w]
            if (frame.shape[1], frame.shape[0]) != (CAM_WIDTH, CAM_HEIGHT):
                frame = cv2.resize(frame, (CAM_WIDTH, CAM_HEIGHT))
            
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
                show_landmarks=show_landmarks
            )
            
            # 4. 앱(HTML <img>) 스트리밍 프레임 갱신 (포트 28080)
            if streamer is not None:
                streamer.update_frame(output_frame)

            # 5. Spring Boot 백엔드로 1초 주기 판정 로그 전송 (포트 18080)
            if sender is not None:
                sender.send_posture_evaluation(landmarks_data, issues, metrics, is_facing_side)
            
            # 6. 로컬 데스크톱 창 표출 (headless 모드가 아닐 때)
            if not args.headless:
                cv2.imshow("SCV-CORE Posture Monitor", output_frame)
                key = cv2.waitKey(1) & 0xFF
                if key == ord('q'):
                    break
                elif key == ord('c'):
                    analyzer.request_calibration()
                elif key == ord('s'):
                    show_landmarks = not show_landmarks
                    print(f"[관절 포인트] {'ON (표시)' if show_landmarks else 'OFF (숨김)'}")
                elif key == ord('1'):
                    analyzer.set_sensitivity('high')
                elif key == ord('2'):
                    analyzer.set_sensitivity('medium')
                elif key == ord('3'):
                    analyzer.set_sensitivity('low')
            else:
                # headless 모드일 때 CPU 과열 방지 미세 딜레이
                import time
                time.sleep(0.01)

    except KeyboardInterrupt:
        print("\n[SCV-CORE] 사용자에 의해 종료 요청됨.")
    finally:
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