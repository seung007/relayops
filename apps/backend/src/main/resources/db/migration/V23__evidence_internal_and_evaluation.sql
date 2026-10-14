-- 단계 5b 남은 것: 내부 근거 3유형(설계 v6 D50, 용어 사전 INTERNAL_CASE·INTERNAL_METRIC·POLICY), 근거 연결,
-- 평가 환류(D51, AC-VOC-25·28). 설계 계획상 V20에 있던 표를 V23으로 더한다(구현에서 정함, 사용자 승인 대기). 모두 추가만.
ALTER TABLE evidence_items DROP CONSTRAINT IF EXISTS evidence_items_evidence_type_check;
ALTER TABLE evidence_items ADD CONSTRAINT evidence_items_evidence_type_check
    CHECK (evidence_type IN ('INTERNAL_CASE', 'INTERNAL_METRIC', 'POLICY', 'OFFICIAL_SOURCE', 'BENCHMARK', 'SIMILAR_CASE', 'VENDOR_CASE'));
ALTER TABLE evidence_items ALTER COLUMN url DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN collected_at DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN applicability DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN similarities DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN differences DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN side_effects DROP NOT NULL;
ALTER TABLE evidence_items ALTER COLUMN limitations DROP NOT NULL;
ALTER TABLE evidence_items ADD COLUMN internal_conversation_id BIGINT;
ALTER TABLE evidence_items ADD COLUMN internal_metric_code VARCHAR(60);
ALTER TABLE evidence_items ADD COLUMN policy_version_id BIGINT;
ALTER TABLE evidence_items ADD CONSTRAINT fk_evidence_conversation FOREIGN KEY (internal_conversation_id, organization_id) REFERENCES conversations(id, organization_id);
-- 외부 유형은 URL·수집일·적용 조건·4칸 필수, 내부 유형은 내부 참조 하나 필수(D50)
ALTER TABLE evidence_items ADD CONSTRAINT chk_evidence_kind CHECK (
    (evidence_type IN ('OFFICIAL_SOURCE', 'BENCHMARK', 'SIMILAR_CASE', 'VENDOR_CASE')
        AND url IS NOT NULL AND collected_at IS NOT NULL AND applicability IS NOT NULL
        AND similarities IS NOT NULL AND differences IS NOT NULL AND side_effects IS NOT NULL AND limitations IS NOT NULL)
    OR (evidence_type = 'INTERNAL_CASE' AND internal_conversation_id IS NOT NULL)
    OR (evidence_type = 'INTERNAL_METRIC' AND internal_metric_code IS NOT NULL)
    OR (evidence_type = 'POLICY' AND policy_version_id IS NOT NULL));

CREATE TABLE evaluation_case_candidates (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    source_id BIGINT NOT NULL,
    reason VARCHAR(30) NOT NULL CHECK (reason IN ('CORRECTION', 'HUMAN_ADDITION', 'AI_EVALUATION_ACTION')),
    action_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, source_id),
    UNIQUE (id, organization_id)
);

CREATE TABLE evaluation_candidate_decisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    candidate_id BIGINT NOT NULL UNIQUE,
    decision VARCHAR(20) NOT NULL CHECK (decision IN ('APPROVED', 'REJECTED')),
    reason VARCHAR(1000),
    masked_text TEXT,
    expected JSONB,
    decided_by BIGINT NOT NULL REFERENCES users(id),
    decided_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (candidate_id, organization_id) REFERENCES evaluation_case_candidates(id, organization_id)
);

CREATE TABLE evaluation_dataset_versions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    label VARCHAR(60) NOT NULL,
    item_count INTEGER NOT NULL,
    created_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, label),
    UNIQUE (id, organization_id)
);

CREATE TABLE evaluation_dataset_items (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    version_id BIGINT NOT NULL,
    candidate_id BIGINT NOT NULL,
    case_body JSONB NOT NULL,
    UNIQUE (version_id, candidate_id),
    FOREIGN KEY (version_id, organization_id) REFERENCES evaluation_dataset_versions(id, organization_id),
    FOREIGN KEY (candidate_id, organization_id) REFERENCES evaluation_case_candidates(id, organization_id)
);

CREATE TRIGGER trg_eval_candidates_append_only BEFORE UPDATE OR DELETE ON evaluation_case_candidates FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_eval_decisions_append_only BEFORE UPDATE OR DELETE ON evaluation_candidate_decisions FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_eval_versions_append_only BEFORE UPDATE OR DELETE ON evaluation_dataset_versions FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_eval_items_append_only BEFORE UPDATE OR DELETE ON evaluation_dataset_items FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
