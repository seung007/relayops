-- 작업 실행·시도(설계서 3부 2장 job_runs·job_attempts, 부록 B-8 "회복 평가 하루 실행 첫 구현"). 추가형 변경만 한다.
CREATE TABLE job_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    job_key TEXT NOT NULL,
    basis_date DATE NOT NULL,
    purpose TEXT NOT NULL CHECK (purpose IN ('SCHEDULED', 'CORRECTION', 'SIMULATION')),
    revision INTEGER NOT NULL CHECK (revision >= 0),
    settings_version_id BIGINT,
    input_watermark BIGINT NOT NULL DEFAULT 0,
    as_of_at TIMESTAMPTZ NOT NULL,
    status TEXT NOT NULL DEFAULT 'READY' CHECK (status IN ('READY', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    cursor JSONB NOT NULL DEFAULT '{}'::jsonb,
    processed_count INTEGER NOT NULL DEFAULT 0,
    heartbeat_at TIMESTAMPTZ,
    lease_owner TEXT,
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMPTZ,
    UNIQUE (organization_id, job_key, basis_date, purpose, revision),
    UNIQUE (organization_id, id),
    CHECK (purpose <> 'SCHEDULED' OR revision = 0),
    CHECK (status <> 'RUNNING' OR (lease_owner IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE TABLE job_attempts (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    job_run_id BIGINT NOT NULL,
    attempt_no INTEGER NOT NULL CHECK (attempt_no >= 1),
    started_by BIGINT REFERENCES users(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    result TEXT CHECK (result IN ('SUCCEEDED', 'FAILED', 'LEASE_LOST')),
    error_code TEXT,
    UNIQUE (organization_id, job_run_id, attempt_no),
    FOREIGN KEY (organization_id, job_run_id) REFERENCES job_runs(organization_id, id)
);
