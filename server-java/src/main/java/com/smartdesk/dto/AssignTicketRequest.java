package com.smartdesk.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 指派工单请求体。
 */
public record AssignTicketRequest(
        @NotNull(message = "处理人 ID 不能为空")
        Long assigneeId,

        @Size(max = 300, message = "备注长度不能超过 300 个字符")
        String comment
) {
}
