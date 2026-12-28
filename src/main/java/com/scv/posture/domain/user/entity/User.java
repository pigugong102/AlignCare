package com.scv.posture.domain.user.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@Entity
@Table(name = "TB_USER", indexes = {
        @Index(name = "idx_user_user_id", columnList = "user_id"),
        @Index(name = "idx_user_email", columnList = "email"),
        @Index(name = "idx_user_firebase_uid", columnList = "firebase_uid")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, unique = true, length = 50)
    private String userId;

    @Column(name = "email", nullable = false, unique = true, length = 100)
    private String email;

    @Column(name = "password", nullable = true, length = 200)
    private String password;

    @Column(name = "name", nullable = false, length = 50)
    private String name;

    @Column(name = "auth_provider", nullable = false, length = 20)
    @Builder.Default
    private String authProvider = "LOCAL";

    @Column(name = "firebase_uid", nullable = true, length = 128)
    private String firebaseUid;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        LocalDateTime now = LocalDateTime.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.updatedAt == null) {
            this.updatedAt = now;
        }
        if (this.authProvider == null) {
            this.authProvider = "LOCAL";
        }
    }

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public void updateProfile(String name, String firebaseUid) {
        if (name != null && !name.isBlank()) {
            this.name = name;
        }
        if (firebaseUid != null && !firebaseUid.isBlank()) {
            this.firebaseUid = firebaseUid;
        }
    }

    public void updatePassword(String newHashedPassword) {
        if (newHashedPassword != null && !newHashedPassword.isBlank()) {
            this.password = newHashedPassword;
        }
    }

    public void updateUserId(String newUserId) {
        if (newUserId != null && !newUserId.isBlank()) {
            this.userId = newUserId;
        }
    }

    public void updateEmail(String newEmail) {
        if (newEmail != null && !newEmail.isBlank()) {
            this.email = newEmail;
        }
    }

    public Map<String, Object> toFirestoreMap() {
        Map<String, Object> map = new HashMap<>();
        map.put("userId", this.userId);
        map.put("email", this.email);
        map.put("name", this.name);
        map.put("password", this.password);
        map.put("authProvider", this.authProvider);
        map.put("firebaseUid", this.firebaseUid);
        map.put("createdAt", this.createdAt != null ? this.createdAt.toString() : null);
        map.put("updatedAt", this.updatedAt != null ? this.updatedAt.toString() : null);
        return map;
    }
}
