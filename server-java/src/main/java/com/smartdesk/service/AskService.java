package com.smartdesk.service;

import com.smartdesk.dto.AskRequest;
import com.smartdesk.dto.AskResponse;
import com.smartdesk.dto.CitationDto;
import com.smartdesk.mapper.AiCallLogMapper;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.model.AiCallType;
import com.smartdesk.model.Role;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.service.AiClientService.PythonQaPayload;
import com.smartdesk.service.AskCacheService.CachedAskValue;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * AI 编排服务：Redis 问答缓存、转发问答请求、超时/失败降级与 ai_call_log 全量留痕。
 */
@Service
public class AskService {

    public static final String DEGRADED_MESSAGE = "AI 暂不可用，请直接提交工单";

    private final AiClientService aiClientService;
    private final AiCallLogMapper aiCallLogMapper;
    private final AskCacheService askCacheService;

    public AskService(
            AiClientService aiClientService,
            AiCallLogMapper aiCallLogMapper,
            AskCacheService askCacheService
    ) {
        this.aiClientService = aiClientService;
        this.aiCallLogMapper = aiCallLogMapper;
        this.askCacheService = askCacheService;
    }

    public AskResponse ask(AskRequest request, AuthenticatedUser principal) {
        String question = request.question().trim();
        long startNs = System.nanoTime();

        Optional<CachedAskValue> cachedOpt = askCacheService.getCached(question);
        if (cachedOpt.isPresent()) {
            long cacheLatencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            CachedAskValue cached = cachedOpt.get();
            List<CitationDto> citations = cached.citations() != null ? cached.citations() : List.of();

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.QA);
            log.setQuestion(question);
            log.setAnswerSummary(truncate("[CACHE] " + cached.answer(), 450));
            log.setModel(cached.model());
            log.setLatencyMs(cacheLatencyMs);
            log.setRefused(false);
            log.setSuccess(true);
            log.setErrorMessage(null);
            aiCallLogMapper.insert(log);

            return new AskResponse(
                    cached.answer(),
                    citations,
                    false,
                    null,
                    false,
                    cached.model(),
                    cached.maxSimilarity(),
                    cacheLatencyMs,
                    true
            );
        }

        try {
            PythonQaPayload payload = aiClientService.ask(question);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            List<CitationDto> citations = payload.citations() != null ? payload.citations() : List.of();

            // 仅缓存非拒答的成功结果
            if (!payload.refused()) {
                askCacheService.putCached(
                        question,
                        new CachedAskValue(payload.answer(), citations, payload.model(), payload.maxSimilarity())
                );
            }

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.QA);
            log.setQuestion(question);
            log.setAnswerSummary(truncate(payload.answer(), 450));
            log.setModel(payload.model());
            log.setLatencyMs(latencyMs);
            log.setRefused(payload.refused());
            log.setSuccess(true);
            log.setErrorMessage(null);
            aiCallLogMapper.insert(log);

            return new AskResponse(
                    payload.answer(),
                    citations,
                    payload.refused(),
                    payload.reason(),
                    false,
                    payload.model(),
                    payload.maxSimilarity(),
                    latencyMs,
                    false
            );
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String reason = ex instanceof HttpTimeoutException ? "timeout" : "service_unavailable";
            String errorText = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 450);

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.QA);
            log.setQuestion(question);
            log.setAnswerSummary(DEGRADED_MESSAGE);
            log.setModel("amd-tokenlab/DeepSeek-V4-Flash");
            log.setLatencyMs(latencyMs);
            log.setRefused(false);
            log.setSuccess(false);
            log.setErrorMessage(errorText);
            aiCallLogMapper.insert(log);

            return new AskResponse(
                    DEGRADED_MESSAGE,
                    List.of(),
                    false,
                    reason,
                    true,
                    null,
                    0.0,
                    latencyMs,
                    false
            );
        }
    }

    public List<AiCallLog> listRecentLogs(AuthenticatedUser principal, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        Long userFilter = principal.role() == Role.ADMIN ? null : principal.id();
        return aiCallLogMapper.findRecent(userFilter, safeLimit);
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return null;
        }
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen) + "...";
    }
}
