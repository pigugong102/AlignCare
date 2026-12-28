package com.scv.posture.domain.posture.entity;

import lombok.Getter;

@Getter
public enum PostureStatus {
    GOOD("정상"),
    BAD("불량"),
    UNDETECTED("미인식");

    private final String description;

    PostureStatus(String description) {
        this.description = description;
    }

    public static boolean isValid(String value) {
        if (value == null) return false;
        for (PostureStatus status : values()) {
            if (status.name().equalsIgnoreCase(value.trim())) {
                return true;
            }
        }
        return false;
    }
}
