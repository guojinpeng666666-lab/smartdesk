package com.smartdesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.TicketMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.model.UserStatus;
import com.smartdesk.security.JwtService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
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
 * 模块 8 建单异步索引、相似工单权限校验与 RESOLVED/CLOSED 同相似度优先排序集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketSimilarIntegrationTest {

    private static HttpServer mockServer;
    private static int mockPort;
    private static final AtomicReference<CountDownLatch> indexLatch = new AtomicReference<>(new CountDownLatch(1));
    private static final AtomicReference<Integer> indexStatusCode = new AtomicReference<>(200);
    private static final AtomicReference<Integer> similarStatusCode = new AtomicReference<>(200);
    private static final AtomicReference<String> similarResponseJson = new AtomicReference<>("{\"items\":[]}");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private TicketMapper ticketMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @BeforeAll
    static void startMockSimilarServer() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPort = mockServer.getAddress().getPort();
        mockServer.createContext("/api/tickets/index", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int code = indexStatusCode.get();
            byte[] payload = (code == 200
                    ? "{\"status\":\"ok\",\"ticket_id\":1,\"collection\":\"smartdesk_tickets\",\"count\":1}"
                    : "{\"detail\":\"index error\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
            indexLatch.get().countDown();
        });
        mockServer.createContext("/api/tickets/similar", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int code = similarStatusCode.get();
            byte[] out = (code == 200 ? similarResponseJson.get() : "{\"detail\":\"similar error\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        mockServer.start();
    }

    @AfterAll
    static void stopMockSimilarServer() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("smartdesk.ai.base-url", () -> "http://127.0.0.1:" + mockPort);
    }

    @Test
    void asyncIndexPermissionAndResolvedPrioritySortShouldWork() throws Exception {
        SysUser emp1 = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");

        SysUser emp2 = new SysUser();
        emp2.setUsername("emp_sim_" + UUID.randomUUID().toString().substring(0, 6));
        emp2.setPasswordHash(passwordEncoder.encode(UUID.randomUUID().toString()));
        emp2.setRole(Role.EMPLOYEE);
        emp2.setDepartment("测试部");
        emp2.setStatus(UserStatus.ACTIVE);
        userMapper.insert(emp2);

        String emp1Token = jwtService.generateToken(emp1);
        String emp2Token = jwtService.generateToken(emp2);
        String l1Token = jwtService.generateToken(l1);

        // 1. 建单触发异步索引
        indexLatch.set(new CountDownLatch(1));
        long tQueryId = createTicket(emp1Token, "查询工单 VPN 401");
        assertThat(indexLatch.get().await(5, TimeUnit.SECONDS)).isTrue();

        long tNewId = createTicket(emp1Token, "历史工单 A（NEW）");
        long tResolvedId = createTicket(emp1Token, "历史工单 B（RESOLVED）");
        ticketMapper.updateStatus(tResolvedId, TicketStatus.RESOLVED);

        // 2. 员工无权查询他人相似工单 -> 403；L1 可查询任何工单 -> 200
        mockMvc.perform(get("/api/tickets/" + tQueryId + "/similar")
                        .header("Authorization", "Bearer " + emp2Token))
                .andExpect(status().isForbidden());

        // 3. 构造同相似度 0.85 返回（tNewId 排前、tResolvedId 排后），验证 Java 端重排把 RESOLVED 置前
        similarResponseJson.set(String.format(
                "{\"items\":[{\"ticket_id\":%d,\"similarity\":0.85},{\"ticket_id\":%d,\"similarity\":0.85}]}",
                tNewId, tResolvedId
        ));

        MvcResult res = mockMvc.perform(get("/api/tickets/" + tQueryId + "/similar")
                        .header("Authorization", "Bearer " + emp1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(tResolvedId))
                .andExpect(jsonPath("$.items[0].status").value("RESOLVED"))
                .andExpect(jsonPath("$.items[1].id").value(tNewId))
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).get("items");
        assertThat(items.get(0).get("title").asText()).contains("RESOLVED");

        mockMvc.perform(get("/api/tickets/" + tQueryId + "/similar")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk());

        // 4. 同相似度时 CLOSED 历史工单也排在 NEW 前面
        long tClosedId = createTicket(emp1Token, "历史工单 C（CLOSED）");
        ticketMapper.updateStatus(tClosedId, TicketStatus.CLOSED);
        similarResponseJson.set(String.format(
                "{\"items\":[{\"ticket_id\":%d,\"similarity\":0.82},{\"ticket_id\":%d,\"similarity\":0.82}]}",
                tNewId, tClosedId
        ));
        mockMvc.perform(get("/api/tickets/" + tQueryId + "/similar")
                        .header("Authorization", "Bearer " + emp1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(tClosedId))
                .andExpect(jsonPath("$.items[0].status").value("CLOSED"))
                .andExpect(jsonPath("$.items[1].id").value(tNewId));

        // 5. 异步索引失败（AI 500）只记日志，建单依然成功返回 201
        indexStatusCode.set(500);
        indexLatch.set(new CountDownLatch(1));
        long tFailIdxId = createTicket(emp1Token, "索引失败仍应建单成功");
        assertThat(indexLatch.get().await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(ticketMapper.findById(tFailIdxId)).isNotNull();
        indexStatusCode.set(200);

        // 6. Python 相似服务异常时降级返回 degraded=true；不存在工单返回 404
        similarStatusCode.set(500);
        mockMvc.perform(get("/api/tickets/" + tQueryId + "/similar")
                        .header("Authorization", "Bearer " + emp1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.items.length()").value(0));
        similarStatusCode.set(200);

        mockMvc.perform(get("/api/tickets/999999/similar")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isNotFound());
    }

    private long createTicket(String token, String title) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", title,
                                "description", "SSL VPN 报错 401 描述",
                                "category", "VPN",
                                "priority", "HIGH"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asLong();
    }
}
