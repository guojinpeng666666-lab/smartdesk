package com.smartdesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.SlaStatus;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.Ticket;
import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.security.JwtService;
import com.smartdesk.service.SlaService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 10 SLA 期限计算、首响记录时机、三种状态读时判定与 ?sla=breached 过滤集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketSlaIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private SlaService slaService;

    @Autowired
    private DataSource dataSource;

    @Test
    void dueDatesByPriorityAndFirstResponseTimingShouldWork() throws Exception {
        SysUser emp = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");
        SysUser l2 = userMapper.findByUsername("l2_engineer");
        String empToken = jwtService.generateToken(emp);
        String l1Token = jwtService.generateToken(l1);

        // 1. 验证四种优先级的首响/解决期限配置计算
        Map<String, long[]> expectedMinutes = Map.of(
                "URGENT", new long[]{30L, 240L},
                "HIGH", new long[]{60L, 480L},
                "MEDIUM", new long[]{240L, 1440L},
                "LOW", new long[]{480L, 2880L}
        );

        for (var entry : expectedMinutes.entrySet()) {
            JsonNode created = createTicket(empToken, "SLA 期限测试-" + entry.getKey(), entry.getKey());
            LocalDateTime createdAt = LocalDateTime.parse(created.get("createdAt").asText());
            LocalDateTime responseDueAt = LocalDateTime.parse(created.get("responseDueAt").asText());
            LocalDateTime resolveDueAt = LocalDateTime.parse(created.get("resolveDueAt").asText());
            assertThat(Duration.between(createdAt, responseDueAt).toMinutes()).isEqualTo(entry.getValue()[0]);
            assertThat(Duration.between(createdAt, resolveDueAt).toMinutes()).isEqualTo(entry.getValue()[1]);
            assertThat(created.get("slaStatus").asText()).isEqualTo("NORMAL");
            assertThat(created.get("slaRemainingMinutes").asLong()).isBetween(entry.getValue()[0] - 1, entry.getValue()[0]);
        }

        // 2. 首响记录时机 A：先指派，再离开 NEW -> 保留指派时记录的首次响应时间
        long assignFirstId = createTicket(empToken, "先指派记录首响", "HIGH").get("id").asLong();
        MvcResult assignRes = mockMvc.perform(post("/api/tickets/" + assignFirstId + "/assign")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("assigneeId", l2.getId()))))
                .andExpect(status().isOk())
                .andReturn();
        String firstRespFromAssign = objectMapper.readTree(assignRes.getResponse().getContentAsString())
                .get("firstResponseAt").asText();
        assertThat(firstRespFromAssign).isNotBlank();

        MvcResult transAfterAssignRes = mockMvc.perform(post("/api/tickets/" + assignFirstId + "/transition")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("targetStatus", "TRIAGED"))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(transAfterAssignRes.getResponse().getContentAsString())
                .get("firstResponseAt").asText()).isEqualTo(firstRespFromAssign);

        // 3. 首响记录时机 B：先离开 NEW，再指派 -> 保留离开 NEW 时记录的首次响应时间
        long transFirstId = createTicket(empToken, "先分诊离开 NEW 记录首响", "MEDIUM").get("id").asLong();
        MvcResult transRes = mockMvc.perform(post("/api/tickets/" + transFirstId + "/transition")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("targetStatus", "TRIAGED"))))
                .andExpect(status().isOk())
                .andReturn();
        String firstRespFromTrans = objectMapper.readTree(transRes.getResponse().getContentAsString())
                .get("firstResponseAt").asText();
        assertThat(firstRespFromTrans).isNotBlank();

        MvcResult assignAfterTransRes = mockMvc.perform(post("/api/tickets/" + transFirstId + "/assign")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("assigneeId", l2.getId()))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(assignAfterTransRes.getResponse().getContentAsString())
                .get("firstResponseAt").asText()).isEqualTo(firstRespFromTrans);
    }

    @Test
    void readTimeEvaluationAndBreachedFilterShouldWork() throws Exception {
        // 1. 纯逻辑覆盖 NORMAL / RESPONSE_BREACHED / RESOLVE_BREACHED / 已 RESOLVED 不超期
        LocalDateTime t0 = LocalDateTime.of(2026, 11, 26, 10, 0, 0);
        Ticket sample = new Ticket();
        sample.setPriority(TicketPriority.URGENT);
        sample.setStatus(TicketStatus.NEW);
        slaService.populateDueDatesForCreate(sample, t0);

        var normalEval = slaService.evaluate(sample, t0.plusMinutes(10));
        assertThat(normalEval.slaStatus()).isEqualTo(SlaStatus.NORMAL);
        assertThat(normalEval.slaRemainingMinutes()).isEqualTo(20L);

        var respBreachEval = slaService.evaluate(sample, t0.plusMinutes(45));
        assertThat(respBreachEval.slaStatus()).isEqualTo(SlaStatus.RESPONSE_BREACHED);
        assertThat(respBreachEval.slaRemainingMinutes()).isEqualTo(-15L);

        sample.setFirstResponseAt(t0.plusMinutes(20));
        sample.setStatus(TicketStatus.TRIAGED);
        var resolveBreachEval = slaService.evaluate(sample, t0.plusHours(5));
        assertThat(resolveBreachEval.slaStatus()).isEqualTo(SlaStatus.RESOLVE_BREACHED);
        assertThat(resolveBreachEval.slaRemainingMinutes()).isEqualTo(-60L);

        sample.setStatus(TicketStatus.RESOLVED);
        var resolvedEval = slaService.evaluate(sample, t0.plusHours(10));
        assertThat(resolvedEval.slaStatus()).isEqualTo(SlaStatus.NORMAL);
        assertThat(resolvedEval.slaRemainingMinutes()).isEqualTo(0L);

        // 2. HTTP 列表 ?sla=breached 过滤验证
        SysUser emp = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");
        String empToken = jwtService.generateToken(emp);
        String l1Token = jwtService.generateToken(l1);

        long normalId = createTicket(empToken, "正常未超期工单", "LOW").get("id").asLong();
        long respBreachId = createTicket(empToken, "超首响未超解决工单", "MEDIUM").get("id").asLong();
        long resolveBreachId = createTicket(empToken, "超解决工单", "HIGH").get("id").asLong();
        long resolvedOverdueId = createTicket(empToken, "已解决超期工单", "HIGH").get("id").asLong();

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        LocalDateTime now = LocalDateTime.now().withNano(0);
        // 回拨 respBreachId 创建时间 5 小时，对应 MEDIUM(首响4h/解决24h) -> RESPONSE_BREACHED
        jdbc.update(
                "UPDATE ticket SET created_at = ?, response_due_at = ?, resolve_due_at = ? WHERE id = ?",
                now.minusHours(5), now.minusHours(1), now.plusHours(19), respBreachId
        );
        // 回拨 resolveBreachId 与 resolvedOverdueId 创建时间 2 天，对应 HIGH(首响1h/解决8h) -> RESOLVE_BREACHED
        jdbc.update(
                "UPDATE ticket SET created_at = ?, response_due_at = ?, resolve_due_at = ?, status = ? WHERE id = ?",
                now.minusDays(2), now.minusDays(2).plusHours(1), now.minusDays(2).plusHours(8), "TRIAGED", resolveBreachId
        );
        jdbc.update(
                "UPDATE ticket SET created_at = ?, response_due_at = ?, resolve_due_at = ?, first_response_at = ?, status = ? WHERE id = ?",
                now.minusDays(2), now.minusDays(2).plusHours(1), now.minusDays(2).plusHours(8), now.minusDays(2).plusMinutes(10), "RESOLVED", resolvedOverdueId
        );

        MvcResult breachedRes = mockMvc.perform(get("/api/tickets?sla=breached")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode breachedList = objectMapper.readTree(breachedRes.getResponse().getContentAsString());

        assertThat(breachedList.findValuesAsText("id")).contains(String.valueOf(respBreachId), String.valueOf(resolveBreachId));
        assertThat(breachedList.findValuesAsText("id")).doesNotContain(String.valueOf(normalId), String.valueOf(resolvedOverdueId));

        for (JsonNode item : breachedList) {
            long id = item.get("id").asLong();
            if (id == respBreachId) {
                assertThat(item.get("slaStatus").asText()).isEqualTo("RESPONSE_BREACHED");
                assertThat(item.get("slaRemainingMinutes").asLong()).isLessThan(0);
            }
            if (id == resolveBreachId) {
                assertThat(item.get("slaStatus").asText()).isEqualTo("RESOLVE_BREACHED");
                assertThat(item.get("slaRemainingMinutes").asLong()).isLessThan(0);
            }
        }

        // 详情接口同步确认已 RESOLVED 的超期工单不再报 RESOLVE_BREACHED
        mockMvc.perform(get("/api/tickets/" + resolvedOverdueId)
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticket.status").value("RESOLVED"))
                .andExpect(jsonPath("$.ticket.slaStatus").value("NORMAL"));
    }

    private JsonNode createTicket(String token, String title, String priority) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", title,
                                "description", "SLA 自动化测试描述",
                                "category", "NETWORK",
                                "priority", priority
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString());
    }
}
