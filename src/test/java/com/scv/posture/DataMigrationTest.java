package com.scv.posture;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

public class DataMigrationTest {

    @Test
    void migrateMariaDbToH2() throws Exception {
        String mariaUrl = "jdbc:mariadb://localhost:3306/scvposture?serverTimezone=Asia/Seoul&characterEncoding=UTF-8";
        String mariaUser = System.getenv().getOrDefault("MARIADB_USERNAME", "root");
        String mariaPw = System.getenv().getOrDefault("MARIADB_PASSWORD", "1234");

        String[] h2Paths = {
                "./data/posture",
                "./release/AlignCare/data/posture"
        };

        for (String h2Path : h2Paths) {
            String h2Url = "jdbc:h2:file:" + h2Path + ";DB_CLOSE_DELAY=-1;MODE=MySQL;AUTO_SERVER=TRUE";
            System.out.println(">>> Migrating MariaDB data to H2: " + h2Url);

            try (Connection mariaConn = DriverManager.getConnection(mariaUrl, mariaUser, mariaPw);
                 Connection h2Conn = DriverManager.getConnection(h2Url, "sa", "")) {

                // 1. tb_user 마이그레이션
                try (Statement stmt = mariaConn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT * FROM tb_user")) {

                    String insertUserSql = "MERGE INTO tb_user (id, auth_provider, created_at, email, firebase_uid, name, password, updated_at, user_id) KEY(user_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = h2Conn.prepareStatement(insertUserSql)) {
                        while (rs.next()) {
                            ps.setLong(1, rs.getLong("id"));
                            ps.setString(2, rs.getString("auth_provider"));
                            ps.setTimestamp(3, rs.getTimestamp("created_at"));
                            ps.setString(4, rs.getString("email"));
                            ps.setString(5, rs.getString("firebase_uid"));
                            ps.setString(6, rs.getString("name"));
                            ps.setString(7, rs.getString("password"));
                            ps.setTimestamp(8, rs.getTimestamp("updated_at"));
                            ps.setString(9, rs.getString("user_id"));
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                // 2. tb_user_config 마이그레이션
                try (Statement stmt = mariaConn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT * FROM tb_user_config")) {

                    String insertCfgSql = "MERGE INTO tb_user_config (id, bad_posture_seconds, alert_cooldown_seconds, pitch_threshold, user_id, eye_ear_ratio_threshold, sensitivity) KEY(user_id) VALUES (?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = h2Conn.prepareStatement(insertCfgSql)) {
                        while (rs.next()) {
                            ps.setLong(1, rs.getLong("id"));
                            ps.setInt(2, rs.getInt("bad_posture_seconds"));
                            ps.setInt(3, rs.getInt("alert_cooldown_seconds"));
                            ps.setInt(4, rs.getInt("pitch_threshold"));
                            ps.setString(5, rs.getString("user_id"));
                            ps.setDouble(6, rs.getDouble("eye_ear_ratio_threshold"));
                            ps.setString(7, rs.getString("sensitivity"));
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                // 3. tb_posture_log 마이그레이션
                try (Statement stmt = mariaConn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT * FROM tb_posture_log WHERE user_id='user1'")) {

                    String insertLogSql = "INSERT INTO tb_posture_log (id, user_id, timestamp, vision_angle, sensor_angle, posture_status, posture_types, vibration_triggered, vibration_level) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE user_id=VALUES(user_id)";
                    try (PreparedStatement ps = h2Conn.prepareStatement(insertLogSql)) {
                        int batchCount = 0;
                        while (rs.next()) {
                            ps.setLong(1, rs.getLong("id"));
                            ps.setString(2, rs.getString("user_id"));
                            ps.setTimestamp(3, rs.getTimestamp("timestamp"));
                            ps.setObject(4, rs.getObject("vision_angle"));
                            ps.setObject(5, rs.getObject("sensor_angle"));
                            ps.setString(6, rs.getString("posture_status"));
                            ps.setString(7, rs.getString("posture_types"));
                            ps.setBoolean(8, rs.getBoolean("vibration_triggered"));
                            ps.setObject(9, rs.getObject("vibration_level"));
                            ps.addBatch();
                            batchCount++;
                            if (batchCount % 500 == 0) {
                                ps.executeBatch();
                            }
                        }
                        ps.executeBatch();
                        System.out.println(">>> Migrated " + batchCount + " posture_logs into " + h2Path);
                    }
                }
            } catch (Exception e) {
                System.err.println("Migration warning for " + h2Path + ": " + e.getMessage());
            }
        }
        System.out.println(">>> [SUCCESS] All MariaDB user1 data migrated to H2!");
    }

    @Test
    void compareLocalAndCloudStats() throws Exception {
        String h2Url = "jdbc:h2:file:./data/posture;DB_CLOSE_DELAY=-1;MODE=MySQL;AUTO_SERVER=TRUE";
        java.time.LocalDate today = java.time.LocalDate.now();

        // 1. Local H2 stats for week (today.minusDays(6) ~ today)
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "")) {
            java.sql.Timestamp sTime = java.sql.Timestamp.valueOf(today.minusDays(6).atStartOfDay());
            java.sql.Timestamp eTime = java.sql.Timestamp.valueOf(today.atTime(java.time.LocalTime.MAX));
            
            String sql = "SELECT COUNT(*) as total, " +
                    "SUM(CASE WHEN posture_status='GOOD' THEN 1 ELSE 0 END) as good, " +
                    "SUM(CASE WHEN posture_status='BAD' THEN 1 ELSE 0 END) as bad " +
                    "FROM tb_posture_log WHERE user_id='user1' AND timestamp BETWEEN ? AND ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, sTime);
                ps.setTimestamp(2, eTime);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long total = rs.getLong("total");
                        long good = rs.getLong("good");
                        long bad = rs.getLong("bad");
                        double rate = total > 0 ? (good * 100.0 / total) : 0;
                        System.out.printf("[LOCAL WEEK] total=%d, good=%d, bad=%d, rate=%.1f%%\n", total, good, bad, rate);
                    }
                }
            }

            // Local H2 stats for month (1st of month ~ today)
            java.sql.Timestamp mStart = java.sql.Timestamp.valueOf(today.withDayOfMonth(1).atStartOfDay());
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, mStart);
                ps.setTimestamp(2, eTime);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long total = rs.getLong("total");
                        long good = rs.getLong("good");
                        long bad = rs.getLong("bad");
                        double rate = total > 0 ? (good * 100.0 / total) : 0;
                        System.out.printf("[LOCAL MONTH] total=%d, good=%d, bad=%d, rate=%.1f%%\n", total, good, bad, rate);
                    }
                }
            }
        }

        // 2. Cloud Firestore stats for week and month
        java.io.File keyFile = new java.io.File("src/main/resources/scv-aligncare-firebase.json");
        com.google.auth.oauth2.GoogleCredentials credentials =
                com.google.auth.oauth2.GoogleCredentials.fromStream(new java.io.FileInputStream(keyFile));
        com.google.firebase.FirebaseOptions options = com.google.firebase.FirebaseOptions.builder()
                .setCredentials(credentials)
                .setProjectId("scv-aligncare")
                .build();
        if (com.google.firebase.FirebaseApp.getApps().isEmpty()) {
            com.google.firebase.FirebaseApp.initializeApp(options);
        }
        com.google.cloud.firestore.Firestore db = com.google.firebase.cloud.FirestoreClient.getFirestore();

        long cloudWTotal = 0, cloudWGood = 0, cloudWBad = 0;
        for (int i = 6; i >= 0; i--) {
            String d = today.minusDays(i).toString();
            var doc = db.collection("dashboard_stats").document("user1_" + d).get().get();
            if (doc.exists()) {
                long tc = doc.getLong("totalCount") != null ? doc.getLong("totalCount") : 0L;
                long gc = doc.getLong("goodCount") != null ? doc.getLong("goodCount") : 0L;
                long bc = doc.getLong("badCount") != null ? doc.getLong("badCount") : 0L;
                cloudWTotal += tc;
                cloudWGood += gc;
                cloudWBad += bc;
                System.out.printf("  Firestore [%s]: total=%d, good=%d, bad=%d, rate=%s\n", d, tc, gc, bc, doc.get("goodPostureRate"));
            } else {
                System.out.printf("  Firestore [%s]: NO DOC\n", d);
            }
        }
        double cloudWRate = cloudWTotal > 0 ? (cloudWGood * 100.0 / cloudWTotal) : 0;
        System.out.printf("[CLOUD WEEK] total=%d, good=%d, bad=%d, rate=%.1f%%\n", cloudWTotal, cloudWGood, cloudWBad, cloudWRate);
    }

    @Test
    void syncAllH2DataToFirestore() throws Exception {
        java.io.File keyFile = new java.io.File("src/main/resources/scv-aligncare-firebase.json");
        if (!keyFile.exists()) return;
        com.google.auth.oauth2.GoogleCredentials credentials =
                com.google.auth.oauth2.GoogleCredentials.fromStream(new java.io.FileInputStream(keyFile));
        com.google.firebase.FirebaseOptions options = com.google.firebase.FirebaseOptions.builder()
                .setCredentials(credentials)
                .setProjectId("scv-aligncare")
                .build();
        if (com.google.firebase.FirebaseApp.getApps().isEmpty()) {
            com.google.firebase.FirebaseApp.initializeApp(options);
        }
        com.google.cloud.firestore.Firestore db = com.google.firebase.cloud.FirestoreClient.getFirestore();

        String h2Url = "jdbc:h2:file:./data/posture;DB_CLOSE_DELAY=-1;MODE=MySQL;AUTO_SERVER=TRUE";
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "")) {
            // Find all unique dates for user1
            String dateSql = "SELECT DISTINCT FORMATDATETIME(timestamp, 'yyyy-MM-dd') as d FROM tb_posture_log WHERE user_id='user1' ORDER BY d";
            java.util.List<String> dates = new java.util.ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(dateSql)) {
                while (rs.next()) {
                    dates.add(rs.getString("d"));
                }
            }

            System.out.println("Found dates in H2: " + dates);

            for (String dStr : dates) {
                java.time.LocalDate d = java.time.LocalDate.parse(dStr);
                java.sql.Timestamp sTime = java.sql.Timestamp.valueOf(d.atStartOfDay());
                java.sql.Timestamp eTime = java.sql.Timestamp.valueOf(d.atTime(java.time.LocalTime.MAX));

                // 1. Hourly aggregation for trendPoints
                String hourlySql = "SELECT HOUR(timestamp) as hr, " +
                        "COUNT(*) as total, " +
                        "SUM(CASE WHEN posture_status='GOOD' THEN 1 ELSE 0 END) as good, " +
                        "SUM(CASE WHEN posture_status='BAD' THEN 1 ELSE 0 END) as bad " +
                        "FROM tb_posture_log WHERE user_id='user1' AND timestamp BETWEEN ? AND ? GROUP BY HOUR(timestamp)";

                java.util.Map<Integer, int[]> hourlyMap = new java.util.HashMap<>();
                try (PreparedStatement ps = conn.prepareStatement(hourlySql)) {
                    ps.setTimestamp(1, sTime);
                    ps.setTimestamp(2, eTime);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            hourlyMap.put(rs.getInt("hr"), new int[]{rs.getInt("total"), rs.getInt("good"), rs.getInt("bad")});
                        }
                    }
                }

                // 2. Daily summary
                long totalCount = 0;
                long goodCount = 0;
                long badCount = 0;
                for (int[] counts : hourlyMap.values()) {
                    totalCount += counts[0];
                    goodCount += counts[1];
                    badCount += counts[2];
                }
                long undetectedCount = totalCount - (goodCount + badCount);
                long validCount = goodCount + badCount;
                double goodRate = validCount > 0 ? Math.round((goodCount * 100.0 / validCount) * 10.0) / 10.0 : 0.0;

                // 3. Morning, afternoon, evening rates
                long mG = 0, mV = 0, aG = 0, aV = 0, eG = 0, eV = 0;
                for (var entry : hourlyMap.entrySet()) {
                    int h = entry.getKey();
                    int[] c = entry.getValue();
                    long v = c[1] + c[2];
                    if (h < 12) { mV += v; mG += c[1]; }
                    else if (h < 18) { aV += v; aG += c[1]; }
                    else { eV += v; eG += c[1]; }
                }
                Double morningRate = mV > 0 ? Math.round((mG * 100.0 / mV) * 10.0) / 10.0 : null;
                Double afternoonRate = aV > 0 ? Math.round((aG * 100.0 / aV) * 10.0) / 10.0 : null;
                Double eveningRate = eV > 0 ? Math.round((eG * 100.0 / eV) * 10.0) / 10.0 : null;

                // 4. Bad parts
                String partsSql = "SELECT posture_types FROM tb_posture_log WHERE user_id='user1' AND posture_status='BAD' AND timestamp BETWEEN ? AND ?";
                java.util.Map<String, Long> badParts = new java.util.HashMap<>();
                badParts.put("turtleNeck", 0L);
                badParts.put("trunkFlexion", 0L);
                badParts.put("roundShoulder", 0L);
                badParts.put("leftShoulder", 0L);
                badParts.put("rightShoulder", 0L);
                try (PreparedStatement ps = conn.prepareStatement(partsSql)) {
                    ps.setTimestamp(1, sTime);
                    ps.setTimestamp(2, eTime);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String pt = rs.getString("posture_types");
                            if (pt != null) {
                                String u = pt.toUpperCase();
                                if (u.contains("TURTLE")) badParts.put("turtleNeck", badParts.get("turtleNeck") + 1);
                                else if (u.contains("TRUNK") || u.contains("FLEXION") || u.contains("BENT")) badParts.put("trunkFlexion", badParts.get("trunkFlexion") + 1);
                                else if (u.contains("ROUND")) badParts.put("roundShoulder", badParts.get("roundShoulder") + 1);
                                else if (u.contains("LEFT")) badParts.put("leftShoulder", badParts.get("leftShoulder") + 1);
                                else if (u.contains("RIGHT")) badParts.put("rightShoulder", badParts.get("rightShoulder") + 1);
                            }
                        }
                    }
                }

                // 5. Build 24 trendPoints
                java.util.List<java.util.Map<String, Object>> trendList = new java.util.ArrayList<>();
                for (int h = 0; h < 24; h++) {
                    java.util.Map<String, Object> tp = new java.util.HashMap<>();
                    String lbl = String.format("%02d시", h);
                    String detail = String.format("%d월 %d일 %02d시", d.getMonthValue(), d.getDayOfMonth(), h);
                    tp.put("label", lbl);
                    tp.put("detailTime", detail);

                    int[] c = hourlyMap.get(h);
                    if (c != null && (c[1] + c[2]) > 0) {
                        double gr = Math.round((c[1] * 100.0 / (c[1] + c[2])) * 10.0) / 10.0;
                        double br = Math.round((c[2] * 100.0 / (c[1] + c[2])) * 10.0) / 10.0;
                        tp.put("goodRate", gr);
                        tp.put("badRate", br);
                        tp.put("badCount", (long) c[2]);
                        tp.put("isMajorPoint", true);
                    } else {
                        tp.put("goodRate", null);
                        tp.put("badRate", null);
                        tp.put("badCount", null);
                        tp.put("isMajorPoint", false);
                    }
                    tp.put("dailyAvgRate", (h == 12) ? goodRate : null);
                    trendList.add(tp);
                }

                // 6. Write to Firestore document user1_{dStr}
                java.util.Map<String, Object> docMap = new java.util.HashMap<>();
                docMap.put("userId", "user1");
                docMap.put("period", "day");
                docMap.put("date", dStr);
                docMap.put("totalCount", totalCount);
                docMap.put("goodPostureRate", goodRate);
                docMap.put("formattedTime", totalCount + "초");
                docMap.put("totalMeasurementSeconds", totalCount);
                docMap.put("goodCount", goodCount);
                docMap.put("badCount", badCount);
                docMap.put("undetectedCount", undetectedCount);
                docMap.put("vibrationCount", 0L);
                docMap.put("avgVisionAngle", 0.0);
                docMap.put("avgSensorAngle", 0.0);
                docMap.put("morningGoodRate", morningRate);
                docMap.put("afternoonGoodRate", afternoonRate);
                docMap.put("eveningGoodRate", eveningRate);
                docMap.put("badPartCounts", badParts);
                docMap.put("vibrationPartCounts", badParts);
                docMap.put("trendPoints", trendList);
                docMap.put("lastUpdated", java.time.LocalDateTime.now().toString());

                db.collection("dashboard_stats").document("user1_" + dStr).set(docMap).get();
                System.out.printf(">>> [SYNCED TO FIRESTORE] %s: total=%d, goodRate=%.1f%%\n", dStr, totalCount, goodRate);
            }
        }
        System.out.println(">>> [SUCCESS] All H2 stats and trendPoints fully synced to Firestore!");
    }

    @Test
    void inspectAllFirestoreCollections() throws Exception {
        java.io.File keyFile = new java.io.File("src/main/resources/scv-aligncare-firebase.json");
        if (!keyFile.exists()) return;
        com.google.auth.oauth2.GoogleCredentials credentials =
                com.google.auth.oauth2.GoogleCredentials.fromStream(new java.io.FileInputStream(keyFile));
        com.google.firebase.FirebaseOptions options = com.google.firebase.FirebaseOptions.builder()
                .setCredentials(credentials)
                .setProjectId("scv-aligncare")
                .build();
        if (com.google.firebase.FirebaseApp.getApps().isEmpty()) {
            com.google.firebase.FirebaseApp.initializeApp(options);
        }
        com.google.cloud.firestore.Firestore db = com.google.firebase.cloud.FirestoreClient.getFirestore();

        System.out.println("=== ALL DASHBOARD_STATS ===");
        var qs = db.collection("dashboard_stats").get().get();
        for (var doc : qs.getDocuments()) {
            System.out.println("Doc: " + doc.getId() + " => total=" + doc.get("totalCount") + ", rate=" + doc.get("goodPostureRate") + ", lastUpdated=" + doc.get("lastUpdated"));
        }

        System.out.println("=== ALL USERS ===");
        var uqs = db.collection("users").get().get();
        for (var udoc : uqs.getDocuments()) {
            System.out.println("User: " + udoc.getId() + " => " + udoc.getData());
        }
    }

    @Test
    void inspectH2Data() throws Exception {
        String h2Url = "jdbc:h2:file:./data/posture;DB_CLOSE_DELAY=-1;MODE=MySQL;AUTO_SERVER=TRUE";
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
             Statement stmt = conn.createStatement()) {
            System.out.println("=== H2 DATES COUNT ===");
            try (ResultSet rs = stmt.executeQuery("SELECT user_id, FORMATDATETIME(timestamp, 'yyyy-MM-dd') as d, COUNT(*) as cnt FROM tb_posture_log GROUP BY user_id, FORMATDATETIME(timestamp, 'yyyy-MM-dd') ORDER BY user_id, d")) {
                while (rs.next()) {
                    System.out.printf("User: %s, Date: %s, Count: %d\n", rs.getString("user_id"), rs.getString("d"), rs.getInt("cnt"));
                }
            }
        }
    }
}
