package com.smartdesk.service;

import com.smartdesk.model.Ticket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 工单异步向量索引服务：建单后后台触发，失败仅记日志不影响建单主流程。
 */
@Service
public class TicketIndexAsyncService {

    private static final Logger log = LoggerFactory.getLogger(TicketIndexAsyncService.class);

    private final AiClientService aiClientService;

    public TicketIndexAsyncService(AiClientService aiClientService) {
        this.aiClientService = aiClientService;
    }

    @Async
    public void indexTicketQuietly(Ticket ticket) {
        if (ticket == null || ticket.getId() == null) {
            return;
        }
        log.info("开始异步索引工单 #{}", ticket.getId());
        try {
            aiClientService.indexTicket(
                    ticket.getId(),
                    ticket.getTitle(),
                    ticket.getDescription(),
                    ticket.getStatus() != null ? ticket.getStatus().name() : "NEW",
                    ticket.getCategory()
            );
            log.info("异步索引工单 #{} 完成", ticket.getId());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("异步索引工单 #{} 失败（不影响建单）: {}", ticket.getId(), ex.getMessage());
        }
    }
}
