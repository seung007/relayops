CREATE TABLE organizations (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE users (
    id BIGSERIAL PRIMARY KEY,
    display_name VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE organization_members (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    user_id BIGINT NOT NULL REFERENCES users(id),
    role VARCHAR(20) NOT NULL CHECK (role IN ('ADMIN', 'MANAGER', 'AGENT')),
    PRIMARY KEY (organization_id, user_id)
);

CREATE TABLE organization_settings (
    organization_id BIGINT PRIMARY KEY REFERENCES organizations(id),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version > 0),
    min_automation_confidence NUMERIC(4,3) NOT NULL DEFAULT 0.700 CHECK (min_automation_confidence BETWEEN 0 AND 1),
    max_auto_replies_per_case INTEGER NOT NULL DEFAULT 1 CHECK (max_auto_replies_per_case >= 0),
    max_assist_replies_per_case INTEGER NOT NULL DEFAULT 1 CHECK (max_assist_replies_per_case >= 0),
    repeat_without_progress_limit INTEGER NOT NULL DEFAULT 3 CHECK (repeat_without_progress_limit >= 2),
    post_auto_reply_message_limit INTEGER NOT NULL DEFAULT 2 CHECK (post_auto_reply_message_limit >= 1),
    max_tool_attempts INTEGER NOT NULL DEFAULT 3 CHECK (max_tool_attempts >= 1),
    resolution_grace_hours INTEGER NOT NULL DEFAULT 72 CHECK (resolution_grace_hours >= 1),
    show_legal_deadline_to_customer BOOLEAN NOT NULL DEFAULT FALSE,
    vip_min_net_payment_krw BIGINT NOT NULL DEFAULT 1000000 CHECK (vip_min_net_payment_krw >= 0),
    vip_min_completed_orders INTEGER NOT NULL DEFAULT 10 CHECK (vip_min_completed_orders >= 0),
    updated_by BIGINT REFERENCES users(id),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE organization_auto_reply_intents (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    intent VARCHAR(40) NOT NULL CHECK (intent IN ('SHIPPING_STATUS', 'POLICY_QUESTION')),
    PRIMARY KEY (organization_id, intent)
);

CREATE TABLE customers (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    external_key VARCHAR(100) NOT NULL,
    name VARCHAR(80) NOT NULL,
    phone_masked VARCHAR(30),
    tier VARCHAR(20) NOT NULL DEFAULT 'STANDARD' CHECK (tier IN ('STANDARD', 'VIP')),
    automation_excluded BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, external_key),
    UNIQUE (id, organization_id)
);

CREATE TABLE conversations (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    related_conversation_id BIGINT,
    assigned_user_id BIGINT,
    subject VARCHAR(160) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'IN_PROGRESS' CHECK (status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
    priority VARCHAR(20) NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW', 'NORMAL', 'HIGH')),
    priority_source VARCHAR(30) CHECK (priority_source IN ('VIP', 'TEMPORAL_URGENCY', 'MANUAL')),
    priority_reason VARCHAR(300),
    automation_mode VARCHAR(30) NOT NULL DEFAULT 'AI_ALLOWED' CHECK (automation_mode IN ('AI_ALLOWED', 'HUMAN_REQUESTED', 'HUMAN_ONLY', 'AI_BLOCKED')),
    auto_reply_blocked BOOLEAN NOT NULL DEFAULT FALSE,
    wait_reason VARCHAR(300),
    snooze_until TIMESTAMPTZ,
    resolution_outcome VARCHAR(40) CHECK (resolution_outcome IN ('CONFIRMED_RESOLVED', 'ASSUMED_RESOLVED', 'ABANDONED_NO_RESPONSE', 'ESCALATED', 'FAILED')),
    version INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    CONSTRAINT fk_conversation_customer FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    CONSTRAINT fk_conversation_related FOREIGN KEY (related_conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    CONSTRAINT fk_conversation_assignee FOREIGN KEY (organization_id, assigned_user_id) REFERENCES organization_members(organization_id, user_id),
    CONSTRAINT chk_snoozed_context CHECK (status <> 'SNOOZED' OR (wait_reason IS NOT NULL AND snooze_until IS NOT NULL)),
    CONSTRAINT chk_closed_outcome CHECK (status <> 'CLOSED' OR resolution_outcome IS NOT NULL)
);

CREATE INDEX idx_conversations_org_status ON conversations(organization_id, status, updated_at DESC);
CREATE INDEX idx_conversations_customer ON conversations(organization_id, customer_id, created_at DESC);

CREATE TABLE messages (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    sender_type VARCHAR(20) NOT NULL CHECK (sender_type IN ('CUSTOMER', 'AGENT', 'SYSTEM')),
    sender_id BIGINT,
    generated_by VARCHAR(20) NOT NULL CHECK (generated_by IN ('HUMAN', 'AI')),
    is_internal BOOLEAN NOT NULL DEFAULT FALSE,
    body TEXT NOT NULL CHECK (length(trim(body)) > 0),
    deleted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_message_conversation FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

CREATE INDEX idx_messages_conversation ON messages(conversation_id, id);

CREATE TABLE conversation_status_history (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    reason VARCHAR(300) NOT NULL,
    actor_type VARCHAR(20) NOT NULL CHECK (actor_type IN ('CUSTOMER', 'USER', 'SYSTEM')),
    actor_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_status_history_conversation FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

CREATE TABLE task_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    status VARCHAR(30) NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'CANCELED', 'FAILED')),
    required BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_task_conversation FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

CREATE TABLE approvals (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_at TIMESTAMPTZ,
    CONSTRAINT fk_approval_conversation FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

CREATE TABLE audit_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id BIGINT NOT NULL,
    event_type VARCHAR(80) NOT NULL,
    actor_type VARCHAR(20) NOT NULL CHECK (actor_type IN ('CUSTOMER', 'USER', 'SYSTEM')),
    actor_id BIGINT,
    reason VARCHAR(300),
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_audit_aggregate ON audit_events(organization_id, aggregate_type, aggregate_id, id);

CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id BIGINT NOT NULL,
    event_type VARCHAR(80) NOT NULL,
    payload JSONB NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ
);

CREATE INDEX idx_outbox_unpublished ON outbox_events(occurred_at) WHERE published_at IS NULL;

CREATE OR REPLACE FUNCTION enforce_conversation_transition()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = NEW.status THEN
        RETURN NEW;
    END IF;

    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'CLOSED_CASE_IMMUTABLE';
    END IF;

    IF NOT (
        (OLD.status = 'IN_PROGRESS' AND NEW.status IN ('SNOOZED', 'RESOLVED')) OR
        (OLD.status = 'SNOOZED' AND NEW.status IN ('IN_PROGRESS', 'RESOLVED')) OR
        (OLD.status = 'RESOLVED' AND NEW.status IN ('IN_PROGRESS', 'CLOSED'))
    ) THEN
        RAISE EXCEPTION 'INVALID_CONVERSATION_TRANSITION: % -> %', OLD.status, NEW.status;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_conversation_transition
BEFORE UPDATE OF status ON conversations
FOR EACH ROW EXECUTE FUNCTION enforce_conversation_transition();

CREATE OR REPLACE FUNCTION prevent_closed_conversation_change()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'CLOSED_CASE_IMMUTABLE';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_closed_conversation_immutable
BEFORE UPDATE OR DELETE ON conversations
FOR EACH ROW EXECUTE FUNCTION prevent_closed_conversation_change();

INSERT INTO organizations(id, name) VALUES (1, 'RelayOps Demo');
INSERT INTO users(id, display_name) VALUES (1, '운영 관리자'), (2, '상담사');
INSERT INTO organization_members(organization_id, user_id, role) VALUES (1, 1, 'MANAGER'), (1, 2, 'AGENT');
INSERT INTO organization_settings(organization_id, updated_by) VALUES (1, 1);
INSERT INTO organization_auto_reply_intents(organization_id, intent) VALUES (1, 'SHIPPING_STATUS'), (1, 'POLICY_QUESTION');
INSERT INTO customers(id, organization_id, external_key, name, phone_masked) VALUES (1, 1, 'demo-customer-1', '김민지', '010-****-1234');

SELECT setval(pg_get_serial_sequence('organizations', 'id'), (SELECT MAX(id) FROM organizations));
SELECT setval(pg_get_serial_sequence('users', 'id'), (SELECT MAX(id) FROM users));
SELECT setval(pg_get_serial_sequence('customers', 'id'), (SELECT MAX(id) FROM customers));
