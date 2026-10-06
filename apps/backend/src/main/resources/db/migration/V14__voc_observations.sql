-- MVP 2 첫 조각(ADR-051, CONTRACTS 9.4): 종료 Case 고객 메시지 → VOC Source → 의견 조각·분류 → 사람 교정.
-- 원문·AI 원래 출력·교정은 서로 덮어쓰지 않는다(NFR-013). 교정은 추가만 한다.

CREATE TABLE voc_sources (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    source_type VARCHAR(30) NOT NULL
        CHECK (source_type IN ('SUPPORT_REQUEST', 'PRODUCT_REVIEW', 'CANCELLATION_REASON', 'RETURN_REASON')),
    source_system VARCHAR(60) NOT NULL,
    source_record_id VARCHAR(120) NOT NULL,
    original_text TEXT NOT NULL CHECK (length(original_text) > 0),
    message_segments JSONB NOT NULL DEFAULT '[]'::jsonb,
    occurred_at TIMESTAMPTZ NOT NULL,
    collected_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    conversation_id BIGINT,
    customer_id BIGINT,
    order_id BIGINT,
    UNIQUE (organization_id, source_system, source_record_id),
    UNIQUE (id, organization_id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id)
);
CREATE INDEX idx_voc_sources_occurred ON voc_sources(organization_id, occurred_at);

CREATE TABLE voc_extraction_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    provider VARCHAR(60),
    model VARCHAR(120),
    prompt_version VARCHAR(80),
    taxonomy_version VARCHAR(60) NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('SUCCEEDED', 'PARTIAL', 'FAILED')),
    proposed_count INTEGER NOT NULL DEFAULT 0 CHECK (proposed_count >= 0),
    saved_count INTEGER NOT NULL DEFAULT 0 CHECK (saved_count >= 0),
    rejected_items JSONB NOT NULL DEFAULT '[]'::jsonb,
    failure_code VARCHAR(60),
    latency_ms BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (source_id, organization_id) REFERENCES voc_sources(id, organization_id),
    CHECK (status <> 'FAILED' OR failure_code IS NOT NULL),
    CHECK (status = 'FAILED' OR saved_count <= proposed_count)
);
-- 원천당 성공(SUCCEEDED·PARTIAL) 실행은 하나만. 실패는 여러 번 남을 수 있다.
CREATE UNIQUE INDEX uq_voc_run_success ON voc_extraction_runs(organization_id, source_id) WHERE status IN ('SUCCEEDED', 'PARTIAL');
CREATE INDEX idx_voc_runs_source ON voc_extraction_runs(organization_id, source_id, id);

CREATE TABLE voc_observations (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    run_id BIGINT,
    origin VARCHAR(10) NOT NULL CHECK (origin IN ('AI', 'HUMAN')),
    span_start INTEGER NOT NULL CHECK (span_start >= 0),
    span_end INTEGER NOT NULL,
    quote TEXT NOT NULL CHECK (length(quote) > 0),
    reason VARCHAR(300),
    created_by BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id),
    FOREIGN KEY (source_id, organization_id) REFERENCES voc_sources(id, organization_id),
    FOREIGN KEY (run_id, organization_id) REFERENCES voc_extraction_runs(id, organization_id),
    FOREIGN KEY (organization_id, created_by) REFERENCES organization_members(organization_id, user_id),
    CHECK (span_end > span_start),
    CHECK ((origin = 'AI' AND run_id IS NOT NULL) OR (origin = 'HUMAN' AND run_id IS NULL AND created_by IS NOT NULL AND reason IS NOT NULL))
);
CREATE INDEX idx_voc_observations_source ON voc_observations(organization_id, source_id);

CREATE TABLE voc_classifications (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    observation_id BIGINT NOT NULL,
    taxonomy_version VARCHAR(60) NOT NULL,
    subject_type VARCHAR(30) NOT NULL,
    attribute VARCHAR(40) NOT NULL,
    polarity VARCHAR(10) NOT NULL CHECK (polarity IN ('POSITIVE', 'NEGATIVE', 'NEUTRAL')),
    confidence NUMERIC(5,4) CHECK (confidence IS NULL OR (confidence >= 0 AND confidence <= 1)),
    origin VARCHAR(10) NOT NULL CHECK (origin IN ('AI', 'HUMAN')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (observation_id),
    FOREIGN KEY (observation_id, organization_id) REFERENCES voc_observations(id, organization_id)
);

CREATE TABLE classification_corrections (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    observation_id BIGINT NOT NULL,
    correction_type VARCHAR(10) NOT NULL CHECK (correction_type IN ('RELABEL', 'DISMISS')),
    taxonomy_version VARCHAR(60) NOT NULL,
    previous_subject_type VARCHAR(30),
    previous_attribute VARCHAR(40),
    previous_polarity VARCHAR(10),
    new_subject_type VARCHAR(30),
    new_attribute VARCHAR(40),
    new_polarity VARCHAR(10) CHECK (new_polarity IS NULL OR new_polarity IN ('POSITIVE', 'NEGATIVE', 'NEUTRAL')),
    reason VARCHAR(300) NOT NULL CHECK (length(trim(reason)) > 0),
    actor_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (observation_id, organization_id) REFERENCES voc_observations(id, organization_id),
    FOREIGN KEY (organization_id, actor_id) REFERENCES organization_members(organization_id, user_id),
    CHECK ((correction_type = 'RELABEL' AND new_subject_type IS NOT NULL AND new_attribute IS NOT NULL AND new_polarity IS NOT NULL)
        OR (correction_type = 'DISMISS' AND new_subject_type IS NULL AND new_attribute IS NULL AND new_polarity IS NULL))
);
CREATE INDEX idx_classification_corrections_observation ON classification_corrections(organization_id, observation_id, id);

-- 원문·원천 열은 바꾸지 않는다(FR-202). 조직 전체 정리(TRUNCATE·조직 삭제)는 시험 환경에서만 쓰인다.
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
       OR NEW.organization_id IS DISTINCT FROM OLD.organization_id THEN
        RAISE EXCEPTION 'VOC_SOURCE_IMMUTABLE';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_voc_source_immutable
BEFORE UPDATE OR DELETE ON voc_sources
FOR EACH ROW EXECUTE FUNCTION prevent_voc_source_change();

-- 의견 조각·원래 분류·교정·분석 실행 기록은 추가만 한다.
CREATE OR REPLACE FUNCTION prevent_voc_append_only_change()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'VOC_APPEND_ONLY';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_voc_observation_append_only BEFORE UPDATE OR DELETE ON voc_observations
FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_voc_classification_append_only BEFORE UPDATE OR DELETE ON voc_classifications
FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_classification_correction_append_only BEFORE UPDATE OR DELETE ON classification_corrections
FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
CREATE TRIGGER trg_voc_run_append_only BEFORE UPDATE OR DELETE ON voc_extraction_runs
FOR EACH ROW EXECUTE FUNCTION prevent_voc_append_only_change();
