package com.smartdesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.AiCallLogMapper;
import com.smartdesk.mapper.TicketMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.model.AiCallType;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.security.JwtService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 9 Java 回复草稿生成权限、不改状态、ai_call_log(call_type=DRAFT) 留痕与异常降级集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketDraftIntegrationTest {

    private static HttpServer mockServer;
    private static int mockPort;
    private static final AtomicReference<String> mode = new AtomicReference<>("GROUNDED");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private TicketMapper ticketMapper;

    @Autowired
    private AiCallLogMapper aiCallLogMapper;

    @Autowired
    private JwtService jwtService;

    @BeforeAll
    static void startMockDraftServer() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPort = mockServer.getAddress().getPort();
        mockServer.createContext("/api/draft", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String current = mode.get();
            if ("ERROR".equals(current)) {
                byte[] err = "{\"detail\":\"draft upstream error\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(502, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            if ("TIMEOUT".equals(current)) {
                try {
                    Thread.sleep(2200);
                } catch (InterruptedException ignored) {
                }
            }
            byte[] payload;
            if ("REFUSED".equals(current)) {
                payload = """
                        {"draft":"您好，非常抱歉，知识库暂无匹配资料。请补充：1. 发生时间；2. 完整截图。","citations":[],"refused_grounding":true,"model":"amd-tokenlab/DeepSeek-V4-Flash"}
                        """.getBytes(StandardCharsets.UTF_8);
            } else {
                payload = """
                        {"draft":"您好，请按以下步骤排查：\\n1. 确认短域账号与令牌同步 [1]。","citations":[{"index":1,"file":"vpn.md","heading":"401 排查","similarity":0.83}],"refused_grounding":false,"model":"amd-tokenlab/DeepSeek-V4-Flash"}
                        """.getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        mockServer.start();
    }

    @AfterAll
    static void stopMockDraftServer() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("smartdesk.ai.base-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("smartdesk.ai.timeout-seconds", () -> "1");
    }

    @Test
    void draftPermissionsGroundingDegradeAndAuditLogShouldWork() throws Exception {
        SysUser emp = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");
        String empToken = jwtService.generateToken(emp);
        String l1Token = jwtService.generateToken(l1);

        MvcResult createRes = mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "SSL VPN 认证 401",
                                "description", "无法建立隧道",
                                "category", "VPN",
                                "priority", "HIGH"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long ticketId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 1. 员工无权生成回复草稿 -> 403
        mockMvc.perform(post("/api/tickets/" + ticketId + "/draft")
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isForbidden());

        // 2. 有依据草稿生成成功，返回引用，不修改工单状态
        mode.set("GROUNDED");
        mockMvc.perform(post("/api/tickets/" + ticketId + "/draft")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.refusedGrounding").value(false))
                .andExpect(jsonPath("$.draft").value(org.hamcrest.Matchers.containsString("[1]")))
                .andExpect(jsonPath("$.citations.length()").value(1));

        assertThat(ticketMapper.findById(ticketId).getStatus()).isEqualTo(TicketStatus.NEW);

        // 3. 无依据场景：refusedGrounding=true 且记录日志
        mode.set("REFUSED");
        mockMvc.perform(post("/api/tickets/" + ticketId + "/draft")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.refusedGrounding").value(true))
                .andExpect(jsonPath("$.citations.length()").value(0));

        // 4. Python 502 异常：降级 degraded=true 并写 ai_call_log(call_type=DRAFT, success=false)
        mode.set("ERROR");
        mockMvc.perform(post("/api/tickets/" + ticketId + "/draft")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.reason").value("service_unavailable"));

        // 5. 不存在工单返回 404
        mockMvc.perform(post("/api/tickets/999999/draft")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isNotFound());

        List<AiCallLog> logs = aiCallLogMapper.findRecent(l1.getId(), 5);
        assertThat(logs.size()).isGreaterThanOrEqualTo(3);
        assertThat(logs.get(0).getCallType()).isEqualTo(AiCallType.DRAFT);
        assertThat(logs.get(0).getSuccess()).isFalse();
        assertThat(logs.get(1).getCallType()).isEqualTo(AiCallType.DRAFT);
        assertThat(logs.get(1).getSuccess()).isTrue();
        assertThat(logs.get(1).getRefused()).isTrue();
        assertThat(logs.get(2).getCallType()).isEqualTo(AiCallType.DRAFT);
        assertThat(logs.get(2).getSuccess()).isTrue();
        assertThat(logs.get(2).getRefused()).isFalse();
    }
}
