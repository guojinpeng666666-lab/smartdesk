package com.smartdesk.dto;

/**
 * 知识库回答引用项。
 */
public record CitationDto(
        int index,
        String file,
        String heading,
        double similarity
) {
}
