-- MVP 2~3 구현 단계 4: 관측 고객 가치·RFM·세그먼트 (ADR-053, 설계 v6 D34~D36·D39·D40). 예측 CLV(D37·D38)는 보류.
-- 고객 가치는 처리 경로·승인·법정 기한·자동 전송에 쓰지 않는다(D40, AC-VOC-15).

CREATE TABLE customer_value_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    as_of TIMESTAMPTZ NOT NULL,
    input_from TIMESTAMPTZ,
    cutoff TIMESTAMPTZ NOT NULL,
    value_version VARCHAR(40) NOT NULL,
    segment_version VARCHAR(40) NOT NULL,
    recalculated_from BIGINT,
    input_fingerprint VARCHAR(64) NOT NULL,
    customer_count INTEGER NOT NULL,
    cost_missing_orders INTEGER NOT NULL,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id)
);

CREATE TABLE customer_value_snapshots (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    revenue BIGINT NOT NULL,
    cost BIGINT NOT NULL,
    contribution BIGINT NOT NULL,
    contribution_12m BIGINT NOT NULL,
    completed_orders INTEGER NOT NULL,
    cost_missing_orders INTEGER NOT NULL,
    recency_days INTEGER,
    frequency INTEGER,
    monetary BIGINT,
    r_score SMALLINT,
    f_score SMALLINT,
    m_score SMALLINT,
    UNIQUE (run_id, customer_id),
    FOREIGN KEY (run_id, organization_id) REFERENCES customer_value_runs(id, organization_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);

CREATE TABLE segment_memberships (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    segment VARCHAR(20) NOT NULL CHECK (segment IN ('HIGH_VALUE', 'AT_RISK', 'NEW', 'REGULAR')),
    UNIQUE (run_id, customer_id, segment),
    FOREIGN KEY (run_id, organization_id) REFERENCES customer_value_runs(id, organization_id)
);

CREATE TRIGGER trg_customer_value_runs_append_only BEFORE UPDATE OR DELETE ON customer_value_runs FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_customer_value_snapshots_append_only BEFORE UPDATE OR DELETE ON customer_value_snapshots FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_segment_memberships_append_only BEFORE UPDATE OR DELETE ON segment_memberships FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
