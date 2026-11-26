package com.smartdesk.service;

import com.smartdesk.common.BusinessException;
import com.smartdesk.dto.ApplyTriageRequest;
import com.smartdesk.dto.AssignTicketRequest;
import com.smartdesk.dto.AuditLogResponse;
import com.smartdesk.dto.CitationDto;
import com.smartdesk.dto.CreateTicketRequest;
import com.smartdesk.dto.SimilarTicketItem;
import com.smartdesk.dto.TicketDetailResponse;
import com.smartdesk.dto.TicketDraftResponse;
import com.smartdesk.dto.TicketResponse;
import com.smartdesk.dto.TicketSimilarResponse;
import com.smartdesk.dto.TicketTriageResponse;
import com.smartdesk.dto.TransitionTicketRequest;
import com.smartdesk.mapper.AiCallLogMapper;
import com.smartdesk.mapper.TicketMapper;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.model.AiCallType;
import com.smartdesk.model.Role;
import com.smartdesk.model.SlaStatus;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.Ticket;
import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.model.UserStatus;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.service.AiClientService.PythonDraftPayload;
import com.smartdesk.service.AiClientService.PythonSimilarHit;
import com.smartdesk.service.AiClientService.PythonSimilarPayload;
import com.smartdesk.service.AiClientService.PythonTriagePayload;
import java.net.http.HttpTimeoutException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 工单业务服务：创建、权限过滤列表、详情、指派、严格状态机迁移与 AI 分诊编排。
 */
@Service
public class TicketService {

    public static final String TRIAGE_DEGRADED_MESSAGE = "AI 分诊暂不可用，请直接人工分诊";
    public static final String DRAFT_DEGRADED_MESSAGE = "AI 回复草稿暂不可用，请人工编写回复";

    private final TicketMapper ticketMapper;
    private final UserMapper userMapper;
    private final AuditLogService auditLogService;
    private final AiClientService aiClientService;
    private final AiCallLogMapper aiCallLogMapper;
    private final TicketIndexAsyncService ticketIndexAsyncService;
    private final SlaService slaService;

    public TicketService(
            TicketMapper ticketMapper,
            UserMapper userMapper,
            AuditLogService auditLogService,
            AiClientService aiClientService,
            AiCallLogMapper aiCallLogMapper,
            TicketIndexAsyncService ticketIndexAsyncService,
            SlaService slaService
    ) {
        this.ticketMapper = ticketMapper;
        this.userMapper = userMapper;
        this.auditLogService = auditLogService;
        this.aiClientService = aiClientService;
        this.aiCallLogMapper = aiCallLogMapper;
        this.ticketIndexAsyncService = ticketIndexAsyncService;
        this.slaService = slaService;
    }

    @Transactional
    public TicketResponse createTicket(CreateTicketRequest request, AuthenticatedUser principal) {
        Ticket ticket = new Ticket();
        ticket.setTitle(request.title().trim());
        ticket.setDescription(request.description().trim());
        ticket.setCategory(request.category().trim());
        ticket.setPriority(request.priority());
        ticket.setStatus(TicketStatus.NEW);
        ticket.setCreatorId(principal.id());
        slaService.populateDueDatesForCreate(ticket, LocalDateTime.now());

        ticketMapper.insert(ticket);
        Ticket saved = ticketMapper.findById(ticket.getId());
        triggerAsyncIndexAfterCommit(saved);
        return toTicketResponse(saved);
    }

    private void triggerAsyncIndexAfterCommit(Ticket saved) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    ticketIndexAsyncService.indexTicketQuietly(saved);
                }
            });
        } else {
            ticketIndexAsyncService.indexTicketQuietly(saved);
        }
    }

    public List<TicketResponse> listTickets(AuthenticatedUser principal, TicketStatus status, String sla) {
        // 员工只能看自己提交的工单；L1 / L2 / ADMIN 可查看全部工单
        Long creatorFilter = principal.role() == Role.EMPLOYEE ? principal.id() : null;
        String slaFilter = sla != null ? sla.trim().toLowerCase() : "";
        if (!slaFilter.isEmpty() && !"breached".equals(slaFilter) && !"normal".equals(slaFilter)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "不支持的 sla 过滤参数: " + sla);
        }
        LocalDateTime now = LocalDateTime.now().withNano(0);
        return ticketMapper.findList(creatorFilter, status).stream()
                .map(t -> TicketResponse.from(t, slaService.evaluate(t, now)))
                .filter(resp -> {
                    if ("breached".equals(slaFilter)) {
                        return resp.slaStatus() == SlaStatus.RESPONSE_BREACHED
                                || resp.slaStatus() == SlaStatus.RESOLVE_BREACHED;
                    }
                    if ("normal".equals(slaFilter)) {
                        return resp.slaStatus() == SlaStatus.NORMAL;
                    }
                    return true;
                })
                .toList();
    }

    public TicketDetailResponse getTicketDetail(Long id, AuthenticatedUser principal) {
        Ticket ticket = loadAndCheckReadPermission(id, principal);
        List<AuditLogResponse> logs = auditLogService.listByTarget(AuditLogService.TARGET_TICKET, id);
        return TicketDetailResponse.of(toTicketResponse(ticket), logs);
    }

    public List<AuditLogResponse> getTicketLogs(Long id, AuthenticatedUser principal) {
        loadAndCheckReadPermission(id, principal);
        return auditLogService.listByTarget(AuditLogService.TARGET_TICKET, id);
    }

    @Transactional
    public TicketResponse assignTicket(Long id, AssignTicketRequest request, AuthenticatedUser principal) {
        if (principal.role() == Role.EMPLOYEE) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "普通员工无权指派工单");
        }

        Ticket ticket = requireTicket(id);
        SysUser assignee = userMapper.findById(request.assigneeId());
        if (assignee == null || assignee.getStatus() != UserStatus.ACTIVE) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "被指派人不存在或已被禁用");
        }
        if (assignee.getRole() == Role.EMPLOYEE) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "只能指派给 L1、L2 或 ADMIN 人员");
        }

        ticketMapper.updateAssignee(id, assignee.getId());
        if (ticket.getFirstResponseAt() == null) {
            ticketMapper.recordFirstResponseIfAbsent(id, LocalDateTime.now().withNano(0));
        }

        String currentStatus = ticket.getStatus().name();
        String detail = "指派处理人: " + assignee.getUsername()
                + (request.comment() != null && !request.comment().isBlank()
                ? " | 备注: " + request.comment().trim()
                : "");
        auditLogService.record(
                AuditLogService.TARGET_TICKET,
                id,
                "ASSIGN",
                principal,
                currentStatus,
                currentStatus,
                detail
        );

        return toTicketResponse(ticketMapper.findById(id));
    }

    @Transactional
    public TicketResponse transitionTicket(Long id, TransitionTicketRequest request, AuthenticatedUser principal) {
        Ticket ticket = requireTicket(id);
        TicketStatus current = ticket.getStatus();
        TicketStatus target = request.targetStatus();

        // 权限检查：L1/L2/ADMIN 可执行流转；工单提交人仅可确认 WAITING_CONFIRM -> RESOLVED
        if (principal.role() == Role.EMPLOYEE) {
            boolean isOwnerConfirm = ticket.getCreatorId().equals(principal.id())
                    && current == TicketStatus.WAITING_CONFIRM
                    && target == TicketStatus.RESOLVED;
            if (!isOwnerConfirm) {
                throw new BusinessException(HttpStatus.FORBIDDEN, "普通员工仅可对本人待确认工单执行确认解决操作");
            }
        }

        // 状态机严格校验：仅允许单向顺延迁移
        if (!current.canTransitionTo(target)) {
            TicketStatus nextAllowed = current.nextAllowed();
            String msg = nextAllowed == null
                    ? "非法状态迁移: 工单已处于终态 " + current.name() + "，不允许再迁移到 " + target.name()
                    : "非法状态迁移: 不允许从 " + current.name() + " 迁移到 " + target.name()
                    + "，仅允许迁移到 " + nextAllowed.name();
            throw new BusinessException(HttpStatus.BAD_REQUEST, msg);
        }

        ticketMapper.updateStatus(id, target);
        if (current == TicketStatus.NEW && target != TicketStatus.NEW && ticket.getFirstResponseAt() == null) {
            ticketMapper.recordFirstResponseIfAbsent(id, LocalDateTime.now().withNano(0));
        }

        String detail = request.comment() != null && !request.comment().isBlank()
                ? request.comment().trim()
                : "状态迁移";
        auditLogService.record(
                AuditLogService.TARGET_TICKET,
                id,
                "TRANSITION",
                principal,
                current.name(),
                target.name(),
                detail
        );

        return toTicketResponse(ticketMapper.findById(id));
    }

    public TicketTriageResponse triageTicket(Long id, AuthenticatedUser principal) {
        if (principal.role() == Role.EMPLOYEE) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "普通员工无权执行 AI 分诊");
        }
        Ticket ticket = requireTicket(id);
        String promptInput = ticket.getTitle() + " | " + ticket.getDescription();
        long startNs = System.nanoTime();

        try {
            PythonTriagePayload payload = aiClientService.triage(ticket.getTitle(), ticket.getDescription());
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

            String sugCat = truncate(payload.category(), 64);
            String sugPri = truncate(payload.priority(), 16);
            String sugRole = truncate(payload.assigneeRole(), 16);
            String sugSummary = truncate(payload.summary(), 200);
            String sugReason = truncate(payload.reason(), 500);

            // 仅写入分诊建议字段，不自动修改工单实际的 category / priority / assignee
            ticketMapper.updateTriageSuggestion(id, sugCat, sugPri, sugRole, sugSummary, sugReason);

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.TRIAGE);
            log.setQuestion(truncate(promptInput, 1000));
            log.setAnswerSummary(truncate(
                    String.format("[%s/%s/%s] %s", sugCat, sugPri, sugRole, sugSummary), 450));
            log.setModel("amd-tokenlab/DeepSeek-V4-Flash");
            log.setLatencyMs(latencyMs);
            log.setRefused(false);
            log.setSuccess(true);
            log.setErrorMessage(null);
            aiCallLogMapper.insert(log);

            Ticket updated = ticketMapper.findById(id);
            return new TicketTriageResponse(toTicketResponse(updated), false, null, null, latencyMs);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String reason = ex instanceof HttpTimeoutException ? "timeout" : "service_unavailable";
            String errText = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 450);

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.TRIAGE);
            log.setQuestion(truncate(promptInput, 1000));
            log.setAnswerSummary(TRIAGE_DEGRADED_MESSAGE);
            log.setModel("amd-tokenlab/DeepSeek-V4-Flash");
            log.setLatencyMs(latencyMs);
            log.setRefused(false);
            log.setSuccess(false);
            log.setErrorMessage(errText);
            aiCallLogMapper.insert(log);

            return new TicketTriageResponse(
                    toTicketResponse(ticket),
                    true,
                    reason,
                    TRIAGE_DEGRADED_MESSAGE,
                    latencyMs
            );
        }
    }

    @Transactional
    public TicketResponse applyTriage(Long id, ApplyTriageRequest request, AuthenticatedUser principal) {
        if (principal.role() == Role.EMPLOYEE) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "普通员工无权采纳分诊建议");
        }
        Ticket ticket = requireTicket(id);
        if (ticket.getSuggestedCategory() == null || ticket.getSuggestedPriority() == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "该工单尚未生成 AI 分诊建议，请先执行 AI 分诊");
        }

        TicketPriority targetPriority;
        try {
            targetPriority = TicketPriority.valueOf(ticket.getSuggestedPriority());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "分诊建议优先级枚举不合法: " + ticket.getSuggestedPriority());
        }

        Long targetAssigneeId = ticket.getAssigneeId();
        String assigneeNote = ticket.getAssigneeUsername() != null ? ticket.getAssigneeUsername() : "未变更";
        if (request != null && request.assigneeId() != null) {
            SysUser chosen = userMapper.findById(request.assigneeId());
            if (chosen == null || chosen.getStatus() != UserStatus.ACTIVE || chosen.getRole() == Role.EMPLOYEE) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "指定处理人不存在、已禁用或角色不合法");
            }
            targetAssigneeId = chosen.getId();
            assigneeNote = chosen.getUsername();
        } else if (targetAssigneeId == null && ticket.getSuggestedAssigneeRole() != null) {
            // 若工单尚无处理人，采纳建议时自动匹配对应层级（L1/L2）的活跃支持人员
            try {
                Role suggestedRole = Role.valueOf(ticket.getSuggestedAssigneeRole());
                SysUser matched = userMapper.findAll().stream()
                        .filter(u -> u.getStatus() == UserStatus.ACTIVE && u.getRole() == suggestedRole)
                        .findFirst()
                        .orElse(null);
                if (matched != null) {
                    targetAssigneeId = matched.getId();
                    assigneeNote = matched.getUsername() + "(" + suggestedRole.name() + ")";
                }
            } catch (IllegalArgumentException ignored) {
            }
        }

        String oldCategory = ticket.getCategory();
        TicketPriority oldPriority = ticket.getPriority();
        ticketMapper.applyTriage(id, ticket.getSuggestedCategory(), targetPriority, targetAssigneeId);
        if (targetAssigneeId != null && ticket.getFirstResponseAt() == null) {
            ticketMapper.recordFirstResponseIfAbsent(id, LocalDateTime.now().withNano(0));
        }

        String currentStatus = ticket.getStatus().name();
        String detail = String.format(
                "采纳 AI 分诊建议: category %s->%s, priority %s->%s, suggested_assignee_role=%s, assignee=%s, summary=%s%s",
                oldCategory,
                ticket.getSuggestedCategory(),
                oldPriority,
                targetPriority,
                ticket.getSuggestedAssigneeRole(),
                assigneeNote,
                ticket.getTriageSummary(),
                (request != null && request.comment() != null && !request.comment().isBlank())
                        ? " | 备注: " + request.comment().trim()
                        : ""
        );
        auditLogService.record(
                AuditLogService.TARGET_TICKET,
                id,
                "TRIAGE_APPLY",
                principal,
                currentStatus,
                currentStatus,
                truncate(detail, 500)
        );

        return toTicketResponse(ticketMapper.findById(id));
    }

    private TicketResponse toTicketResponse(Ticket ticket) {
        return TicketResponse.from(ticket, slaService.evaluate(ticket));
    }

    public TicketSimilarResponse getSimilarTickets(Long id, int topK, AuthenticatedUser principal) {
        Ticket ticket = loadAndCheckReadPermission(id, principal);
        int safeTopK = Math.max(1, Math.min(topK, 20));
        try {
            PythonSimilarPayload payload = aiClientService.findSimilarTickets(
                    ticket.getId(),
                    ticket.getTitle(),
                    ticket.getDescription(),
                    safeTopK
            );
            List<SimilarTicketItem> items = new ArrayList<>();
            if (payload != null && payload.items() != null) {
                for (PythonSimilarHit hit : payload.items()) {
                    if (hit.ticketId() == null || hit.ticketId().equals(id)) {
                        continue;
                    }
                    Ticket target = ticketMapper.findById(hit.ticketId());
                    if (target != null) {
                        items.add(new SimilarTicketItem(
                                target.getId(),
                                target.getTitle(),
                                target.getCategory(),
                                target.getPriority(),
                                target.getStatus(),
                                hit.similarity(),
                                target.getCreatedAt()
                        ));
                    }
                }
            }
            // 先按相似度降序；同相似度时优先展示 RESOLVED/CLOSED 历史工单
            items.sort(Comparator.comparingDouble(SimilarTicketItem::similarity).reversed()
                    .thenComparing(item -> !isResolvedOrClosed(item.status()))
                    .thenComparing(SimilarTicketItem::id));
            return new TicketSimilarResponse(id, items, false, null);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new TicketSimilarResponse(id, List.of(), true, "相似工单推荐暂不可用");
        }
    }

    private boolean isResolvedOrClosed(TicketStatus status) {
        return status == TicketStatus.RESOLVED || status == TicketStatus.CLOSED;
    }

    public TicketDraftResponse draftReply(Long id, AuthenticatedUser principal) {
        if (principal.role() == Role.EMPLOYEE) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "普通员工无权生成回复草稿");
        }
        Ticket ticket = requireTicket(id);
        String promptInput = ticket.getTitle() + " | " + ticket.getDescription();
        long startNs = System.nanoTime();

        try {
            PythonDraftPayload payload = aiClientService.draftReply(ticket.getTitle(), ticket.getDescription());
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            List<CitationDto> citations = payload.citations() != null ? payload.citations() : List.of();
            String modelName = payload.model() != null && !payload.model().isBlank()
                    ? payload.model()
                    : "amd-tokenlab/DeepSeek-V4-Flash";

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.DRAFT);
            log.setQuestion(truncate(promptInput, 1000));
            log.setAnswerSummary(truncate(payload.draft(), 450));
            log.setModel(truncate(modelName, 100));
            log.setLatencyMs(latencyMs);
            log.setRefused(payload.refusedGrounding());
            log.setSuccess(true);
            log.setErrorMessage(null);
            aiCallLogMapper.insert(log);

            return new TicketDraftResponse(
                    id,
                    payload.draft() != null ? payload.draft() : "",
                    citations,
                    payload.refusedGrounding(),
                    false,
                    null,
                    null,
                    latencyMs
            );
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String reason = ex instanceof HttpTimeoutException ? "timeout" : "service_unavailable";
            String errText = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 450);

            AiCallLog log = new AiCallLog();
            log.setUserId(principal.id());
            log.setUsername(principal.username());
            log.setCallType(AiCallType.DRAFT);
            log.setQuestion(truncate(promptInput, 1000));
            log.setAnswerSummary(DRAFT_DEGRADED_MESSAGE);
            log.setModel("amd-tokenlab/DeepSeek-V4-Flash");
            log.setLatencyMs(latencyMs);
            log.setRefused(false);
            log.setSuccess(false);
            log.setErrorMessage(errText);
            aiCallLogMapper.insert(log);

            return new TicketDraftResponse(
                    id,
                    "",
                    List.of(),
                    false,
                    true,
                    reason,
                    DRAFT_DEGRADED_MESSAGE,
                    latencyMs
            );
        }
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return null;
        }
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen);
    }

    private Ticket requireTicket(Long id) {
        Ticket ticket = ticketMapper.findById(id);
        if (ticket == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "工单不存在: " + id);
        }
        return ticket;
    }

    private Ticket loadAndCheckReadPermission(Long id, AuthenticatedUser principal) {
        Ticket ticket = requireTicket(id);
        if (principal.role() == Role.EMPLOYEE && !ticket.getCreatorId().equals(principal.id())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "无权查看他人提交的工单");
        }
        return ticket;
    }
}
