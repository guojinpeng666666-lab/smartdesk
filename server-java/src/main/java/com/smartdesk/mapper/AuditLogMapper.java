package com.smartdesk.mapper;

import com.smartdesk.model.AuditLog;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * audit_log 表 MyBatis Mapper。
 */
@Mapper
public interface AuditLogMapper {

    int insert(AuditLog log);

    List<AuditLog> findByTarget(
            @Param("targetType") String targetType,
            @Param("targetId") Long targetId
    );
}
