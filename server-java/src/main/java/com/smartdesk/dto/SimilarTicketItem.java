package com.smartdesk.dto;

import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import java.time.LocalDateTime;

/**
 * 相似工单推荐条目（含标题、状态与相似度）。
 */
public record SimilarTicketItem(
        Long id,
        String title,
        String category,
        TicketPriority priority,
        TicketStatus status,
        double similarity,
        LocalDateTime createdAt
) {
}
