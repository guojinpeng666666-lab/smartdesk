package com.smartdesk.controller;

import com.smartdesk.dto.AskRequest;
import com.smartdesk.dto.AskResponse;
import com.smartdesk.model.AiCallLog;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.service.AskService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 智能问答编排与调用日志接口。
 */
@RestController
@RequestMapping("/api/ask")
public class AskController {

    private final AskService askService;

    public AskController(AskService askService) {
        this.askService = askService;
    }

    @PostMapping
    public AskResponse ask(
            @Valid @RequestBody AskRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return askService.ask(request, principal);
    }

    @GetMapping("/logs")
    public List<AiCallLog> listLogs(
            @RequestParam(defaultValue = "20") int limit,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return askService.listRecentLogs(principal, limit);
    }
}
