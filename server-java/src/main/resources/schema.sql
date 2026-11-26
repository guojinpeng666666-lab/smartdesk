CREATE TABLE IF NOT EXISTS sys_user (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(20) NOT NULL,
    department VARCHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ticket (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    description TEXT NOT NULL,
    category VARCHAR(64) NOT NULL,
    priority VARCHAR(16) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'NEW',
    creator_id BIGINT NOT NULL,
    assignee_id BIGINT NULL,
    suggested_category VARCHAR(64) NULL,
    suggested_priority VARCHAR(16) NULL,
    suggested_assignee_role VARCHAR(16) NULL,
    triage_summary VARCHAR(200) NULL,
    triage_reason VARCHAR(500) NULL,
    response_due_at DATETIME NULL,
    resolve_due_at DATETIME NULL,
    first_response_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_ticket_creator (creator_id),
    INDEX idx_ticket_status (status),
    CONSTRAINT fk_ticket_creator FOREIGN KEY (creator_id) REFERENCES sys_user (id),
    CONSTRAINT fk_ticket_assignee FOREIGN KEY (assignee_id) REFERENCES sys_user (id)
);

CREATE TABLE IF NOT EXISTS audit_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    target_type VARCHAR(32) NOT NULL,
    target_id BIGINT NOT NULL,
    action VARCHAR(32) NOT NULL,
    operator_id BIGINT NOT NULL,
    operator_username VARCHAR(64) NOT NULL,
    from_status VARCHAR(32) NULL,
    to_status VARCHAR(32) NULL,
    detail VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_audit_target (target_type, target_id),
    CONSTRAINT fk_audit_operator FOREIGN KEY (operator_id) REFERENCES sys_user (id)
);

CREATE TABLE IF NOT EXISTS kb_doc (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    category VARCHAR(64) NOT NULL,
    file_path VARCHAR(500) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'ONLINE',
    updated_by BIGINT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_kb_doc_status (status),
    CONSTRAINT fk_kb_doc_updater FOREIGN KEY (updated_by) REFERENCES sys_user (id)
);

CREATE TABLE IF NOT EXISTS ai_call_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    username VARCHAR(64) NOT NULL,
    call_type VARCHAR(16) NOT NULL DEFAULT 'QA',
    question TEXT NOT NULL,
    answer_summary VARCHAR(500) NULL,
    model VARCHAR(100) NULL,
    latency_ms BIGINT NOT NULL,
    refused BOOLEAN NOT NULL DEFAULT FALSE,
    success BOOLEAN NOT NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_ai_call_user (user_id),
    CONSTRAINT fk_ai_call_user FOREIGN KEY (user_id) REFERENCES sys_user (id)
);
