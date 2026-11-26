package com.smartdesk.dto;

/**
 * 登录响应体。
 */
public record LoginResponse(
        String token,
        String tokenType,
        long expiresIn,
        UserProfileResponse user
) {
}
