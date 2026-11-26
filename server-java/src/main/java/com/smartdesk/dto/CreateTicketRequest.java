package com.smartdesk.dto;

import com.smartdesk.model.TicketPriority;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 创建工单请求体。
 */
public record CreateTicketRequest(
        @NotBlank(message = "工单标题不能为空")
        @Size(max = 200, message = "工单标题不能超过 200 个字符")
        String title,

        @NotBlank(message = "工单描述不能为空")
        String description,

        @NotBlank(message = "工单分类不能为空")
        @Size(max = 64, message = "工单分类不能超过 64 个字符")
        String category,

        @NotNull(message = "优先级不能为空")
        TicketPriority priority
) {
}
