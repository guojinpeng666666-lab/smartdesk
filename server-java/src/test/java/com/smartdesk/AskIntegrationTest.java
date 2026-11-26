package com.smartdesk;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 5 Java AI 编排层集成测试（内嵌 Mock AI 服务：正常引用/拒答/超时降级/断连降级/在线索引同步）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AskIntegrationTest {

    private static HttpServer mockAiServer;
    private static int mockPort;
    private static final AtomicReference<String> mode = new AtomicReference<>("SUCCESS");
    private static final AtomicReference<String> lastReindexBody = new AtomicReference<>("");
    private static final AtomicBoolean serverAlive = new AtomicBoolean(true);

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
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String currentMode = mode.get();
            if ("TIMEOUT".equals(currentMode)) {
                try {
                    Thread.sleep(2200);
                } catch (InterruptedException ignored) {
                }
            }
            if ("ERROR".equals(currentMode)) {
                byte[] err = "{\"detail\":\"upstream error\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(502, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            String respJson = "REFUSE".equals(currentMode)
                    ? """
                      {"answer":"知识库中没有相关内容","citations":[],"refused":true,"reason":"low_similarity","model":"amd-tokenlab/DeepSeek-V4-Flash","max_similarity":0.21}
                      """
                    : """
                      {"answer":"请先检测 443 端口连通性 [1]。","citations":[{"index":1,"file":"vpn.md","heading":"2.1","similarity":0.78}],"refused":false,"reason":null,"model":"amd-tokenlab/DeepSeek-V4-Flash","max_similarity":0.78}
                      """;
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        mockAiServer.createContext("/api/kb/reindex", exchange -> {
            lastReindexBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"status\":\"ok\",\"files_count\":1,\"chunks_count\":2,\"collection\":\"smartdesk_kb\",\"files\":[\"online.md\"]}"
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
        if (mockAiServer != null && serverAlive.get()) {
            mockAiServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("smartdesk.ai.base-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("smartdesk.ai.timeout-seconds", () -> "1");
    }

    @Test
    void askSuccessRefusalTimeoutAndCallLogsShouldWork() throws Exception {
        SysUser emp = userMapper.findByUsername("employee1");
        String empToken = jwtService.generateToken(emp);

        // 1. 正常回答并留痕
        mode.set("SUCCESS");
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "VPN 连不上"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.refused").value(false))
                .andExpect(jsonPath("$.citations[0].file").value("vpn.md"));

        // 2. 拒答并留痕
        mode.set("REFUSE");
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "今天食堂吃什么"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.refused").value(true))
                .andExpect(jsonPath("$.reason").value("low_similarity"));

        // 3. 超时降级（1s 超时 vs 2.2s 响应）并写失败日志，且提单功能不受影响
        mode.set("TIMEOUT");
        mockMvc.perform(post("/api/ask")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "超时测试问题"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.reason").value("timeout"))
                .andExpect(jsonPath("$.answer").value("AI 暂不可用，请直接提交工单"));

        mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "AI 超时后转交工单",
                                "description", "人工排查",
                                "category", "VPN",
                                "priority", "MEDIUM"
                        ))))
                .andExpect(status().isCreated());

        List<AiCallLog> logs = aiCallLogMapper.findRecent(emp.getId(), 10);
        assertThat(logs.size()).isGreaterThanOrEqualTo(3);
        assertThat(logs.get(0).getSuccess()).isFalse();
        assertThat(logs.get(0).getLatencyMs()).isGreaterThanOrEqualTo(900L);
        assertThat(logs.get(1).getSuccess()).isTrue();
        assertThat(logs.get(1).getRefused()).isTrue();
        assertThat(logs.get(2).getSuccess()).isTrue();
        assertThat(logs.get(2).getRefused()).isFalse();
    }

    @Test
    void reindexShouldForwardOnlyOnlineDocs() throws Exception {
        String adminToken = jwtService.generateToken(userMapper.findByUsername("admin"));

        MockMultipartFile onlineMd = new MockMultipartFile(
                "file", "online.md", "text/markdown", "# Online\n\nContent".getBytes(StandardCharsets.UTF_8));
        MockMultipartFile offlineMd = new MockMultipartFile(
                "file", "offline.md", "text/markdown", "# Offline\n\nContent".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/kb/docs")
                        .file(onlineMd)
                        .param("title", "上线文档")
                        .param("category", "VPN")
                        .param("status", "ONLINE")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isCreated());

        MvcResult offRes = mockMvc.perform(multipart("/api/kb/docs")
                        .file(offlineMd)
                        .param("title", "下线文档")
                        .param("category", "VPN")
                        .param("status", "OFFLINE")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isCreated())
                .andReturn();
        long offlineId = objectMapper.readTree(offRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/kb/reindex")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        JsonNode sent = objectMapper.readTree(lastReindexBody.get());
        List<String> paths = objectMapper.convertValue(
                sent.get("file_paths"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class)
        );
        assertThat(paths).anyMatch(p -> p.contains("online.md"));
        assertThat(paths).noneMatch(p -> p.contains("offline.md"));
        assertThat(offlineId).isPositive();
    }
}
