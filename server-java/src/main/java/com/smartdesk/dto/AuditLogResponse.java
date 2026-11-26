package com.smartdesk.dto;

import com.smartdesk.model.AuditLog;
import java.time.LocalDateTime;

/**
 * 审计日志响应体。
 */
public record AuditLogResponse(
        Long id,
        String targetType,
        Long targetId,
        String action,
        Long operatorId,
        String operatorUsername,
        String fromStatus,
        String toStatus,
        String detail,
        LocalDateTime createdAt
) {
    public static AuditLogResponse from(AuditLog log) {
        return new AuditLogResponse(
                log.getId(),
                log.getTargetType(),
                log.getTargetId(),
                log.getAction(),
                log.getOperatorId(),
                log.getOperatorUsername(),
                log.getFromStatus(),
                log.getToStatus(),
                log.getDetail(),
                log.getCreatedAt()
        );
    }
}
