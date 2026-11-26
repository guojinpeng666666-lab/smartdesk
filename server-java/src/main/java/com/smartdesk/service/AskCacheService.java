package com.smartdesk.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.dto.CitationDto;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * /api/ask 问答答案 Redis 缓存服务：
 * 缓存键 = smartdesk:ask:v{kbVersion}:{sha256(规范化问题)}；
 * 知识库重建索引后递增 Redis 计数器 smartdesk:kb:version 使旧缓存自然失效；
 * Redis 异常仅记 WARN 日志，不阻塞主流程。
 */
@Service
public class AskCacheService {

    private static final Logger log = LoggerFactory.getLogger(AskCacheService.class);

    public static final String KB_VERSION_KEY = "smartdesk:kb:version";
    private static final String ASK_KEY_PREFIX = "smartdesk:ask:v";
    private static final Duration CACHE_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public AskCacheService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CachedAskValue(
            String answer,
            List<CitationDto> citations,
            String model,
            double maxSimilarity
    ) {
    }

    /**
     * 规范化问题文本（去首尾空格、合并连续空白为单空格）。
     */
    public static String normalizeQuestion(String question) {
        if (question == null) {
            return "";
        }
        return question.trim().replaceAll("\\s+", " ");
    }

    /**
     * 计算规范化问题文本的 SHA-256 十六进制摘要。
     */
    public static String sha256Hex(String normalizedQuestion) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(normalizedQuestion.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", ex);
        }
    }

    public String buildCacheKey(String question) {
        String version = getCurrentKbVersion();
        String hash = sha256Hex(normalizeQuestion(question));
        return ASK_KEY_PREFIX + version + ":" + hash;
    }

    public String getCurrentKbVersion() {
        String val = redisTemplate.opsForValue().get(KB_VERSION_KEY);
        return (val == null || val.isBlank()) ? "0" : val.trim();
    }

    /**
     * 知识库重建索引成功后递增版本号，使旧版本缓存自然失效。
     */
    public void bumpKbVersion() {
        try {
            Long next = redisTemplate.opsForValue().increment(KB_VERSION_KEY);
            log.info("知识库缓存版本号已递增为 {}", next);
        } catch (Exception ex) {
            log.warn("递增 Redis 知识库版本号失败（忽略不影响索引重建）: {}", ex.getMessage());
        }
    }

    /**
     * 尝试读取缓存；Redis 异常或反序列化失败时仅记 WARN 并返回 empty，自动回退直调 Python。
     */
    public Optional<CachedAskValue> getCached(String question) {
        try {
            String key = buildCacheKey(question);
            String json = redisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            CachedAskValue value = objectMapper.readValue(json, CachedAskValue.class);
            if (value == null || value.answer() == null) {
                return Optional.empty();
            }
            return Optional.of(value);
        } catch (Exception ex) {
            log.warn("读取 Redis 问答缓存失败，回退直调 Python: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入成功问答缓存；Redis 异常只记 WARN 不影响响应。
     */
    public void putCached(String question, CachedAskValue value) {
        try {
            String key = buildCacheKey(question);
            String json = objectMapper.writeValueAsString(value);
            redisTemplate.opsForValue().set(key, json, CACHE_TTL);
        } catch (Exception ex) {
            log.warn("写入 Redis 问答缓存失败（忽略不影响问答返回）: {}", ex.getMessage());
        }
    }
}
