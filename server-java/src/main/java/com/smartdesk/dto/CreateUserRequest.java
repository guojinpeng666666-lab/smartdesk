package com.smartdesk.dto;

import com.smartdesk.model.Role;
import com.smartdesk.model.UserStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 管理员创建用户请求体。
 */
public record CreateUserRequest(
        @NotBlank(message = "用户名不能为空")
        @Size(min = 3, max = 64, message = "用户名长度需在 3~64 个字符之间")
        String username,

        @NotBlank(message = "密码不能为空")
        @Size(min = 6, max = 72, message = "密码长度需在 6~72 个字符之间")
        String password,

        @NotNull(message = "角色不能为空")
        Role role,

        @NotBlank(message = "部门不能为空")
        @Size(max = 64, message = "部门长度不能超过 64 个字符")
        String department,

        UserStatus status
) {
}
