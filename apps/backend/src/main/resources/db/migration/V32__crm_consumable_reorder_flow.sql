-- 소모품 재구매 흐름 첫 구현(부록 B-6, B-8 "소모품 재구매 흐름 첫 구현"). 추가형 변경만 한다.

-- 상품 소모 주기 판. 마지막 판이 현재값이고, 바뀐 판은 새 진입부터 쓴다.
CREATE TABLE crm_product_cycles (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    product_id BIGINT NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    enabled BOOLEAN NOT NULL,
    cycle_days INTEGER NOT NULL CHECK (cycle_days BETWEEN 7 AND 365),
    reason TEXT NOT NULL,
    set_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, product_id, version),
    FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id)
);

CREATE TABLE crm_flows (
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL CHECK (flow_key IN ('CONSUMABLE_REORDER_V1')),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    activated_at TIMESTAMPTZ,
    control_percent INTEGER NOT NULL DEFAULT 10 CHECK (control_percent BETWEEN 1 AND 15),
    emergency_paused BOOLEAN NOT NULL DEFAULT FALSE,
    row_version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (organization_id, flow_key),
    CHECK (NOT enabled OR activated_at IS NOT NULL)
);

-- 진입: 고객 × 상품 × 기준 주문 품목. 일정·주기 판·배정은 진입 때 고정한다.
CREATE TABLE crm_flow_enrollments (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL,
    customer_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    base_order_id BIGINT NOT NULL,
    base_line_id BIGINT NOT NULL,
    base_purchase_date DATE NOT NULL,
    product_cycle_version INTEGER NOT NULL,
    cycle_days INTEGER NOT NULL,
    step1_at TIMESTAMPTZ NOT NULL,
    step2_at TIMESTAMPTZ NOT NULL,
    measure_end_at TIMESTAMPTZ NOT NULL,
    experiment_group TEXT NOT NULL CHECK (experiment_group IN ('TREATMENT', 'CONTROL')),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'PAUSED', 'STOPPED', 'COMPLETED', 'EXPIRED')),
    stop_reason TEXT CHECK (stop_reason IN ('PURCHASE', 'CONSENT', 'CAUTION', 'RETURN', 'PRODUCT_DISABLED')),
    enrolled_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, flow_key, customer_id, product_id, base_line_id),
    UNIQUE (organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id),
    CHECK (step2_at > step1_at AND measure_end_at > step2_at),
    CHECK ((status = 'STOPPED') = (stop_reason IS NOT NULL))
);
CREATE INDEX crm_flow_enrollments_customer ON crm_flow_enrollments (organization_id, customer_id, status);

-- 메시지 실행 시도는 회복 진입 또는 흐름 진입 하나에 속한다.
ALTER TABLE crm_message_attempts ALTER COLUMN entry_id DROP NOT NULL;
ALTER TABLE crm_message_attempts ADD COLUMN enrollment_id BIGINT;
ALTER TABLE crm_message_attempts ADD CONSTRAINT crm_message_attempts_enrollment_fk
    FOREIGN KEY (organization_id, enrollment_id) REFERENCES crm_flow_enrollments(organization_id, id);
ALTER TABLE crm_message_attempts ADD CONSTRAINT crm_message_attempts_one_owner CHECK ((entry_id IS NULL) <> (enrollment_id IS NULL));
ALTER TABLE crm_message_attempts ADD COLUMN purpose TEXT NOT NULL DEFAULT 'RECOVERY' CHECK (purpose IN ('RECOVERY', 'ADVERTISING'));
CREATE INDEX crm_message_attempts_customer_recent ON crm_message_attempts (organization_id, customer_id, purpose, attempted_at DESC);
