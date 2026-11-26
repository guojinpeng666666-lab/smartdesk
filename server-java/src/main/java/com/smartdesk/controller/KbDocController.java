package com.smartdesk.controller;

import com.smartdesk.dto.AuditLogResponse;
import com.smartdesk.dto.KbDocDetailResponse;
import com.smartdesk.dto.KbDocResponse;
import com.smartdesk.model.KbDocStatus;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.service.KbDocService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识库文档管理接口。
 */
@RestController
@RequestMapping("/api/kb")
public class KbDocController {

    private final KbDocService kbDocService;

    public KbDocController(KbDocService kbDocService) {
        this.kbDocService = kbDocService;
    }

    @PostMapping(value = "/docs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    public KbDocResponse uploadDoc(
            @RequestParam("file") MultipartFile file,
            @RequestParam("title") String title,
            @RequestParam("category") String category,
            @RequestParam(value = "status", required = false) KbDocStatus status,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return kbDocService.uploadDoc(file, title, category, status, principal);
    }

    @GetMapping("/docs")
    public List<KbDocResponse> listDocs(
            @RequestParam(required = false) KbDocStatus status,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return kbDocService.listDocs(principal, status);
    }

    @GetMapping("/docs/{id}")
    public KbDocDetailResponse getDocDetail(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return kbDocService.getDocDetail(id, principal);
    }

    @PostMapping("/docs/{id}/online")
    @PreAuthorize("hasRole('ADMIN')")
    public KbDocResponse onlineDoc(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return kbDocService.changeStatus(id, KbDocStatus.ONLINE, principal);
    }

    @PostMapping("/docs/{id}/offline")
    @PreAuthorize("hasRole('ADMIN')")
    public KbDocResponse offlineDoc(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return kbDocService.changeStatus(id, KbDocStatus.OFFLINE, principal);
    }

    @GetMapping("/docs/{id}/logs")
    @PreAuthorize("hasRole('ADMIN')")
    public List<AuditLogResponse> getDocLogs(@PathVariable Long id) {
        return kbDocService.getDocLogs(id);
    }

    @PostMapping("/reindex")
    @PreAuthorize("hasRole('ADMIN')")
    public java.util.Map<String, Object> reindexOnlineDocs() {
        return kbDocService.syncOnlineIndexToAi();
    }
}
