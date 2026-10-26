-- 고객 해결 확인 첫 구현(부록 B-8 "고객 해결 확인·37일 결과 첫 구현", 데이터 계약 recovery_confirmation_events). 추가형 변경만 한다.
ALTER TABLE crm_recovery_entries ADD COLUMN first_confirmed_at TIMESTAMPTZ;

-- 진입마다 토큰 1개. 원문은 저장하지 않고 sha256만 둔다.
CREATE TABLE crm_recovery_tokens (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    entry_id BIGINT NOT NULL,
    token_sha256 TEXT NOT NULL UNIQUE,
    basis_revision INTEGER NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, entry_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (organization_id, entry_id) REFERENCES crm_recovery_entries(organization_id, id)
);

CREATE TABLE recovery_confirmation_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    entry_id BIGINT NOT NULL,
    basis_revision INTEGER NOT NULL,
    conversation_ids BIGINT[] NOT NULL,
    answer TEXT NOT NULL CHECK (answer IN ('RESOLVED', 'NOT_RESOLVED')),
    idempotency_key TEXT NOT NULL,
    request_sha256 TEXT NOT NULL,
    proof_ref TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, entry_id, idempotency_key),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (organization_id, entry_id) REFERENCES crm_recovery_entries(organization_id, id)
);

CREATE FUNCTION prevent_recovery_confirmation_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'recovery_confirmation_events is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER recovery_confirmation_events_append_only
    BEFORE UPDATE OR DELETE ON recovery_confirmation_events
    FOR EACH ROW EXECUTE FUNCTION prevent_recovery_confirmation_change();
