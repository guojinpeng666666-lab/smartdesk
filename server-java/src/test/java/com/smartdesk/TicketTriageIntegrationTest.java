package com.smartdesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.AiCallLogMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.model.AiCallType;
import com.smartdesk.model.SysUser;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 7 Java 分诊编排、人工确认采纳、降级与 call_type=TRIAGE 留痕集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketTriageIntegrationTest {

    private static HttpServer mockServer;
    private static int mockPort;
    private static final AtomicReference<String> mode = new AtomicReference<>("SUCCESS");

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
    static void startMockTriageServer() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPort = mockServer.getAddress().getPort();
        mockServer.createContext("/api/triage", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String current = mode.get();
            if ("TIMEOUT".equals(current)) {
                try {
                    Thread.sleep(2200);
                } catch (InterruptedException ignored) {
                }
            }
            if ("ERROR".equals(current)) {
                byte[] err = "{\"detail\":\"upstream error\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(502, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            byte[] ok = """
                    {"category":"VPN","priority":"URGENT","assignee_role":"L2","summary":"VPN 拨号阻断远程访问","reason":"涉及 VPN 协议及虚拟网卡底层"}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        mockServer.start();
    }

    @AfterAll
    static void stopMockTriageServer() {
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
    void triageApplyDegradeAndPermissionsShouldWork() throws Exception {
        SysUser emp = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");
        String empToken = jwtService.generateToken(emp);
        String l1Token = jwtService.generateToken(l1);

        // 1. 创建初始工单（category=OTHER, priority=LOW）
        MvcResult createRes = mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "VPN 连不上内网",
                                "description", "报错 403 且虚拟网卡异常",
                                "category", "OTHER",
                                "priority", "LOW"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long ticketId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 2. 员工无权触发分诊或采纳 -> 403
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage")
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage/apply")
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isForbidden());

        // 3. 未分诊前直接 apply -> 400
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage/apply")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isBadRequest());

        // 4. L1 触发 AI 分诊：写入建议字段，实际 category/priority/assignee 不自动修改
        mode.set("SUCCESS");
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.ticket.category").value("OTHER"))
                .andExpect(jsonPath("$.ticket.priority").value("LOW"))
                .andExpect(jsonPath("$.ticket.assigneeId").doesNotExist())
                .andExpect(jsonPath("$.ticket.suggestedCategory").value("VPN"))
                .andExpect(jsonPath("$.ticket.suggestedPriority").value("URGENT"))
                .andExpect(jsonPath("$.ticket.suggestedAssigneeRole").value("L2"));

        // 5. L1 采纳建议：落库到实际字段，并写 TRIAGE_APPLY 审计日志
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage/apply")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("VPN"))
                .andExpect(jsonPath("$.priority").value("URGENT"))
                .andExpect(jsonPath("$.assigneeUsername").value("l2_engineer"));

        mockMvc.perform(get("/api/tickets/" + ticketId + "/logs")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("TRIAGE_APPLY"))
                .andExpect(jsonPath("$[0].detail").value(org.hamcrest.Matchers.containsString("VPN")));

        // 6. 超时降级路径：返回 degraded=true，并记录 call_type=TRIAGE, success=false
        mode.set("TIMEOUT");
        mockMvc.perform(post("/api/tickets/" + ticketId + "/triage")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.reason").value("timeout"));

        List<AiCallLog> logs = aiCallLogMapper.findRecent(l1.getId(), 5);
        assertThat(logs.size()).isGreaterThanOrEqualTo(2);
        assertThat(logs.get(0).getCallType()).isEqualTo(AiCallType.TRIAGE);
        assertThat(logs.get(0).getSuccess()).isFalse();
        assertThat(logs.get(1).getCallType()).isEqualTo(AiCallType.TRIAGE);
        assertThat(logs.get(1).getSuccess()).isTrue();
    }
}
