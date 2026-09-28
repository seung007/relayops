ALTER TABLE conversations ADD COLUMN handoff_reason VARCHAR(60);
ALTER TABLE conversations ADD CONSTRAINT conversations_handoff_reason_check CHECK (handoff_reason IS NULL OR handoff_reason IN (
    'NO_POLICY_EVIDENCE','LOW_CONFIDENCE','UNCLASSIFIED','MISSING_CONTEXT',
    'INVALID_AI_OUTPUT','PROVIDER_FAILURE','TOOL_FAILURE','APPROVAL_EXPIRED',
    'PERMISSION_DENIED','CUSTOMER_REJECTED_RESOLUTION','AUTO_REPLY_LIMIT_REACHED',
    'AUTO_REPLY_SEND_FAILED','HUMAN_REQUESTED','REPEATED_WITHOUT_PROGRESS',
    'AUTO_REPLY_NOT_LANDING','NEGATIVE_SENTIMENT','LEGAL_REVIEW_REQUIRED',
    'AUTOMATION_EXCLUDED_CUSTOMER'
));

CREATE TABLE policy_index_entries (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    policy_version_id BIGINT NOT NULL,
    index_version VARCHAR(80) NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE','RETIRED')),
    indexed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (organization_id, policy_version_id, index_version),
    FOREIGN KEY (policy_version_id, organization_id) REFERENCES policy_versions(id, organization_id)
);

INSERT INTO policy_index_entries(organization_id, policy_version_id, index_version, status)
SELECT organization_id, id, 'policy-index-v1', 'ACTIVE' FROM policy_versions WHERE status = 'APPROVED';

CREATE TABLE ax_analysis_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    trigger_message_id BIGINT,
    order_id BIGINT,
    provider_run_id VARCHAR(120) NOT NULL,
    provider VARCHAR(60),
    model VARCHAR(120),
    prompt_version VARCHAR(80),
    duration_ms BIGINT,
    intent VARCHAR(40),
    confidence NUMERIC(5,4),
    sentiment VARCHAR(20),
    risk_level VARCHAR(20),
    recommended_action VARCHAR(60),
    requires_approval BOOLEAN,
    route VARCHAR(30) CHECK (route IS NULL OR route IN ('R1_AUTO','R2_INSUFFICIENT','R3_APPROVAL','R4_FAILURE')),
    disposition VARCHAR(30) CHECK (disposition IS NULL OR disposition IN ('AUTO_REPLY','CLARIFY','HANDOFF','APPROVAL','FAILURE')),
    reason_code VARCHAR(60),
    auto_sent BOOLEAN NOT NULL DEFAULT FALSE,
    message_id BIGINT,
    task_id BIGINT,
    approval_id BIGINT,
    raw_payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_at TIMESTAMPTZ,
    UNIQUE (organization_id, provider_run_id),
    UNIQUE (id, organization_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id)
);

CREATE INDEX idx_ax_runs_case ON ax_analysis_runs(organization_id, conversation_id, id);

CREATE TABLE ax_analysis_evidence (
    analysis_run_id BIGINT NOT NULL,
    organization_id BIGINT NOT NULL,
    policy_id BIGINT NOT NULL,
    policy_version_id BIGINT NOT NULL,
    policy_version INTEGER NOT NULL,
    index_version VARCHAR(80) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    excerpt TEXT NOT NULL,
    PRIMARY KEY (analysis_run_id, policy_version_id, source_ref),
    FOREIGN KEY (analysis_run_id, organization_id) REFERENCES ax_analysis_runs(id, organization_id),
    FOREIGN KEY (policy_version_id, organization_id) REFERENCES policy_versions(id, organization_id)
);

ALTER TABLE messages ADD COLUMN automation_purpose VARCHAR(30);
ALTER TABLE messages ADD COLUMN analysis_run_id BIGINT;
ALTER TABLE messages ADD CONSTRAINT messages_automation_purpose_check CHECK (
    automation_purpose IS NULL OR automation_purpose IN ('AUTO_ANSWER','CLARIFICATION','RECOVERY')
);
ALTER TABLE messages ADD CONSTRAINT messages_analysis_run_fk FOREIGN KEY (analysis_run_id) REFERENCES ax_analysis_runs(id);

CREATE TABLE message_policy_evidence (
    message_id BIGINT NOT NULL REFERENCES messages(id),
    policy_version_id BIGINT NOT NULL,
    organization_id BIGINT NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    PRIMARY KEY (message_id, policy_version_id, source_ref),
    FOREIGN KEY (policy_version_id, organization_id) REFERENCES policy_versions(id, organization_id)
);
