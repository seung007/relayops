-- 정의 밖 고객사의 사람 전용 연결(설계서 2부 10장, ADR-063). 러닝화 사이트 "뛰다가 아메리카노"를 고객사로 등록하고,
-- 사이트 문의를 가져오고(커서·받은 항목) 상담사 답과 분류 기록을 돌려보내는(보낼 답·분류) 표와 연결 이력을 둔다.
-- 글 원문은 상담 메시지(messages)에만 있다. 여기 표에는 번호·시각·지문·결과 코드만 남긴다.

-- 사람 전용 고객사: 여기 오른 회사의 상담은 AI 분석 대기열·경로 판정·시스템 안내 글·자동 종결·합성 하루 실행에서 빠진다.
CREATE TABLE human_only_tenants (
    organization_id BIGINT PRIMARY KEY REFERENCES organizations(id),
    tenant_key VARCHAR(60) NOT NULL UNIQUE,
    reason VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

WITH org AS (
    INSERT INTO organizations(name) VALUES ('뛰다가 아메리카노') RETURNING id
)
INSERT INTO human_only_tenants(organization_id, tenant_key, reason)
SELECT id, 'ddaiga-americano', '정의 밖 고객사(러닝화 사이트). 사람 전용, 자동 메시지 없음, AI는 유형 제안 기록만(ADR-063)' FROM org;

-- 설정 행은 열 기본값으로 둔다(설정을 읽는 기존 서비스가 행이 없어 실패하지 않게). 자동 답변 횟수는 0으로 둔다.
INSERT INTO organization_settings(organization_id, max_auto_replies_per_case, max_assist_replies_per_case)
SELECT organization_id, 0, 0 FROM human_only_tenants WHERE tenant_key = 'ddaiga-americano';

-- 사람 전용 고객사의 상담은 어느 경로로 만들거나 고쳐도 사람 전용이다(AI 자동 처리로 바뀌지 않게 DB가 붙잡음).
CREATE FUNCTION human_only_tenant_conversation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM human_only_tenants WHERE organization_id = NEW.organization_id) THEN
        NEW.automation_mode := 'HUMAN_ONLY';
        NEW.auto_reply_blocked := TRUE;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER conversations_human_only_tenant BEFORE INSERT OR UPDATE OF automation_mode, auto_reply_blocked ON conversations
    FOR EACH ROW EXECUTE FUNCTION human_only_tenant_conversation();

-- 연결 상태(고객사마다 하나). 커서는 한 묶음을 저장한 같은 트랜잭션의 끝에서만 옮긴다.
-- 멈춤 사유가 있으면 그 방향은 사람이 풀 때까지 돌지 않는다(배포 문서 17장).
CREATE TABLE ddaiga_sync_state (
    organization_id BIGINT PRIMARY KEY REFERENCES human_only_tenants(organization_id),
    inbound_cursor TEXT,
    inbound_halted_reason VARCHAR(60),
    outbound_halted_reason VARCHAR(60),
    halted_at TIMESTAMPTZ,
    last_inbound_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO ddaiga_sync_state(organization_id) SELECT organization_id FROM human_only_tenants WHERE tenant_key = 'ddaiga-americano';

-- 상담 ↔ 사이트 문의 번호. 닫힌 상담에 이어 쓴 글은 새 상담을 만들므로 한 문의에 상담이 여럿일 수 있다.
CREATE TABLE ddaiga_conversations (
    conversation_id BIGINT PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES human_only_tenants(organization_id),
    inquiry_ref UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX idx_ddaiga_conversations_inquiry ON ddaiga_conversations(inquiry_ref, conversation_id DESC);

-- 받은 항목. ref 하나에 한 줄이라 같은 항목을 두 번 받아도 한 건이다. ORPHAN은 문의 번호를 몰라 상담에 붙이지 못한 글.
CREATE TABLE ddaiga_inbound_items (
    ref UUID PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES human_only_tenants(organization_id),
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('inquiry', 'message')),
    inquiry_ref UUID NOT NULL,
    site_created_at TIMESTAMPTZ NOT NULL,
    conversation_id BIGINT,
    message_id BIGINT REFERENCES messages(id),
    outcome VARCHAR(20) NOT NULL CHECK (outcome IN ('STORED', 'ORPHAN')),
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((outcome = 'STORED') = (conversation_id IS NOT NULL AND message_id IS NOT NULL)),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX idx_ddaiga_inbound_items_received ON ddaiga_inbound_items(organization_id, received_at);

-- 보낼 답. 상담사가 쓴 공개 답(사람이 쓴 AGENT 글, 내부 메모 아님)마다 고정 reply_ref 하나.
-- sent_fingerprint = 마지막으로 사이트가 200을 준 값(본문·지움·고친 시각·상태)의 지문. 지금 값의 지문과 다를 때만 보낸다.
CREATE TABLE ddaiga_outbound_replies (
    message_id BIGINT PRIMARY KEY REFERENCES messages(id),
    organization_id BIGINT NOT NULL REFERENCES human_only_tenants(organization_id),
    conversation_id BIGINT NOT NULL,
    reply_ref UUID NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    sent_fingerprint TEXT,
    failed_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
    retries_total INTEGER NOT NULL DEFAULT 0 CHECK (retries_total >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    stopped_reason VARCHAR(60),
    last_http_status INTEGER,
    last_sent_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX idx_ddaiga_outbound_replies_due ON ddaiga_outbound_replies(organization_id, next_attempt_at) WHERE stopped_reason IS NULL;

-- 보낼 분류 기록. 유형 제안(ai = ml_predictions)과 상담사 확정(human = ml_type_decisions)마다 고정 label_ref 하나, 한 번만 보낸다.
CREATE TABLE ddaiga_outbound_labels (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES human_only_tenants(organization_id),
    source VARCHAR(5) NOT NULL CHECK (source IN ('ai', 'human')),
    source_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    label_ref UUID NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    sent_at TIMESTAMPTZ,
    failed_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
    retries_total INTEGER NOT NULL DEFAULT 0 CHECK (retries_total >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    stopped_reason VARCHAR(60),
    last_http_status INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (source, source_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX idx_ddaiga_outbound_labels_due ON ddaiga_outbound_labels(organization_id, next_attempt_at) WHERE sent_at IS NULL AND stopped_reason IS NULL;

-- 연결 이력: 시도마다 한 줄(방향·건수·결과 코드·걸린 시간). 글 내용은 넣지 않는다. 추가만 한다.
CREATE TABLE ddaiga_sync_log (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES human_only_tenants(organization_id),
    direction VARCHAR(12) NOT NULL CHECK (direction IN ('INBOUND', 'REPLY', 'LABEL', 'AI_SKIP', 'WORKER')),
    item_count INTEGER NOT NULL DEFAULT 0 CHECK (item_count >= 0),
    result_code VARCHAR(40) NOT NULL,
    http_status INTEGER,
    elapsed_ms BIGINT NOT NULL DEFAULT 0 CHECK (elapsed_ms >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_ddaiga_sync_log_time ON ddaiga_sync_log(organization_id, created_at);

CREATE FUNCTION ddaiga_sync_log_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'DDAIGA_SYNC_LOG_APPEND_ONLY';
END;
$$;
CREATE TRIGGER ddaiga_sync_log_no_change BEFORE UPDATE OR DELETE ON ddaiga_sync_log
    FOR EACH ROW EXECUTE FUNCTION ddaiga_sync_log_append_only();
