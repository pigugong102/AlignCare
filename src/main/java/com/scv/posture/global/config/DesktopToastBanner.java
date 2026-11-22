package com.scv.posture.global.config;

import lombok.extern.slf4j.Slf4j;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;

@Slf4j
public final class DesktopToastBanner {

    private static final int BANNER_WIDTH = 460;
    private static final int BANNER_HEIGHT = 126;
    private static final int DEFAULT_DURATION_MS = 4500;
    private static final int TICK_MS = 40;

    private static JWindow currentWindow;
    private static Timer progressTimer;
    private static long shownAtMs;
    private static int activeDurationMs = DEFAULT_DURATION_MS;
    private static JPanel progressPanel;
    private static volatile boolean lightTheme = false;

    private DesktopToastBanner() {
    }

    public static void setLightTheme(boolean isLight) {
        lightTheme = isLight;
    }

    public static boolean isLightTheme() {
        return lightTheme;
    }

    public static boolean show(String title, String message, boolean isWarning, int durationMs) {
        return show(title, message, isWarning, durationMs, lightTheme);
    }

    public static boolean show(String title, String message, boolean isWarning, int durationMs, boolean isLight) {
        if (GraphicsEnvironment.isHeadless()) {
            return false;
        }
        final int effectiveDuration = durationMs > 0 ? durationMs : DEFAULT_DURATION_MS;
        final String safeTitle = (title == null || title.isBlank()) ? "AlignCare 알림" : title;
        final String safeMessage = message == null ? "" : message;

        try {
            SwingUtilities.invokeLater(() -> showOnEdt(safeTitle, safeMessage, isWarning, effectiveDuration, isLight));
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

    private static void showOnEdt(String title, String message, boolean isWarning, int durationMs, boolean isLight) {
        dismissOnEdt();

        GraphicsConfiguration gc = GraphicsEnvironment
                .getLocalGraphicsEnvironment()
                .getDefaultScreenDevice()
                .getDefaultConfiguration();
        Rectangle bounds = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);

        int x = bounds.x + bounds.width - insets.right - BANNER_WIDTH - 20;
        int y = bounds.y + bounds.height - insets.bottom - BANNER_HEIGHT - 20;

        final Color accentColor;
        final Color bgColor;
        final Color borderColor;
        final Color titleColor;
        final Color bodyColor;
        final Color closeNormalColor;
        final Color closeHoverColor;
        final Color progressTrackColor;

        if (!isLight) {
            accentColor = isWarning ? new Color(244, 63, 94) : new Color(139, 92, 246);
            bgColor = new Color(15, 17, 23);
            borderColor = new Color(39, 45, 59);
            titleColor = new Color(248, 250, 252);
            bodyColor = new Color(203, 213, 225);
            closeNormalColor = new Color(148, 163, 184);
            closeHoverColor = titleColor;
            progressTrackColor = new Color(30, 41, 59);
        } else if (isWarning) {
            accentColor = new Color(225, 29, 72);
            bgColor = new Color(254, 244, 245);
            borderColor = new Color(244, 182, 193);
            titleColor = new Color(136, 19, 55);
            bodyColor = new Color(71, 85, 105);
            closeNormalColor = new Color(148, 112, 122);
            closeHoverColor = titleColor;
            progressTrackColor = new Color(248, 215, 221);
        } else {
            accentColor = new Color(124, 58, 237);
            bgColor = new Color(245, 247, 251);
            borderColor = new Color(203, 213, 225);
            titleColor = new Color(15, 23, 42);
            bodyColor = new Color(51, 65, 85);
            closeNormalColor = new Color(100, 116, 139);
            closeHoverColor = titleColor;
            progressTrackColor = new Color(226, 232, 240);
        }

        JWindow window = new JWindow(gc);
        window.setFocusableWindowState(false);
        window.setAutoRequestFocus(false);
        window.setAlwaysOnTop(true);
        window.setSize(BANNER_WIDTH, BANNER_HEIGHT);
        try {
            window.setBackground(new Color(0, 0, 0, 0));
        } catch (Exception ignored) {
            window.setBackground(bgColor);
        }

        JPanel root = new JPanel() {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

                int w = getWidth();
                int h = getHeight();
                Shape cardShape = new RoundRectangle2D.Float(0, 0, w - 1, h - 1, 16, 16);
                g2.setColor(bgColor);
                g2.fill(cardShape);

                // Left accent strip clipped to rounded card
                Shape prevClip = g2.getClip();
                g2.setClip(cardShape);
                g2.setColor(accentColor);
                g2.fillRect(0, 0, 5, h);
                g2.setClip(prevClip);

                // Outer 1px border
                g2.setColor(borderColor);
                g2.draw(cardShape);

                // Circular 42x42 icon badge
                int badgeX = 22;
                int badgeY = 28;
                int badgeSize = 42;
                g2.setColor(accentColor);
                g2.fillOval(badgeX, badgeY, badgeSize, badgeSize);

                String iconText = isWarning ? "!" : "A";
                g2.setColor(Color.WHITE);
                g2.setFont(new Font("Segoe UI", Font.BOLD, 22));
                FontMetrics iconFm = g2.getFontMetrics();
                int iconTx = badgeX + (badgeSize - iconFm.stringWidth(iconText)) / 2;
                int iconTy = badgeY + ((badgeSize - iconFm.getHeight()) / 2) + iconFm.getAscent() - 1;
                g2.drawString(iconText, iconTx, iconTy);

                // Title
                int textX = 80;
                int maxTextWidth = w - textX - 44;
                g2.setColor(titleColor);
                g2.setFont(new Font("Malgun Gothic", Font.BOLD, 16));
                FontMetrics titleFm = g2.getFontMetrics();
                g2.drawString(clipText(title, titleFm, maxTextWidth), textX, 39);

                // Message (auto-wrapped up to 2 lines)
                g2.setColor(bodyColor);
                g2.setFont(new Font("Malgun Gothic", Font.PLAIN, 14));
                FontMetrics bodyFm = g2.getFontMetrics();
                java.util.List<String> wrappedLines = wrapLines(message, bodyFm, maxTextWidth, 2);
                if (!wrappedLines.isEmpty() && !wrappedLines.get(0).isEmpty()) {
                    g2.drawString(wrappedLines.get(0), textX, 68);
                }
                if (wrappedLines.size() > 1 && !wrappedLines.get(1).isEmpty()) {
                    g2.drawString(wrappedLines.get(1), textX, 92);
                }

                g2.dispose();
            }
        };
        root.setLayout(null);
        root.setOpaque(false);
        root.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

        final boolean[] closeHovered = {false};
        JPanel closeBtn = new JPanel() {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(closeHovered[0] ? closeHoverColor : closeNormalColor);
                g2.setStroke(new BasicStroke(2.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.drawLine(8, 8, 19, 19);
                g2.drawLine(19, 8, 8, 19);
                g2.dispose();
            }
        };
        closeBtn.setBounds(BANNER_WIDTH - 38, 12, 28, 28);
        closeBtn.setOpaque(false);
        closeBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        closeBtn.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                closeHovered[0] = true;
                closeBtn.repaint();
            }

            @Override
            public void mouseExited(MouseEvent e) {
                closeHovered[0] = false;
                closeBtn.repaint();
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
                g2.setColor(progressTrackColor);
                g2.fillRect(0, 0, w, h);
                g2.setColor(accentColor);
                g2.fillRect(0, 0, (int) Math.round(w * remaining), h);
                g2.dispose();
            }
        };
        barPanel.setBounds(12, BANNER_HEIGHT - 6, BANNER_WIDTH - 24, 4);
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

    private static java.util.List<String> wrapLines(String message, FontMetrics fm, int maxWidth, int maxLines) {
        java.util.List<String> result = new java.util.ArrayList<>();
        if (message == null || message.isEmpty() || maxLines <= 0) {
            return result;
        }
        String[] paragraphs = message.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int pIdx = 0; pIdx < paragraphs.length; pIdx++) {
            String remaining = paragraphs[pIdx].trim();
            if (remaining.isEmpty()) {
                continue;
            }
            while (!remaining.isEmpty()) {
                if (result.size() == maxLines - 1) {
                    StringBuilder finalLine = new StringBuilder(remaining);
                    for (int k = pIdx + 1; k < paragraphs.length; k++) {
                        String nextPara = paragraphs[k].trim();
                        if (!nextPara.isEmpty()) {
                            finalLine.append(' ').append(nextPara);
                        }
                    }
                    result.add(clipText(finalLine.toString(), fm, maxWidth));
                    return result;
                }
                if (fm.stringWidth(remaining) <= maxWidth) {
                    result.add(remaining);
                    break;
                }
                int fitIdx = 0;
                int lastSpaceIdx = -1;
                for (int i = 1; i <= remaining.length(); i++) {
                    if (fm.stringWidth(remaining.substring(0, i)) > maxWidth) {
                        break;
                    }
                    fitIdx = i;
                    if (remaining.charAt(i - 1) == ' ') {
                        lastSpaceIdx = i - 1;
                    }
                }
                int breakIdx = (lastSpaceIdx > 0) ? lastSpaceIdx : Math.max(1, fitIdx);
                result.add(remaining.substring(0, breakIdx).trim());
                remaining = remaining.substring(breakIdx).trim();
            }
        }
        return result;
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
