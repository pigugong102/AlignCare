package com.scv.posture.global.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    INVALID_INPUT_VALUE(HttpStatus.BAD_REQUEST, "C001", "요청 값이 올바르지 않습니다."),
    INVALID_POSTURE_STATUS(HttpStatus.BAD_REQUEST, "P001", "자세 상태는 GOOD, BAD, UNDETECTED 중 하나여야 합니다."),
    INVALID_ANGLE_VALUE(HttpStatus.BAD_REQUEST, "P002", "각도 값이 유효 범위를 벗어났습니다."),
    INVALID_PERIOD_TYPE(HttpStatus.BAD_REQUEST, "P003", "통계 조회 기간은 day, week, month 중 하나여야 합니다."),
    INVALID_MINUTES_VALUE(HttpStatus.BAD_REQUEST, "P004", "삭제 요청 분(minutes)은 0보다 커야 합니다."),
    USER_CONFIG_NOT_FOUND(HttpStatus.NOT_FOUND, "U001", "사용자 설정을 찾을 수 없습니다."),
    USER_NOT_FOUND(HttpStatus.NOT_FOUND, "U002", "사용자를 찾을 수 없습니다."),
    DUPLICATE_EMAIL(HttpStatus.CONFLICT, "U003", "이미 사용 중인 이메일입니다."),
    INVALID_PASSWORD(HttpStatus.UNAUTHORIZED, "U004", "비밀번호가 일치하지 않습니다."),
    UNAUTHORIZED_ACCESS(HttpStatus.UNAUTHORIZED, "U005", "인증되지 않았거나 접근 권한이 없습니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "S001", "서버 내부 오류가 발생했습니다.");

    private final HttpStatus httpStatus;
    private final String code;
    private final String message;
}
