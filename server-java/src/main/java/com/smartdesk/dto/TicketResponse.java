package com.smartdesk.dto;

import com.smartdesk.model.SlaStatus;
import com.smartdesk.model.Ticket;
import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.service.SlaService.SlaEvaluation;
import java.time.LocalDateTime;

/**
 * 工单列表项/基础响应体（含读时计算的 SLA 状态与剩余分钟数）。
 */
public record TicketResponse(
        Long id,
        String title,
        String description,
        String category,
        TicketPriority priority,
        TicketStatus status,
        Long creatorId,
        String creatorUsername,
        Long assigneeId,
        String assigneeUsername,
        String suggestedCategory,
        String suggestedPriority,
        String suggestedAssigneeRole,
        String triageSummary,
        String triageReason,
        LocalDateTime responseDueAt,
        LocalDateTime resolveDueAt,
        LocalDateTime firstResponseAt,
        SlaStatus slaStatus,
        long slaRemainingMinutes,
        Long responseRemainingMinutes,
        Long resolveRemainingMinutes,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static TicketResponse from(Ticket ticket, SlaEvaluation sla) {
        return new TicketResponse(
                ticket.getId(),
                ticket.getTitle(),
                ticket.getDescription(),
                ticket.getCategory(),
                ticket.getPriority(),
                ticket.getStatus(),
                ticket.getCreatorId(),
                ticket.getCreatorUsername(),
                ticket.getAssigneeId(),
                ticket.getAssigneeUsername(),
                ticket.getSuggestedCategory(),
                ticket.getSuggestedPriority(),
                ticket.getSuggestedAssigneeRole(),
                ticket.getTriageSummary(),
                ticket.getTriageReason(),
                sla.responseDueAt(),
                sla.resolveDueAt(),
                ticket.getFirstResponseAt(),
                sla.slaStatus(),
                sla.slaRemainingMinutes(),
                sla.responseRemainingMinutes(),
                sla.resolveRemainingMinutes(),
                ticket.getCreatedAt(),
                ticket.getUpdatedAt()
        );
    }

    public static TicketResponse from(Ticket ticket) {
        return new TicketResponse(
                ticket.getId(),
                ticket.getTitle(),
                ticket.getDescription(),
                ticket.getCategory(),
                ticket.getPriority(),
                ticket.getStatus(),
                ticket.getCreatorId(),
                ticket.getCreatorUsername(),
                ticket.getAssigneeId(),
                ticket.getAssigneeUsername(),
                ticket.getSuggestedCategory(),
                ticket.getSuggestedPriority(),
                ticket.getSuggestedAssigneeRole(),
                ticket.getTriageSummary(),
                ticket.getTriageReason(),
                ticket.getResponseDueAt(),
                ticket.getResolveDueAt(),
                ticket.getFirstResponseAt(),
                SlaStatus.NORMAL,
                0L,
                null,
                null,
                ticket.getCreatedAt(),
                ticket.getUpdatedAt()
        );
    }
}
