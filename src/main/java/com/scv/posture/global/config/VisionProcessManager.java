package com.scv.posture.global.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.File;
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
        return visionProcess != null && visionProcess.isAlive();
    }

    public synchronized boolean startVisionProcess() {
        if (visionProcess != null && visionProcess.isAlive()) {
            log.info("[VisionProcessManager] Vision process is already running (PID: {}).", visionProcess.pid());
            return true;
        }

        try {
            // 시작 전 혹시 모를 잔류 28080 프로세스 정리
            cleanupPort(28080);

            List<String> command = resolveVisionCommand(serverPort);
            if (command == null || command.isEmpty()) {
                log.warn("[VisionProcessManager] No Python or scv-core executable found. Cannot start vision process.");
                return false;
            }

            log.info("[VisionProcessManager] Starting vision AI engine (headless) with command: {}", command);
            ProcessBuilder pb = new ProcessBuilder(command);
            
            // 작업 디렉토리 설정 (core 폴더가 존재하면 core/ 내부로 설정)
            File coreDir = new File("core");
            if (coreDir.isDirectory()) {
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

        // 윈도우 환경: 잔류 scv-core.exe 및 28080 포트 점유 프로세스 완전 정리 (웹캠 장치 즉시 반환)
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

        // 2. 개발 환경: python main.py 탐색
        File scriptInCore = new File("core", "main.py");
        File scriptAtRoot = new File("main.py");
        String scriptPath = null;
        if (scriptInCore.isFile()) {
            scriptPath = "main.py"; // core 디렉토리 내부 기준
        } else if (scriptAtRoot.isFile()) {
            scriptPath = scriptAtRoot.getAbsolutePath();
        }

        if (scriptPath != null) {
            String pythonCmd = findPythonExecutable();
            if (pythonCmd != null) {
                cmd.add(pythonCmd);
                cmd.add(scriptPath);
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
        String[] pythonCandidates = {
                new File(".venv/Scripts/python.exe").getAbsolutePath(),
                new File("core/.venv/Scripts/python.exe").getAbsolutePath(),
                "C:\\Users\\" + username + "\\anaconda3\\envs\\py311\\python.exe",
                "C:\\Users\\" + username + "\\anaconda3\\python.exe",
                "python",
                "py"
        };

        for (String candidate : pythonCandidates) {
            try {
                // 1. Python 버전 확인
                Process checkVer = new ProcessBuilder(candidate, "--version")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (!checkVer.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS) || checkVer.exitValue() != 0) {
                    continue;
                }

                // 2. 필수 라이브러리(mediapipe.solutions, cv2, flask) 설치 여부 검증
                Process checkLibs = new ProcessBuilder(candidate, "-c", "import mediapipe as mp, cv2, flask; _ = mp.solutions.pose")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (checkLibs.waitFor(3000, java.util.concurrent.TimeUnit.MILLISECONDS) && checkLibs.exitValue() == 0) {
                    log.info("[VisionProcessManager] Verified working Python environment: {}", candidate);
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }
}
