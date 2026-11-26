package com.smartdesk.model;

/**
 * 工单状态机枚举：严格限定线性单向流转路径
 * NEW -> TRIAGED -> PROCESSING -> WAITING_CONFIRM -> RESOLVED -> CLOSED
 */
public enum TicketStatus {
    NEW,
    TRIAGED,
    PROCESSING,
    WAITING_CONFIRM,
    RESOLVED,
    CLOSED;

    /**
     * 返回当前状态唯一允许迁移的下一状态；终态 CLOSED 返回 null。
     */
    public TicketStatus nextAllowed() {
        return switch (this) {
            case NEW -> TRIAGED;
            case TRIAGED -> PROCESSING;
            case PROCESSING -> WAITING_CONFIRM;
            case WAITING_CONFIRM -> RESOLVED;
            case RESOLVED -> CLOSED;
            case CLOSED -> null;
        };
    }

    public boolean canTransitionTo(TicketStatus target) {
        return target != null && target == nextAllowed();
    }
}
