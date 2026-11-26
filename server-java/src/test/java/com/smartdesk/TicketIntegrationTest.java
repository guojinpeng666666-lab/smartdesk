package com.smartdesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.model.UserStatus;
import com.smartdesk.security.JwtService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 2 工单生命周期、状态机约束、角色列表过滤与审计日志集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Test
    void fullTicketLifecycleInvalidTransitionAndRoleFilterShouldWork() throws Exception {
        SysUser emp1 = userMapper.findByUsername("employee1");
        SysUser l1 = userMapper.findByUsername("l1_support");
        SysUser l2 = userMapper.findByUsername("l2_engineer");
        SysUser admin = userMapper.findByUsername("admin");

        // 再创建第二名员工，用于验证员工只能看自己的工单
        SysUser emp2 = new SysUser();
        emp2.setUsername("emp2_" + UUID.randomUUID().toString().substring(0, 6));
        emp2.setPasswordHash(passwordEncoder.encode(UUID.randomUUID().toString()));
        emp2.setRole(Role.EMPLOYEE);
        emp2.setDepartment("市场部");
        emp2.setStatus(UserStatus.ACTIVE);
        userMapper.insert(emp2);

        String emp1Token = jwtService.generateToken(emp1);
        String emp2Token = jwtService.generateToken(emp2);
        String l1Token = jwtService.generateToken(l1);
        String l2Token = jwtService.generateToken(l2);
        String adminToken = jwtService.generateToken(admin);

        // 1. employee1 与 emp2 各自创建一条工单
        long ticket1Id = createTicketAndGetId(emp1Token, "VPN 无法连接", "拨号报错 619", "NETWORK", "HIGH");
        long ticket2Id = createTicketAndGetId(emp2Token, "邮箱容量已满", "无法接收邮件", "ACCOUNT", "MEDIUM");

        // 2. 列表权限过滤对比：employee1 只看 1 条（自己的），L1 看全部（至少 2 条）
        MvcResult empListRes = mockMvc.perform(get("/api/tickets")
                        .header("Authorization", "Bearer " + emp1Token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode empList = objectMapper.readTree(empListRes.getResponse().getContentAsString());
        assertThat(empList.isArray()).isTrue();
        for (JsonNode item : empList) {
            assertThat(item.get("creatorId").asLong()).isEqualTo(emp1.getId());
        }
        assertThat(empList.findValuesAsText("id")).doesNotContain(String.valueOf(ticket2Id));

        MvcResult l1ListRes = mockMvc.perform(get("/api/tickets")
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode l1List = objectMapper.readTree(l1ListRes.getResponse().getContentAsString());
        assertThat(l1List.size()).isGreaterThanOrEqualTo(2);

        // 员工查看他人详情返回 403
        mockMvc.perform(get("/api/tickets/" + ticket2Id)
                        .header("Authorization", "Bearer " + emp1Token))
                .andExpect(status().isForbidden());

        // 3. 非法迁移：NEW -> RESOLVED 应被明确拒绝 (400)
        mockMvc.perform(post("/api/tickets/" + ticket1Id + "/transition")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetStatus", "RESOLVED",
                                "comment", "尝试跳过中间状态"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("非法状态迁移")));

        // 4. 指派工单（员工无权指派 -> 403；L1 指派给 L2 -> 200）
        mockMvc.perform(post("/api/tickets/" + ticket1Id + "/assign")
                        .header("Authorization", "Bearer " + emp1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("assigneeId", l2.getId()))))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/tickets/" + ticket1Id + "/assign")
                        .header("Authorization", "Bearer " + l1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "assigneeId", l2.getId(),
                                "comment", "转交二线排查 VPN 网关"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assigneeId").value(l2.getId()))
                .andExpect(jsonPath("$.assigneeUsername").value(l2.getUsername()));

        // 5. 走完合法生命周期：NEW -> TRIAGED -> PROCESSING -> WAITING_CONFIRM -> RESOLVED -> CLOSED
        transitionAndAssert(ticket1Id, l1Token, TicketStatus.TRIAGED, "分诊确认网络类");
        transitionAndAssert(ticket1Id, l2Token, TicketStatus.PROCESSING, "排查认证策略");
        transitionAndAssert(ticket1Id, l2Token, TicketStatus.WAITING_CONFIRM, "已重置策略请验证");
        transitionAndAssert(ticket1Id, emp1Token, TicketStatus.RESOLVED, "员工确认恢复");
        transitionAndAssert(ticket1Id, adminToken, TicketStatus.CLOSED, "管理员关单归档");

        // 6. 终态 CLOSED 再次迁移被拒
        mockMvc.perform(post("/api/tickets/" + ticket1Id + "/transition")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("targetStatus", "NEW"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("终态 CLOSED")));

        // 7. 审计日志验证：1 次指派 + 5 次迁移 = 6 条日志
        mockMvc.perform(get("/api/tickets/" + ticket1Id)
                        .header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticket.status").value("CLOSED"))
                .andExpect(jsonPath("$.auditLogs.length()").value(6))
                .andExpect(jsonPath("$.auditLogs[0].action").value("ASSIGN"))
                .andExpect(jsonPath("$.auditLogs[1].fromStatus").value("NEW"))
                .andExpect(jsonPath("$.auditLogs[1].toStatus").value("TRIAGED"))
                .andExpect(jsonPath("$.auditLogs[5].fromStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.auditLogs[5].toStatus").value("CLOSED"));
    }

    private long createTicketAndGetId(
            String token,
            String title,
            String description,
            String category,
            String priority
    ) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", title,
                                "description", description,
                                "category", category,
                                "priority", priority
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("NEW"))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private void transitionAndAssert(
            long ticketId,
            String token,
            TicketStatus target,
            String comment
    ) throws Exception {
        mockMvc.perform(post("/api/tickets/" + ticketId + "/transition")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetStatus", target.name(),
                                "comment", comment
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(target.name()));
    }
}
