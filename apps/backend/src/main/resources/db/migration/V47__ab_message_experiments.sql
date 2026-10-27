-- 문구 A/B(설계서 2부 5장 "문구·혜택 A/B", 3부 6장 표 이름 ab_experiments·ab_variants·ab_decisions). 추가형 변경만 한다.

CREATE FUNCTION crm_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END; $$ LANGUAGE plpgsql;

-- 실험: 회사·흐름마다 진행 중 하나. 모집 기한은 시작 + recruit_days(회사값, 시작 14일).
CREATE TABLE ab_experiments (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL CHECK (flow_key IN ('CONSUMABLE_REORDER_V1')),
    status TEXT NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING', 'DECIDED')),
    default_variant TEXT NOT NULL DEFAULT 'A' CHECK (default_variant IN ('A', 'B')),
    recruit_days INTEGER NOT NULL CHECK (recruit_days BETWEEN 1 AND 90),
    started_at TIMESTAMPTZ NOT NULL,
    recruit_until TIMESTAMPTZ NOT NULL,
    reason TEXT NOT NULL,
    created_by BIGINT NOT NULL REFERENCES users(id),
    last_evaluated_at TIMESTAMPTZ,
    last_observation JSONB,
    decided_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 0,
    UNIQUE (organization_id, id),
    CHECK (recruit_until > started_at),
    CHECK ((status = 'DECIDED') = (decided_at IS NOT NULL))
);
CREATE UNIQUE INDEX ab_experiments_one_running ON ab_experiments (organization_id, flow_key) WHERE status = 'RUNNING';

-- 변형: 첫 버전은 2개. A는 시작할 때의 기본 문구.
CREATE TABLE ab_variants (
    organization_id BIGINT NOT NULL,
    experiment_id BIGINT NOT NULL,
    variant_key TEXT NOT NULL CHECK (variant_key IN ('A', 'B')),
    template_key TEXT NOT NULL,
    PRIMARY KEY (experiment_id, variant_key),
    FOREIGN KEY (organization_id, experiment_id) REFERENCES ab_experiments(organization_id, id)
);
CREATE TRIGGER ab_variants_no_change BEFORE UPDATE OR DELETE ON ab_variants FOR EACH ROW EXECUTE FUNCTION crm_append_only();

-- 판정: 실험마다 최종 한 번(조건 충족 승자 / 기한 종료 관측값 / 기본 유지). 도중 관측은 실험 행의 last_observation에만.
CREATE TABLE ab_decisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    experiment_id BIGINT NOT NULL UNIQUE,
    kind TEXT NOT NULL CHECK (kind IN ('WINNER_SIGNIFICANT', 'DEADLINE_OBSERVED', 'KEEP_DEFAULT')),
    winner_variant TEXT CHECK (winner_variant IN ('A', 'B')),
    template_key TEXT,
    win_probability_b DOUBLE PRECISION,
    overlap DOUBLE PRECISION,
    observation JSONB NOT NULL,
    reason TEXT NOT NULL,
    job_run_id BIGINT,
    decided_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (organization_id, experiment_id) REFERENCES ab_experiments(organization_id, id),
    CHECK (kind = 'KEEP_DEFAULT' OR winner_variant IS NOT NULL)
);
CREATE TRIGGER ab_decisions_no_change BEFORE UPDATE OR DELETE ON ab_decisions FOR EACH ROW EXECUTE FUNCTION crm_append_only();

-- 흐름 기본 문구 판. 판정이 기본을 바꿀 때만 새 판. 판이 없으면 처음 문구(CONSUMABLE_REORDER_V1).
CREATE TABLE crm_flow_message_versions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    template_key TEXT NOT NULL,
    decision_id BIGINT REFERENCES ab_decisions(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (organization_id, flow_key, version)
);
CREATE TRIGGER crm_flow_message_versions_no_change BEFORE UPDATE OR DELETE ON crm_flow_message_versions
    FOR EACH ROW EXECUTE FUNCTION crm_append_only();

-- 진입 때 문구·판·변형을 고정한다(진행 중 진입은 새 기본으로 바뀌지 않음). 표본은 실험 안 고객의 첫 진입 1건.
ALTER TABLE crm_flow_enrollments ADD COLUMN message_template_key TEXT;
ALTER TABLE crm_flow_enrollments ADD COLUMN message_version INTEGER;
ALTER TABLE crm_flow_enrollments ADD COLUMN ab_experiment_id BIGINT;
ALTER TABLE crm_flow_enrollments ADD COLUMN ab_variant TEXT CHECK (ab_variant IN ('A', 'B'));
ALTER TABLE crm_flow_enrollments ADD COLUMN ab_sample BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE crm_flow_enrollments ADD CONSTRAINT crm_flow_enrollments_ab_fk
    FOREIGN KEY (organization_id, ab_experiment_id) REFERENCES ab_experiments(organization_id, id);
ALTER TABLE crm_flow_enrollments ADD CONSTRAINT crm_flow_enrollments_ab_pair CHECK ((ab_experiment_id IS NULL) = (ab_variant IS NULL));
ALTER TABLE crm_flow_enrollments ADD CONSTRAINT crm_flow_enrollments_ab_sample_treatment
    CHECK (NOT ab_sample OR (ab_experiment_id IS NOT NULL AND experiment_group = 'TREATMENT'));
CREATE UNIQUE INDEX crm_flow_enrollments_ab_one_sample ON crm_flow_enrollments (organization_id, ab_experiment_id, customer_id) WHERE ab_sample;
