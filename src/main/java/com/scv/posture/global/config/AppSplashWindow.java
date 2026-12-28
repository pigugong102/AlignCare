package com.scv.posture.global.config;

import javax.swing.*;
import java.awt.*;

public class AppSplashWindow {

    private static JWindow window;
    private static Timer safetyTimer;

    public static void show() {
        if (GraphicsEnvironment.isHeadless()) {
            return;
        }

        try {
            SwingUtilities.invokeLater(() -> {
                window = new JWindow();
                window.setSize(360, 140);
                window.setLocationRelativeTo(null);
                window.setAlwaysOnTop(true);

                JPanel panel = new JPanel() {
                    @Override
                    protected void paintComponent(Graphics g) {
                        super.paintComponent(g);
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

                        // Background
                        g2.setColor(new Color(15, 17, 23)); // #0f1117 (AlignCare Dark Theme)
                        g2.fillRoundRect(0, 0, getWidth(), getHeight(), 16, 16);

                        // Subtle Border
                        g2.setColor(new Color(39, 45, 59)); // #272d3b
                        g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 16, 16);
                        g2.dispose();
                    }
                };
                panel.setLayout(null);
                panel.setOpaque(false);

                // Title
                JLabel title = new JLabel("AlignCare");
                title.setFont(new Font("Segoe UI", Font.BOLD, 24));
                title.setForeground(new Color(59, 130, 246)); // #3b82f6
                title.setBounds(28, 22, 300, 30);
                panel.add(title);

                // Subtitle
                JLabel sub = new JLabel("스마트 자세 교정 시스템 시작 중...");
                sub.setFont(new Font("Malgun Gothic", Font.PLAIN, 13));
                sub.setForeground(new Color(148, 163, 184)); // slate-400
                sub.setBounds(28, 58, 304, 20);
                panel.add(sub);

                // Modern Indeterminate Progress Bar
                JProgressBar bar = new JProgressBar();
                bar.setIndeterminate(true);
                bar.setBounds(28, 92, 304, 4);
                bar.setForeground(new Color(59, 130, 246));
                bar.setBackground(new Color(30, 41, 59));
                bar.setBorderPainted(false);
                panel.add(bar);

                try {
                    window.setBackground(new Color(0, 0, 0, 0));
                } catch (Exception ignored) {
                    window.setBackground(new Color(15, 17, 23));
                }
                window.setContentPane(panel);
                window.setVisible(true);

                // Safety fallback: Auto-close after 8 seconds in case of any unhandled hang
                safetyTimer = new Timer(8000, e -> close());
                safetyTimer.setRepeats(false);
                safetyTimer.start();
            });
        } catch (Exception ignored) {
            // Splash failure is non-fatal
        }
    }

    public static void close() {
        try {
            SwingUtilities.invokeLater(() -> {
                if (safetyTimer != null) {
                    safetyTimer.stop();
                    safetyTimer = null;
                }
                if (window != null) {
                    window.setVisible(false);
                    window.dispose();
                    window = null;
                }
            });
        } catch (Exception ignored) {
        }
    }
}
