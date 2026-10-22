import threading
import time
import cv2
import logging
from flask import Flask, Response

class VideoStreamServer:
    """
    OpenCV에서 분석/렌더링된 프레임을 앱(HTML index.html)으로
    실시간 MJPEG 스트리밍(포트 28080)해주는 초경량 Flask 서버
    """
    def __init__(self, host='0.0.0.0', port=28080):
        self.host = host
        self.port = port
        self.app = Flask("SCV-CORE-Streamer")
        self.latest_frame_bytes = None
        self.frame_id = 0
        self.condition = threading.Condition()
        self.running = False
        self.server_thread = None

        # Flask/Werkzeug 콘솔 요청 로그 음소거 (프레임 요청으로 인한 터미널 도배 방지)
        log = logging.getLogger('werkzeug')
        log.setLevel(logging.ERROR)

        @self.app.route('/video_feed')
        def video_feed():
            return Response(
                self._generate_frames(),
                mimetype='multipart/x-mixed-replace; boundary=frame'
            )

        @self.app.route('/health')
        def health():
            return {"status": "ok", "service": "scv-core-streaming", "port": self.port}

    def update_frame(self, frame):
        """
        메인 비전 루프에서 렌더링된 최신 프레임을 JPEG로 인코딩하여 캐싱 및 대기 스레드 깨우기
        """
        if frame is None:
            return

        # 퀄리티 80으로 가볍고 빠르게 JPEG 압축 (네트워크 지연 최소화)
        ret, buffer = cv2.imencode('.jpg', frame, [cv2.IMWRITE_JPEG_QUALITY, 80])
        if ret:
            with self.condition:
                self.latest_frame_bytes = buffer.tobytes()
                self.frame_id += 1
                self.condition.notify_all()

    def _generate_frames(self):
        """
        웹 클라이언트(HTML <img id="webcamStreamImg">)에게 MJPEG 바이트 스트림 지속 전송
        (새 프레임이 렌더링되었을 때만 전송하여 불필요한 중복 패킷 및 CPU 소모 방지)
        """
        last_sent_id = -1
        while self.running:
            with self.condition:
                if self.frame_id == last_sent_id:
                    self.condition.wait(timeout=0.05)
                frame_bytes = self.latest_frame_bytes
                curr_id = self.frame_id

            if frame_bytes is not None and curr_id != last_sent_id:
                last_sent_id = curr_id
                try:
                    yield (b'--frame\r\n'
                           b'Content-Type: image/jpeg\r\n\r\n' + frame_bytes + b'\r\n')
                except (GeneratorExit, ConnectionResetError, BrokenPipeError):
                    break
                except Exception:
                    break

    def start(self):
        """
        백그라운드 데몬 스레드로 Flask 스트리밍 서버 기동
        """
        if self.running:
            return

        self.running = True
        self.server_thread = threading.Thread(
            target=lambda: self.app.run(host=self.host, port=self.port, threaded=True, use_reloader=False),
            daemon=True
        )
        self.server_thread.start()
        print(f"[SCV-CORE] MJPEG 비디오 스트리밍 서버 가동 완료 (http://localhost:{self.port}/video_feed)")

    def stop(self):
        self.running = False
        with self.condition:
            self.condition.notify_all()
