package com.scv.posture;

import com.scv.posture.global.config.AppSplashWindow;
import com.scv.posture.global.config.AppWindowLauncher;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.net.InetSocketAddress;
import java.net.Socket;

@SpringBootApplication
public class ScvPostureApplication {

    private static final int DEFAULT_PORT = 18080;

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "false");
        boolean isProd = "prod".equalsIgnoreCase(System.getProperty("spring.profiles.active"));

        // # 1. 이미 앱이 실행 중인 경우: 기존 백그라운드/트레이 창 활성화 요청 후 중복 인스턴스는 즉시 종료
        if (isServerAlreadyRunning(DEFAULT_PORT)) {
            boolean restored = requestRestoreExistingInstance(DEFAULT_PORT);
            if (!restored && isProd) {
                AppWindowLauncher.launchStandaloneWindow("http://localhost:" + DEFAULT_PORT);
            }
            System.exit(0);
            return;
        }

        // # 2. 최초 기동 시에만 깔끔한 스플래시 화면 표시
        if (isProd) {
            AppSplashWindow.show();
        }

        try {
            SpringApplication.run(ScvPostureApplication.class, args);
        } catch (Throwable t) {
            // # 3. 기동 실패 시 로딩바가 멈춰있지 않도록 즉각 닫고 종료
            AppSplashWindow.close();
            if (isServerAlreadyRunning(DEFAULT_PORT)) {
                requestRestoreExistingInstance(DEFAULT_PORT);
            }
            System.exit(0);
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
