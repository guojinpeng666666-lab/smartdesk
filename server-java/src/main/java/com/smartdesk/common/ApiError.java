package com.smartdesk.common;

import java.time.Instant;

/**
 * 统一错误响应结构。
 */
public record ApiError(
        int status,
        String error,
        String message,
        Instant timestamp
) {
    public static ApiError of(int status, String error, String message) {
        return new ApiError(status, error, message, Instant.now());
    }
}
