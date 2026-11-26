package com.smartdesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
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
 * 模块 1 RBAC 与 JWT 登录集成测试（H2 MySQL 兼容模式）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthIntegrationTest {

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
    void seedUsersShouldExistWithExpectedRoles() {
        assertThat(userMapper.findByUsername("employee1").getRole()).isEqualTo(Role.EMPLOYEE);
        assertThat(userMapper.findByUsername("l1_support").getRole()).isEqualTo(Role.L1);
        assertThat(userMapper.findByUsername("l2_engineer").getRole()).isEqualTo(Role.L2);
        assertThat(userMapper.findByUsername("admin").getRole()).isEqualTo(Role.ADMIN);
    }

    @Test
    void unauthenticatedAccessShouldReturn401() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(get("/api/admin/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void loginAndRbacAuthorizationFlowShouldWork() throws Exception {
        // 1. 使用管理员种子账号签发 JWT，创建普通员工与管理员测试用户
        SysUser adminSeed = userMapper.findByUsername("admin");
        String adminToken = jwtService.generateToken(adminSeed);

        String empUsername = "emp_" + UUID.randomUUID().toString().substring(0, 8);
        String empSecret = UUID.randomUUID().toString();

        mockMvc.perform(post("/api/admin/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", empUsername,
                                "password", empSecret,
                                "role", "EMPLOYEE",
                                "department", "测试部"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value(empUsername))
                .andExpect(jsonPath("$.role").value("EMPLOYEE"));

        // 2. 新员工登录拿 JWT token
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", empUsername,
                                "password", empSecret
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.user.role").value("EMPLOYEE"))
                .andReturn();

        JsonNode body = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        String empToken = body.get("token").asText();

        // 3. 员工访问 /api/auth/me 成功
        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(empUsername))
                .andExpect(jsonPath("$.role").value("EMPLOYEE"));

        // 4. 员工 token 访问管理员接口返回 403
        mockMvc.perform(get("/api/admin/users")
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(post("/api/admin/users")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "blocked_user",
                                "password", UUID.randomUUID().toString(),
                                "role", "EMPLOYEE",
                                "department", "测试部"
                        ))))
                .andExpect(status().isForbidden());
    }

    @Test
    void l1AndL2CannotAccessAdminEndpointsAndDisabledUserCannotLogin() throws Exception {
        String l1Token = jwtService.generateToken(userMapper.findByUsername("l1_support"));
        String l2Token = jwtService.generateToken(userMapper.findByUsername("l2_engineer"));

        mockMvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + l1Token))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + l2Token))
                .andExpect(status().isForbidden());

        // 禁用账号登录应被拒绝
        String disabledName = "disabled_" + UUID.randomUUID().toString().substring(0, 8);
        String disabledSecret = UUID.randomUUID().toString();
        SysUser disabled = new SysUser();
        disabled.setUsername(disabledName);
        disabled.setPasswordHash(passwordEncoder.encode(disabledSecret));
        disabled.setRole(Role.EMPLOYEE);
        disabled.setDepartment("测试部");
        disabled.setStatus(UserStatus.DISABLED);
        userMapper.insert(disabled);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", disabledName,
                                "password", disabledSecret
                        ))))
                .andExpect(status().isForbidden());
    }
}
