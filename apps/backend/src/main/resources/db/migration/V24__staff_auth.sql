-- F0 직원 로그인(설계서 부록 B-4·B-7, 3부 1장). 추가형 변경만 한다. V1~V23과 기존 행은 고치지 않는다.

-- ── 직원 로그인 정보 ─────────────────────────────────────────────
-- 기존 직원은 이메일이 없어 로그인할 수 없다(로그인 정보는 초대·시드로만 넣는다). 원문 비밀번호는 저장하지 않는다.
ALTER TABLE users ADD COLUMN email_normalized TEXT;
ALTER TABLE users ADD COLUMN password_hash TEXT;
ALTER TABLE users ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE users ADD COLUMN credentials_changed_at TIMESTAMPTZ;
ALTER TABLE users ADD CONSTRAINT users_email_normalized_key UNIQUE (email_normalized);
ALTER TABLE users ADD CONSTRAINT users_email_normalized_form
    CHECK (email_normalized IS NULL OR (email_normalized = lower(btrim(email_normalized)) AND email_normalized LIKE '%_@_%'));
ALTER TABLE users ADD CONSTRAINT users_login_needs_password
    CHECK (email_normalized IS NULL OR password_hash IS NOT NULL);

-- ── 소속과 역할 ───────────────────────────────────────────────────
-- 목표 역할은 6종(OWNER·ADMIN·MANAGER·AGENT·MARKETER·PLANNER). CX_MANAGER는 이전이 남은 옛 값으로 임시로만 둔다.
-- 2단계(권한 코드를 바꾸는 묶음)에서 CX_MANAGER 행을 AGENT로 옮기고 이 값을 뺀다(F0 준비 문서 3-2절 역할).
ALTER TABLE organization_members ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE organization_members DROP CONSTRAINT IF EXISTS organization_members_role_check;
ALTER TABLE organization_members ADD CONSTRAINT organization_members_role_check
    CHECK (role IN ('OWNER', 'ADMIN', 'MANAGER', 'AGENT', 'MARKETER', 'PLANNER', 'CX_MANAGER'));

-- 새로 CX_MANAGER를 지정하지 못하게 한다: 다른 역할에서 CX_MANAGER로 바꾸기, 로그인 정보가 있는 직원에게 CX_MANAGER 소속 추가.
-- 로그인 정보가 없는 옛 시연·시험 행(직원 3번과 같은 모양)은 2단계 이전까지 그대로 들어갈 수 있다.
CREATE FUNCTION forbid_new_cx_manager_membership() RETURNS trigger AS $$
BEGIN
    IF NEW.role <> 'CX_MANAGER' THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.role = 'CX_MANAGER' THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE'
        OR EXISTS (SELECT 1 FROM users WHERE id = NEW.user_id AND email_normalized IS NOT NULL) THEN
        RAISE EXCEPTION 'CX_MANAGER is a legacy role pending migration and cannot be newly assigned'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER organization_members_no_new_cx_manager
    BEFORE INSERT OR UPDATE OF role ON organization_members
    FOR EACH ROW EXECUTE FUNCTION forbid_new_cx_manager_membership();

-- ── 인증 사건 ─────────────────────────────────────────────────────
-- 회사를 고르기 전 사건(로그인 실패 등)도 남기려고 audit_events(회사 필수)와 따로 둔다. IP와 입력 이메일은 해시로만 남긴다.
CREATE TABLE auth_events (
    id BIGSERIAL PRIMARY KEY,
    event_type TEXT NOT NULL CHECK (event_type IN
        ('LOGIN_SUCCEEDED', 'LOGIN_FAILED', 'LOGIN_RATE_LIMITED', 'LOGOUT', 'ORGANIZATION_SELECTED', 'ORGANIZATION_DENIED')),
    user_id BIGINT REFERENCES users(id),
    organization_id BIGINT REFERENCES organizations(id),
    account_key_hash TEXT,
    ip_hash TEXT,
    reason TEXT,
    request_id TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX auth_events_user_time ON auth_events (user_id, occurred_at DESC);
CREATE INDEX auth_events_time ON auth_events (occurred_at DESC);

CREATE FUNCTION prevent_auth_event_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'auth_events is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER auth_events_append_only
    BEFORE UPDATE OR DELETE ON auth_events
    FOR EACH ROW EXECUTE FUNCTION prevent_auth_event_change();

-- ── 로그인 실패 제한 ───────────────────────────────────────────────
-- 계정·IP 각각 15분 안 실패 5회부터 15분 제한(B-4). 서버를 여러 대 띄워도 같은 판정이 되도록 DB에 둔다.
CREATE TABLE login_attempts (
    id BIGSERIAL PRIMARY KEY,
    scope TEXT NOT NULL CHECK (scope IN ('ACCOUNT', 'IP')),
    key_hash TEXT NOT NULL,
    succeeded BOOLEAN NOT NULL,
    attempted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX login_attempts_lookup ON login_attempts (scope, key_hash, attempted_at DESC);
