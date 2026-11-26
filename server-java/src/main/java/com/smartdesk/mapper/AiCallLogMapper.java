package com.smartdesk.mapper;

import com.smartdesk.model.AiCallLog;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * ai_call_log 表 MyBatis Mapper。
 */
@Mapper
public interface AiCallLogMapper {

    int insert(AiCallLog log);

    List<AiCallLog> findRecent(@Param("userId") Long userId, @Param("limit") int limit);
}
