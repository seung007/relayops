-- 수동 주의 표시와 인수인계(설계서 부록 B-3 "기록·주의 표시·저장된 보기"). 추가형 변경만 한다.
-- 기존 customers.automation_excluded는 방문자 고객 생성 등 다른 이유의 자동화 제외라 그대로 둔다. 주의 표시는 이 표의 ACTIVE 행이며,
-- 자동화 판단은 둘 중 하나라도 참이면 제외한다. 주의 표시를 해제해도 automation_excluded는 바뀌지 않는다.

-- 주의 표시 하나. CS 팀장만 등록·재검토·해제한다(서버 검사). 회사·고객마다 ACTIVE는 하나.
-- review_due_on은 재검토 예정일(등록·재검토 때 30일 뒤)이며 자동 해제 기한이 아니다.
CREATE TABLE customer_caution_flags (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    reason_code TEXT NOT NULL CHECK (reason_code IN ('ABUSIVE_LANGUAGE', 'THREAT', 'REPEATED_UNREASONABLE_DEMAND', 'RETURN_ABUSE', 'OTHER_CONDUCT')),
    evidence_conversation_id BIGINT NOT NULL,
    description TEXT NOT NULL CHECK (length(trim(description)) BETWEEN 1 AND 1000),
    protected_user_id BIGINT NOT NULL,
    review_due_on DATE NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RELEASED')),
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    released_by BIGINT,
    released_at TIMESTAMPTZ,
    release_reason TEXT,
    row_version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (evidence_conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, protected_user_id) REFERENCES organization_members(organization_id, user_id),
    FOREIGN KEY (organization_id, created_by) REFERENCES organization_members(organization_id, user_id),
    CHECK (status <> 'RELEASED' OR (released_by IS NOT NULL AND released_at IS NOT NULL AND length(trim(release_reason)) > 0))
);
CREATE UNIQUE INDEX customer_caution_flags_one_active ON customer_caution_flags (organization_id, customer_id) WHERE status = 'ACTIVE';
CREATE INDEX customer_caution_flags_review_due ON customer_caution_flags (organization_id, review_due_on) WHERE status = 'ACTIVE';

-- 등록·재검토·해제 이력(고치지 않고 쌓는다). 고객 타임라인이 이 표를 읽는다.
CREATE TABLE customer_caution_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flag_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    action TEXT NOT NULL CHECK (action IN ('SET', 'REVIEWED', 'RELEASED')),
    actor_user_id BIGINT NOT NULL,
    note TEXT NOT NULL CHECK (length(trim(note)) > 0),
    review_due_on DATE,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (organization_id, flag_id) REFERENCES customer_caution_flags(organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id)
);
CREATE INDEX customer_caution_events_customer ON customer_caution_events (organization_id, customer_id, occurred_at);

-- 인수인계(HANDOFF): 상담의 내부 메모 한 줄과 구조화된 칸. 고객용 응답에는 싣지 않는다. 받는 사람이 없으면(NULL) CS 팀장 대기열로 돌린다(기존 배정 규칙).
CREATE TABLE conversation_handoffs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    conversation_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL REFERENCES messages(id),
    from_user_id BIGINT,
    to_user_id BIGINT,
    requested_by BIGINT NOT NULL,
    reason TEXT NOT NULL CHECK (length(trim(reason)) > 0),
    request TEXT NOT NULL CHECK (length(trim(request)) > 0),
    done_so_far TEXT NOT NULL CHECK (length(trim(done_so_far)) > 0),
    cautions TEXT,
    evidence_refs TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (conversation_id, organization_id) REFERENCES conversations(id, organization_id),
    FOREIGN KEY (organization_id, to_user_id) REFERENCES organization_members(organization_id, user_id)
);
CREATE INDEX conversation_handoffs_conversation ON conversation_handoffs (organization_id, conversation_id, id);
