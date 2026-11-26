package com.smartdesk.service;

import com.smartdesk.dto.AuditLogResponse;
import com.smartdesk.mapper.AuditLogMapper;
import com.smartdesk.model.AuditLog;
import com.smartdesk.security.AuthenticatedUser;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 统一审计日志记录与查询服务。
 */
@Service
public class AuditLogService {

    public static final String TARGET_TICKET = "TICKET";
    public static final String TARGET_KB_DOC = "KB_DOC";

    private final AuditLogMapper auditLogMapper;

    public AuditLogService(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    public void record(
            String targetType,
            Long targetId,
            String action,
            AuthenticatedUser operator,
            String fromStatus,
            String toStatus,
            String detail
    ) {
        AuditLog log = new AuditLog();
        log.setTargetType(targetType);
        log.setTargetId(targetId);
        log.setAction(action);
        log.setOperatorId(operator.id());
        log.setOperatorUsername(operator.username());
        log.setFromStatus(fromStatus);
        log.setToStatus(toStatus);
        log.setDetail(detail);
        auditLogMapper.insert(log);
    }

    public List<AuditLogResponse> listByTarget(String targetType, Long targetId) {
        return auditLogMapper.findByTarget(targetType, targetId).stream()
                .map(AuditLogResponse::from)
                .toList();
    }
}
