import re
import threading
import cv2
import logging
from flask import Flask, Response, request, jsonify
from src.config import STREAM_JPEG_QUALITY

_LOCAL_ORIGIN_RE = re.compile(r"^https?://(127\.0\.0\.1|localhost)(:\d+)?$")

class VideoStreamServer:
    """
    OpenCV에서 분석/렌더링된 프레임을 앱(HTML index.html)으로
    실시간 MJPEG 스트리밍(포트 28080)해주고 웹 UI 제어 명령을 수신하는 초경량 Flask 서버
    """
    _JPEG_PARAMS = [int(cv2.IMWRITE_JPEG_QUALITY), STREAM_JPEG_QUALITY]
    def __init__(self, host='127.0.0.1', port=28080, control_handler=None, state_provider=None, cameras_provider=None):
        self.host = host
        self.port = port
        self.control_handler = control_handler
        self.state_provider = state_provider
        self.cameras_provider = cameras_provider
        self.app = Flask("SCV-CORE-Streamer")
        self.app.config['MAX_CONTENT_LENGTH'] = 64 * 1024
        self.latest_frame_bytes = None
        self.frame_id = 0
        self.active_clients = 0
        self.condition = threading.Condition()
        self.running = False
        self.server_thread = None
        self._http_server = None

        # Flask/Werkzeug 콘솔 요청 로그 음소거 (프레임 요청으로 인한 터미널 도배 방지)
        log = logging.getLogger('werkzeug')
        log.setLevel(logging.ERROR)

        @self.app.after_request
        def add_cors_headers(response):
            response.headers['X-Content-Type-Options'] = 'nosniff'
            origin = request.headers.get('Origin', '')
            if origin and _LOCAL_ORIGIN_RE.match(origin):
                response.headers['Access-Control-Allow-Origin'] = origin
                response.headers['Vary'] = 'Origin'
                response.headers['Access-Control-Allow-Methods'] = 'GET, POST, OPTIONS'
                response.headers['Access-Control-Allow-Headers'] = 'Content-Type'
            return response

        @self.app.route('/video_feed')
        def video_feed():
            return Response(
                self._generate_frames(),
                mimetype='multipart/x-mixed-replace; boundary=frame'
            )

        @self.app.route('/health')
        def health():
            state = self.state_provider() if callable(self.state_provider) else {}
            return jsonify({
                "status": "ok",
                "service": "scv-core-streaming",
                "port": self.port,
                **state
            })

        @self.app.route('/api/state', methods=['GET'])
        def get_state():
            state = self.state_provider() if callable(self.state_provider) else {}
            return jsonify({"success": True, **state})

        @self.app.route('/api/cameras', methods=['GET'])
        def get_cameras():
            cams = self.cameras_provider() if callable(self.cameras_provider) else []
            state = self.state_provider() if callable(self.state_provider) else {}
            return jsonify({
                "success": True,
                "cameras": cams,
                "activeCameraIndex": state.get("cameraIndex", 0)
            })

        @self.app.route('/api/control', methods=['POST', 'OPTIONS'])
        def control():
            if request.method == 'OPTIONS':
                return jsonify({"success": True})

            origin = request.headers.get('Origin', '')
            if origin and not _LOCAL_ORIGIN_RE.match(origin):
                return jsonify({"success": False, "error": "forbidden origin"}), 403

            raw_data = request.get_json(force=True, silent=True)
            data = raw_data if isinstance(raw_data, dict) else {}
            if callable(self.control_handler):
                result = self.control_handler(data)
                if isinstance(result, dict):
                    return jsonify({"success": True, **result})
            state = self.state_provider() if callable(self.state_provider) else {}
            return jsonify({"success": True, **state})

    def update_frame(self, frame):
        """
        메인 비전 루프에서 렌더링된 최신 프레임을 JPEG로 인코딩하여 캐싱 및 대기 스레드 깨우기
        """
        if frame is None:
            return

        with self.condition:
            # 활성 스트리밍 클라이언트가 없으면 무거운 JPEG 인코딩 생략 (CPU 사용량 최적화)
            if self.active_clients <= 0:
                return

        # 퀄리티 80으로 가볍고 빠르게 JPEG 압축 (네트워크 지연 최소화)
        ret, buffer = cv2.imencode('.jpg', frame, self._JPEG_PARAMS)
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
        with self.condition:
            self.active_clients += 1

        last_sent_id = -1
        try:
            while self.running:
                with self.condition:
                    while self.running and (self.latest_frame_bytes is None or self.frame_id == last_sent_id):
                        self.condition.wait(timeout=0.5)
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
        finally:
            with self.condition:
                self.active_clients = max(0, self.active_clients - 1)

    def _run_server(self):
        try:
            from werkzeug.serving import make_server
            self._http_server = make_server(self.host, self.port, self.app, threaded=True)
            self._http_server.serve_forever()
        except Exception:
            if self.running:
                self.app.run(host=self.host, port=self.port, threaded=True, use_reloader=False)

    def start(self):
        """
        백그라운드 데몬 스레드로 Flask 스트리밍 서버 기동
        """
        if self.running:
            return

        self.running = True
        self.server_thread = threading.Thread(
            target=self._run_server,
            daemon=True
        )
        self.server_thread.start()
        print(f"[SCV-CORE] MJPEG 비디오 스트리밍 서버 가동 완료 (http://127.0.0.1:{self.port}/video_feed)")

    def stop(self):
        self.running = False
        with self.condition:
            self.condition.notify_all()
        srv = self._http_server
        if srv is not None:
            try:
                srv.shutdown()
            except Exception:
                pass
            try:
                srv.server_close()
            except Exception:
                pass
            self._http_server = None
        if self.server_thread is not None and self.server_thread.is_alive():
            self.server_thread.join(timeout=1.0)
