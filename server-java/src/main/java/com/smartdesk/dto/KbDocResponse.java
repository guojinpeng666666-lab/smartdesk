package com.smartdesk.dto;

import com.smartdesk.model.KbDoc;
import com.smartdesk.model.KbDocStatus;
import java.time.LocalDateTime;

/**
 * 知识库文档元数据响应体。
 */
public record KbDocResponse(
        Long id,
        String title,
        String category,
        String filePath,
        Integer version,
        KbDocStatus status,
        Long updatedBy,
        String updatedByUsername,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static KbDocResponse from(KbDoc doc) {
        return new KbDocResponse(
                doc.getId(),
                doc.getTitle(),
                doc.getCategory(),
                doc.getFilePath(),
                doc.getVersion(),
                doc.getStatus(),
                doc.getUpdatedBy(),
                doc.getUpdatedByUsername(),
                doc.getCreatedAt(),
                doc.getUpdatedAt()
        );
    }
}
