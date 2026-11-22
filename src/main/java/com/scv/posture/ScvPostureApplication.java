package com.scv.posture;

import com.scv.posture.global.config.AppSplashWindow;
import com.scv.posture.global.config.AppWindowLauncher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

@Slf4j
@SpringBootApplication
public class ScvPostureApplication {

    private static final int BASE_PORT = 18080;
    private static final int MAX_PORT_SEARCH = 10; // 업계 표준 탐색 범위: 18080 ~ 18089

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "false");
        boolean isStandaloneApp = Boolean.parseBoolean(System.getProperty("app.launch-window.enabled", "false"));

        // # 1. 배포된 데스크톱 앱(AlignCare.exe)인 경우: 기존 인스턴스가 실행 중이면 창 복원 후 즉시 종료
        if (isStandaloneApp && isServerAlreadyRunning(BASE_PORT)) {
            boolean restored = requestRestoreExistingInstance(BASE_PORT);
            if (restored) {
                log.info("[ScvPostureApplication] Existing app instance restored on port {}. Exiting duplicate process.", BASE_PORT);
                System.exit(0);
                return;
            }
        }

        // # 2. 포트 사용 가능 여부 탐색 (18080 -> 18081 -> 18082 ... 최대 10개)
        int selectedPort = allocateAvailablePort(BASE_PORT, MAX_PORT_SEARCH);
        System.setProperty("server.port", String.valueOf(selectedPort));
        log.info("[ScvPostureApplication] Allocated available port: {}", selectedPort);

        // 기존 인스턴스가 실행 중이지 않을 때 이전 실행/타 PC 압축본에서 남은 잔여 H2 락 파일 정리
        if (selectedPort == BASE_PORT) {
            try {
                java.io.File staleLock = new java.io.File("data/posture.lock.db");
                if (staleLock.isFile()) {
                    staleLock.delete();
                }
            } catch (Exception ignored) {}
        }

        // # 3. 배포된 데스크톱 앱(AlignCare.exe)일 때만 스플래시 화면 표시
        if (isStandaloneApp) {
            AppSplashWindow.show();
        }

        try {
            SpringApplication app = new SpringApplication(ScvPostureApplication.class);
            app.setHeadless(false);
            app.run(args);
        } catch (Throwable t) {
            if (isStandaloneApp) {
                AppSplashWindow.close();
                System.exit(0);
            }
            throw t;
        }
    }

    private static int allocateAvailablePort(int basePort, int maxAttempts) {
        for (int i = 0; i < maxAttempts; i++) {
            int port = basePort + i;
            if (isPortAvailable(port)) {
                return port;
            }
        }
        throw new IllegalStateException("포트 " + basePort + " ~ " + (basePort + maxAttempts - 1) + "가 모두 사용 중입니다.");
    }

    private static boolean isPortAvailable(int port) {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean requestRestoreExistingInstance(int port) {
        try {
            java.net.URI uri = java.net.URI.create("http://127.0.0.1:" + port + "/api/app/tray/restore");
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofMillis(1500))
                    .build();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(java.time.Duration.ofMillis(2000))
                    .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                    .build();
            java.net.http.HttpResponse<String> response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isServerAlreadyRunning(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
