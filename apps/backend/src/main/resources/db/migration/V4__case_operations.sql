ALTER TABLE organization_settings
    ADD COLUMN organization_timezone VARCHAR(80) NOT NULL DEFAULT 'Asia/Seoul',
    ADD COLUMN business_start TIME NOT NULL DEFAULT '09:00',
    ADD COLUMN business_end TIME NOT NULL DEFAULT '18:00',
    ADD COLUMN first_human_response_target_minutes INTEGER NOT NULL DEFAULT 60 CHECK (first_human_response_target_minutes > 0),
    ADD COLUMN customer_information_wait_hours INTEGER NOT NULL DEFAULT 48 CHECK (customer_information_wait_hours > 0),
    ADD CONSTRAINT chk_business_hours CHECK (business_end > business_start);

ALTER TABLE organization_members
    ADD COLUMN available_for_assignment BOOLEAN NOT NULL DEFAULT TRUE;

ALTER TABLE conversations
    ADD COLUMN next_actor VARCHAR(20) NOT NULL DEFAULT 'TEAM_LEAD'
        CHECK (next_actor IN ('AI', 'CUSTOMER', 'AGENT', 'TEAM_LEAD', 'SYSTEM')),
    ADD COLUMN next_response_due_at TIMESTAMPTZ,
    ADD COLUMN assigned_at TIMESTAMPTZ,
    ADD COLUMN assigned_by BIGINT,
    ADD CONSTRAINT fk_conversation_assigner
        FOREIGN KEY (organization_id, assigned_by) REFERENCES organization_members(organization_id, user_id);

CREATE TABLE organization_business_calendar (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    business_date DATE NOT NULL,
    is_open BOOLEAN NOT NULL,
    reason VARCHAR(160),
    PRIMARY KEY (organization_id, business_date)
);

CREATE TABLE conversation_assignment_history (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    from_user_id BIGINT,
    to_user_id BIGINT,
    assigned_by BIGINT NOT NULL,
    reason VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, assigned_by) REFERENCES organization_members(organization_id, user_id)
);

CREATE TABLE conversation_reads (
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    last_read_message_id BIGINT NOT NULL,
    read_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (organization_id, conversation_id, user_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, user_id) REFERENCES organization_members(organization_id, user_id),
    FOREIGN KEY (last_read_message_id) REFERENCES messages(id)
);

ALTER TABLE messages ADD COLUMN edited_at TIMESTAMPTZ;

CREATE TABLE customer_satisfaction_responses (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    score INTEGER NOT NULL CHECK (score BETWEEN 1 AND 5),
    comment VARCHAR(1000),
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, conversation_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);

CREATE INDEX idx_conversation_reads_user ON conversation_reads(organization_id, user_id, conversation_id);
CREATE INDEX idx_conversation_assignment_history_case ON conversation_assignment_history(organization_id, conversation_id, id);
CREATE INDEX idx_conversations_queue ON conversations(organization_id, status, next_response_due_at, updated_at);

UPDATE users SET display_name = '팀장' WHERE id = 1 AND display_name = '운영 관리자';

UPDATE policy_documents
SET title = '출고 전 주문 취소 정책'
WHERE organization_id = 1 AND title = 'Demo cancellation policy';

UPDATE policy_versions
SET body = '출고 전 결제 완료 주문은 담당자 승인 후 전체 취소할 수 있습니다.'
WHERE organization_id = 1 AND policy_id IN (
    SELECT id FROM policy_documents WHERE organization_id = 1 AND title = '출고 전 주문 취소 정책'
);

INSERT INTO policy_documents(organization_id, title)
VALUES (1, '배송 조회 정책');

INSERT INTO policy_versions(
    organization_id, policy_id, version, status, effective_from, allows_cancellation, body
)
SELECT 1, id, 1, 'APPROVED', '2026-01-01T00:00:00Z', FALSE,
       '배송 중인 주문은 택배사와 송장번호, 현재 배송 상태를 확인해 고객에게 안내합니다.'
FROM policy_documents
WHERE organization_id = 1 AND title = '배송 조회 정책';

INSERT INTO policy_index_entries(organization_id, policy_version_id, index_version, status)
SELECT organization_id, id, 'policy-index-v1', 'ACTIVE'
FROM policy_versions
WHERE organization_id = 1
  AND policy_id IN (
      SELECT id FROM policy_documents WHERE organization_id = 1 AND title = '배송 조회 정책'
  );
