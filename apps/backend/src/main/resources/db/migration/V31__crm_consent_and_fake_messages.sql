-- 회복 메시지 FAKE 발송 첫 구현(부록 B-5, B-8 "회복 메시지 FAKE 발송 첫 구현"). 추가형 변경만 한다.

-- 동의 사건. 현재값은 원천 발생 시각이 가장 늦은 사건(같은 시각이면 철회 우선), 사건이 없으면 UNKNOWN.
CREATE TABLE crm_consent_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    channel TEXT NOT NULL CHECK (channel IN ('EMAIL')),
    purpose TEXT NOT NULL CHECK (purpose IN ('ADVERTISING')),
    status TEXT NOT NULL CHECK (status IN ('GRANTED', 'REVOKED')),
    source TEXT NOT NULL,
    source_event_id TEXT NOT NULL,
    source_occurred_at TIMESTAMPTZ NOT NULL,
    collected_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    evidence_ref TEXT,
    is_fake BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (organization_id, source, source_event_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    CHECK (status <> 'GRANTED' OR evidence_ref IS NOT NULL)
);
CREATE INDEX crm_consent_events_current ON crm_consent_events (organization_id, customer_id, channel, purpose, source_occurred_at DESC);

-- FAKE 채널 결과 지정(FAKE 전용). 행이 없으면 ACCEPTED.
CREATE TABLE crm_fake_channel_outcomes (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    outcome TEXT NOT NULL CHECK (outcome IN ('ACCEPTED', 'UNKNOWN', 'FAILED')),
    PRIMARY KEY (organization_id, customer_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);

-- 메시지 실행 시도. 같은 단계는 고정 키 하나.
CREATE TABLE crm_message_attempts (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    entry_id BIGINT NOT NULL,
    step INTEGER NOT NULL CHECK (step >= 1),
    channel TEXT NOT NULL CHECK (channel IN ('FAKE_EMAIL')),
    idempotency_key TEXT NOT NULL,
    template_key TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('SCHEDULED', 'ACCEPTED', 'SKIPPED', 'EXPIRED', 'UNKNOWN', 'FAILED')),
    reason TEXT,
    scheduled_at TIMESTAMPTZ,
    attempted_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    rendered_preview TEXT,
    is_fake BOOLEAN NOT NULL DEFAULT TRUE,
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, idempotency_key),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (organization_id, entry_id) REFERENCES crm_recovery_entries(organization_id, id),
    CHECK (status NOT IN ('SKIPPED', 'EXPIRED', 'FAILED') OR reason IS NOT NULL)
);

ALTER TABLE crm_recovery_entries DROP CONSTRAINT crm_recovery_entries_message_status_check;
ALTER TABLE crm_recovery_entries ADD CONSTRAINT crm_recovery_entries_message_status_check CHECK (message_status IN
    ('CHANNEL_NOT_ENABLED', 'NOT_APPLICABLE_CONTROL', 'WAITING_READY', 'SCHEDULED', 'ACCEPTED', 'SKIPPED', 'EXPIRED', 'UNKNOWN', 'FAILED'));
