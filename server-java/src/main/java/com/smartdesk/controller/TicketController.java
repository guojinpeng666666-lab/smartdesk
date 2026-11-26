package com.smartdesk.controller;

import com.smartdesk.dto.ApplyTriageRequest;
import com.smartdesk.dto.AssignTicketRequest;
import com.smartdesk.dto.AuditLogResponse;
import com.smartdesk.dto.CreateTicketRequest;
import com.smartdesk.dto.TicketDetailResponse;
import com.smartdesk.dto.TicketDraftResponse;
import com.smartdesk.dto.TicketResponse;
import com.smartdesk.dto.TicketSimilarResponse;
import com.smartdesk.dto.TicketTriageResponse;
import com.smartdesk.dto.TransitionTicketRequest;
import com.smartdesk.model.TicketStatus;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.service.TicketService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工单管理与状态流转接口。
 */
@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketService ticketService;

    public TicketController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TicketResponse createTicket(
            @Valid @RequestBody CreateTicketRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.createTicket(request, principal);
    }

    @GetMapping
    public List<TicketResponse> listTickets(
            @RequestParam(required = false) TicketStatus status,
            @RequestParam(required = false) String sla,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.listTickets(principal, status, sla);
    }

    @GetMapping("/{id}")
    public TicketDetailResponse getTicketDetail(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.getTicketDetail(id, principal);
    }

    @PostMapping("/{id}/assign")
    public TicketResponse assignTicket(
            @PathVariable Long id,
            @Valid @RequestBody AssignTicketRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.assignTicket(id, request, principal);
    }

    @PostMapping("/{id}/transition")
    public TicketResponse transitionTicket(
            @PathVariable Long id,
            @Valid @RequestBody TransitionTicketRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.transitionTicket(id, request, principal);
    }

    @GetMapping("/{id}/logs")
    public List<AuditLogResponse> getTicketLogs(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.getTicketLogs(id, principal);
    }

    @PostMapping("/{id}/triage")
    public TicketTriageResponse triageTicket(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.triageTicket(id, principal);
    }

    @PostMapping("/{id}/triage/apply")
    public TicketResponse applyTriage(
            @PathVariable Long id,
            @RequestBody(required = false) ApplyTriageRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.applyTriage(id, request, principal);
    }

    @GetMapping("/{id}/similar")
    public TicketSimilarResponse getSimilarTickets(
            @PathVariable Long id,
            @RequestParam(defaultValue = "5") int topK,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.getSimilarTickets(id, topK, principal);
    }

    @PostMapping("/{id}/draft")
    public TicketDraftResponse draftReply(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ticketService.draftReply(id, principal);
    }
}
