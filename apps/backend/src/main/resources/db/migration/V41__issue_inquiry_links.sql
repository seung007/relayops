-- 흐름 메시지 뒤 문의를 기존 반복 문제의 근거로 잇기(부록 B-8 "기존 개선 계보 연결 첫 구현"). 추가형 변경만 한다.
CREATE TABLE issue_inquiry_links (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    issue_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    message_link_id BIGINT NOT NULL REFERENCES crm_conversation_message_links(id),
    linked_by BIGINT NOT NULL REFERENCES users(id),
    reason TEXT NOT NULL CHECK (length(trim(reason)) > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, issue_id, conversation_id),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX issue_inquiry_links_issue ON issue_inquiry_links (organization_id, issue_id);
