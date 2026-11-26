package com.smartdesk.dto;

/**
 * 工单 AI 分诊响应体（支持服务不可用/超时降级）。
 */
public record TicketTriageResponse(
        TicketResponse ticket,
        boolean degraded,
        String reason,
        String message,
        long latencyMs
) {
}
