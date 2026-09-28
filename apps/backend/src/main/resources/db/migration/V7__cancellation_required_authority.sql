-- ADR-038 / CONTRACTS 7.1: 표준 전체 취소는 담당 상담사가 실행 확인하고, 위임 한도 초과는 팀장이 예외 승인한다
ALTER TABLE organization_settings ADD COLUMN agent_cancellation_limit_krw BIGINT NOT NULL DEFAULT 100000
    CHECK (agent_cancellation_limit_krw >= 0);

-- 기존 승인 건은 관리자 전용 결정으로 만들어졌으므로 MANAGER로 남긴다
ALTER TABLE approvals ADD COLUMN required_authority VARCHAR(10) NOT NULL DEFAULT 'MANAGER'
    CHECK (required_authority IN ('AGENT','MANAGER'));
ALTER TABLE approvals ADD COLUMN authority_reason VARCHAR(40)
    CHECK (authority_reason IS NULL OR authority_reason IN ('STANDARD_CANCELLATION','AGENT_LIMIT_EXCEEDED'));
