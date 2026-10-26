-- 회복 보상 팀장 위임 한도(부록 B-8 "회복 보상 요청·승인 첫 구현" 2026-10-27 정정). 추가형 변경만 한다.
-- 제품 기본값은 없다. 행이 없으면 미설정이며 팀장 승인·실행이 되지 않는다.
CREATE TABLE crm_compensation_limits (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    version INTEGER NOT NULL CHECK (version >= 1),
    manager_limit_krw BIGINT NOT NULL CHECK (manager_limit_krw >= 0),
    reason TEXT NOT NULL,
    set_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (organization_id, version)
);

ALTER TABLE crm_compensation_requests ADD COLUMN decision_limit_version INTEGER;
ALTER TABLE crm_compensation_requests ADD CONSTRAINT crm_compensation_requests_approved_limit
    CHECK (status NOT IN ('APPROVED', 'EXECUTED', 'EXECUTION_UNKNOWN') OR decision_limit_version IS NOT NULL);
