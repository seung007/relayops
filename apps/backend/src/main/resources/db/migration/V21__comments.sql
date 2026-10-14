-- 작업 의견(댓글, 설계 v6 D45, CONTRACTS 10.2 단계 3·5a 행, 10.8.4 P4). 설계 계획상 V17·V19에 있던 표를
-- 구현 순서 때문에 V21로 더한다(마이그레이션 번호는 구현에서 정함, 사용자 승인 대기). 추가만.
CREATE TABLE comments (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    target_type VARCHAR(20) NOT NULL CHECK (target_type IN ('ISSUE', 'PROPOSAL', 'ACTION')),
    issue_id BIGINT,
    proposal_id BIGINT,
    action_id BIGINT,
    body VARCHAR(4000) NOT NULL,
    on_behalf_of_target VARCHAR(30) CHECK (on_behalf_of_target IN ('PRODUCT', 'LOGISTICS', 'SERVICE_PROCESS', 'SUPPORT_POLICY', 'AI_EVALUATION')),
    author_id BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((target_type = 'ISSUE') = (issue_id IS NOT NULL) AND (target_type = 'PROPOSAL') = (proposal_id IS NOT NULL)
           AND (target_type = 'ACTION') = (action_id IS NOT NULL)),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id),
    FOREIGN KEY (action_id, organization_id) REFERENCES improvement_actions(id, organization_id)
);
CREATE INDEX idx_comments_target ON comments (organization_id, target_type, issue_id, proposal_id, action_id, id);
CREATE TRIGGER trg_comments_append_only BEFORE UPDATE OR DELETE ON comments FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
