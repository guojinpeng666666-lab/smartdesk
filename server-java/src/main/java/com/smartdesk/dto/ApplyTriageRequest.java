package com.smartdesk.dto;

/**
 * 人工确认采纳 AI 分诊建议请求体（全部字段可选，留空则按工单建议自动落库）。
 */
public record ApplyTriageRequest(
        Long assigneeId,
        String comment
) {
}
