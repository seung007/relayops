-- MVP 2~3 구현 단계 5a 일부: 영향 분석·개선 제안·개정판·승인·과제·보고서 전달·검수 단계 (ADR-053·054, 설계 v6 D41~D44·D48·D56~D58)
-- 이번 범위 밖(2026-10-15 시간 제한): AI 초안 실행(improvement_draft_runs·인용 표), 결과 기록(improvement_outcomes), 작업 의견, 계보 API

ALTER TABLE organization_settings
    ADD COLUMN outcome_maturation_days INTEGER NOT NULL DEFAULT 30 CHECK (outcome_maturation_days >= 0),
    ADD COLUMN feedback_target_recipients JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN report_review_stage SMALLINT NOT NULL DEFAULT 1 CHECK (report_review_stage IN (1, 2, 3)),
    ADD COLUMN report_review_thresholds JSONB NOT NULL DEFAULT '{}'::jsonb;

CREATE TABLE issue_value_impacts (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    issue_id BIGINT NOT NULL,
    as_of TIMESTAMPTZ NOT NULL,
    value_run_id BIGINT,
    drivers VARCHAR(30)[] NOT NULL,
    expected_effect VARCHAR(1000) NOT NULL,
    verification_metric_code VARCHAR(40) NOT NULL,
    comparison JSONB NOT NULL,
    created_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (value_run_id, organization_id) REFERENCES customer_value_runs(id, organization_id)
);

CREATE TABLE improvement_proposals (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    issue_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'REJECTED')),
    supersedes_proposal_id BIGINT,
    approval_requested_by BIGINT REFERENCES users(id),
    approval_requested_at TIMESTAMPTZ,
    decided_by BIGINT REFERENCES users(id),
    decided_at TIMESTAMPTZ,
    decision_reason VARCHAR(1000),
    created_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (supersedes_proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id)
);

CREATE FUNCTION check_proposal_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'improvement_proposals are append-only'; END IF;
    IF NEW.issue_id <> OLD.issue_id OR NEW.supersedes_proposal_id IS DISTINCT FROM OLD.supersedes_proposal_id THEN
        RAISE EXCEPTION 'proposal key is immutable';
    END IF;
    IF NEW.status <> OLD.status AND NOT (OLD.status = 'DRAFT' AND NEW.status IN ('APPROVED', 'REJECTED')) THEN
        RAISE EXCEPTION 'invalid proposal transition % -> %', OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_proposals_transition BEFORE UPDATE OR DELETE ON improvement_proposals FOR EACH ROW EXECUTE FUNCTION check_proposal_transition();

CREATE TABLE improvement_proposal_revisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    proposal_id BIGINT NOT NULL,
    origin VARCHAR(10) NOT NULL CHECK (origin IN ('HUMAN', 'AI')),
    problem VARCHAR(2000) NOT NULL,
    scope VARCHAR(2000) NOT NULL,
    root_cause_hypothesis VARCHAR(2000) NOT NULL,
    proposed_action VARCHAR(2000) NOT NULL,
    ltv_drivers VARCHAR(30)[] NOT NULL,
    business_impact_hypothesis VARCHAR(2000) NOT NULL,
    metric_code VARCHAR(40) NOT NULL,
    impact_analysis_id BIGINT,
    created_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id),
    FOREIGN KEY (impact_analysis_id, organization_id) REFERENCES issue_value_impacts(id, organization_id)
);

CREATE TABLE improvement_actions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    proposal_id BIGINT NOT NULL UNIQUE,
    revision_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PLANNED', 'IN_PROGRESS', 'MEASURING', 'COMPLETED', 'CANCELED')),
    owner_id BIGINT NOT NULL REFERENCES users(id),
    primary_target VARCHAR(30) NOT NULL CHECK (primary_target IN ('PRODUCT', 'LOGISTICS', 'SERVICE_PROCESS', 'SUPPORT_POLICY', 'AI_EVALUATION')),
    secondary_targets VARCHAR(30)[] NOT NULL,
    metric_code VARCHAR(40) NOT NULL,
    period_days INTEGER NOT NULL CHECK (period_days BETWEEN 28 AND 90),
    measure_from TIMESTAMPTZ NOT NULL,
    approved_as_of TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id),
    FOREIGN KEY (revision_id, organization_id) REFERENCES improvement_proposal_revisions(id, organization_id)
);

CREATE TABLE improvement_action_history (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    action_id BIGINT NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    reason VARCHAR(1000),
    changed_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (action_id, organization_id) REFERENCES improvement_actions(id, organization_id)
);

CREATE TABLE improvement_report_deliveries (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    proposal_id BIGINT NOT NULL,
    revision_id BIGINT NOT NULL,
    target VARCHAR(30) NOT NULL,
    recipient JSONB NOT NULL,
    format VARCHAR(10) NOT NULL CHECK (format IN ('IN_APP', 'EXPORT')),
    delivered_by BIGINT NOT NULL REFERENCES users(id),
    delivered_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (proposal_id, organization_id) REFERENCES improvement_proposals(id, organization_id),
    FOREIGN KEY (revision_id, organization_id) REFERENCES improvement_proposal_revisions(id, organization_id)
);

CREATE TABLE report_review_stage_changes (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    from_stage SMALLINT NOT NULL,
    to_stage SMALLINT NOT NULL,
    reason VARCHAR(1000),
    changed_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TRIGGER trg_issue_value_impacts_append_only BEFORE UPDATE OR DELETE ON issue_value_impacts FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_proposal_revisions_append_only BEFORE UPDATE OR DELETE ON improvement_proposal_revisions FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_action_history_append_only BEFORE UPDATE OR DELETE ON improvement_action_history FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_report_deliveries_append_only BEFORE UPDATE OR DELETE ON improvement_report_deliveries FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_review_stage_changes_append_only BEFORE UPDATE OR DELETE ON report_review_stage_changes FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
