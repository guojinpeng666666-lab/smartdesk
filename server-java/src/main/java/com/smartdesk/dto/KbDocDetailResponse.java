package com.smartdesk.dto;

import com.smartdesk.model.KbDoc;

/**
 * 知识库文档详情响应体（包含 Markdown 原文）。
 */
public record KbDocDetailResponse(
        KbDocResponse doc,
        String content
) {
    public static KbDocDetailResponse of(KbDoc doc, String content) {
        return new KbDocDetailResponse(KbDocResponse.from(doc), content);
    }
}
