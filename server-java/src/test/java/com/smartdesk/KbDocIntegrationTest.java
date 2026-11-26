package com.smartdesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.SysUser;
import com.smartdesk.security.JwtService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模块 3 知识库上传校验、权限控制、上下线与审计日志集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class KbDocIntegrationTest {

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private ObjectMapper objectMapper;

        @Autowired
        private UserMapper userMapper;

        @Autowired
        private JwtService jwtService;

        @AfterEach
        void cleanupTestKbDir() throws Exception {
                Path testKb = Path.of("target/test-kb");
                if (Files.exists(testKb)) {
                        try (var stream = Files.walk(testKb)) {
                                stream.sorted(Comparator.reverseOrder())
                                                .forEach(p -> {
                                                        try {
                                                                Files.deleteIfExists(p);
                                                        } catch (Exception ignored) {
                                                        }
                                                });
                        }
                }
        }

        @Test
        void kbUploadPermissionsOnlineOfflineAndAuditLogsShouldWork() throws Exception {
                SysUser emp = userMapper.findByUsername("employee1");
                SysUser admin = userMapper.findByUsername("admin");
                String empToken = jwtService.generateToken(emp);
                String adminToken = jwtService.generateToken(admin);

                MockMultipartFile mdFile = new MockMultipartFile(
                                "file",
                                "vpn-sop.md",
                                "text/markdown",
                                "# VPN 排障指南\n\n检查本地网络与客户端证书。".getBytes(StandardCharsets.UTF_8));

                // 1. 员工无权上传 -> 403
                mockMvc.perform(multipart("/api/kb/docs")
                                .file(mdFile)
                                .param("title", "VPN 排障指南")
                                .param("category", "VPN")
                                .header("Authorization", "Bearer " + empToken))
                                .andExpect(status().isForbidden());

                // 2. 管理员上传非 .md 文件 -> 400
                MockMultipartFile txtFile = new MockMultipartFile(
                                "file",
                                "notes.txt",
                                "text/plain",
                                "plain text".getBytes(StandardCharsets.UTF_8));
                mockMvc.perform(multipart("/api/kb/docs")
                                .file(txtFile)
                                .param("title", "非法格式")
                                .param("category", "OTHER")
                                .header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isBadRequest())
                                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(".md")));

                // 3. 管理员上传超过 1MB 文件 -> 400
                byte[] oversize = new byte[1024 * 1024 + 10];
                java.util.Arrays.fill(oversize, (byte) 'a');
                MockMultipartFile bigMd = new MockMultipartFile("file", "big.md", "text/markdown", oversize);
                mockMvc.perform(multipart("/api/kb/docs")
                                .file(bigMd)
                                .param("title", "超大文档")
                                .param("category", "OTHER")
                                .header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isBadRequest());

                // 4. 管理员上传正常 .md 文档 -> 201
                MvcResult created = mockMvc.perform(multipart("/api/kb/docs")
                                .file(mdFile)
                                .param("title", "VPN 排障指南")
                                .param("category", "VPN")
                                .header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isCreated())
                                .andExpect(jsonPath("$.status").value("ONLINE"))
                                .andExpect(jsonPath("$.filePath").value(org.hamcrest.Matchers.startsWith("docs/kb/")))
                                .andReturn();
                long docId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

                // 5. 员工列表可见且可读详情
                MvcResult onlineListRes = mockMvc
                                .perform(get("/api/kb/docs").header("Authorization", "Bearer " + empToken))
                                .andExpect(status().isOk())
                                .andReturn();
                var onlineIds = objectMapper.readTree(onlineListRes.getResponse().getContentAsString())
                                .findValuesAsText("id");
                org.assertj.core.api.Assertions.assertThat(onlineIds).contains(String.valueOf(docId));

                mockMvc.perform(get("/api/kb/docs/" + docId).header("Authorization", "Bearer " + empToken))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.content")
                                                .value(org.hamcrest.Matchers.containsString("VPN 排障指南")));

                // 6. 员工无权下线 -> 403；管理员下线 -> 200
                mockMvc.perform(post("/api/kb/docs/" + docId + "/offline").header("Authorization",
                                "Bearer " + empToken))
                                .andExpect(status().isForbidden());

                mockMvc.perform(post("/api/kb/docs/" + docId + "/offline").header("Authorization",
                                "Bearer " + adminToken))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.status").value("OFFLINE"));

                // 7. 下线后员工列表不可见、读详情返回 404，管理员仍可读
                MvcResult offlineListRes = mockMvc
                                .perform(get("/api/kb/docs").header("Authorization", "Bearer " + empToken))
                                .andExpect(status().isOk())
                                .andReturn();
                var offlineIds = objectMapper.readTree(offlineListRes.getResponse().getContentAsString())
                                .findValuesAsText("id");
                org.assertj.core.api.Assertions.assertThat(offlineIds).doesNotContain(String.valueOf(docId));

                mockMvc.perform(get("/api/kb/docs/" + docId).header("Authorization", "Bearer " + empToken))
                                .andExpect(status().isNotFound());

                mockMvc.perform(get("/api/kb/docs/" + docId).header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.doc.status").value("OFFLINE"));

                // 8. 管理员重新上线并核查 3 条 KB_DOC 审计日志（UPLOAD -> OFFLINE -> ONLINE）
                mockMvc.perform(post("/api/kb/docs/" + docId + "/online").header("Authorization",
                                "Bearer " + adminToken))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.status").value("ONLINE"));

                mockMvc.perform(get("/api/kb/docs/" + docId + "/logs").header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.length()").value(3))
                                .andExpect(jsonPath("$[0].targetType").value("KB_DOC"))
                                .andExpect(jsonPath("$[0].action").value("UPLOAD"))
                                .andExpect(jsonPath("$[1].action").value("OFFLINE"))
                                .andExpect(jsonPath("$[2].action").value("ONLINE"));
        }
}
