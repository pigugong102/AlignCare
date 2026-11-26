package com.scv.posture.global.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class VisionProcessManager {

    public static volatile Process visionProcess = null;
    private volatile int activeCameraIndex = 0;

    @Value("${app.vision-core.auto-start:false}")
    private boolean autoStart;

    @Value("${server.port:18080}")
    private int serverPort;

    public int getActiveCameraIndex() {
        return activeCameraIndex;
    }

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
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", 28080), 200);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public boolean startVisionProcess() {
        return startVisionProcess(null);
    }

    public boolean startVisionProcess(Integer requestedCameraIndex) {
        synchronized (VisionProcessManager.class) {
            int targetCam = (requestedCameraIndex != null && requestedCameraIndex >= 0)
                    ? requestedCameraIndex
                    : this.activeCameraIndex;
            this.activeCameraIndex = targetCam;

            // 1. 이미 28080 스트리밍 포트가 열려 있다면 선택된 카메라 인덱스로 즉시 전환 명령 전달
            if (isStreamPortListening()) {
                log.info("[VisionProcessManager] Video stream server is already listening on port 28080. Switching to camera #{}.", targetCam);
                if (requestedCameraIndex != null) {
                    requestRunningStreamCameraSwitch(targetCam);
                }
                return true;
            }

            // 2. 이미 백엔드가 관리 중인 비전 프로세스가 살아있다면
            if (visionProcess != null && visionProcess.isAlive()) {
                log.info("[VisionProcessManager] Vision process is already running (PID: {}).", visionProcess.pid());
                if (requestedCameraIndex != null) {
                    new Thread(() -> {
                        for (int i = 0; i < 15; i++) {
                            try {
                                Thread.sleep(300);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            if (isStreamPortListening()) {
                                requestRunningStreamCameraSwitch(targetCam);
                                break;
                            }
                        }
                    }, "vision-cam-switch-waiter").start();
                }
                return true;
            }

            try {
                List<String> command = resolveVisionCommand(serverPort, targetCam);
                if (command == null || command.isEmpty()) {
                    log.warn("[VisionProcessManager] No Python or scv-core executable found. Cannot start vision process.");
                    return false;
                }

                log.info("[VisionProcessManager] Starting vision AI engine (camera #{}) with command: {}", targetCam, command);
                ProcessBuilder pb = new ProcessBuilder(command);

                // 작업 디렉토리 설정 (core 폴더가 존재하면 core/ 내부로 설정)
                File coreDir = resolveCoreDirectory();
                if (coreDir != null && coreDir.isDirectory()) {
                    pb.directory(coreDir);
                }

                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD); // 콘솔 버퍼 블로킹 방지

                visionProcess = pb.start();
                log.info("[VisionProcessManager] Vision AI process started (PID: {}) on port {}, camera #{}",
                        visionProcess.pid(), serverPort, targetCam);

                // 만약 scv-core.exe 단독 실행파일이 DLL 누락 등으로 시작 직후(1.2초 이내) 비정상 종료된 경우 Python 스크립트 폴백 시도
                if (command.get(0).toLowerCase().endsWith("scv-core.exe")) {
                    if (visionProcess.waitFor(1200, TimeUnit.MILLISECONDS) && !visionProcess.isAlive()) {
                        int crashCode = visionProcess.exitValue();
                        log.warn("[VisionProcessManager] scv-core.exe exited immediately (code={}). Attempting Python script fallback...", crashCode);
                        List<String> pyFallbackCmd = resolvePythonVisionCommand(serverPort, targetCam);
                        if (pyFallbackCmd != null && !pyFallbackCmd.isEmpty()) {
                            ProcessBuilder pyPb = new ProcessBuilder(pyFallbackCmd);
                            if (coreDir != null && coreDir.isDirectory()) {
                                pyPb.directory(coreDir);
                            }
                            pyPb.redirectErrorStream(true);
                            pyPb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                            visionProcess = pyPb.start();
                            log.info("[VisionProcessManager] Fallback Python Vision AI process started (PID: {}): {}",
                                    visionProcess.pid(), pyFallbackCmd);
                        }
                    }
                }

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
    }

    private void requestRunningStreamCameraSwitch(int cameraIndex) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create("http://127.0.0.1:28080/api/control").toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(2000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            String json = "{\"action\":\"switch_camera\",\"cameraIndex\":" + cameraIndex + "}";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
        } catch (Exception e) {
            log.debug("[VisionProcessManager] Could not switch camera on active stream: {}", e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 현재 시스템에 연결된 카메라 목록(JSON 문자열)을 조회합니다.
     */
    public String getAvailableCamerasJson() {
        // 1. 스트리밍 서버(28080)가 이미 실행 중이면 즉시 HTTP 조회
        if (isStreamPortListening()) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) URI.create("http://127.0.0.1:28080/api/cameras").toURL().openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(800);
                conn.setReadTimeout(2000);
                if (conn.getResponseCode() == 200) {
                    try (java.io.InputStream is = conn.getInputStream()) {
                        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        // 2. 스트리밍 서버 미실행 시 초경량 CLI 옵션(--list-cameras-out)으로 카메라 LED 점등 없이 즉시 조회
        File tempOut = null;
        try {
            List<String> baseCmd = resolveBaseExecutableCommand();
            if (baseCmd != null && !baseCmd.isEmpty()) {
                tempOut = File.createTempFile("aligncare-cameras-", ".json");
                List<String> cmd = new ArrayList<>(baseCmd);
                cmd.add("--list-cameras-out");
                cmd.add(tempOut.getAbsolutePath());

                ProcessBuilder pb = new ProcessBuilder(cmd);
                File coreDir = resolveCoreDirectory();
                if (coreDir != null && coreDir.isDirectory()) {
                    pb.directory(coreDir);
                }
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);

                Process p = pb.start();
                boolean finished = p.waitFor(15000, TimeUnit.MILLISECONDS);
                if (!finished) {
                    p.destroyForcibly();
                }

                if (tempOut.isFile() && tempOut.length() > 0) {
                    String json = Files.readString(tempOut.toPath(), StandardCharsets.UTF_8).trim();
                    if (!json.isEmpty() && !json.replace(" ", "").contains("\"cameras\":[]")) {
                        return json;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[VisionProcessManager] Camera enumeration via vision executable failed: {}", e.getMessage());
        } finally {
            if (tempOut != null && tempOut.exists()) {
                try {
                    Files.deleteIfExists(tempOut.toPath());
                } catch (Exception ignored) {}
            }
        }

        // 3. 다른 PC 첫 실행 시 Windows Defender 검사 지연이나 DirectShow 미등록 카메라 대비 Windows PnP 직접 조회 폴백
        String fallbackJson = detectWindowsCamerasViaPowerShell();
        if (fallbackJson != null && !fallbackJson.isBlank()) {
            return fallbackJson;
        }

        return "{\"cameras\":[]}";
    }

    private String detectWindowsCamerasViaPowerShell() {
        Process p = null;
        try {
            String psScript = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                    + "$cams = @(Get-CimInstance Win32_PnPEntity -ErrorAction SilentlyContinue | "
                    + "Where-Object { ($_.PNPClass -eq 'Camera' -or $_.PNPClass -eq 'Image') -and $_.Status -eq 'OK' }); "
                    + "$idx = 0; $list = foreach ($c in $cams) { @{ index = $idx; name = [string]$c.Name }; $idx++ }; "
                    + "@{ cameras = @($list) } | ConvertTo-Json -Compress";
            p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", psScript)
                    .redirectErrorStream(true)
                    .start();
            final Process procRef = p;
            java.util.concurrent.CompletableFuture<byte[]> reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (java.io.InputStream is = procRef.getInputStream()) {
                    return is.readAllBytes();
                } catch (Exception e) {
                    return new byte[0];
                }
            });
            boolean finished = p.waitFor(6000, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            byte[] outBytes = reader.get(1500, TimeUnit.MILLISECONDS);
            if (outBytes != null && outBytes.length > 0) {
                String out = new String(outBytes, StandardCharsets.UTF_8).trim();
                int idx = out.indexOf("{\"cameras\"");
                if (idx >= 0) {
                    return out.substring(idx);
                }
            }
        } catch (Exception e) {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            log.debug("[VisionProcessManager] PowerShell PnP camera fallback failed: {}", e.getMessage());
        }
        return null;
    }

    public static synchronized void stopVisionProcess() {
        boolean hadManagedProcess = (visionProcess != null);
        if (visionProcess != null) {
            try {
                log.info("[VisionProcessManager] Stopping vision AI process (PID: {})...", visionProcess.pid());
                visionProcess.descendants().forEach(ProcessHandle::destroyForcibly);
                visionProcess.destroy();
                // 1초 대기 후 강제 종료
                if (!visionProcess.waitFor(1000, TimeUnit.MILLISECONDS)) {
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
                    Process tk = new ProcessBuilder("taskkill", "/f", "/im", "scv-core.exe")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
                    tk.waitFor(1500, TimeUnit.MILLISECONDS);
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
                p.waitFor(1000, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ignored) {}
    }

    @PreDestroy
    public void onShutdown() {
        stopVisionProcess();
    }

    private File resolveCoreDirectory() {
        File scriptFile = findMainScriptFile();
        if (scriptFile != null) {
            try {
                File parent = scriptFile.getCanonicalFile().getParentFile();
                if (parent != null && parent.isDirectory()) {
                    return parent;
                }
            } catch (Exception ignored) {
                File parent = scriptFile.getAbsoluteFile().getParentFile();
                if (parent != null && parent.isDirectory()) {
                    return parent;
                }
            }
        }
        File c1 = new File("core");
        if (c1.isDirectory()) return c1;
        File installDir = resolveAppInstallDir();
        if (installDir != null) {
            File installCore = new File(installDir, "core");
            if (installCore.isDirectory()) return installCore;
        }
        File c2 = new File("../core");
        if (c2.isDirectory()) return c2;
        File c3 = new File("../../core");
        if (c3.isDirectory()) return c3;
        File c4 = new File(System.getProperty("user.home"), "IdeaProjects/SCV-CORE/core");
        if (c4.isDirectory()) return c4;
        return null;
    }

    private boolean isPythonSourceNewerThanExe(File exeFile, File scriptFile) {
        if (scriptFile == null || !scriptFile.isFile()) return false;
        long exeTime = exeFile.lastModified();
        if (scriptFile.lastModified() > exeTime) return true;
        File srcDir = new File(scriptFile.getParentFile(), "src");
        if (srcDir.isDirectory()) {
            File[] pyFiles = srcDir.listFiles((dir, name) -> name.endsWith(".py"));
            if (pyFiles != null) {
                for (File py : pyFiles) {
                    if (py.lastModified() > exeTime) return true;
                }
            }
        }
        return false;
    }

    private File findMainScriptFile() {
        File[] candidateScripts = {
                new File("core", "main.py"),
                new File("main.py"),
                new File("../core", "main.py"),
                new File("../../core", "main.py"),
                new File(System.getProperty("user.home"), "IdeaProjects/SCV-CORE/core/main.py")
        };
        for (File f : candidateScripts) {
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    private File resolveAppInstallDir() {
        try {
            String cmdPath = ProcessHandle.current().info().command().orElse(null);
            if (cmdPath != null) {
                File exe = new File(cmdPath).getAbsoluteFile();
                File parent = exe.getParentFile();
                if (parent != null) {
                    if ("bin".equalsIgnoreCase(parent.getName()) && parent.getParentFile() != null) {
                        File runtimeDir = parent.getParentFile();
                        if ("runtime".equalsIgnoreCase(runtimeDir.getName()) && runtimeDir.getParentFile() != null) {
                            return runtimeDir.getParentFile();
                        }
                    }
                    return parent;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 실행 가능한 기본 비전 실행 파일([scv-core.exe] 또는 [python, main.py])을 반환합니다.
     */
    private List<String> resolveBaseExecutableCommand() {
        File scriptFile = findMainScriptFile();
        File installDir = resolveAppInstallDir();

        // 1. 패키징된 배포판: scv-core.exe 탐색 (단, 개발 환경에서 최신 main.py 소스가 더 새로우면 python 스크립트 우선)
        String[] candidateExePaths = {
                "core/dist/scv-core/scv-core.exe",
                "core/scv-core.exe",
                "app/core/scv-core.exe",
                "scv-core.exe"
        };

        File foundExe = null;
        for (String path : candidateExePaths) {
            File exeFile = new File(path);
            if (exeFile.isFile() && exeFile.canExecute()) {
                foundExe = exeFile;
                break;
            }
            if (installDir != null) {
                File installExeFile = new File(installDir, path);
                if (installExeFile.isFile() && installExeFile.canExecute()) {
                    foundExe = installExeFile;
                    break;
                }
            }
        }

        boolean hasLocalProjectVenv = new File(".venv/Scripts/python.exe").isFile()
                || new File("../../.venv/Scripts/python.exe").isFile();

        if (foundExe != null && isStandaloneExeHealthy(foundExe) && (!hasLocalProjectVenv || !isPythonSourceNewerThanExe(foundExe, scriptFile))) {
            List<String> cmd = new ArrayList<>();
            cmd.add(foundExe.getAbsolutePath());
            return cmd;
        }

        // 2. 개발 환경 / 소스 실행 환경: python main.py 탐색
        List<String> pyCmd = resolvePythonBaseCommand(scriptFile);
        if (pyCmd != null) {
            return pyCmd;
        }

        // 3. 파이썬 런타임이 없는 배포 PC라면 exe 폴백
        if (foundExe != null) {
            List<String> cmd = new ArrayList<>();
            cmd.add(foundExe.getAbsolutePath());
            return cmd;
        }

        return null;
    }

    private boolean isStandaloneExeHealthy(File exeFile) {
        if (exeFile == null || !exeFile.isFile()) return false;
        File parent = exeFile.getParentFile();
        if (parent == null) return true;
        File internalDir = new File(parent, "_internal");
        if (!internalDir.isDirectory()) return true;
        return new File(internalDir, "ffi-8.dll").isFile()
                || new File(internalDir, "libffi-8.dll").isFile()
                || new File(internalDir, "ffi.dll").isFile()
                || new File(parent, "ffi-8.dll").isFile()
                || new File(parent, "ffi.dll").isFile();
    }

    private List<String> resolvePythonBaseCommand(File scriptFile) {
        if (scriptFile == null) {
            scriptFile = findMainScriptFile();
        }
        if (scriptFile != null) {
            String pythonCmd = findPythonExecutable();
            if (pythonCmd != null) {
                List<String> cmd = new ArrayList<>();
                cmd.add(pythonCmd);
                try {
                    cmd.add(scriptFile.getCanonicalPath());
                } catch (Exception e) {
                    cmd.add(scriptFile.getAbsolutePath());
                }
                return cmd;
            }
        }
        return null;
    }

    private List<String> resolvePythonVisionCommand(int port, int cameraIndex) {
        List<String> cmd = resolvePythonBaseCommand(findMainScriptFile());
        if (cmd == null || cmd.isEmpty()) {
            return null;
        }
        cmd.add("--port");
        cmd.add(String.valueOf(port));
        cmd.add("--camera");
        cmd.add(String.valueOf(Math.max(0, cameraIndex)));
        cmd.add("--headless");
        return cmd;
    }

    /**
     * 실행 가능한 비전 명령어(scv-core.exe 또는 python main.py)를 탐색
     */
    private List<String> resolveVisionCommand(int port, int cameraIndex) {
        List<String> cmd = resolveBaseExecutableCommand();
        if (cmd == null || cmd.isEmpty()) {
            return null;
        }
        cmd.add("--port");
        cmd.add(String.valueOf(port));
        cmd.add("--camera");
        cmd.add(String.valueOf(Math.max(0, cameraIndex)));
        cmd.add("--headless"); // UI 앱 스트리밍 전용 (OpenCV 창 비활성화)
        return cmd;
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
                Process checkVer = new ProcessBuilder(candidate, "--version")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (!checkVer.waitFor(2000, TimeUnit.MILLISECONDS) || checkVer.exitValue() != 0) {
                    continue;
                }

                File pyFile = new File(candidate);
                // 가상환경(.venv)인 경우 실행 파일 정상 동작 확인 후 site-packages 디렉토리 존재 여부로 즉시 판정
                if (pyFile.isFile()) {
                    File scriptsDir = pyFile.getParentFile();
                    if (scriptsDir != null && "Scripts".equalsIgnoreCase(scriptsDir.getName())) {
                        File venvDir = scriptsDir.getParentFile();
                        if (venvDir != null) {
                            File mpDir = new File(venvDir, "Lib/site-packages/mediapipe");
                            File cv2Dir = new File(venvDir, "Lib/site-packages/cv2");
                            if (mpDir.isDirectory() && cv2Dir.isDirectory()) {
                                String resolved = pyFile.getCanonicalPath();
                                log.info("[VisionProcessManager] Verified valid project .venv Python: {}", resolved);
                                return resolved;
                            }
                        }
                    }
                }

                // 일반 시스템 Python 또는 콘다 환경 검증: 가벼운 import 검증 (타임아웃 10초)
                Process checkLibs = new ProcessBuilder(candidate, "-c", "import sys, mediapipe, cv2, flask; sys.exit(0)")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (checkLibs.waitFor(10000, TimeUnit.MILLISECONDS) && checkLibs.exitValue() == 0) {
                    log.info("[VisionProcessManager] Verified working Python environment: {}", candidate);
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }
}
