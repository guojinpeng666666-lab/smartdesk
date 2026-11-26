package com.smartdesk.security;

import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.UserStatus;

/**
 * 认证上下文中的当前登录用户主体。
 */
public record AuthenticatedUser(
        Long id,
        String username,
        Role role,
        String department,
        UserStatus status
) {
    public static AuthenticatedUser from(SysUser user) {
        return new AuthenticatedUser(
                user.getId(),
                user.getUsername(),
                user.getRole(),
                user.getDepartment(),
                user.getStatus()
        );
    }
}
