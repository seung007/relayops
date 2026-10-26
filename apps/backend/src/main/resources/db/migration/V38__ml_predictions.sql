-- 상담 유형 모델 예측·직원 확정 기록(설계서 5부 3장 "Java 쪽 예측·확정 기록", 3부 2장 ml_predictions·ml_model_versions). 추가형 변경만 한다.
CREATE TABLE ml_model_versions (
    model_version TEXT PRIMARY KEY,
    taxonomy_version TEXT NOT NULL,
    stage TEXT NOT NULL CHECK (stage IN ('SHADOW', 'SUGGEST', 'BLOCKED')),
    note TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 묶어 둔 첫 모델 판(apps/ai/models/cstype/ACTIVE). 그림자 단계로 시작한다(합성 데이터 평가만 있음).
INSERT INTO ml_model_versions(model_version, taxonomy_version, stage, note)
VALUES ('cstype-char_tfidf_lr-20261026-3845fdcf', 'cs-route-map-v1', 'SHADOW', '합성 데이터 평가만, 그림자 단계');

CREATE TABLE ml_predictions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    source_revision BIGINT NOT NULL CHECK (source_revision > 0),
    input_cutoff TEXT NOT NULL,
    input_hash TEXT NOT NULL CHECK (length(input_hash) = 64),
    request_id TEXT NOT NULL UNIQUE,
    model_version TEXT NOT NULL REFERENCES ml_model_versions(model_version),
    suggested_type TEXT NOT NULL,
    scores JSONB NOT NULL,
    rejected BOOLEAN NOT NULL,
    reason TEXT,
    elapsed_ms DOUBLE PRECISION,
    status TEXT NOT NULL CHECK (status IN ('SHADOW', 'SUGGESTED', 'STALE')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, conversation_id, source_revision, model_version),
    UNIQUE (organization_id, id),
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

CREATE TABLE ml_type_decisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    source_revision BIGINT NOT NULL,
    decided_type TEXT NOT NULL,
    decision TEXT NOT NULL CHECK (decision IN ('ACCEPTED', 'MODIFIED', 'MANUAL')),
    prediction_id BIGINT,
    reason TEXT,
    decided_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, prediction_id) REFERENCES ml_predictions(organization_id, id),
    CHECK ((decision = 'MANUAL') = (prediction_id IS NULL))
);
CREATE INDEX ml_type_decisions_conversation ON ml_type_decisions (organization_id, conversation_id, id DESC);

CREATE FUNCTION prevent_ml_type_decision_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ml_type_decisions is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ml_type_decisions_append_only
    BEFORE UPDATE OR DELETE ON ml_type_decisions
    FOR EACH ROW EXECUTE FUNCTION prevent_ml_type_decision_change();
