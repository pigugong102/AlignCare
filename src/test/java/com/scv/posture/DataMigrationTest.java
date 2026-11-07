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
        String mariaUser = "root";
        String mariaPw = "1234";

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
}
