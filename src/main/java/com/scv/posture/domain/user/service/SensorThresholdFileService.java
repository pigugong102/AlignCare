package com.scv.posture.domain.user.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
public class SensorThresholdFileService {

    public static final double DEFAULT_HIGH = 6.0;
    public static final double DEFAULT_MEDIUM = 9.0;
    public static final double DEFAULT_LOW = 12.0;
    public static final double DEFAULT_HYSTERESIS = 2.5;
    public static final double DEFAULT_OFFSET = 0.0;
    public static final String FILE_NAME = "sensor-threshold.txt";

    private static final String DEFAULT_TEMPLATE = String.join(System.lineSeparator(),
            "# AlignCare 센서 판정 각도 설정 파일 (단위: 도 / deg)",
            "# 메모장으로 숫자만 수정하고 저장하면 앱 재실행 또는 창 복귀/설정 적용 시 즉시 반영됩니다.",
            "#",
            "# [민감도별 센서 굽힘 판정 기준 각도] (값이 작을수록 민감, 클수록 둔감)",
            "high=6.0",
            "medium=9.0",
            "low=12.0",
            "",
            "# [경고 해제 여유 각도 (히스테리시스, 기본 2.5)]",
            "hysteresis=2.5",
            "",
            "# [센서 각도 보정 오프셋 (기본 0.0)] - 센서 값이 한쪽으로 치우칠 때 더하거나 뺄 값",
            "offset=0.0",
            ""
    );

    private volatile String cachedPath = null;
    private volatile long cachedMtime = Long.MIN_VALUE;
    private volatile long cachedLength = Long.MIN_VALUE;
    private volatile Map<String, Object> cachedSnapshot = null;

    public synchronized Map<String, Object> getThresholds() {
        Path configPath = resolveConfigFile();
        try {
            if (!Files.exists(configPath)) {
                ensureDefaultFile(configPath);
            }
            if (Files.isRegularFile(configPath)) {
                String pathStr = configPath.toAbsolutePath().normalize().toString();
                long mtime = Files.getLastModifiedTime(configPath).toMillis();
                long len = Files.size(configPath);
                if (cachedSnapshot != null
                        && pathStr.equals(cachedPath)
                        && mtime == cachedMtime
                        && len == cachedLength) {
                    return cachedSnapshot;
                }
                Map<String, Object> parsed = parseFile(configPath);
                cachedPath = pathStr;
                cachedMtime = mtime;
                cachedLength = len;
                cachedSnapshot = parsed;
                return parsed;
            }
        } catch (Exception e) {
            log.warn("[SensorThresholdFileService] Failed to read {}: {}", configPath, e.getMessage());
        }
        return buildResult(DEFAULT_HIGH, DEFAULT_MEDIUM, DEFAULT_LOW, DEFAULT_HYSTERESIS, DEFAULT_OFFSET, 0L, configPath);
    }

    public Path resolveConfigFile() {
        File installDir = resolveAppInstallDir();
        if (installDir != null && isPackagedAppDir(installDir)) {
            return installDir.toPath().resolve(FILE_NAME).toAbsolutePath().normalize();
        }
        return Path.of(FILE_NAME).toAbsolutePath().normalize();
    }

    private File resolveAppInstallDir() {
        try {
            String cmdPath = ProcessHandle.current().info().command().orElse(null);
            if (cmdPath != null && !cmdPath.isBlank()) {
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
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isPackagedAppDir(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        if (new File(dir, "AlignCare.exe").isFile()) {
            return true;
        }
        return new File(dir, "app/scvposture.jar").isFile();
    }

    private void ensureDefaultFile(Path configPath) {
        try {
            Path parent = configPath.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Files.writeString(configPath, DEFAULT_TEMPLATE, StandardCharsets.UTF_8);
            log.info("[SensorThresholdFileService] Created default {}", configPath);
        } catch (Exception e) {
            log.debug("[SensorThresholdFileService] Could not create default {}: {}", configPath, e.getMessage());
        }
    }

    public Map<String, Object> parseFile(Path path) throws IOException {
        double high = DEFAULT_HIGH;
        double medium = DEFAULT_MEDIUM;
        double low = DEFAULT_LOW;
        double hysteresis = DEFAULT_HYSTERESIS;
        double offset = DEFAULT_OFFSET;

        boolean hasExplicitSensitivity = false;
        Double bareNumber = null;

        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (i == 0 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
            }
            String clean = stripInlineComment(line).trim();
            if (clean.isEmpty()) {
                continue;
            }

            int sepIdx = clean.indexOf('=');
            if (sepIdx < 0) {
                sepIdx = clean.indexOf(':');
            }
            if (sepIdx < 0) {
                Double parsed = tryParseDouble(clean);
                if (parsed != null && bareNumber == null) {
                    bareNumber = parsed;
                }
                continue;
            }

            String key = clean.substring(0, sepIdx).trim().toLowerCase(Locale.ROOT);
            String valStr = clean.substring(sepIdx + 1).trim();
            Double val = tryParseDouble(valStr);
            if (val == null) {
                continue;
            }

            switch (key) {
                case "high" -> {
                    high = clamp(val, 1.0, 45.0);
                    hasExplicitSensitivity = true;
                }
                case "medium" -> {
                    medium = clamp(val, 1.0, 45.0);
                    hasExplicitSensitivity = true;
                }
                case "low" -> {
                    low = clamp(val, 1.0, 45.0);
                    hasExplicitSensitivity = true;
                }
                case "hysteresis" -> hysteresis = clamp(val, 0.0, 15.0);
                case "offset" -> offset = clamp(val, -45.0, 45.0);
                default -> {
                    // 알 수 없는 키는 무시
                }
            }
        }

        if (!hasExplicitSensitivity && bareNumber != null) {
            double singleVal = clamp(bareNumber, 1.0, 45.0);
            high = singleVal;
            medium = singleVal;
            low = singleVal;
        }

        long mtime = Files.isRegularFile(path) ? Files.getLastModifiedTime(path).toMillis() : 0L;
        return buildResult(high, medium, low, hysteresis, offset, mtime, path);
    }

    private String stripInlineComment(String line) {
        int hashIdx = line.indexOf('#');
        int semiIdx = line.indexOf(';');
        int cut = -1;
        if (hashIdx >= 0 && semiIdx >= 0) {
            cut = Math.min(hashIdx, semiIdx);
        } else if (hashIdx >= 0) {
            cut = hashIdx;
        } else if (semiIdx >= 0) {
            cut = semiIdx;
        }
        return cut >= 0 ? line.substring(0, cut) : line;
    }

    private Double tryParseDouble(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            double v = Double.parseDouble(s.trim());
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private Map<String, Object> buildResult(
            double high, double medium, double low,
            double hysteresis, double offset,
            long lastModified, Path filePath
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("high", high);
        result.put("medium", medium);
        result.put("low", low);
        result.put("hysteresis", hysteresis);
        result.put("offset", offset);
        result.put("lastModified", lastModified);
        result.put("filePath", filePath != null ? filePath.toAbsolutePath().normalize().toString() : FILE_NAME);
        return Map.copyOf(result);
    }
}
