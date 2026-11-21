package com.scv.posture.global.config;

import lombok.extern.slf4j.Slf4j;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;

@Slf4j
public final class DesktopToastBanner {

    private static final int BANNER_WIDTH = 372;
    private static final int BANNER_HEIGHT = 98;
    private static final int DEFAULT_DURATION_MS = 4500;
    private static final int TICK_MS = 40;

    private static JWindow currentWindow;
    private static Timer progressTimer;
    private static long shownAtMs;
    private static int activeDurationMs = DEFAULT_DURATION_MS;
    private static JPanel progressPanel;

    private DesktopToastBanner() {
    }

    public static boolean show(String title, String message, boolean isWarning, int durationMs) {
        if (GraphicsEnvironment.isHeadless()) {
            return false;
        }
        final int effectiveDuration = durationMs > 0 ? durationMs : DEFAULT_DURATION_MS;
        final String safeTitle = (title == null || title.isBlank()) ? "AlignCare 알림" : title;
        final String safeMessage = message == null ? "" : message;

        try {
            SwingUtilities.invokeLater(() -> showOnEdt(safeTitle, safeMessage, isWarning, effectiveDuration));
            return true;
        } catch (Exception e) {
            log.debug("[DesktopToastBanner] Failed to schedule toast banner: {}", e.getMessage());
            return false;
        }
    }

    public static void dismiss() {
        if (GraphicsEnvironment.isHeadless()) {
            return;
        }
        try {
            SwingUtilities.invokeLater(DesktopToastBanner::dismissOnEdt);
        } catch (Exception ignored) {
        }
    }

    private static void dismissOnEdt() {
        if (progressTimer != null) {
            progressTimer.stop();
            progressTimer = null;
        }
        progressPanel = null;
        if (currentWindow != null) {
            currentWindow.setVisible(false);
            currentWindow.dispose();
            currentWindow = null;
        }
    }

    private static void showOnEdt(String title, String message, boolean isWarning, int durationMs) {
        dismissOnEdt();

        GraphicsConfiguration gc = GraphicsEnvironment
                .getLocalGraphicsEnvironment()
                .getDefaultScreenDevice()
                .getDefaultConfiguration();
        Rectangle bounds = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);

        int x = bounds.x + bounds.width - insets.right - BANNER_WIDTH - 16;
        int y = bounds.y + bounds.height - insets.bottom - BANNER_HEIGHT - 16;

        JWindow window = new JWindow(gc);
        window.setFocusableWindowState(false);
        window.setAutoRequestFocus(false);
        window.setAlwaysOnTop(true);
        window.setSize(BANNER_WIDTH, BANNER_HEIGHT);
        try {
            window.setBackground(new Color(0, 0, 0, 0));
        } catch (Exception ignored) {
            window.setBackground(new Color(15, 17, 23));
        }

        Color accentColor = isWarning ? new Color(244, 63, 94) : new Color(139, 92, 246);
        Color bgColor = new Color(15, 17, 23);
        Color borderColor = new Color(39, 45, 59);
        Color titleColor = new Color(248, 250, 252);
        Color bodyColor = new Color(203, 213, 225);

        String[] lines = safeSplitLines(message);

        JPanel root = new JPanel() {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

                int w = getWidth();
                int h = getHeight();
                Shape cardShape = new RoundRectangle2D.Float(0, 0, w - 1, h - 1, 14, 14);
                g2.setColor(bgColor);
                g2.fill(cardShape);

                // Left accent strip clipped to rounded card
                Shape prevClip = g2.getClip();
                g2.setClip(cardShape);
                g2.setColor(accentColor);
                g2.fillRect(0, 0, 4, h);
                g2.setClip(prevClip);

                // Outer 1px border
                g2.setColor(borderColor);
                g2.draw(cardShape);

                // Circular 32x32 icon badge
                int badgeX = 18;
                int badgeY = 20;
                int badgeSize = 32;
                g2.setColor(accentColor);
                g2.fillOval(badgeX, badgeY, badgeSize, badgeSize);

                String iconText = isWarning ? "!" : "A";
                g2.setColor(Color.WHITE);
                g2.setFont(new Font("Segoe UI", Font.BOLD, 17));
                FontMetrics iconFm = g2.getFontMetrics();
                int iconTx = badgeX + (badgeSize - iconFm.stringWidth(iconText)) / 2;
                int iconTy = badgeY + ((badgeSize - iconFm.getHeight()) / 2) + iconFm.getAscent() - 1;
                g2.drawString(iconText, iconTx, iconTy);

                // Title
                int textX = 62;
                int maxTextWidth = w - textX - 36;
                g2.setColor(titleColor);
                g2.setFont(new Font("Malgun Gothic", Font.BOLD, 13));
                FontMetrics titleFm = g2.getFontMetrics();
                g2.drawString(clipText(title, titleFm, maxTextWidth), textX, 29);

                // Message (up to 2 lines)
                g2.setColor(bodyColor);
                g2.setFont(new Font("Malgun Gothic", Font.PLAIN, 12));
                FontMetrics bodyFm = g2.getFontMetrics();
                if (lines.length > 0 && !lines[0].isEmpty()) {
                    g2.drawString(clipText(lines[0], bodyFm, maxTextWidth), textX, 51);
                }
                if (lines.length > 1 && !lines[1].isEmpty()) {
                    g2.drawString(clipText(lines[1], bodyFm, maxTextWidth), textX, 70);
                }

                g2.dispose();
            }
        };
        root.setLayout(null);
        root.setOpaque(false);
        root.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

        JLabel closeBtn = new JLabel("\u2715", SwingConstants.CENTER);
        closeBtn.setBounds(BANNER_WIDTH - 30, 8, 22, 22);
        closeBtn.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        closeBtn.setForeground(new Color(148, 163, 184));
        closeBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        closeBtn.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                closeBtn.setForeground(titleColor);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                closeBtn.setForeground(new Color(148, 163, 184));
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                e.consume();
                dismissOnEdt();
            }
        });
        root.add(closeBtn);

        JPanel barPanel = new JPanel() {
            @Override
            protected void paintComponent(Graphics g) {
                long elapsed = System.currentTimeMillis() - shownAtMs;
                double remaining = Math.max(0.0, Math.min(1.0, 1.0 - (double) elapsed / activeDurationMs));
                int w = getWidth();
                int h = getHeight();
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(new Color(30, 41, 59));
                g2.fillRect(0, 0, w, h);
                g2.setColor(accentColor);
                g2.fillRect(0, 0, (int) Math.round(w * remaining), h);
                g2.dispose();
            }
        };
        barPanel.setBounds(10, BANNER_HEIGHT - 5, BANNER_WIDTH - 20, 3);
        barPanel.setOpaque(false);
        root.add(barPanel);

        root.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                dismissOnEdt();
                Thread restoreThread = new Thread(AppSystemTray::restoreAppWindow, "toast-restore-window");
                restoreThread.setDaemon(true);
                restoreThread.start();
            }
        });

        window.setContentPane(root);
        window.setLocation(x, y);
        window.setVisible(true);

        currentWindow = window;
        progressPanel = barPanel;
        shownAtMs = System.currentTimeMillis();
        activeDurationMs = durationMs;

        progressTimer = new Timer(TICK_MS, e -> {
            long elapsed = System.currentTimeMillis() - shownAtMs;
            if (elapsed >= activeDurationMs) {
                dismissOnEdt();
            } else if (progressPanel != null) {
                progressPanel.repaint();
            }
        });
        progressTimer.start();
    }

    private static String[] safeSplitLines(String message) {
        String[] raw = message.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        if (raw.length <= 2) {
            return raw;
        }
        StringBuilder second = new StringBuilder(raw[1]);
        for (int i = 2; i < raw.length; i++) {
            second.append(' ').append(raw[i]);
        }
        return new String[]{raw[0], second.toString()};
    }

    private static String clipText(String text, FontMetrics fm, int maxWidth) {
        if (text == null) {
            return "";
        }
        if (fm.stringWidth(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "...";
        int ellipsisW = fm.stringWidth(ellipsis);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (fm.stringWidth(sb.toString() + c) + ellipsisW > maxWidth) {
                break;
            }
            sb.append(c);
        }
        return sb + ellipsis;
    }
}
