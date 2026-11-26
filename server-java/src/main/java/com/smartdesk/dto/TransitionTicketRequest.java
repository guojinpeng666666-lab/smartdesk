package com.smartdesk.dto;

import com.smartdesk.model.TicketStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 工单状态迁移请求体。
 */
public record TransitionTicketRequest(
        @NotNull(message = "目标状态不能为空")
        TicketStatus targetStatus,

        @Size(max = 300, message = "备注长度不能超过 300 个字符")
        String comment
) {
}
