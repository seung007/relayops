-- CS 흐름의 AI 분석 대기열(2026-11-05 결정 기록 "대기열 워커"). 접수 트랜잭션 안에서 한 줄을 남기고 바로 응답한다.
-- 대기열 워커가 SKIP LOCKED로 꺼내 실행권(lease_until)을 잡고, 꺼낼 때마다 오르는 실행 번호(claim_no)가 같을 때만 끝낸다.
CREATE TABLE cs_ai_jobs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'READY' CHECK (status IN ('READY', 'RUNNING', 'DONE', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    claim_no BIGINT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(120),
    lease_until TIMESTAMPTZ,
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ,
    CONSTRAINT fk_cs_ai_job_conversation FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id)
);

-- 아직 시작하지 않은 분석은 상담마다 하나만: 연달아 온 메시지는 분석 한 번으로 합친다(분석은 꺼낼 때의 최신 메시지 기준)
CREATE UNIQUE INDEX uq_cs_ai_jobs_ready ON cs_ai_jobs(conversation_id) WHERE status = 'READY';
CREATE INDEX idx_cs_ai_jobs_due ON cs_ai_jobs(next_run_at, id) WHERE status = 'READY';
CREATE INDEX idx_cs_ai_jobs_lease ON cs_ai_jobs(lease_until) WHERE status = 'RUNNING';
