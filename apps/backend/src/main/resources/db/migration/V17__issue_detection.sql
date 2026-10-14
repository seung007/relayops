-- MVP 2~3 구현 단계 3: 반복 문제 후보와 사람 검토 (ADR-053·ADR-056, 설계 v6 D27~D33, CONTRACTS 10.2·10.5)
-- 후보는 규칙으로만 만든다(AI 없음). 측정 전이므로 탐지 성능을 주장하지 않는다(ADR-056).

ALTER TABLE organization_settings
    ADD COLUMN issue_window_days INTEGER NOT NULL DEFAULT 28 CHECK (issue_window_days >= 1),
    ADD COLUMN issue_product_repeat_days INTEGER NOT NULL DEFAULT 56 CHECK (issue_product_repeat_days >= 1),
    ADD COLUMN issue_repeat_sources INTEGER NOT NULL DEFAULT 5 CHECK (issue_repeat_sources >= 1),
    ADD COLUMN issue_repeat_customers INTEGER NOT NULL DEFAULT 3 CHECK (issue_repeat_customers >= 1),
    ADD COLUMN issue_baseline_weeks INTEGER NOT NULL DEFAULT 26 CHECK (issue_baseline_weeks >= 1),
    ADD COLUMN issue_baseline_probability NUMERIC(8,6) NOT NULL DEFAULT 0.001 CHECK (issue_baseline_probability > 0 AND issue_baseline_probability < 1),
    ADD COLUMN issue_surge_days INTEGER NOT NULL DEFAULT 7 CHECK (issue_surge_days >= 1),
    ADD COLUMN issue_surge_sources INTEGER NOT NULL DEFAULT 4 CHECK (issue_surge_sources >= 1),
    ADD COLUMN issue_surge_customers INTEGER NOT NULL DEFAULT 3 CHECK (issue_surge_customers >= 1),
    ADD COLUMN issue_surge_multiplier NUMERIC(6,2) NOT NULL DEFAULT 2.0 CHECK (issue_surge_multiplier > 0),
    ADD COLUMN issue_surge_compare_weeks INTEGER NOT NULL DEFAULT 8 CHECK (issue_surge_compare_weeks >= 1),
    ADD COLUMN issue_high_sources INTEGER NOT NULL DEFAULT 2 CHECK (issue_high_sources >= 1),
    ADD COLUMN issue_critical_sources INTEGER NOT NULL DEFAULT 1 CHECK (issue_critical_sources >= 1);

CREATE TABLE issue_detection_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    as_of TIMESTAMPTZ NOT NULL,
    cutoff TIMESTAMPTZ NOT NULL,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    rule_settings JSONB NOT NULL,
    result JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id)
);

CREATE TABLE issues (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    subject_type VARCHAR(40) NOT NULL,
    attribute VARCHAR(60) NOT NULL,
    product_id BIGINT,
    title VARCHAR(200) NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('CANDIDATE', 'CONFIRMED', 'REJECTED', 'CLOSED')),
    rules VARCHAR(20)[] NOT NULL,
    created_run_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (created_run_id, organization_id) REFERENCES issue_detection_runs(id, organization_id),
    FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id)
);
-- 열린 Issue(CANDIDATE·CONFIRMED)는 키당 하나(D30)
CREATE UNIQUE INDEX uq_issues_open_key ON issues (organization_id, subject_type, attribute, product_id) NULLS NOT DISTINCT
    WHERE status IN ('CANDIDATE', 'CONFIRMED');

CREATE TABLE issue_status_history (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    issue_id BIGINT NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    reason VARCHAR(500),
    decided_as_of TIMESTAMPTZ,
    decided_by BIGINT REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id)
);

-- 상태 전이: CANDIDATE→CONFIRMED·REJECTED, CONFIRMED→CLOSED. 키·제목은 바꾸지 않는다(D31)
CREATE FUNCTION check_issue_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'issues are append-only';
    END IF;
    IF NEW.subject_type <> OLD.subject_type OR NEW.attribute <> OLD.attribute OR NEW.product_id IS DISTINCT FROM OLD.product_id
       OR NEW.created_run_id <> OLD.created_run_id THEN
        RAISE EXCEPTION 'issue key is immutable';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'CANDIDATE' AND NEW.status IN ('CONFIRMED', 'REJECTED')) OR
        (OLD.status = 'CONFIRMED' AND NEW.status = 'CLOSED')) THEN
        RAISE EXCEPTION 'invalid issue transition % -> %', OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_issues_transition BEFORE UPDATE OR DELETE ON issues FOR EACH ROW EXECUTE FUNCTION check_issue_transition();

CREATE TABLE issue_detection_hits (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    issue_id BIGINT NOT NULL,
    rules VARCHAR(20)[] NOT NULL,
    source_count INTEGER NOT NULL,
    customer_count INTEGER NOT NULL,
    created BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (run_id, organization_id) REFERENCES issue_detection_runs(id, organization_id),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id)
);

CREATE TABLE issue_observation_links (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    issue_id BIGINT NOT NULL,
    observation_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (issue_id, observation_id),
    FOREIGN KEY (issue_id, organization_id) REFERENCES issues(id, organization_id),
    FOREIGN KEY (run_id, organization_id) REFERENCES issue_detection_runs(id, organization_id)
);

CREATE TRIGGER trg_issue_detection_runs_append_only BEFORE UPDATE OR DELETE ON issue_detection_runs FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_issue_status_history_append_only BEFORE UPDATE OR DELETE ON issue_status_history FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_issue_detection_hits_append_only BEFORE UPDATE OR DELETE ON issue_detection_hits FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_issue_observation_links_append_only BEFORE UPDATE OR DELETE ON issue_observation_links FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
