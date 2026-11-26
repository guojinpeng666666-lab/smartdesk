package com.smartdesk.dto;

import java.util.List;

/**
 * 智能提问响应体（含降级标识、缓存命中标识与耗时）。
 */
public record AskResponse(
        String answer,
        List<CitationDto> citations,
        boolean refused,
        String reason,
        boolean degraded,
        String model,
        double maxSimilarity,
        long latencyMs,
        boolean cached
) {
}
