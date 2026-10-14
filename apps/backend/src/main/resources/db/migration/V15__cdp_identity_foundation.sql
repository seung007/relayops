-- MVP 2~3 구현 단계 1: 기반과 고객 식별 연결 (ADR-053, CONTRACTS 10.1·10.5 V15·10.8.3, 설계 v6 D2~D16)
-- MVP 1 테이블 변경(기존 행 채우기 포함)은 2026-10-14 사용자 승인.

-- ── 역할과 조직 설정 (D2·D58, 10.8.1) ─────────────────────────────
ALTER TABLE organization_members DROP CONSTRAINT IF EXISTS organization_members_role_check;
ALTER TABLE organization_members ADD CONSTRAINT organization_members_role_check
    CHECK (role IN ('ADMIN', 'MANAGER', 'AGENT', 'CX_MANAGER', 'PLANNER'));
INSERT INTO users(id, display_name) VALUES (3, 'CS/CX 관리자'), (4, '기획자') ON CONFLICT (id) DO NOTHING;
INSERT INTO organization_members(organization_id, user_id, role) VALUES (1, 3, 'CX_MANAGER'), (1, 4, 'PLANNER')
    ON CONFLICT DO NOTHING;
SELECT setval(pg_get_serial_sequence('users', 'id'), GREATEST((SELECT max(id) FROM users), 1));

ALTER TABLE organization_settings ADD COLUMN planner_can_approve_improvements BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE organization_settings ADD COLUMN analysis_as_of_default TIMESTAMPTZ;
ALTER TABLE organization_settings ADD COLUMN synthetic_world BOOLEAN NOT NULL DEFAULT FALSE;

-- ── 상품 (D15) ─────────────────────────────────────────────────────
CREATE TABLE products (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    sku VARCHAR(80) NOT NULL,
    name VARCHAR(160) NOT NULL,
    category VARCHAR(30) NOT NULL CHECK (category IN ('FOOD', 'APPAREL', 'HOME_APPLIANCE', 'COSMETICS', 'KITCHEN')),
    unit_cost BIGINT CHECK (unit_cost >= 0),
    list_price BIGINT CHECK (list_price >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, sku),
    UNIQUE (id, organization_id)
);

-- ── 수집 실행 (D13, 10.8.3) ────────────────────────────────────────
CREATE TABLE cdp_ingestion_runs (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    source_system VARCHAR(20) NOT NULL CHECK (source_system IN ('CRM', 'COMMERCE', 'INTERACTION')),
    batch_key VARCHAR(120) NOT NULL,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    status VARCHAR(20) NOT NULL CHECK (status IN ('COMPLETED', 'FAILED')),
    result JSONB NOT NULL DEFAULT '{}'::jsonb,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, source_system, batch_key),
    UNIQUE (id, organization_id)
);

-- ── MVP 1 주문 원장 확장 (D15) ─────────────────────────────────────
ALTER TABLE orders ADD COLUMN ordered_at TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN ordered_at_estimated BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE orders ADD COLUMN canceled_at TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN canceled_at_estimated BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE orders ADD COLUMN source_system VARCHAR(20) CHECK (source_system IN ('CRM', 'COMMERCE', 'INTERACTION'));
ALTER TABLE orders ADD COLUMN source_order_id VARCHAR(120);
ALTER TABLE orders ADD CONSTRAINT chk_orders_source_pair CHECK ((source_system IS NULL) = (source_order_id IS NULL));
CREATE UNIQUE INDEX uq_orders_source ON orders(organization_id, source_system, source_order_id) WHERE source_order_id IS NOT NULL;

ALTER TABLE order_items ADD COLUMN product_id BIGINT;
ALTER TABLE order_items ADD COLUMN unit_cost BIGINT CHECK (unit_cost >= 0);
ALTER TABLE order_items ADD CONSTRAINT fk_order_items_product FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id);

ALTER TABLE fulfillments ADD COLUMN delivered_at TIMESTAMPTZ;
ALTER TABLE fulfillments ADD COLUMN delivered_at_estimated BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE order_returns ADD COLUMN reason_code VARCHAR(20) CHECK (reason_code IN ('SIZE', 'DEFECT', 'DAMAGED', 'WRONG_ITEM', 'CHANGE_OF_MIND', 'OTHER'));
ALTER TABLE order_returns ADD COLUMN refund_amount BIGINT CHECK (refund_amount >= 0);
ALTER TABLE order_returns ADD COLUMN return_product_id BIGINT;
ALTER TABLE order_returns ADD CONSTRAINT fk_order_returns_product FOREIGN KEY (return_product_id, organization_id) REFERENCES products(id, organization_id);

-- 기존 MVP 1 행 채우기(10.5 V15). 추정으로 채운 열은 *_estimated = true, 채운 건수는 data_backfill_records에 남긴다
CREATE TABLE data_backfill_records (
    id BIGSERIAL PRIMARY KEY,
    migration VARCHAR(40) NOT NULL,
    table_name VARCHAR(60) NOT NULL,
    column_name VARCHAR(60) NOT NULL,
    rule TEXT NOT NULL,
    filled_count INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

WITH first_audit AS (
    SELECT (payload->>'orderId')::bigint AS order_id, organization_id, min(created_at) AS at
    FROM audit_events WHERE payload ? 'orderId' AND payload->>'orderId' ~ '^[0-9]+$'
    GROUP BY 1, 2
), filled AS (
    UPDATE orders o SET ordered_at = COALESCE(a.at, o.updated_at), ordered_at_estimated = TRUE
    FROM orders o2 LEFT JOIN first_audit a ON a.order_id = o2.id AND a.organization_id = o2.organization_id
    WHERE o.id = o2.id AND o.ordered_at IS NULL
    RETURNING o.id
)
INSERT INTO data_backfill_records(migration, table_name, column_name, rule, filled_count)
SELECT 'V15', 'orders', 'ordered_at', '가장 이른 감사 기록 시각(없으면 updated_at)', count(*) FROM filled;

WITH success AS (
    SELECT (payload->>'orderId')::bigint AS order_id, organization_id, min(created_at) AS at
    FROM audit_events WHERE event_type = 'CANCELLATION_SUCCEEDED' AND payload->>'orderId' ~ '^[0-9]+$'
    GROUP BY 1, 2
), filled AS (
    UPDATE orders o SET canceled_at = COALESCE(s.at, o.updated_at), canceled_at_estimated = TRUE
    FROM orders o2 LEFT JOIN success s ON s.order_id = o2.id AND s.organization_id = o2.organization_id
    WHERE o.id = o2.id AND o.status = 'CANCELED' AND o.canceled_at IS NULL
    RETURNING o.id
)
INSERT INTO data_backfill_records(migration, table_name, column_name, rule, filled_count)
SELECT 'V15', 'orders', 'canceled_at', '취소 성공 감사 기록 시각(없으면 updated_at)', count(*) FROM filled;

WITH filled AS (
    UPDATE fulfillments SET delivered_at = updated_at, delivered_at_estimated = TRUE
    WHERE status = 'DELIVERED' AND delivered_at IS NULL
    RETURNING order_id
)
INSERT INTO data_backfill_records(migration, table_name, column_name, rule, filled_count)
SELECT 'V15', 'fulfillments', 'delivered_at', 'fulfillments.updated_at', count(*) FROM filled;

ALTER TABLE orders ALTER COLUMN ordered_at SET DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE orders ALTER COLUMN ordered_at SET NOT NULL;

-- ── 원천 고객 레코드 (D4·D9, 변경 금지) ────────────────────────────
CREATE TABLE source_customer_records (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    source_system VARCHAR(20) NOT NULL CHECK (source_system IN ('CRM', 'COMMERCE', 'INTERACTION')),
    source_customer_id VARCHAR(120) NOT NULL,
    record_kind VARCHAR(10) NOT NULL CHECK (record_kind IN ('MEMBER', 'GUEST', 'CONTACT')),
    masked_name VARCHAR(80),
    name_hash VARCHAR(64),
    email_hash VARCHAR(64),
    masked_email VARCHAR(160),
    phone_hash VARCHAR(64),
    masked_phone VARCHAR(30),
    email_auto_link BOOLEAN NOT NULL DEFAULT FALSE,
    phone_auto_link BOOLEAN NOT NULL DEFAULT FALSE,
    hash_key_version VARCHAR(20) NOT NULL,
    ingestion_run_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, source_system, source_customer_id),
    UNIQUE (id, organization_id),
    FOREIGN KEY (ingestion_run_id, organization_id) REFERENCES cdp_ingestion_runs(id, organization_id)
);
CREATE INDEX idx_scr_email ON source_customer_records(organization_id, email_hash) WHERE email_hash IS NOT NULL;
CREATE INDEX idx_scr_phone ON source_customer_records(organization_id, phone_hash) WHERE phone_hash IS NOT NULL;

-- 검토 묶음(D10). 상태는 묶음 안 레코드의 현재 연결에서 계산한다
CREATE TABLE identity_review_groups (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (id, organization_id)
);

-- 식별 연결(추가만). 레코드별 최신 행이 현재 연결이다
CREATE TABLE identity_links (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    record_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    link_rule VARCHAR(20) NOT NULL CHECK (link_rule IN ('SOURCE_ID', 'EMAIL', 'PHONE', 'NEW_PROFILE', 'MANUAL', 'REVIEW_REQUIRED')),
    link_evidence VARCHAR(20) CHECK (link_evidence IN ('VERIFIED_ID', 'EMAIL_ONLY', 'PHONE_ONLY', 'EMAIL_AND_PHONE', 'MANUAL')),
    review_group_id BIGINT,
    decision VARCHAR(20) CHECK (decision IN ('SAME_CUSTOMER', 'SEPARATE')),
    decided_by BIGINT REFERENCES users(id),
    reason VARCHAR(300),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (link_rule <> 'REVIEW_REQUIRED' OR review_group_id IS NOT NULL),
    CHECK (link_rule <> 'MANUAL' OR (decision IS NOT NULL AND decided_by IS NOT NULL)),
    FOREIGN KEY (record_id, organization_id) REFERENCES source_customer_records(id, organization_id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (review_group_id, organization_id) REFERENCES identity_review_groups(id, organization_id),
    UNIQUE (id, organization_id)
);
CREATE INDEX idx_identity_links_record ON identity_links(organization_id, record_id, id DESC);
CREATE INDEX idx_identity_links_group ON identity_links(organization_id, review_group_id) WHERE review_group_id IS NOT NULL;

CREATE TABLE identity_link_candidates (
    link_id BIGINT NOT NULL,
    organization_id BIGINT NOT NULL,
    candidate_customer_id BIGINT NOT NULL,
    conflict_reasons VARCHAR(2)[] NOT NULL,
    PRIMARY KEY (link_id, candidate_customer_id),
    FOREIGN KEY (link_id, organization_id) REFERENCES identity_links(id, organization_id),
    FOREIGN KEY (candidate_customer_id, organization_id) REFERENCES customers(id, organization_id)
);

-- 모호 식별자(추가만, D10): 이후 자동 연결에 쓰지 않는다
CREATE TABLE identity_ambiguous_identifiers (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    identifier_kind VARCHAR(10) NOT NULL CHECK (identifier_kind IN ('EMAIL', 'PHONE')),
    identifier_hash VARCHAR(64) NOT NULL,
    reason VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_ambiguous_identifier ON identity_ambiguous_identifiers(organization_id, identifier_kind, identifier_hash);

-- 별칭(추가만, D11). 별칭 고객별 최신 행이 현재 기준 고객이다. 원장 행은 옮기지 않는다
CREATE TABLE customer_aliases (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    alias_customer_id BIGINT NOT NULL,
    canonical_customer_id BIGINT NOT NULL,
    created_by BIGINT REFERENCES users(id),
    reason VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (alias_customer_id <> canonical_customer_id),
    FOREIGN KEY (alias_customer_id, organization_id) REFERENCES customers(id, organization_id),
    FOREIGN KEY (canonical_customer_id, organization_id) REFERENCES customers(id, organization_id)
);
CREATE INDEX idx_customer_aliases ON customer_aliases(organization_id, alias_customer_id, id DESC);

-- ── 상품 후기 (D15). 글이 있는 후기의 VOC 원천 연결은 단계 2(V16) ──
CREATE TABLE product_reviews (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    source_system VARCHAR(20) NOT NULL CHECK (source_system IN ('CRM', 'COMMERCE', 'INTERACTION')),
    source_review_id VARCHAR(120) NOT NULL,
    product_id BIGINT NOT NULL,
    order_id BIGINT,
    source_customer_record_id BIGINT,
    rating SMALLINT NOT NULL CHECK (rating BETWEEN 1 AND 5),
    body TEXT,
    written_at TIMESTAMPTZ NOT NULL,
    ingestion_run_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, source_system, source_review_id),
    UNIQUE (id, organization_id),
    FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id),
    FOREIGN KEY (source_customer_record_id, organization_id) REFERENCES source_customer_records(id, organization_id),
    FOREIGN KEY (ingestion_run_id, organization_id) REFERENCES cdp_ingestion_runs(id, organization_id)
);

-- ── 추가만·변경 금지 트리거 (10.5 공통) ────────────────────────────
CREATE FUNCTION reject_cdp_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = 'P0001';
END;
$$;
CREATE TRIGGER trg_source_customer_records_immutable BEFORE UPDATE OR DELETE ON source_customer_records
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_identity_links_append_only BEFORE UPDATE OR DELETE ON identity_links
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_identity_link_candidates_append_only BEFORE UPDATE OR DELETE ON identity_link_candidates
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_identity_ambiguous_append_only BEFORE UPDATE OR DELETE ON identity_ambiguous_identifiers
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_customer_aliases_append_only BEFORE UPDATE OR DELETE ON customer_aliases
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
CREATE TRIGGER trg_product_reviews_immutable BEFORE UPDATE OR DELETE ON product_reviews
    FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
