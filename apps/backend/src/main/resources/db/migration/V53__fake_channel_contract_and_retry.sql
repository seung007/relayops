-- 흐름 메시지 FAKE 발송의 시험 계약과 재시도(부록 B-9 "메시지 상태와 외부 호출", 무료 배포 최종 보강 R2). 추가형 변경만 한다.
-- FAKE 어댑터가 "바깥 대행사" 역할로 남기는 기록이라 발송 시도 표와 따로 둔다. 실제 대행사 연동은 없다.

-- 고객별 FAKE 응답 지정(흐름 발송 시험 전용). 기존 crm_fake_channel_outcomes(ACCEPTED·UNKNOWN·FAILED)는 회복 발송도 읽으므로 그대로 두고,
-- 표 하나로 표현되지 않는 오류는 여기서 지정한다. 행이 있으면 이것이 앞선다.
--   FAILED_RETRYABLE: 명확한 미접수(재시도 대상) / REJECTED: 명확한 거절(재시도 없음) / RATE_LIMITED: 429(retry_after_seconds)
--   TIMEOUT: 접수하지 않고 응답 없음 / LOST_AFTER_ACCEPT: 접수했으나 응답 유실 / DELAYED: delay_ms 뒤 접수
-- fail_times가 있으면 그 횟수만큼만 지정 응답을 내고 그 뒤에는 접수한다.
CREATE TABLE crm_fake_channel_behaviors (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    behavior TEXT NOT NULL CHECK (behavior IN ('FAILED_RETRYABLE', 'REJECTED', 'RATE_LIMITED', 'TIMEOUT', 'LOST_AFTER_ACCEPT', 'DELAYED')),
    fail_times INTEGER CHECK (fail_times IS NULL OR fail_times >= 1),
    retry_after_seconds INTEGER CHECK (retry_after_seconds IS NULL OR retry_after_seconds >= 0),
    delay_ms INTEGER CHECK (delay_ms IS NULL OR delay_ms BETWEEN 0 AND 10000),
    PRIMARY KEY (organization_id, customer_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);

-- FAKE 대행사가 받은 호출 하나하나(외부 호출 0의 근거: 발송은 이 기록으로만 일어난다).
CREATE TABLE crm_fake_channel_requests (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    idempotency_key TEXT NOT NULL,
    customer_id BIGINT NOT NULL,
    call_no INTEGER NOT NULL CHECK (call_no >= 1),
    called_at TIMESTAMPTZ NOT NULL,
    response TEXT NOT NULL,
    provider_request_id TEXT,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, idempotency_key, call_no)
);
CREATE INDEX crm_fake_channel_requests_org_called ON crm_fake_channel_requests (organization_id, called_at);

-- 키별 접수는 하나뿐(키별 1접수). 같은 키로 다시 부르면 같은 접수 번호를 돌려준다.
CREATE TABLE crm_fake_channel_accepts (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    idempotency_key TEXT NOT NULL,
    provider_request_id TEXT NOT NULL UNIQUE,
    accepted_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (organization_id, idempotency_key)
);

-- 결과 수신(도달 등). 같은 결과 번호가 두 번 와도 한 번만 남는다(중복 결과 수신).
CREATE TABLE crm_fake_channel_results (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    idempotency_key TEXT NOT NULL,
    result_id TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('DELIVERED')),
    received_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (organization_id, idempotency_key, result_id)
);

-- 발송 시도에 대행사 접수 번호·도달 시각·마지막 응답(재시도 사유)을 둔다.
ALTER TABLE crm_message_attempts ADD COLUMN provider_request_id TEXT;
ALTER TABLE crm_message_attempts ADD COLUMN delivered_at TIMESTAMPTZ;
ALTER TABLE crm_message_attempts ADD COLUMN last_response TEXT;
-- 발송 스캔: 회사별 예약 시각이 된 시도
CREATE INDEX crm_message_attempts_due ON crm_message_attempts (organization_id, scheduled_at) WHERE status = 'SCHEDULED';
