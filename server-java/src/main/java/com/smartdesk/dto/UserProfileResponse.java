package com.smartdesk.dto;

import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.UserStatus;
import java.time.LocalDateTime;

/**
 * 对外暴露的安全用户信息（不包含密码哈希）。
 */
public record UserProfileResponse(
        Long id,
        String username,
        Role role,
        String department,
        UserStatus status,
        LocalDateTime createdAt
) {
    public static UserProfileResponse from(SysUser user) {
        return new UserProfileResponse(
                user.getId(),
                user.getUsername(),
                user.getRole(),
                user.getDepartment(),
                user.getStatus(),
                user.getCreatedAt()
        );
    }
}
