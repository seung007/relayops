-- MVP 2~3 구현 단계 2: 원천 확장·나머지 분류 축·고객 누적 요약 (ADR-053, CONTRACTS 10.5 V16·10.6·10.7, 설계 v6 D17~D26·D59)

-- ── VOC 원천 확장 (D17·D19·D24). 백필 없음 ─────────────────────────
ALTER TABLE voc_sources ADD COLUMN product_id BIGINT;
ALTER TABLE voc_sources ADD COLUMN source_customer_record_id BIGINT;
ALTER TABLE voc_sources ADD COLUMN contact_reason_kind VARCHAR(30) CHECK (contact_reason_kind IN ('CS_TYPE', 'RETURN_REASON_CODE'));
ALTER TABLE voc_sources ADD COLUMN contact_reason_code VARCHAR(30);
ALTER TABLE voc_sources ADD CONSTRAINT chk_voc_contact_reason CHECK ((contact_reason_kind IS NULL) = (contact_reason_code IS NULL));
ALTER TABLE voc_sources ADD CONSTRAINT fk_voc_sources_product FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id);
ALTER TABLE voc_sources ADD CONSTRAINT fk_voc_sources_record FOREIGN KEY (source_customer_record_id, organization_id)
    REFERENCES source_customer_records(id, organization_id);

CREATE OR REPLACE FUNCTION prevent_voc_source_change()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'VOC_SOURCE_IMMUTABLE';
    END IF;
    IF NEW.original_text IS DISTINCT FROM OLD.original_text
       OR NEW.source_type IS DISTINCT FROM OLD.source_type
       OR NEW.source_system IS DISTINCT FROM OLD.source_system
       OR NEW.source_record_id IS DISTINCT FROM OLD.source_record_id
       OR NEW.message_segments IS DISTINCT FROM OLD.message_segments
       OR NEW.occurred_at IS DISTINCT FROM OLD.occurred_at
       OR NEW.organization_id IS DISTINCT FROM OLD.organization_id
       OR NEW.product_id IS DISTINCT FROM OLD.product_id
       OR NEW.source_customer_record_id IS DISTINCT FROM OLD.source_customer_record_id
       OR NEW.contact_reason_kind IS DISTINCT FROM OLD.contact_reason_kind
       OR NEW.contact_reason_code IS DISTINCT FROM OLD.contact_reason_code THEN
        RAISE EXCEPTION 'VOC_SOURCE_IMMUTABLE';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- 2-1 원천(변경 금지)의 상품·문의 이유는 Case·주문에서 계산한다(D19·D24). 종료 Case라 값이 바뀌지 않는다
CREATE VIEW voc_source_context AS
SELECT s.id AS source_id, s.organization_id,
       COALESCE(s.product_id,
                (SELECT max(i.product_id) FROM order_items i WHERE i.organization_id=s.organization_id AND i.order_id=s.order_id
                 HAVING count(*) = 1)) AS product_id,
       COALESCE(s.contact_reason_kind,
                CASE WHEN s.conversation_id IS NOT NULL AND EXISTS (
                    SELECT 1 FROM ax_analysis_runs a WHERE a.organization_id=s.organization_id AND a.conversation_id=s.conversation_id AND a.cs_type IS NOT NULL)
                     THEN 'CS_TYPE' END) AS contact_reason_kind,
       COALESCE(s.contact_reason_code,
                (SELECT a.cs_type FROM ax_analysis_runs a WHERE a.organization_id=s.organization_id AND a.conversation_id=s.conversation_id
                   AND a.cs_type IS NOT NULL ORDER BY a.id DESC LIMIT 1)) AS contact_reason_code
FROM voc_sources s;

-- ── 분류 축 (D20~D23) ──────────────────────────────────────────────
ALTER TABLE voc_classifications ADD COLUMN ai_severity VARCHAR(10) CHECK (ai_severity IN ('NONE', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL'));

CREATE TABLE voc_observation_axes (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    observation_id BIGINT NOT NULL,
    journey_stage VARCHAR(20) NOT NULL CHECK (journey_stage IN ('DISCOVERY', 'ORDER', 'PAYMENT', 'FULFILLMENT', 'DELIVERY', 'USE', 'RETURN', 'SUPPORT', 'UNKNOWN')),
    severity VARCHAR(10) NOT NULL CHECK (severity IN ('NONE', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    dictionary_matches TEXT[] NOT NULL DEFAULT '{}',
    ai_severity VARCHAR(10) CHECK (ai_severity IN ('NONE', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    derivation_version VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (observation_id, organization_id) REFERENCES voc_observations(id, organization_id)
);
CREATE INDEX idx_voc_axes_observation ON voc_observation_axes(organization_id, observation_id, id DESC);

-- 교정 REGRADE(심각도·여정 단계, 사유 필수, 이전 값 저장)
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'classification_corrections'::regclass AND contype = 'c'
             AND (pg_get_constraintdef(oid) LIKE '%RELABEL%') LOOP
        EXECUTE format('ALTER TABLE classification_corrections DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE classification_corrections ADD COLUMN previous_severity VARCHAR(10);
ALTER TABLE classification_corrections ADD COLUMN new_severity VARCHAR(10) CHECK (new_severity IN ('NONE', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL'));
ALTER TABLE classification_corrections ADD COLUMN previous_journey_stage VARCHAR(20);
ALTER TABLE classification_corrections ADD COLUMN new_journey_stage VARCHAR(20)
    CHECK (new_journey_stage IN ('DISCOVERY', 'ORDER', 'PAYMENT', 'FULFILLMENT', 'DELIVERY', 'USE', 'RETURN', 'SUPPORT', 'UNKNOWN'));
ALTER TABLE classification_corrections ADD CONSTRAINT classification_corrections_type_check
    CHECK (correction_type IN ('RELABEL', 'DISMISS', 'REGRADE'));
ALTER TABLE classification_corrections ADD CONSTRAINT classification_corrections_shape_check CHECK (
    (correction_type = 'RELABEL' AND new_subject_type IS NOT NULL AND new_attribute IS NOT NULL AND new_polarity IS NOT NULL
        AND new_severity IS NULL AND new_journey_stage IS NULL)
    OR (correction_type = 'DISMISS' AND new_subject_type IS NULL AND new_attribute IS NULL AND new_polarity IS NULL
        AND new_severity IS NULL AND new_journey_stage IS NULL)
    OR (correction_type = 'REGRADE' AND new_subject_type IS NULL AND new_attribute IS NULL AND new_polarity IS NULL
        AND (new_severity IS NOT NULL OR new_journey_stage IS NOT NULL)));

-- 안전 표현 검토(D21): 원천 전문의 CRITICAL 사전 일치 중 현재 CRITICAL 조각이 덮지 않은 것
CREATE TABLE voc_safety_flags (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    expression VARCHAR(40) NOT NULL,
    span_start INTEGER NOT NULL CHECK (span_start >= 0),
    span_end INTEGER NOT NULL,
    dictionary_version VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (span_end > span_start),
    UNIQUE (organization_id, source_id, span_start, span_end, dictionary_version),
    UNIQUE (id, organization_id),
    FOREIGN KEY (source_id, organization_id) REFERENCES voc_sources(id, organization_id)
);
CREATE TABLE voc_safety_flag_decisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    flag_id BIGINT NOT NULL UNIQUE,
    decision VARCHAR(30) NOT NULL CHECK (decision IN ('ADDED_OBSERVATION', 'NOT_A_SAFETY_ISSUE')),
    reason VARCHAR(300) NOT NULL CHECK (length(trim(reason)) > 0),
    actor_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (flag_id, organization_id) REFERENCES voc_safety_flags(id, organization_id),
    FOREIGN KEY (organization_id, actor_id) REFERENCES organization_members(organization_id, user_id)
);

-- ── 고객 누적 요약 (D59, FR-220). 추가만 ───────────────────────────
CREATE TABLE customer_summary_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    as_of TIMESTAMPTZ NOT NULL,
    cutoff TIMESTAMPTZ NOT NULL,
    input_ids JSONB NOT NULL,
    input_fingerprint VARCHAR(64) NOT NULL,
    provider VARCHAR(60),
    model VARCHAR(120),
    prompt_version VARCHAR(80),
    status VARCHAR(20) NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED')),
    result JSONB,
    failure_reason VARCHAR(60),
    requested_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((status = 'SUCCEEDED' AND result IS NOT NULL AND failure_reason IS NULL) OR (status = 'FAILED' AND failure_reason IS NOT NULL)),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);
CREATE INDEX idx_customer_summary_runs ON customer_summary_runs(organization_id, customer_id, id DESC);

CREATE TRIGGER trg_voc_axes_append_only BEFORE UPDATE OR DELETE ON voc_observation_axes
    FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_voc_safety_flags_append_only BEFORE UPDATE OR DELETE ON voc_safety_flags
    FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_voc_safety_decisions_append_only BEFORE UPDATE OR DELETE ON voc_safety_flag_decisions
    FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_customer_summary_runs_append_only BEFORE UPDATE OR DELETE ON customer_summary_runs
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
