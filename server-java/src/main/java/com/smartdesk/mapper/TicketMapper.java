package com.smartdesk.mapper;

import com.smartdesk.model.Ticket;
import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * ticket 表 MyBatis Mapper。
 */
@Mapper
public interface TicketMapper {

    int insert(Ticket ticket);

    Ticket findById(@Param("id") Long id);

    List<Ticket> findList(
            @Param("creatorId") Long creatorId,
            @Param("status") TicketStatus status
    );

    int updateAssignee(
            @Param("id") Long id,
            @Param("assigneeId") Long assigneeId
    );

    int updateStatus(
            @Param("id") Long id,
            @Param("status") TicketStatus status
    );

    int recordFirstResponseIfAbsent(
            @Param("id") Long id,
            @Param("firstResponseAt") LocalDateTime firstResponseAt
    );

    int updateTriageSuggestion(
            @Param("id") Long id,
            @Param("suggestedCategory") String suggestedCategory,
            @Param("suggestedPriority") String suggestedPriority,
            @Param("suggestedAssigneeRole") String suggestedAssigneeRole,
            @Param("triageSummary") String triageSummary,
            @Param("triageReason") String triageReason
    );

    int applyTriage(
            @Param("id") Long id,
            @Param("category") String category,
            @Param("priority") TicketPriority priority,
            @Param("assigneeId") Long assigneeId
    );
}
