package com.smartdesk.service;

import com.smartdesk.config.SlaProperties;
import com.smartdesk.model.SlaStatus;
import com.smartdesk.model.Ticket;
import com.smartdesk.model.TicketPriority;
import com.smartdesk.model.TicketStatus;
import java.time.Duration;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;

/**
 * 工单 SLA 期限计算与读时状态判定服务（不依赖定时任务）。
 */
@Service
public class SlaService {

    public record SlaEvaluation(
            LocalDateTime responseDueAt,
            LocalDateTime resolveDueAt,
            SlaStatus slaStatus,
            long slaRemainingMinutes,
            Long responseRemainingMinutes,
            Long resolveRemainingMinutes
    ) {
    }

    private final SlaProperties slaProperties;

    public SlaService(SlaProperties slaProperties) {
        this.slaProperties = slaProperties;
    }

    /**
     * 建单时根据优先级配置与创建时间计算首响期限与解决期限。
     */
    public void populateDueDatesForCreate(Ticket ticket, LocalDateTime createdAt) {
        LocalDateTime baseTime = createdAt.withNano(0);
        SlaProperties.Rule rule = slaProperties.requireRule(ticket.getPriority());
        ticket.setCreatedAt(baseTime);
        ticket.setResponseDueAt(baseTime.plusMinutes(rule.getResponseMinutes()));
        ticket.setResolveDueAt(baseTime.plusMinutes(rule.getResolveMinutes()));
    }

    public SlaEvaluation evaluate(Ticket ticket) {
        return evaluate(ticket, LocalDateTime.now().withNano(0));
    }

    /**
     * 读时计算工单 SLA 状态与距最近期限的剩余分钟数（已超期为负数）。
     */
    public SlaEvaluation evaluate(Ticket ticket, LocalDateTime now) {
        LocalDateTime currentTime = now.withNano(0);
        TicketPriority priority = ticket.getPriority() != null ? ticket.getPriority() : TicketPriority.MEDIUM;
        SlaProperties.Rule rule = slaProperties.requireRule(priority);

        LocalDateTime baseCreated = ticket.getCreatedAt() != null ? ticket.getCreatedAt().withNano(0) : currentTime;
        LocalDateTime effectiveResponseDue = ticket.getResponseDueAt() != null
                ? ticket.getResponseDueAt().withNano(0)
                : baseCreated.plusMinutes(rule.getResponseMinutes());
        LocalDateTime effectiveResolveDue = ticket.getResolveDueAt() != null
                ? ticket.getResolveDueAt().withNano(0)
                : baseCreated.plusMinutes(rule.getResolveMinutes());

        boolean resolvedOrClosed = ticket.getStatus() == TicketStatus.RESOLVED
                || ticket.getStatus() == TicketStatus.CLOSED;
        boolean responded = ticket.getFirstResponseAt() != null;

        SlaStatus slaStatus;
        if (resolvedOrClosed) {
            // 已 RESOLVED/CLOSED 的工单不再报超期
            slaStatus = SlaStatus.NORMAL;
        } else if (currentTime.isAfter(effectiveResolveDue)) {
            slaStatus = SlaStatus.RESOLVE_BREACHED;
        } else if (!responded && currentTime.isAfter(effectiveResponseDue)) {
            slaStatus = SlaStatus.RESPONSE_BREACHED;
        } else {
            slaStatus = SlaStatus.NORMAL;
        }

        long nearestRemaining;
        if (resolvedOrClosed) {
            nearestRemaining = 0L;
        } else if (slaStatus == SlaStatus.RESOLVE_BREACHED) {
            nearestRemaining = computeMinutesDelta(currentTime, effectiveResolveDue);
        } else if (slaStatus == SlaStatus.RESPONSE_BREACHED) {
            nearestRemaining = computeMinutesDelta(currentTime, effectiveResponseDue);
        } else {
            LocalDateTime activeNearestDue = responded
                    ? effectiveResolveDue
                    : (effectiveResponseDue.isBefore(effectiveResolveDue) ? effectiveResponseDue : effectiveResolveDue);
            nearestRemaining = computeMinutesDelta(currentTime, activeNearestDue);
        }

        Long responseRemaining = (resolvedOrClosed || responded)
                ? null
                : computeMinutesDelta(currentTime, effectiveResponseDue);
        Long resolveRemaining = resolvedOrClosed
                ? null
                : computeMinutesDelta(currentTime, effectiveResolveDue);

        return new SlaEvaluation(
                effectiveResponseDue,
                effectiveResolveDue,
                slaStatus,
                nearestRemaining,
                responseRemaining,
                resolveRemaining
        );
    }

    static long computeMinutesDelta(LocalDateTime now, LocalDateTime due) {
        if (now.isAfter(due)) {
            long overdueSeconds = Duration.between(due, now).getSeconds();
            return -Math.max(1L, (overdueSeconds + 59L) / 60L);
        }
        long remainingSeconds = Duration.between(now, due).getSeconds();
        return remainingSeconds / 60L;
    }
}
