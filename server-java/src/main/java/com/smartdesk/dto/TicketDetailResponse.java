package com.smartdesk.dto;

import com.smartdesk.model.Ticket;
import java.util.List;

/**
 * 工单详情响应体（含关联审计日志）。
 */
public record TicketDetailResponse(
        TicketResponse ticket,
        List<AuditLogResponse> auditLogs
) {
    public static TicketDetailResponse of(Ticket ticket, List<AuditLogResponse> logs) {
        return new TicketDetailResponse(TicketResponse.from(ticket), logs);
    }

    public static TicketDetailResponse of(TicketResponse ticket, List<AuditLogResponse> logs) {
        return new TicketDetailResponse(ticket, logs);
    }
}
