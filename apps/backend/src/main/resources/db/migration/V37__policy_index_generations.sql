-- 정책 색인 판(설계서 3부 "회사 정책 색인 새 약속", 3부 2장 policy_index_generations, 부록 B-8 "정책 색인 판 첫 구현"). 추가형 변경만 한다.
-- 판 상태는 STAGING → READY / FAILED, 교체되면 RETIRED. 사용 중 여부는 Java 포인터(policy_index_active) 하나로만 정한다.
CREATE TABLE policy_index_generations (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    generation_id TEXT NOT NULL,
    manifest_digest TEXT NOT NULL CHECK (length(manifest_digest) = 64),
    document_count INTEGER NOT NULL CHECK (document_count >= 0),
    policy_version_ids BIGINT[] NOT NULL,
    expected_previous_generation_id TEXT,
    status TEXT NOT NULL DEFAULT 'STAGING' CHECK (status IN ('STAGING', 'READY', 'FAILED', 'RETIRED')),
    failure_code TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_at TIMESTAMPTZ,
    UNIQUE (organization_id, generation_id),
    CHECK (status <> 'FAILED' OR failure_code IS NOT NULL)
);

CREATE TABLE policy_index_active (
    organization_id BIGINT PRIMARY KEY REFERENCES organizations(id),
    generation_id TEXT NOT NULL,
    switched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    row_version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (organization_id, generation_id) REFERENCES policy_index_generations(organization_id, generation_id)
);
