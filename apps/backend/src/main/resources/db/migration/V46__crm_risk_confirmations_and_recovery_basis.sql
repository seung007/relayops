-- 직원 확인 위험 근거·회복 근거 revision·회차별 확인 토큰·대조군 공통 확인 판정(부록 B-8 "직원 확인 위험 근거와 회복 근거 갱신 첫 구현").
-- 추가형 변경만 한다. V44·V45와 그 이전 파일은 고치지 않는다.

-- 위험 근거 사건에 원천 판(확인한 원천의 판 표식)을 더한다. 직원 확인 근거는 무엇을 보고 확정했는지 남긴다.
ALTER TABLE crm_risk_evidence_events ADD COLUMN source_revision TEXT;

-- 회복 진입의 근거 상담 집합 이력. 진입 행의 basis_conversation_ids·basis_revision은 현재 판이고, 판마다 행을 남긴다(덮어쓰지 않음).
CREATE TABLE crm_recovery_basis_revisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    entry_id BIGINT NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    conversation_ids BIGINT[] NOT NULL,
    added_conversation_ids BIGINT[] NOT NULL,
    reason TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, entry_id, revision),
    FOREIGN KEY (organization_id, entry_id) REFERENCES crm_recovery_entries(organization_id, id)
);

INSERT INTO crm_recovery_basis_revisions(organization_id, entry_id, revision, conversation_ids, added_conversation_ids, reason, created_at)
SELECT organization_id, id, basis_revision, basis_conversation_ids, basis_conversation_ids, 'ENTRY_CREATED', entered_at
FROM crm_recovery_entries;

CREATE FUNCTION prevent_recovery_basis_revision_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'crm_recovery_basis_revisions is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER crm_recovery_basis_revisions_append_only
    BEFORE UPDATE OR DELETE ON crm_recovery_basis_revisions
    FOR EACH ROW EXECUTE FUNCTION prevent_recovery_basis_revision_change();

-- 확인 토큰을 진입마다 1개에서 (진입, 근거 판)마다 1개로 넓힌다. 처음 토큰을 쓴 뒤 추가된 근거를 확인할 새 범위를 위해서다.
ALTER TABLE crm_recovery_tokens DROP CONSTRAINT crm_recovery_tokens_organization_id_entry_id_key;
ALTER TABLE crm_recovery_tokens ADD CONSTRAINT crm_recovery_tokens_entry_revision_key UNIQUE (organization_id, entry_id, basis_revision);

-- 대조군의 공통 확인 판정. 발송군이 메시지 검사에서 받는 판정(동의·주의 표시·기한)을 같은 시점에 한 번만 정한다.
ALTER TABLE crm_recovery_entries ADD COLUMN control_gate_status TEXT
    CHECK (control_gate_status IN ('PASSED', 'SKIPPED', 'EXPIRED'));
ALTER TABLE crm_recovery_entries ADD COLUMN control_gate_reason TEXT;
ALTER TABLE crm_recovery_entries ADD CONSTRAINT crm_recovery_entries_control_gate_group
    CHECK (control_gate_status IS NULL OR experiment_group = 'CONTROL');
