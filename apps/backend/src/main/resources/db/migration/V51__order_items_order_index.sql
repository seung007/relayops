-- 품목을 주문으로 찾는 색인(S6 D2). 고객 기본 정보·원천 사건 트리거·흐름이 (회사, 주문)으로 품목을 읽는데 색인이 없어
-- 고객 10만 명·품목 107만 행에서 조회 한 번이 전체 읽기(약 55ms)였고, 주문이 많은 고객의 기본 정보가 1초 가까이 걸렸다.
-- 표·열·제약을 바꾸지 않는 추가형이라 쓰기를 멈추지 않고 적용한다(docs/DEPLOYMENT.md V51).
CREATE INDEX IF NOT EXISTS order_items_org_order ON order_items (organization_id, order_id, id);
