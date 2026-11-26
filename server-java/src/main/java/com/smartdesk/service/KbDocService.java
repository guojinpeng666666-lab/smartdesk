package com.smartdesk.service;

import com.smartdesk.common.BusinessException;
import com.smartdesk.config.KbProperties;
import com.smartdesk.dto.AuditLogResponse;
import com.smartdesk.dto.KbDocDetailResponse;
import com.smartdesk.dto.KbDocResponse;
import com.smartdesk.mapper.KbDocMapper;
import com.smartdesk.model.KbDoc;
import com.smartdesk.model.KbDocStatus;
import com.smartdesk.model.Role;
import com.smartdesk.security.AuthenticatedUser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识库文档管理服务：Markdown 上传、权限列表、详情读取与上下线审计。
 */
@Service
public class KbDocService {

    private static final DateTimeFormatter FILE_TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final KbDocMapper kbDocMapper;
    private final AuditLogService auditLogService;
    private final KbProperties kbProperties;
    private final AiClientService aiClientService;
    private final AskCacheService askCacheService;

    public KbDocService(
            KbDocMapper kbDocMapper,
            AuditLogService auditLogService,
            KbProperties kbProperties,
            AiClientService aiClientService,
            AskCacheService askCacheService) {
        this.kbDocMapper = kbDocMapper;
        this.auditLogService = auditLogService;
        this.kbProperties = kbProperties;
        this.aiClientService = aiClientService;
        this.askCacheService = askCacheService;
    }

    @Transactional
    public KbDocResponse uploadDoc(
            MultipartFile file,
            String title,
            String category,
            KbDocStatus initialStatus,
            AuthenticatedUser principal) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "上传文件不能为空");
        }
        if (file.getSize() > kbProperties.getMaxFileBytes()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "上传文件大小超过上限（最大允许 1MB）");
        }

        String originalName = file.getOriginalFilename();
        if (originalName == null || !originalName.toLowerCase(Locale.ROOT).endsWith(".md")) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "仅允许上传 .md 格式的 Markdown 文档");
        }
        if (title == null || title.isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "文档标题不能为空");
        }
        if (category == null || category.isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "文档分类不能为空");
        }

        String content;
        try {
            content = new String(file.getBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "读取上传文件内容失败");
        }
        if (content.isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Markdown 文档内容不能为空");
        }

        String storedFileName = buildSafeFileName(originalName);
        Path rootDir = resolveStorageRoot();
        Path targetPath = rootDir.resolve(storedFileName).normalize();
        if (!targetPath.startsWith(rootDir)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "非法文件路径");
        }

        try {
            Files.writeString(targetPath, content, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "保存文档到磁盘失败");
        }

        KbDocStatus status = initialStatus != null ? initialStatus : KbDocStatus.ONLINE;
        KbDoc doc = new KbDoc();
        doc.setTitle(title.trim());
        doc.setCategory(category.trim());
        doc.setFilePath("docs/kb/" + storedFileName);
        doc.setVersion(1);
        doc.setStatus(status);
        doc.setUpdatedBy(principal.id());

        kbDocMapper.insert(doc);

        auditLogService.record(
                AuditLogService.TARGET_KB_DOC,
                doc.getId(),
                "UPLOAD",
                principal,
                null,
                status.name(),
                "上传知识库文档: " + doc.getTitle() + " (" + doc.getFilePath() + ")");

        return KbDocResponse.from(kbDocMapper.findById(doc.getId()));
    }

    public List<KbDocResponse> listDocs(AuthenticatedUser principal, KbDocStatus requestedStatus) {
        // 非管理员只能看到已上线文档；管理员可查看全部或按状态筛选
        KbDocStatus effectiveStatus = principal.role() == Role.ADMIN
                ? requestedStatus
                : KbDocStatus.ONLINE;
        return kbDocMapper.findList(effectiveStatus).stream()
                .map(KbDocResponse::from)
                .toList();
    }

    public KbDocDetailResponse getDocDetail(Long id, AuthenticatedUser principal) {
        KbDoc doc = requireDoc(id);
        // 员工等非管理员访问已下线文档返回 404，不暴露未上线文档的存在性
        if (doc.getStatus() != KbDocStatus.ONLINE && principal.role() != Role.ADMIN) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "知识库文档不存在或已下线");
        }

        Path rootDir = resolveStorageRoot();
        String fileName = Path.of(doc.getFilePath()).getFileName().toString();
        Path filePath = rootDir.resolve(fileName).normalize();
        if (!filePath.startsWith(rootDir) || !Files.exists(filePath)) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "知识库文档文件不存在");
        }

        try {
            String content = Files.readString(filePath, StandardCharsets.UTF_8);
            return KbDocDetailResponse.of(doc, content);
        } catch (IOException ex) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "读取文档内容失败");
        }
    }

    @Transactional
    public KbDocResponse changeStatus(Long id, KbDocStatus targetStatus, AuthenticatedUser principal) {
        KbDoc doc = requireDoc(id);
        if (doc.getStatus() == targetStatus) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "文档已处于 " + targetStatus.name() + " 状态");
        }

        kbDocMapper.updateStatus(id, targetStatus, principal.id());
        String action = targetStatus == KbDocStatus.ONLINE ? "ONLINE" : "OFFLINE";
        String detail = (targetStatus == KbDocStatus.ONLINE ? "上线" : "下线") + "知识库文档: " + doc.getTitle();

        auditLogService.record(
                AuditLogService.TARGET_KB_DOC,
                id,
                action,
                principal,
                doc.getStatus().name(),
                targetStatus.name(),
                detail);

        return KbDocResponse.from(kbDocMapper.findById(id));
    }

    public List<AuditLogResponse> getDocLogs(Long id) {
        requireDoc(id);
        return auditLogService.listByTarget(AuditLogService.TARGET_KB_DOC, id);
    }

    public java.util.Map<String, Object> syncOnlineIndexToAi() {
        List<String> onlinePaths = kbDocMapper.findList(KbDocStatus.ONLINE).stream()
                .map(KbDoc::getFilePath)
                .toList();
        try {
            java.util.Map<String, Object> result = aiClientService.reindex(onlinePaths);
            // 知识库索引重建成功后递增缓存版本号，使旧问答缓存自然失效
            askCacheService.bumpKbVersion();
            return result;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "调用 AI 服务重建索引失败: " + ex.getMessage());
        }
    }

    private KbDoc requireDoc(Long id) {
        KbDoc doc = kbDocMapper.findById(id);
        if (doc == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "知识库文档不存在: " + id);
        }
        return doc;
    }

    private Path resolveStorageRoot() {
        Path configured = Path.of(kbProperties.getStorageDir());
        if ("../docs/kb".equals(kbProperties.getStorageDir())
                && !Files.exists(Path.of("../docs"))
                && Files.exists(Path.of("docs/kb"))) {
            configured = Path.of("docs/kb");
        }
        Path normalized = configured.toAbsolutePath().normalize();
        try {
            Files.createDirectories(normalized);
        } catch (IOException ex) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "初始化知识库目录失败");
        }
        return normalized;
    }

    private String buildSafeFileName(String originalFilename) {
        String baseName = Path.of(originalFilename).getFileName().toString();
        String sanitized = baseName.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (!sanitized.toLowerCase(Locale.ROOT).endsWith(".md")) {
            sanitized = sanitized + ".md";
        }
        String ts = LocalDateTime.now().format(FILE_TS_FORMAT);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        return ts + "_" + suffix + "_" + sanitized;
    }
}
