package com.scv.posture.global.exception;

import com.scv.posture.global.common.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(CustomException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> handleCustomException(CustomException ex) {
        log.warn("CustomException: {} - {}", ex.getErrorCode().getCode(), ex.getMessage());
        Map<String, String> details = new HashMap<>();
        details.put("code", ex.getErrorCode().getCode());
        return ResponseEntity
                .status(ex.getErrorCode().getHttpStatus())
                .body(ApiResponse.error(ex.getMessage(), details));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> handleValidationException(MethodArgumentNotValidException ex) {
        Map<String, String> errors = new HashMap<>();
        String firstErrorMessage = null;
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            errors.put(fieldError.getField(), fieldError.getDefaultMessage());
            if (firstErrorMessage == null && fieldError.getDefaultMessage() != null && !fieldError.getDefaultMessage().isBlank()) {
                firstErrorMessage = fieldError.getDefaultMessage();
            }
        }
        log.warn("Validation error: {}", errors);
        String message = (firstErrorMessage != null && !firstErrorMessage.isBlank())
                ? firstErrorMessage
                : "입력 정보를 다시 확인해주세요.";
        return ResponseEntity
                .badRequest()
                .body(ApiResponse.error(message, errors));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<String>> handleIllegalArgumentException(IllegalArgumentException ex) {
        log.warn("IllegalArgumentException: {}", ex.getMessage());
        return ResponseEntity
                .badRequest()
                .body(ApiResponse.error(ex.getMessage()));
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<String>> handleNoResourceFoundException(org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        return ResponseEntity
                .status(org.springframework.http.HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("요청하신 리소스 또는 API 엔드포인트를 찾을 수 없습니다: " + ex.getResourcePath()));
    }

    // # 클라이언트 브라우저 강제 종료 또는 새로고침 시 단순 중단 예외 무시
    @ExceptionHandler(org.apache.catalina.connector.ClientAbortException.class)
    public void handleClientAbortException(org.apache.catalina.connector.ClientAbortException ex) {
        log.debug("Client aborted connection: {}", ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<String>> handleAllException(Exception ex) {
        log.error("Unhandled Exception: ", ex);
        return ResponseEntity
            .internalServerError()
            .body(ApiResponse.error("서버 내부 오류가 발생했습니다: " + ex.getMessage()));
    }
}
