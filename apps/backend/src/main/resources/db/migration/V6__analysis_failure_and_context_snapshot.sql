-- CONTRACTS 4.2.1: AI 실패 단계를 장애와 답변 오류로 나눠 기록한다
ALTER TABLE ax_analysis_runs ADD COLUMN failure_stage VARCHAR(20)
    CHECK (failure_stage IS NULL OR failure_stage IN ('SCHEMA','CONTENT','CALL_CONTRACT','PROVIDER'));

-- 4.1 요약 필수화: 사람에게 넘길 때 맥락을 전달한다
ALTER TABLE ax_analysis_runs ADD COLUMN summary TEXT;

-- CONTRACTS 4.2.2: 분석 시작 시점의 맥락을 기록하고 발송 직전에 현재 값과 비교한다
CREATE TABLE ax_context_snapshots (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    trigger_message_id BIGINT NOT NULL,
    order_id BIGINT,
    last_customer_message_id BIGINT,
    customer_messages_hash VARCHAR(64) NOT NULL,
    last_human_public_message_id BIGINT,
    ai_public_message_count INT NOT NULL,
    conversation_status VARCHAR(20) NOT NULL,
    automation_mode VARCHAR(30) NOT NULL,
    auto_reply_blocked BOOLEAN NOT NULL,
    order_hash VARCHAR(64),
    policy_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);
CREATE INDEX idx_ax_snapshots_case ON ax_context_snapshots(organization_id, conversation_id, id);

ALTER TABLE ax_analysis_runs ADD COLUMN context_snapshot_id BIGINT REFERENCES ax_context_snapshots(id);

ALTER TABLE ax_analysis_runs DROP CONSTRAINT ax_analysis_runs_disposition_check;
ALTER TABLE ax_analysis_runs ADD CONSTRAINT ax_analysis_runs_disposition_check CHECK (
    disposition IS NULL OR disposition IN ('AUTO_REPLY','CLARIFY','HANDOFF','APPROVAL','FAILURE','STALE_DISCARDED')
);

ALTER TABLE conversations DROP CONSTRAINT conversations_handoff_reason_check;
ALTER TABLE conversations ADD CONSTRAINT conversations_handoff_reason_check CHECK (handoff_reason IS NULL OR handoff_reason IN (
    'NO_POLICY_EVIDENCE','LOW_CONFIDENCE','UNCLASSIFIED','MISSING_CONTEXT',
    'INVALID_AI_OUTPUT','PROVIDER_FAILURE','TOOL_FAILURE','APPROVAL_EXPIRED',
    'PERMISSION_DENIED','CUSTOMER_REJECTED_RESOLUTION','AUTO_REPLY_LIMIT_REACHED',
    'AUTO_REPLY_SEND_FAILED','HUMAN_REQUESTED','REPEATED_WITHOUT_PROGRESS',
    'AUTO_REPLY_NOT_LANDING','NEGATIVE_SENTIMENT','LEGAL_REVIEW_REQUIRED',
    'AUTOMATION_EXCLUDED_CUSTOMER','HUMAN_JUDGMENT_REQUIRED','CONTEXT_CHANGED'
));

-- 7절 종료값: ESCALATED는 과거 데이터 읽기용으로만 남기고 새로 쓰지 못하게 한다 (이관은 종료가 아니다)
CREATE OR REPLACE FUNCTION prevent_new_escalated_outcome()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.resolution_outcome = 'ESCALATED'
       AND (TG_OP = 'INSERT' OR OLD.resolution_outcome IS DISTINCT FROM 'ESCALATED') THEN
        RAISE EXCEPTION 'ESCALATED_OUTCOME_READ_ONLY';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_escalated_outcome_read_only
BEFORE INSERT OR UPDATE OF resolution_outcome ON conversations
FOR EACH ROW EXECUTE FUNCTION prevent_new_escalated_outcome();
