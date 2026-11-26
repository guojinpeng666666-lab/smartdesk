package com.smartdesk.dto;

import java.util.List;

/**
 * 工单 AI 回复草稿响应体（仅返回展示与人工编辑，不自动发送或不改工单状态）。
 */
public record TicketDraftResponse(
        Long ticketId,
        String draft,
        List<CitationDto> citations,
        boolean refusedGrounding,
        boolean degraded,
        String reason,
        String message,
        long latencyMs
) {
}
