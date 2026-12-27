package com.tomato.live.common;

import java.time.Instant;
import java.util.Map;

public record ErrorResponse(ErrorBody error) {

    public record ErrorBody(
            String code,
            String message,
            int status,
            Instant timestamp,
            String path,
            Map<String, Object> details
    ) {}

    public static ErrorResponse of(int status, String code, String message, String path, Map<String, Object> details) {
        return new ErrorResponse(new ErrorBody(code, message, status, Instant.now(), path, details));
    }

    public static ErrorResponse of(int status, String code, String message, String path) {
        return of(status, code, message, path, null);
    }
}
