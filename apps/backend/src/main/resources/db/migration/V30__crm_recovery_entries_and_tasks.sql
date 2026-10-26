-- 회복 진입과 확인 작업 첫 구현(설계서 2부 4장, 부록 B-8 "회복 진입·확인 작업 첫 구현"). 추가형 변경만 한다.

ALTER TABLE organization_settings ADD COLUMN recovery_wait_days INTEGER NOT NULL DEFAULT 7 CHECK (recovery_wait_days BETWEEN 1 AND 30);
ALTER TABLE organization_settings ADD COLUMN recovery_control_percent INTEGER NOT NULL DEFAULT 10 CHECK (recovery_control_percent BETWEEN 1 AND 15);

-- 위험 구간마다 진입 1개. 근거 상담 집합·실험 배정·대기 기한은 진입 때 고정한다.
CREATE TABLE crm_recovery_entries (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    episode_start DATE NOT NULL,
    entered_at TIMESTAMPTZ NOT NULL,
    experiment_group TEXT NOT NULL CHECK (experiment_group IN ('TREATMENT', 'CONTROL')),
    basis_conversation_ids BIGINT[] NOT NULL,
    basis_revision INTEGER NOT NULL DEFAULT 1 CHECK (basis_revision >= 1),
    wait_until TIMESTAMPTZ NOT NULL,
    auto_step_status TEXT NOT NULL DEFAULT 'WAITING' CHECK (auto_step_status IN ('WAITING', 'READY', 'EXPIRED')),
    send_basis_at TIMESTAMPTZ,
    send_expires_at TIMESTAMPTZ,
    message_status TEXT NOT NULL CHECK (message_status IN ('CHANNEL_NOT_ENABLED', 'NOT_APPLICABLE_CONTROL')),
    settings_version_id BIGINT NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, customer_id, episode_start),
    UNIQUE (organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    CHECK (wait_until > entered_at),
    CHECK ((send_basis_at IS NULL) = (send_expires_at IS NULL)),
    CHECK (auto_step_status <> 'READY' OR send_basis_at IS NOT NULL),
    CHECK ((experiment_group = 'CONTROL') = (message_status = 'NOT_APPLICABLE_CONTROL'))
);

-- 사람 작업. 실행 시도 표와 분리한다(설계서 7부 3장 "사람 작업 표와 실행 표 분리").
CREATE TABLE crm_tasks (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    entry_id BIGINT,
    kind TEXT NOT NULL CHECK (kind IN ('RECOVERY_CHECK', 'SEVERE_REVIEW')),
    reason_code TEXT NOT NULL,
    source_ref TEXT,
    escalated_role TEXT CHECK (escalated_role IN ('MANAGER')),
    status TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'DONE', 'CANCELLED')),
    assignee_user_id BIGINT,
    due_at TIMESTAMPTZ NOT NULL,
    resolution_code TEXT,
    note TEXT,
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (organization_id, entry_id) REFERENCES crm_recovery_entries(organization_id, id),
    FOREIGN KEY (organization_id, assignee_user_id) REFERENCES organization_members(organization_id, user_id),
    CHECK (status <> 'IN_PROGRESS' OR assignee_user_id IS NOT NULL),
    CHECK (status <> 'DONE' OR (resolution_code IS NOT NULL AND note IS NOT NULL)),
    CHECK (status <> 'CANCELLED' OR note IS NOT NULL),
    CHECK (kind <> 'RECOVERY_CHECK' OR entry_id IS NOT NULL),
    CHECK (kind <> 'SEVERE_REVIEW' OR source_ref IS NOT NULL)
);
CREATE UNIQUE INDEX crm_tasks_one_per_entry ON crm_tasks (organization_id, kind, entry_id) WHERE entry_id IS NOT NULL;
CREATE UNIQUE INDEX crm_tasks_one_per_source ON crm_tasks (organization_id, kind, source_ref) WHERE source_ref IS NOT NULL;
CREATE INDEX crm_tasks_queue ON crm_tasks (organization_id, status, due_at);
CREATE INDEX crm_tasks_assignee ON crm_tasks (organization_id, assignee_user_id, status);
