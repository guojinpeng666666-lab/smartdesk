package com.smartdesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.AiCallLogMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.model.SysUser;
import com.smartdesk.security.JwtService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 11 Redis 问答缓存离线集成测试：缓存命中不调 Python、reindex 版本失效、拒答不入缓存、Redis 异常回退直调。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AskCacheIntegrationTest {

    private static HttpServer mockAiServer;
    private static int mockPort;
    private static final AtomicInteger qaCallCount = new AtomicInteger(0);
    private static final AtomicReference<String> mode = new AtomicReference<>("SUCCESS");

    private final Map<String, String> fakeRedisStore = new ConcurrentHashMap<>();
    private final AtomicBoolean redisDown = new AtomicBoolean(false);

    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private AiCallLogMapper aiCallLogMapper;

    @Autowired
    private JwtService jwtService;

    @BeforeAll
    static void startMockAi() throws IOException {
        mockAiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPort = mockAiServer.getAddress().getPort();
        mockAiServer.createContext("/api/qa", exchange -> {
            exchange.getRequestBody().readAllBytes();
            qaCallCount.incrementAndGet();
            String respJson = "REFUSE".equals(mode.get())
                    ? """
                      {"answer":"知识库中没有相关内容","citations":[],"refused":true,"reason":"low_similarity","model":"amd-tokenlab/DeepSeek-V4-Flash","max_similarity":0.18}
                      """
                    : """
                      {"answer":"请使用短域账号登录 VPN 并确认令牌有效期 [1]。","citations":[{"index":1,"file":"vpn.md","heading":"2.2","similarity":0.82}],"refused":false,"reason":null,"model":"amd-tokenlab/DeepSeek-V4-Flash","max_similarity":0.82}
                      """;
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        mockAiServer.createContext("/api/kb/reindex", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] out = "{\"status\":\"ok\",\"files_count\":1,\"chunks_count\":2,\"collection\":\"smartdesk_kb\",\"files\":[\"vpn.md\"]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        mockAiServer.start();
    }

    @AfterAll
    static void stopMockAi() {
        if (mockAiServer != null) {
            mockAiServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("smartdesk.ai.base-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("smartdesk.ai.timeout-seconds", () -> "2");
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setupFakeRedis() {
        fakeRedisStore.clear();
        redisDown.set(false);
        qaCallCount.set(0);
        mode.set("SUCCESS");

        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);

        when(valueOps.get(anyString())).thenAnswer(inv -> {
            if (redisDown.get()) {
                throw new RedisConnectionFailureException("Simulated Redis down");
            }
            return fakeRedisStore.get(inv.getArgument(0, String.class));
        });

        doAnswer(inv -> {
            if (redisDown.get()) {
                throw new RedisConnectionFailureException("Simulated Redis down");
            }
            fakeRedisStore.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

        when(valueOps.increment(anyString())).thenAnswer(inv -> {
            if (redisDown.get()) {
                throw new RedisConnectionFailureException("Simulated Redis down");
            }
            String key = inv.getArgument(0, String.class);
            long next = Long.parseLong(fakeRedisStore.getOrDefault(key, "0")) + 1L;
            fakeRedisStore.put(key, String.valueOf(next));
            return next;
        });
    }

    @Test
    void cacheHitVersionBumpNoRefusalCacheAndFallbackShouldWork() throws Exception {
        SysUser emp = userMapper.findByUsername("employee1");
        SysUser admin = userMapper.findByUsername("admin");
        String empToken = jwtService.generateToken(emp);
        String adminToken = jwtService.generateToken(admin);

        // 1. 首次提问：未命中缓存 -> 调 Python 1 次，cached=false
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "  SSL VPN   报错 401  "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(false))
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.citations.length()").value(1));
        assertThat(qaCallCount.get()).isEqualTo(1);

        // 2. 相同语义空白差异再问：命中缓存 -> 不调 Python（计数仍为 1），cached=true，日志带 [CACHE]
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "SSL VPN 报错 401"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.citations.length()").value(1));
        assertThat(qaCallCount.get()).isEqualTo(1);

        List<AiCallLog> logs = aiCallLogMapper.findRecent(emp.getId(), 5);
        assertThat(logs.get(0).getAnswerSummary()).startsWith("[CACHE] ");

        // 3. /api/kb/reindex 递增知识库版本号 -> 再次提问失效并直调 Python（计数=2）
        mockMvc.perform(post("/api/kb/reindex")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "SSL VPN 报错 401"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(false));
        assertThat(qaCallCount.get()).isEqualTo(2);

        // 4. 拒答结果不入缓存：连续问两次都必须直调 Python（计数 3 -> 4）
        mode.set("REFUSE");
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/ask")
                            .header("Authorization", "Bearer " + empToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("question", "今天食堂吃什么"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.refused").value(true))
                    .andExpect(jsonPath("$.cached").value(false));
        }
        assertThat(qaCallCount.get()).isEqualTo(4);

        // 5. Redis 异常时自动回退直调 Python，不报错（计数=5）
        mode.set("SUCCESS");
        redisDown.set(true);
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "SSL VPN 报错 401"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.cached").value(false));
        assertThat(qaCallCount.get()).isEqualTo(5);
    }
}
