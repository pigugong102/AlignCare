package com.scv.posture;

import com.scv.posture.domain.user.service.SensorThresholdFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SensorThresholdFileServiceTest {

    @Test
    void parsesCustomThresholdsWithBomAndComments(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("sensor-threshold.txt");
        String content = "\uFEFF# comment\n"
                + "high = 4.5 # inline comment\n"
                + "medium: 8.0 ; semicolon comment\n"
                + "low=11.5\n"
                + "hysteresis=1.5\n"
                + "offset=-2.0\n";
        Files.writeString(file, content, StandardCharsets.UTF_8);

        SensorThresholdFileService svc = new SensorThresholdFileService();
        Map<String, Object> parsed = svc.parseFile(file);

        assertEquals(4.5, (Double) parsed.get("high"), 1e-6);
        assertEquals(8.0, (Double) parsed.get("medium"), 1e-6);
        assertEquals(11.5, (Double) parsed.get("low"), 1e-6);
        assertEquals(1.5, (Double) parsed.get("hysteresis"), 1e-6);
        assertEquals(-2.0, (Double) parsed.get("offset"), 1e-6);
    }

    @Test
    void parsesSingleBareNumberForAllSensitivities(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("sensor-threshold.txt");
        Files.writeString(file, "# just one threshold\n10.5\n", StandardCharsets.UTF_8);

        SensorThresholdFileService svc = new SensorThresholdFileService();
        Map<String, Object> parsed = svc.parseFile(file);

        assertEquals(10.5, (Double) parsed.get("high"), 1e-6);
        assertEquals(10.5, (Double) parsed.get("medium"), 1e-6);
        assertEquals(10.5, (Double) parsed.get("low"), 1e-6);
        assertEquals(SensorThresholdFileService.DEFAULT_HYSTERESIS, (Double) parsed.get("hysteresis"), 1e-6);
        assertEquals(SensorThresholdFileService.DEFAULT_OFFSET, (Double) parsed.get("offset"), 1e-6);
    }

    @Test
    void clampsBoundsAndResistsInvalidValues(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("sensor-threshold.txt");
        String content = "high=0.2\n"
                + "medium=abc\n"
                + "low=99.0\n"
                + "hysteresis=-3.0\n"
                + "offset=120.0\n";
        Files.writeString(file, content, StandardCharsets.UTF_8);

        SensorThresholdFileService svc = new SensorThresholdFileService();
        Map<String, Object> parsed = svc.parseFile(file);

        assertEquals(1.0, (Double) parsed.get("high"), 1e-6);
        assertEquals(SensorThresholdFileService.DEFAULT_MEDIUM, (Double) parsed.get("medium"), 1e-6);
        assertEquals(45.0, (Double) parsed.get("low"), 1e-6);
        assertEquals(0.0, (Double) parsed.get("hysteresis"), 1e-6);
        assertEquals(45.0, (Double) parsed.get("offset"), 1e-6);
    }

    @Test
    void reloadsUpdatedFileWhenMtimeOrLengthChanges(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("sensor-threshold.txt");
        SensorThresholdFileService svc = new SensorThresholdFileService() {
            @Override
            public Path resolveConfigFile() {
                return file;
            }
        };

        // File missing initially -> auto-creates with defaults
        Map<String, Object> initial = svc.getThresholds();
        assertTrue(Files.isRegularFile(file));
        assertEquals(9.0, (Double) initial.get("medium"), 1e-6);

        // Update file and bump mtime
        Files.writeString(file, "high=5.0\nmedium=7.5\nlow=13.0\nhysteresis=2.0\noffset=1.25\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(5)));

        Map<String, Object> updated = svc.getThresholds();
        assertEquals(5.0, (Double) updated.get("high"), 1e-6);
        assertEquals(7.5, (Double) updated.get("medium"), 1e-6);
        assertEquals(13.0, (Double) updated.get("low"), 1e-6);
        assertEquals(2.0, (Double) updated.get("hysteresis"), 1e-6);
        assertEquals(1.25, (Double) updated.get("offset"), 1e-6);
    }
}
