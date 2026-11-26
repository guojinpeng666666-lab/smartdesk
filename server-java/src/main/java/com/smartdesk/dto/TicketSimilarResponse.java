package com.smartdesk.dto;

import java.util.List;

/**
 * 相似工单推荐响应体。
 */
public record TicketSimilarResponse(
        Long ticketId,
        List<SimilarTicketItem> items,
        boolean degraded,
        String message
) {
}
