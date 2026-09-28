-- 데모 주문의 발송 예정일 (ADR-045 B1). 확인된 예정일이 없으면 배송 문의가 자동 안내되지 않으므로
-- 데모 화면에서 AC-E2E-01·13을 볼 수 있게 출고 전 데모 주문에 예정일을 넣는다. 실제 조직 데이터는 건드리지 않는다.
UPDATE fulfillments f SET expected_ship_date = CURRENT_DATE + 2
FROM orders o
WHERE o.organization_id = f.organization_id AND o.id = f.order_id
  AND o.organization_id = 1 AND o.order_number = 'DEMO-ORDER-1001'
  AND f.status = 'READY' AND f.expected_ship_date IS NULL;
