-- 흐름 메시지 → 문의 연결 첫 구현(부록 B-8 "흐름 메시지 → 문의 연결 첫 구현"). 추가형 변경만 한다.
CREATE TABLE crm_conversation_message_links (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    message_attempt_id BIGINT NOT NULL REFERENCES crm_message_attempts(id),
    enrollment_id BIGINT NOT NULL,
    step INTEGER NOT NULL,
    basis TEXT NOT NULL CHECK (basis IN ('STAFF_CONFIRMED', 'MESSAGE_LINK_TOKEN')),
    linked_by BIGINT REFERENCES users(id),
    reason TEXT NOT NULL,
    linked_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, conversation_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, enrollment_id) REFERENCES crm_flow_enrollments(organization_id, id),
    CHECK (basis <> 'STAFF_CONFIRMED' OR linked_by IS NOT NULL)
);
