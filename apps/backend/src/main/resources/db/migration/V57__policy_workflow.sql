-- 정책 최소 업무(설계서 3부 1장 "정책 문서 승인·시행", 3부 7장 "회사 정책 색인 새 약속" 1번, 4부 화면 "정책·문서 목록·상세").
-- 지원 입력은 텍스트 원문만. 사업 정책은 대표, 상담 운영 정책은 CS 팀장이 승인하고 작성자 자기 승인은 금지한다.
-- 승인·반려·폐기와 같은 트랜잭션에 색인 발행 요청(policy_index_requests)을 남기고, 시행·만료 시각이 지나 유효 집합이 바뀌면 예약 검사가 같은 요청을 만든다.
ALTER TABLE policy_documents ADD COLUMN policy_kind TEXT NOT NULL DEFAULT 'BUSINESS' CHECK (policy_kind IN ('BUSINESS', 'CS_OPERATIONS'));
ALTER TABLE policy_documents ADD COLUMN created_by BIGINT REFERENCES users(id);
ALTER TABLE policy_documents ADD COLUMN created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

DO $$
DECLARE c TEXT;
BEGIN
    SELECT conname INTO c FROM pg_constraint
    WHERE conrelid = 'policy_versions'::regclass AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%DRAFT%APPROVED%RETIRED%';
    IF c IS NOT NULL THEN EXECUTE format('ALTER TABLE policy_versions DROP CONSTRAINT %I', c); END IF;
END $$;
ALTER TABLE policy_versions ADD CONSTRAINT policy_versions_status_check CHECK (status IN ('DRAFT', 'APPROVED', 'REJECTED', 'RETIRED'));
ALTER TABLE policy_versions ADD COLUMN created_by BIGINT REFERENCES users(id);
ALTER TABLE policy_versions ADD COLUMN created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE policy_versions ADD COLUMN decided_by BIGINT REFERENCES users(id);
ALTER TABLE policy_versions ADD COLUMN decided_at TIMESTAMPTZ;
ALTER TABLE policy_versions ADD COLUMN decision_reason TEXT;
ALTER TABLE policy_versions ADD COLUMN retired_by BIGINT REFERENCES users(id);
ALTER TABLE policy_versions ADD COLUMN retired_at TIMESTAMPTZ;
ALTER TABLE policy_versions ADD CONSTRAINT policy_versions_no_self_decision CHECK (decided_by IS NULL OR created_by IS NULL OR decided_by <> created_by);
ALTER TABLE policy_versions ADD CONSTRAINT policy_versions_decision_complete
    CHECK (status NOT IN ('REJECTED') OR (decided_by IS NOT NULL AND decided_at IS NOT NULL AND decision_reason IS NOT NULL));
CREATE UNIQUE INDEX policy_versions_one_draft ON policy_versions (organization_id, policy_id) WHERE status = 'DRAFT';

CREATE TABLE policy_index_requests (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    reason TEXT NOT NULL CHECK (reason IN ('APPROVED', 'RETIRED', 'EFFECTIVE_SET_CHANGED', 'MANUAL')),
    policy_version_id BIGINT,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    generation_id TEXT,
    result TEXT,
    failure_code TEXT,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    processed_at TIMESTAMPTZ,
    CHECK ((status = 'PENDING') = (processed_at IS NULL)),
    CHECK (status <> 'FAILED' OR failure_code IS NOT NULL)
);
CREATE INDEX policy_index_requests_pending ON policy_index_requests (organization_id, id) WHERE status = 'PENDING';
