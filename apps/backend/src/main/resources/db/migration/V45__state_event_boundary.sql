-- 상태 계산·정정의 사건 경계와 설정 복사본(설계서 부록 B-8 "상태 계산·상점 주기·복귀·정정의 사건 경계"). 추가형 변경만 한다.
-- 이미 적용된 V44는 고치지 않고, 주문 사실 함수에 구매 시각 추정 여부만 더해 다시 만든다.
ALTER TABLE customer_state_runs ADD COLUMN input_event_seq BIGINT, ADD COLUMN settings_snapshot JSONB, ADD COLUMN customer_id_watermark BIGINT;
ALTER TABLE crm_state_corrections ADD COLUMN input_event_seq BIGINT;
ALTER TABLE crm_store_cycle_daily ADD COLUMN input_event_seq BIGINT;

CREATE OR REPLACE FUNCTION crm_order_facts(o orders) RETURNS JSONB AS $$
    SELECT jsonb_build_object('orderId', o.id, 'customerId', o.customer_id, 'status', o.status, 'orderedAt', o.ordered_at,
                              'orderedAtEstimated', o.ordered_at_estimated, 'canceledAt', o.canceled_at)
$$ LANGUAGE sql IMMUTABLE;

-- 구매 시각 추정 여부가 바뀌어도 사건을 남긴다(상태 근거의 sourceOrders에 쓰임). 나머지 동작은 V44와 같다.
CREATE OR REPLACE FUNCTION crm_orders_source_event() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        PERFORM crm_record_source_event(NEW.organization_id, NEW.customer_id, NEW.id, 'ORDER', NEW.id::text, 'ORDER_PLACED', NEW.ordered_at, crm_order_facts(NEW), FALSE);
    ELSIF TG_OP = 'UPDATE' THEN
        IF (NEW.status, NEW.customer_id, NEW.ordered_at, NEW.ordered_at_estimated, NEW.canceled_at)
           IS DISTINCT FROM (OLD.status, OLD.customer_id, OLD.ordered_at, OLD.ordered_at_estimated, OLD.canceled_at) THEN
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
