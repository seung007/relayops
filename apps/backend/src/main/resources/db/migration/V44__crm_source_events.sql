-- 주문 원천 사건과 회사별 커밋 순번(설계서 부록 B-2, B-3 crm_tenant_cursors·crm_source_events,
-- 부록 B-8 "주문 원천 사건과 재구매 선정 입력 경계"). 추가형 변경만 한다.
-- 쓰기는 트리거가 업무 행과 같은 트랜잭션에서 회사 커서 행을 잠그고(커밋까지 유지) 다음 번호를 받아 사건을 넣는다.
-- 그래서 같은 회사 안에서 번호 순서 = 커밋 순서이고, 실패하면 업무 데이터·사건·커서가 함께 롤백된다.

CREATE TABLE crm_tenant_cursors (
    organization_id BIGINT PRIMARY KEY REFERENCES organizations(id),
    committed_input_seq BIGINT NOT NULL DEFAULT 0,
    -- 전환 기준선: 이 번호까지는 V44 실행 때 상태를 한 번 적은 것(그 이전 변경 이력 없음). 마이그레이션 뒤 생긴 회사는 0.
    baseline_input_seq BIGINT NOT NULL DEFAULT 0,
    baseline_at TIMESTAMPTZ
);

CREATE TABLE crm_source_events (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    input_seq BIGINT NOT NULL,
    customer_id BIGINT,
    order_id BIGINT,
    source_type TEXT NOT NULL CHECK (source_type IN ('ORDER', 'ORDER_LINE', 'PAYMENT', 'RETURN')),
    source_id TEXT NOT NULL,
    source_revision TEXT NOT NULL,
    event_type TEXT NOT NULL,
    -- 원장에 사실 시각이 있을 때만(구매·취소·반품 환불). 없으면 NULL이고 만들어 내지 않는다.
    occurred_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    payload JSONB NOT NULL,
    supersedes_id BIGINT,
    baseline BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (organization_id, input_seq),
    UNIQUE (organization_id, source_type, source_id, source_revision, event_type)
);
CREATE INDEX crm_source_events_customer ON crm_source_events (organization_id, customer_id, occurred_at, id);
CREATE INDEX crm_source_events_source ON crm_source_events (organization_id, source_type, source_id, input_seq DESC);
CREATE INDEX crm_source_events_order ON crm_source_events (organization_id, order_id, source_type, input_seq DESC);

CREATE FUNCTION crm_source_events_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'crm_source_events is append-only';
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_source_events_no_change BEFORE UPDATE OR DELETE ON crm_source_events
    FOR EACH ROW EXECUTE FUNCTION crm_source_events_append_only();

-- 회사 커서 행을 잠그고 다음 번호를 돌려준다. 잠금은 호출한 트랜잭션이 끝날 때까지 유지된다.
CREATE FUNCTION crm_next_input_seq(org BIGINT) RETURNS BIGINT AS $$
DECLARE next_seq BIGINT;
BEGIN
    INSERT INTO crm_tenant_cursors(organization_id) VALUES (org) ON CONFLICT (organization_id) DO NOTHING;
    UPDATE crm_tenant_cursors SET committed_input_seq = committed_input_seq + 1 WHERE organization_id = org
        RETURNING committed_input_seq INTO next_seq;
    RETURN next_seq;
END; $$ LANGUAGE plpgsql;

-- 원천 행마다 revision을 1부터 늘린다(커서 잠금 아래라 같은 회사의 다른 쓰기와 겹치지 않음).
CREATE FUNCTION crm_record_source_event(org BIGINT, customer BIGINT, order_ref BIGINT, kind TEXT, source_ref TEXT, event TEXT,
                                        occurred TIMESTAMPTZ, facts JSONB, is_baseline BOOLEAN) RETURNS VOID AS $$
DECLARE next_seq BIGINT; revision BIGINT;
BEGIN
    next_seq := crm_next_input_seq(org);
    SELECT count(*) + 1 INTO revision FROM crm_source_events WHERE organization_id = org AND source_type = kind AND source_id = source_ref;
    INSERT INTO crm_source_events(organization_id, input_seq, customer_id, order_id, source_type, source_id, source_revision, event_type,
                                  occurred_at, payload, baseline)
    VALUES (org, next_seq, customer, order_ref, kind, source_ref, revision::text, event, occurred, facts, is_baseline);
END; $$ LANGUAGE plpgsql;

CREATE FUNCTION crm_order_facts(o orders) RETURNS JSONB AS $$
    SELECT jsonb_build_object('orderId', o.id, 'customerId', o.customer_id, 'status', o.status, 'orderedAt', o.ordered_at, 'canceledAt', o.canceled_at)
$$ LANGUAGE sql IMMUTABLE;
CREATE FUNCTION crm_line_facts(l order_items) RETURNS JSONB AS $$
    SELECT jsonb_build_object('lineId', l.id, 'orderId', l.order_id, 'productId', l.product_id, 'status', l.status)
$$ LANGUAGE sql IMMUTABLE;
CREATE FUNCTION crm_payment_facts(p payments) RETURNS JSONB AS $$
    SELECT jsonb_build_object('orderId', p.order_id, 'status', p.status)
$$ LANGUAGE sql IMMUTABLE;
CREATE FUNCTION crm_return_facts(r order_returns) RETURNS JSONB AS $$
    SELECT jsonb_build_object('orderId', r.order_id, 'receivedAt', r.received_at, 'refundedAt', r.refunded_at)
$$ LANGUAGE sql IMMUTABLE;

-- 상품 주기 판·흐름 설정도 같은 번호로 고정한다.
ALTER TABLE crm_product_cycles ADD COLUMN input_seq BIGINT;
ALTER TABLE job_runs ADD COLUMN input_event_seq BIGINT;

CREATE TABLE crm_flow_setting_versions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    flow_key TEXT NOT NULL,
    input_seq BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL,
    activated_at TIMESTAMPTZ,
    control_percent INTEGER NOT NULL,
    emergency_paused BOOLEAN NOT NULL,
    baseline BOOLEAN NOT NULL DEFAULT FALSE,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (organization_id, input_seq)
);
CREATE INDEX crm_flow_setting_versions_lookup ON crm_flow_setting_versions (organization_id, flow_key, input_seq DESC);
CREATE TRIGGER crm_flow_setting_versions_no_change BEFORE UPDATE OR DELETE ON crm_flow_setting_versions
    FOR EACH ROW EXECUTE FUNCTION crm_source_events_append_only();

-- 전환 기준선: 지금 있는 행을 회사마다 그때 상태로 한 번 적는다(변경 이력은 만들지 않음).
DO $$
DECLARE org RECORD; o orders; l order_items; p payments; r order_returns; c RECORD; f RECORD; customer BIGINT;
BEGIN
    FOR org IN SELECT id FROM organizations ORDER BY id LOOP
        INSERT INTO crm_tenant_cursors(organization_id) VALUES (org.id) ON CONFLICT (organization_id) DO NOTHING;
        FOR o IN SELECT * FROM orders WHERE organization_id = org.id ORDER BY id LOOP
            PERFORM crm_record_source_event(org.id, o.customer_id, o.id, 'ORDER', o.id::text, 'ORDER_BASELINE', o.ordered_at, crm_order_facts(o), TRUE);
        END LOOP;
        FOR l IN SELECT * FROM order_items WHERE organization_id = org.id ORDER BY id LOOP
            SELECT customer_id INTO customer FROM orders WHERE id = l.order_id;
            PERFORM crm_record_source_event(org.id, customer, l.order_id, 'ORDER_LINE', l.id::text, 'ORDER_LINE_BASELINE', NULL, crm_line_facts(l), TRUE);
        END LOOP;
        FOR p IN SELECT * FROM payments WHERE organization_id = org.id ORDER BY order_id LOOP
            SELECT customer_id INTO customer FROM orders WHERE id = p.order_id;
            PERFORM crm_record_source_event(org.id, customer, p.order_id, 'PAYMENT', p.order_id::text, 'PAYMENT_BASELINE', NULL, crm_payment_facts(p), TRUE);
        END LOOP;
        FOR r IN SELECT * FROM order_returns WHERE organization_id = org.id ORDER BY order_id LOOP
            SELECT customer_id INTO customer FROM orders WHERE id = r.order_id;
            PERFORM crm_record_source_event(org.id, customer, r.order_id, 'RETURN', r.order_id::text, 'RETURN_BASELINE', r.refunded_at, crm_return_facts(r), TRUE);
        END LOOP;
        FOR c IN SELECT id FROM crm_product_cycles WHERE organization_id = org.id ORDER BY id LOOP
            UPDATE crm_product_cycles SET input_seq = crm_next_input_seq(org.id) WHERE id = c.id;
        END LOOP;
        FOR f IN SELECT * FROM crm_flows WHERE organization_id = org.id ORDER BY flow_key LOOP
            INSERT INTO crm_flow_setting_versions(organization_id, flow_key, input_seq, enabled, activated_at, control_percent, emergency_paused, baseline)
            VALUES (org.id, f.flow_key, crm_next_input_seq(org.id), f.enabled, f.activated_at, f.control_percent, f.emergency_paused, TRUE);
        END LOOP;
        UPDATE crm_tenant_cursors SET baseline_input_seq = committed_input_seq, baseline_at = clock_timestamp() WHERE organization_id = org.id;
    END LOOP;
END $$;
ALTER TABLE crm_product_cycles ALTER COLUMN input_seq SET NOT NULL;

-- 이후 쓰기: 선정 관련 칸이 실제로 바뀔 때만 사건(같은 값으로 다시 쓰면 사건 없음).
CREATE FUNCTION crm_orders_source_event() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        PERFORM crm_record_source_event(NEW.organization_id, NEW.customer_id, NEW.id, 'ORDER', NEW.id::text, 'ORDER_PLACED', NEW.ordered_at, crm_order_facts(NEW), FALSE);
    ELSIF TG_OP = 'UPDATE' THEN
        IF (NEW.status, NEW.customer_id, NEW.ordered_at, NEW.canceled_at) IS DISTINCT FROM (OLD.status, OLD.customer_id, OLD.ordered_at, OLD.canceled_at) THEN
            IF NEW.status = 'CANCELED' AND OLD.status <> 'CANCELED' THEN
                PERFORM crm_record_source_event(NEW.organization_id, NEW.customer_id, NEW.id, 'ORDER', NEW.id::text, 'ORDER_CANCELED', NEW.canceled_at, crm_order_facts(NEW), FALSE);
            ELSE
                PERFORM crm_record_source_event(NEW.organization_id, NEW.customer_id, NEW.id, 'ORDER', NEW.id::text, 'ORDER_CHANGED', NULL, crm_order_facts(NEW), FALSE);
            END IF;
        END IF;
    ELSE
        PERFORM crm_record_source_event(OLD.organization_id, OLD.customer_id, OLD.id, 'ORDER', OLD.id::text, 'ORDER_DELETED', NULL,
                                        crm_order_facts(OLD) || '{"deleted": true}'::jsonb, FALSE);
    END IF;
    RETURN NULL;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_orders_source_event AFTER INSERT OR UPDATE OR DELETE ON orders FOR EACH ROW EXECUTE FUNCTION crm_orders_source_event();

CREATE FUNCTION crm_order_items_source_event() RETURNS trigger AS $$
DECLARE customer BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        SELECT customer_id INTO customer FROM orders WHERE id = OLD.order_id;
        PERFORM crm_record_source_event(OLD.organization_id, customer, OLD.order_id, 'ORDER_LINE', OLD.id::text, 'ORDER_LINE_DELETED', NULL,
                                        crm_line_facts(OLD) || '{"deleted": true}'::jsonb, FALSE);
        RETURN NULL;
    END IF;
    SELECT customer_id INTO customer FROM orders WHERE id = NEW.order_id;
    IF TG_OP = 'INSERT' THEN
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'ORDER_LINE', NEW.id::text, 'ORDER_LINE_ADDED', NULL, crm_line_facts(NEW), FALSE);
    ELSIF (NEW.order_id, NEW.product_id, NEW.status) IS DISTINCT FROM (OLD.order_id, OLD.product_id, OLD.status) THEN
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'ORDER_LINE', NEW.id::text,
                                        CASE WHEN NEW.status = 'CANCELED' AND OLD.status <> 'CANCELED' THEN 'ORDER_LINE_CANCELED' ELSE 'ORDER_LINE_CHANGED' END,
                                        NULL, crm_line_facts(NEW), FALSE);
    END IF;
    RETURN NULL;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_order_items_source_event AFTER INSERT OR UPDATE OR DELETE ON order_items FOR EACH ROW EXECUTE FUNCTION crm_order_items_source_event();

CREATE FUNCTION crm_payments_source_event() RETURNS trigger AS $$
DECLARE customer BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        SELECT customer_id INTO customer FROM orders WHERE id = OLD.order_id;
        PERFORM crm_record_source_event(OLD.organization_id, customer, OLD.order_id, 'PAYMENT', OLD.order_id::text, 'PAYMENT_DELETED', NULL,
                                        crm_payment_facts(OLD) || '{"deleted": true}'::jsonb, FALSE);
        RETURN NULL;
    END IF;
    SELECT customer_id INTO customer FROM orders WHERE id = NEW.order_id;
    IF TG_OP = 'INSERT' THEN
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'PAYMENT', NEW.order_id::text, 'PAYMENT_RECORDED', NULL, crm_payment_facts(NEW), FALSE);
    ELSIF NEW.status IS DISTINCT FROM OLD.status THEN
        -- 결제 환불은 원장에 시각 칸이 없어 occurred_at을 비운다
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'PAYMENT', NEW.order_id::text,
                                        CASE WHEN NEW.status = 'REFUNDED' THEN 'PAYMENT_REFUNDED' ELSE 'PAYMENT_CHANGED' END, NULL, crm_payment_facts(NEW), FALSE);
    END IF;
    RETURN NULL;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_payments_source_event AFTER INSERT OR UPDATE OR DELETE ON payments FOR EACH ROW EXECUTE FUNCTION crm_payments_source_event();

CREATE FUNCTION crm_order_returns_source_event() RETURNS trigger AS $$
DECLARE customer BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        SELECT customer_id INTO customer FROM orders WHERE id = OLD.order_id;
        PERFORM crm_record_source_event(OLD.organization_id, customer, OLD.order_id, 'RETURN', OLD.order_id::text, 'RETURN_DELETED', NULL,
                                        crm_return_facts(OLD) || '{"deleted": true}'::jsonb, FALSE);
        RETURN NULL;
    END IF;
    SELECT customer_id INTO customer FROM orders WHERE id = NEW.order_id;
    IF TG_OP = 'INSERT' THEN
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'RETURN', NEW.order_id::text,
                                        CASE WHEN NEW.refunded_at IS NOT NULL THEN 'RETURN_REFUNDED' ELSE 'RETURN_RECORDED' END, NEW.refunded_at,
                                        crm_return_facts(NEW), FALSE);
    ELSIF (NEW.received_at, NEW.refunded_at) IS DISTINCT FROM (OLD.received_at, OLD.refunded_at) THEN
        PERFORM crm_record_source_event(NEW.organization_id, customer, NEW.order_id, 'RETURN', NEW.order_id::text,
                                        CASE WHEN NEW.refunded_at IS NOT NULL AND OLD.refunded_at IS NULL THEN 'RETURN_REFUNDED' ELSE 'RETURN_CHANGED' END,
                                        CASE WHEN NEW.refunded_at IS NOT NULL AND OLD.refunded_at IS NULL THEN NEW.refunded_at END, crm_return_facts(NEW), FALSE);
    END IF;
    RETURN NULL;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_order_returns_source_event AFTER INSERT OR UPDATE OR DELETE ON order_returns FOR EACH ROW EXECUTE FUNCTION crm_order_returns_source_event();

CREATE FUNCTION crm_product_cycles_input_seq() RETURNS trigger AS $$
BEGIN
    NEW.input_seq := crm_next_input_seq(NEW.organization_id);
    RETURN NEW;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_product_cycles_input_seq BEFORE INSERT ON crm_product_cycles FOR EACH ROW EXECUTE FUNCTION crm_product_cycles_input_seq();

CREATE FUNCTION crm_flows_setting_version() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' OR (NEW.enabled, NEW.activated_at, NEW.control_percent, NEW.emergency_paused)
                           IS DISTINCT FROM (OLD.enabled, OLD.activated_at, OLD.control_percent, OLD.emergency_paused) THEN
        INSERT INTO crm_flow_setting_versions(organization_id, flow_key, input_seq, enabled, activated_at, control_percent, emergency_paused)
        VALUES (NEW.organization_id, NEW.flow_key, crm_next_input_seq(NEW.organization_id), NEW.enabled, NEW.activated_at, NEW.control_percent,
                NEW.emergency_paused);
    END IF;
    RETURN NULL;
END; $$ LANGUAGE plpgsql;
CREATE TRIGGER crm_flows_setting_version AFTER INSERT OR UPDATE ON crm_flows FOR EACH ROW EXECUTE FUNCTION crm_flows_setting_version();
