package com.scv.posture.global.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Component
public class VisionProcessManager {

    public static volatile Process visionProcess = null;

    @Value("${app.vision-core.auto-start:false}")
    private boolean autoStart;

    @Value("${server.port:18080}")
    private int serverPort;

    @EventListener(org.springframework.boot.web.context.WebServerInitializedEvent.class)
    public void onWebServerInitialized(org.springframework.boot.web.context.WebServerInitializedEvent event) {
        this.serverPort = event.getWebServer().getPort();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!autoStart) {
            log.info("[VisionProcessManager] Vision AI auto-start is disabled by default. Waiting for camera start request.");
            return;
        }

        // 비전 프로세스 백그라운드 기동
        new Thread(this::startVisionProcess, "vision-process-starter").start();
    }

    public static synchronized boolean isRunning() {
        if (visionProcess != null && visionProcess.isAlive()) {
            return true;
        }
        return isStreamPortListening();
    }

    public static boolean isStreamPortListening() {
        try (Socket socket = new Socket("127.0.0.1", 28080)) {
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public synchronized boolean startVisionProcess() {
        // 1. 이미 28080 스트리밍 포트가 열려 있다면(외부에서 직접 main.py를 켰거나 이전 프로세스가 유효한 경우)
        if (isStreamPortListening()) {
            log.info("[VisionProcessManager] Video stream server is already listening on port 28080. Using existing instance.");
            return true;
        }

        // 2. 이미 백엔드가 관리 중인 비전 프로세스가 살아있다면
        if (visionProcess != null && visionProcess.isAlive()) {
            log.info("[VisionProcessManager] Vision process is already running (PID: {}).", visionProcess.pid());
            return true;
        }

        try {
            List<String> command = resolveVisionCommand(serverPort);
            if (command == null || command.isEmpty()) {
                log.warn("[VisionProcessManager] No Python or scv-core executable found. Cannot start vision process.");
                return false;
            }

            log.info("[VisionProcessManager] Starting vision AI engine (headless) with command: {}", command);
            ProcessBuilder pb = new ProcessBuilder(command);
            
            // 작업 디렉토리 설정 (core 폴더가 존재하면 core/ 내부로 설정)
            File coreDir = resolveCoreDirectory();
            if (coreDir != null && coreDir.isDirectory()) {
                pb.directory(coreDir);
            }

            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD); // 콘솔 버퍼 블로킹 방지

            visionProcess = pb.start();
            log.info("[VisionProcessManager] Vision AI process started successfully (PID: {}) on port {}", 
                    visionProcess.pid(), serverPort);

            // 프로세스 비정상 종료 모니터링
            visionProcess.onExit().thenAccept(proc -> {
                int exitCode = proc.exitValue();
                log.info("[VisionProcessManager] Vision AI process terminated with exit code: {}", exitCode);
            });

            return true;
        } catch (Exception e) {
            log.warn("[VisionProcessManager] Failed to start vision process: {}", e.getMessage());
            return false;
        }
    }

    public static synchronized void stopVisionProcess() {
        boolean hadManagedProcess = (visionProcess != null);
        if (visionProcess != null) {
            try {
                log.info("[VisionProcessManager] Stopping vision AI process (PID: {})...", visionProcess.pid());
                visionProcess.descendants().forEach(ProcessHandle::destroyForcibly);
                visionProcess.destroy();
                // 1초 대기 후 강제 종료
                if (!visionProcess.waitFor(1000, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    visionProcess.destroyForcibly();
                }
            } catch (Exception ignored) {
            } finally {
                visionProcess = null;
            }
        }

        // 백엔드가 직접 구동했던 관리 프로세스가 존재했던 경우에만 잔류 프로세스 및 포트 정리
        // (사용자가 IDE/터미널에서 직접 실행한 외부 main.py는 함부로 kill하지 않음)
        if (hadManagedProcess) {
            try {
                String os = System.getProperty("os.name", "").toLowerCase();
                if (os.contains("win")) {
                    new ProcessBuilder("taskkill", "/f", "/im", "scv-core.exe")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
                    cleanupPort(28080);
                }
            } catch (Exception ignored) {}
        }
    }

    public static void cleanupPort(int port) {
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win")) {
                String cmd = String.format("for /f \"tokens=5\" %%a in ('netstat -aon ^| findstr :%d ^| findstr LISTENING') do taskkill /f /pid %%a", port);
                Process p = new ProcessBuilder("cmd.exe", "/c", cmd)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                p.waitFor(1000, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } catch (Exception ignored) {}
    }

    @PreDestroy
    public void onShutdown() {
        stopVisionProcess();
    }

    private File resolveCoreDirectory() {
        File c1 = new File("core");
        if (c1.isDirectory()) return c1;
        File c2 = new File("../core");
        if (c2.isDirectory()) return c2;
        File c3 = new File("../../core");
        if (c3.isDirectory()) return c3;
        File c4 = new File(System.getProperty("user.home"), "IdeaProjects/SCV-CORE/core");
        if (c4.isDirectory()) return c4;
        return null;
    }

    /**
     * 실행 가능한 비전 명령어(scv-core.exe 또는 python main.py)를 탐색
     */
    private List<String> resolveVisionCommand(int port) {
        List<String> cmd = new ArrayList<>();

        // 1. 패키징된 배포판: scv-core.exe 탐색
        String[] candidateExePaths = {
                "core/dist/scv-core/scv-core.exe",
                "core/scv-core.exe",
                "app/core/scv-core.exe",
                "scv-core.exe"
        };

        for (String path : candidateExePaths) {
            File exeFile = new File(path);
            if (exeFile.isFile() && exeFile.canExecute()) {
                cmd.add(exeFile.getAbsolutePath());
                cmd.add("--port");
                cmd.add(String.valueOf(port));
                cmd.add("--headless"); // UI 앱 스트리밍 전용 (OpenCV 창 비활성화)
                return cmd;
            }
        }

        // 2. 개발 환경 / 패키징 환경: python main.py 탐색
        File scriptFile = null;
        File[] candidateScripts = {
                new File("core", "main.py"),
                new File("main.py"),
                new File("../core", "main.py"),
                new File("../../core", "main.py"),
                new File(System.getProperty("user.home"), "IdeaProjects/SCV-CORE/core/main.py")
        };
        for (File f : candidateScripts) {
            if (f.isFile()) {
                scriptFile = f;
                break;
            }
        }

        if (scriptFile != null) {
            String pythonCmd = findPythonExecutable();
            if (pythonCmd != null) {
                cmd.add(pythonCmd);
                File coreDir = resolveCoreDirectory();
                if (coreDir != null && scriptFile.getAbsolutePath().startsWith(coreDir.getAbsolutePath())) {
                    cmd.add("main.py");
                } else {
                    cmd.add(scriptFile.getAbsolutePath());
                }
                cmd.add("--port");
                cmd.add(String.valueOf(port));
                cmd.add("--headless"); // UI 앱 스트리밍 전용 (OpenCV 창 비활성화)
                return cmd;
            }
        }

        return null;
    }

    private String findPythonExecutable() {
        String username = System.getProperty("user.name");
        List<String> pythonCandidates = new ArrayList<>();

        // 1. 가상환경(.venv) 상대경로 및 상위 디렉토리 탐색
        String[] relPaths = {
                ".venv/Scripts/python.exe",
                "core/.venv/Scripts/python.exe",
                "../.venv/Scripts/python.exe",
                "../../.venv/Scripts/python.exe",
                "../../../.venv/Scripts/python.exe"
        };
        for (String rel : relPaths) {
            File f = new File(rel);
            if (f.isFile()) {
                pythonCandidates.add(f.getAbsolutePath());
            }
        }

        // 2. 개발자 홈 디렉토리 내 프로젝트 가상환경
        File ideaVenv = new File(System.getProperty("user.home"), "IdeaProjects/SCV-CORE/.venv/Scripts/python.exe");
        if (ideaVenv.isFile()) {
            pythonCandidates.add(ideaVenv.getAbsolutePath());
        }

        // 3. Anaconda / Conda py311 환경
        pythonCandidates.add("C:\\Users\\" + username + "\\anaconda3\\envs\\py311\\python.exe");
        pythonCandidates.add("C:\\Users\\" + username + "\\anaconda3\\python.exe");

        // 4. 시스템 PATH
        pythonCandidates.add("python");
        pythonCandidates.add("py");

        for (String candidate : pythonCandidates) {
            try {
                File pyFile = new File(candidate);
                // 가상환경(.venv)인 경우 site-packages 디렉토리 존재 여부로 즉시 검증 (무거운 import 대기 시간 없이 0초 판정)
                if (pyFile.isFile()) {
                    File scriptsDir = pyFile.getParentFile();
                    if (scriptsDir != null && "Scripts".equalsIgnoreCase(scriptsDir.getName())) {
                        File venvDir = scriptsDir.getParentFile();
                        if (venvDir != null) {
                            File mpDir = new File(venvDir, "Lib/site-packages/mediapipe");
                            File cv2Dir = new File(venvDir, "Lib/site-packages/cv2");
                            if (mpDir.isDirectory() && cv2Dir.isDirectory()) {
                                log.info("[VisionProcessManager] Verified valid project .venv Python: {}", candidate);
                                return candidate;
                            }
                        }
                    }
                }

                // 일반 시스템 Python 또는 콘다 환경 검증: 버전 확인 후 가벼운 import 검증 (타임아웃 10초)
                Process checkVer = new ProcessBuilder(candidate, "--version")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (!checkVer.waitFor(2000, java.util.concurrent.TimeUnit.MILLISECONDS) || checkVer.exitValue() != 0) {
                    continue;
                }

                Process checkLibs = new ProcessBuilder(candidate, "-c", "import mediapipe, cv2, flask; sys.exit(0)")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (checkLibs.waitFor(10000, java.util.concurrent.TimeUnit.MILLISECONDS) && checkLibs.exitValue() == 0) {
                    log.info("[VisionProcessManager] Verified working Python environment: {}", candidate);
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }
}
