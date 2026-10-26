-- 관계 위험 근거 사건(설계서 2부 3장, 부록 B-8 "관계 위험 조회 첫 구현"). 추가형·append-only.
-- 조건 다(FAILED 종료)·라(만족도 1~2)는 기존 표에서 파생하고, 가(고객 부정 응답)·나(직원이 같은 문제로 확인한 재문의)·
-- 마(직원이 확인한 HIGH 이상 의견)는 이 표에 기록된 것만 센다. 어느 조건이든 같은 원천 참조를 CANCEL로 취소할 수 있다.
-- 원천 참조(condition, source_ref)마다 가장 마지막 행이 유효 revision이다.
CREATE TABLE crm_risk_evidence_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    condition TEXT NOT NULL CHECK (condition IN
        ('CUSTOMER_UNRESOLVED', 'SAME_ISSUE_REINQUIRY', 'FAILED_CLOSE', 'LOW_SATISFACTION', 'CONFIRMED_HIGH_VOC')),
    action TEXT NOT NULL CHECK (action IN ('ASSERT', 'CANCEL')),
    source_ref TEXT NOT NULL,
    experienced_at TIMESTAMPTZ,
    severity TEXT CHECK (severity IN ('HIGH', 'CRITICAL')),
    confirmed_by BIGINT REFERENCES users(id),
    confirmed_at TIMESTAMPTZ,
    reason TEXT,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    CHECK (action <> 'ASSERT' OR experienced_at IS NOT NULL),
    CHECK (action <> 'ASSERT' OR condition <> 'CONFIRMED_HIGH_VOC' OR (severity IS NOT NULL AND confirmed_by IS NOT NULL AND confirmed_at IS NOT NULL)),
    CHECK (action <> 'ASSERT' OR condition <> 'SAME_ISSUE_REINQUIRY' OR (confirmed_by IS NOT NULL AND confirmed_at IS NOT NULL)),
    CHECK (action <> 'CANCEL' OR reason IS NOT NULL)
);
CREATE INDEX crm_risk_evidence_events_customer ON crm_risk_evidence_events (organization_id, customer_id, condition, source_ref, id DESC);

CREATE FUNCTION prevent_risk_evidence_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'crm_risk_evidence_events is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER crm_risk_evidence_events_append_only
    BEFORE UPDATE OR DELETE ON crm_risk_evidence_events
    FOR EACH ROW EXECUTE FUNCTION prevent_risk_evidence_change();
