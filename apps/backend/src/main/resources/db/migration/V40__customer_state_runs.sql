-- 생애 단계 계산 실행·결과·이동과 과거 날짜 정정(설계서 2부 6장, 3부 2장 customer_state_runs·customer_state_values·customer_stage_transitions,
-- 부록 B-8 "과거 날짜 정정 실행 첫 구현"). 추가형 변경만 한다.
CREATE TABLE crm_state_corrections (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    from_date DATE NOT NULL,
    to_date DATE NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    status TEXT NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    reason TEXT NOT NULL,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMPTZ,
    UNIQUE (organization_id, revision),
    CHECK (from_date <= to_date)
);

CREATE TABLE customer_state_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    job_run_id BIGINT NOT NULL UNIQUE,
    basis_date DATE NOT NULL,
    purpose TEXT NOT NULL CHECK (purpose IN ('SCHEDULED', 'CORRECTION')),
    revision INTEGER NOT NULL,
    correction_id BIGINT REFERENCES crm_state_corrections(id),
    settings_version_id BIGINT NOT NULL,
    input_watermark BIGINT NOT NULL,
    as_of_at TIMESTAMPTZ NOT NULL,
    row_count INTEGER,
    result_hash TEXT,
    published_at TIMESTAMPTZ,
    UNIQUE (organization_id, id),
    FOREIGN KEY (organization_id, job_run_id) REFERENCES job_runs(organization_id, id)
);

CREATE TABLE customer_state_values (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    state_run_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    stage TEXT,
    reason_code TEXT NOT NULL,
    order_count INTEGER NOT NULL CHECK (order_count >= 0),
    last_purchase_date DATE,
    cycle_days INTEGER NOT NULL CHECK (cycle_days >= 7),
    cycle_source TEXT NOT NULL,
    PRIMARY KEY (organization_id, state_run_id, customer_id),
    FOREIGN KEY (organization_id, state_run_id) REFERENCES customer_state_runs(organization_id, id)
);

CREATE TABLE customer_stage_transitions (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    state_run_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    previous_stage TEXT,
    next_stage TEXT,
    previous_run_id BIGINT,
    basis_date DATE NOT NULL,
    PRIMARY KEY (organization_id, state_run_id, customer_id),
    FOREIGN KEY (organization_id, state_run_id) REFERENCES customer_state_runs(organization_id, id)
);

-- 기준일마다 활성 결과 하나. 정정은 새 run을 만들고 포인터만 바꾸며 옛 run은 남는다.
CREATE TABLE crm_state_active_runs (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    basis_date DATE NOT NULL,
    state_run_id BIGINT NOT NULL,
    switched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (organization_id, basis_date),
    FOREIGN KEY (organization_id, state_run_id) REFERENCES customer_state_runs(organization_id, id)
);
