-- 단계 5a 남은 것: AI 개선 제안 초안 실행(D42), 개정판 인용(D49 연결 테이블), 결과 기록(D46·D47)
-- 설계 계획상 V19에 있던 표를 구현 순서 때문에 V22로 더한다(구현에서 정함, 사용자 승인 대기). 모두 추가만.
CREATE TABLE improvement_draft_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    issue_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED')),
    failure_reason VARCHAR(60),
    provider VARCHAR(40),
    model VARCHAR(80),
    prompt_version VARCHAR(60),
    proposal_id BIGINT,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id)
);

CREATE TABLE proposal_revision_citations (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    revision_id BIGINT NOT NULL,
    observation_id BIGINT,
    evidence_id BIGINT,
    CHECK ((observation_id IS NULL) <> (evidence_id IS NULL)),
    FOREIGN KEY (revision_id, organization_id) REFERENCES improvement_proposal_revisions(id, organization_id),
    FOREIGN KEY (evidence_id, organization_id) REFERENCES evidence_items(id, organization_id)
);

CREATE TABLE improvement_outcomes (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    action_id BIGINT NOT NULL,
    as_of TIMESTAMPTZ NOT NULL,
    cutoff TIMESTAMPTZ NOT NULL,
    metric_code VARCHAR(40) NOT NULL,
    baseline_from TIMESTAMPTZ NOT NULL,
    baseline_to TIMESTAMPTZ NOT NULL,
    measure_from TIMESTAMPTZ NOT NULL,
    measure_to TIMESTAMPTZ NOT NULL,
    maturation_days INTEGER NOT NULL,
    baseline_numerator NUMERIC NOT NULL,
    baseline_denominator NUMERIC NOT NULL,
    baseline_value NUMERIC NOT NULL,
    result_numerator NUMERIC NOT NULL,
    result_denominator NUMERIC NOT NULL,
    result_value NUMERIC NOT NULL,
    baseline_unlinked_ratio NUMERIC,
    result_unlinked_ratio NUMERIC,
    external_factors VARCHAR(2000) NOT NULL,
    limitations VARCHAR(2000) NOT NULL,
    interpretation VARCHAR(30) NOT NULL DEFAULT 'BEFORE_AFTER_ONLY' CHECK (interpretation = 'BEFORE_AFTER_ONLY'),
    derivation_version VARCHAR(60) NOT NULL,
    recorded_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (action_id, organization_id) REFERENCES improvement_actions(id, organization_id)
);

CREATE TRIGGER trg_draft_runs_append_only BEFORE UPDATE OR DELETE ON improvement_draft_runs FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_revision_citations_append_only BEFORE UPDATE OR DELETE ON proposal_revision_citations FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_outcomes_append_only BEFORE UPDATE OR DELETE ON improvement_outcomes FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();

-- 검수 단계 자동 되돌림(D57)은 행위자 SYSTEM으로 남긴다
ALTER TABLE report_review_stage_changes ALTER COLUMN changed_by DROP NOT NULL;
ALTER TABLE report_review_stage_changes ADD COLUMN actor_type VARCHAR(10) NOT NULL DEFAULT 'USER' CHECK (actor_type IN ('USER', 'SYSTEM'));
ALTER TABLE report_review_stage_changes ADD CONSTRAINT chk_stage_change_actor CHECK ((actor_type = 'SYSTEM') = (changed_by IS NULL));
