-- 흐름 기준 조정(흐름 파일 1번 ⑨ "문의 층"·"흐름 효과 층", 설계서 7부 묶음 4 "흐름 메시지별 문의 비율로 문구·횟수 조정 제안(마케터 승인)").
-- 문의 층은 CS 팀장이 의견을 붙여 제안하고, 흐름 효과 층은 시스템이 기존 비교 결과로 제안한다. 결정은 마케팅 담당자(자기 요청 결정 금지).
-- 승인한 변경은 새 진입부터 고정 판으로 적용한다(진행 중 진입의 예정·대조군 배정·과거 분모는 바꾸지 않음). 추가형 변경만 한다.
CREATE TABLE crm_flow_adjustments (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL,
    layer TEXT NOT NULL CHECK (layer IN ('INQUIRY', 'EFFECT')),
    change_kind TEXT NOT NULL CHECK (change_kind IN ('REDUCE_TO_ONE_STEP', 'START_COPY_TEST')),
    variant_template TEXT,
    basis JSONB NOT NULL,
    requested_by BIGINT REFERENCES users(id),
    requester_note TEXT,
    status TEXT NOT NULL DEFAULT 'PROPOSED' CHECK (status IN ('PROPOSED', 'APPROVED', 'REJECTED', 'STALE')),
    decided_by BIGINT REFERENCES users(id),
    decision_reason TEXT,
    decided_at TIMESTAMPTZ,
    applied JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (organization_id, id),
    CHECK (change_kind <> 'START_COPY_TEST' OR variant_template IS NOT NULL),
    CHECK (layer <> 'INQUIRY' OR (requested_by IS NOT NULL AND requester_note IS NOT NULL)),
    CHECK (status = 'PROPOSED' OR decided_at IS NOT NULL),
    CHECK (decided_by IS NULL OR requested_by IS NULL OR decided_by <> requested_by)
);
CREATE UNIQUE INDEX crm_flow_adjustments_one_open ON crm_flow_adjustments (organization_id, flow_key) WHERE status = 'PROPOSED';

-- 발송 단계 수 판. 판이 없으면 2단계(처음 설계). 진입 때 판·단계 수를 고정한다.
CREATE TABLE crm_flow_step_settings (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    step_count INTEGER NOT NULL CHECK (step_count IN (1, 2)),
    adjustment_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (organization_id, flow_key, version),
    FOREIGN KEY (organization_id, adjustment_id) REFERENCES crm_flow_adjustments(organization_id, id)
);
CREATE TRIGGER crm_flow_step_settings_no_change BEFORE UPDATE OR DELETE ON crm_flow_step_settings FOR EACH ROW EXECUTE FUNCTION crm_append_only();

ALTER TABLE crm_flow_enrollments ADD COLUMN step_count INTEGER NOT NULL DEFAULT 2 CHECK (step_count IN (1, 2));
ALTER TABLE crm_flow_enrollments ADD COLUMN step_setting_version INTEGER;
