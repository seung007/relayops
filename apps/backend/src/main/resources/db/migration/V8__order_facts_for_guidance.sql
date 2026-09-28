-- MVP 1 설계서 7절 "같은 유형 안에서 안내가 갈리는 경우": 확인된 값이 있을 때만 자동 안내한다
-- B1 배송 지연: 출고 전은 발송 예정일, 출고 후는 출고일·택배사·송장번호
ALTER TABLE fulfillments ADD COLUMN expected_ship_date DATE;
ALTER TABLE fulfillments ADD COLUMN carrier VARCHAR(60);
ALTER TABLE fulfillments ADD COLUMN shipped_at TIMESTAMPTZ;

-- C4 환불: 반품 도착일로 법정 기한(전자상거래법 제18조 ②, LEGAL-DEADLINES L-15)을 판정한다
CREATE TABLE order_returns (
    order_id BIGINT PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    received_at TIMESTAMPTZ,
    refunded_at TIMESTAMPTZ,
    CHECK (refunded_at IS NULL OR received_at IS NOT NULL),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id)
);
