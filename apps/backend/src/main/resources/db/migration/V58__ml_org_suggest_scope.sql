-- 상담 유형 모델의 회사 단위 제안 범위(설계서 5부 3장, 합성 데모 한정). 전체 모델 단계(ml_model_versions.stage)는 SHADOW 그대로 두고,
-- 합성 설정에서 운영 관리자가 사유와 저장된 평가 요약을 남겨 회사 하나만 SUGGEST로 바꾼다. 추가만 하는 이력이고 마지막 행이 지금 범위다.
CREATE TABLE ml_model_org_stage_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    model_version TEXT NOT NULL REFERENCES ml_model_versions(model_version),
    stage TEXT NOT NULL CHECK (stage IN ('SHADOW', 'SUGGEST')),
    changed_by BIGINT NOT NULL REFERENCES users(id),
    reason TEXT NOT NULL CHECK (length(trim(reason)) > 0),
    evaluation JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX ml_model_org_stage_events_latest ON ml_model_org_stage_events (organization_id, model_version, id DESC);
CREATE TRIGGER ml_model_org_stage_events_no_change BEFORE UPDATE OR DELETE ON ml_model_org_stage_events FOR EACH ROW EXECUTE FUNCTION crm_append_only();
