-- S6 합성 대용량 데이터(별도 DB relayops-s6-db 전용, 실제 고객 아님). psql -v customers=N [-v chunk=M]
-- 고객 N명, 고객당 주문 수는 치우친 분포(0건 고객 포함, 평균 약 10건), 주문 날짜는 기준 시각 전 730일 안 균등,
-- 취소 약 3%, 반품 환불 약 2%, 상담은 고객당 평균 3건. 모든 주문·품목·반품은 원천 사건 트리거를 그대로 거친다.
-- 무작위 값은 (고객 순번, 주문 순번, 용도)의 해시로 정해 묶음 크기·실행 순서와 관계없이 같은 데이터가 나온다(보고마다 대조 수가 달라지지 않게).
\if :{?chunk}
\else
\set chunk 1000
\endif
CREATE FUNCTION s6_rand(a BIGINT, b INT, salt INT) RETURNS DOUBLE PRECISION IMMUTABLE LANGUAGE sql AS
  $$ SELECT ('x' || substr(md5(a || ':' || b || ':' || salt), 1, 8))::bit(32)::bigint / 4294967296.0 $$;
DO $$
DECLARE org BIGINT;
BEGIN
  SELECT id INTO org FROM organizations WHERE name = 'F0 시험 회사 A';
  INSERT INTO products(organization_id, sku, name, category) VALUES (org, 'S6-A', 'S6 세제', 'HOME_APPLIANCE'), (org, 'S6-B', 'S6 샴푸', 'COSMETICS'), (org, 'S6-C', 'S6 커피', 'FOOD')
    ON CONFLICT DO NOTHING;
END $$;
SELECT id AS s6_org_id FROM organizations WHERE name = 'F0 시험 회사 A' \gset
\if :{?anchor}
\set s6_anchor :anchor
\else
SELECT now() AS s6_anchor \gset
\endif
CREATE TABLE s6_customers AS
  WITH c AS (
    INSERT INTO customers(organization_id, external_key, name, phone_masked)
    SELECT :s6_org_id, 's6-' || g, 'S6 합성 고객', '010-****-' || lpad((g % 10000)::text, 4, '0') FROM generate_series(1, :customers) g
    RETURNING id, external_key)
  SELECT id, substr(external_key, 4)::bigint AS rn FROM c;
ALTER TABLE s6_customers ADD COLUMN n_orders INT, ADD COLUMN n_conv INT;
UPDATE s6_customers SET n_orders = greatest(0, floor(exp(s6_rand(rn, 0, 1) * ln(48))) - 1)::int, n_conv = floor(s6_rand(rn, 0, 2) * 7)::int;
CREATE TABLE s6_orders(id BIGINT PRIMARY KEY, rn BIGINT, k INT, status TEXT);
-- 묶음 하나 = 최상위 문장 하나(자동 커밋). 프로시저 안 COMMIT은 CALL이 끝날 때까지 정리 기준(xmin)을 붙잡아
-- 회사 입력 순번 행의 옛 버전이 쌓이므로(S6 D1에서 확인) 쓰지 않는다.
CREATE FUNCTION s6_chunk(org BIGINT, anchor TIMESTAMPTZ, lo BIGINT, chunk INT) RETURNS INT LANGUAGE plpgsql AS $$
DECLARE done BIGINT; prods BIGINT[]; n INT;
BEGIN
  SELECT coalesce(max(id), 0) INTO done FROM s6_orders;
  SELECT array_agg(id ORDER BY id) INTO prods FROM products WHERE organization_id = org AND sku LIKE 'S6-%';
  WITH src AS (
    SELECT c.id AS customer_id, c.rn, k, s6_rand(c.rn, k, 4) AS rc
    FROM s6_customers c CROSS JOIN LATERAL generate_series(1, c.n_orders) k
    WHERE c.rn > lo AND c.rn <= lo + chunk ORDER BY c.rn, k),
  o AS (
    INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at, canceled_at)
    SELECT org, customer_id, 's6-' || rn || '-' || k, CASE WHEN rc < 0.03 THEN 'CANCELED' ELSE 'PAID' END, 9000 + (k % 5) * 1000,
           anchor - make_interval(secs => floor(s6_rand(rn, k, 3) * 730 * 86400)),
           CASE WHEN rc < 0.03 THEN anchor - interval '1 day' END
    FROM src RETURNING id, order_number, status)
  INSERT INTO s6_orders SELECT id, split_part(order_number, '-', 2)::bigint, split_part(order_number, '-', 3)::int, status FROM o;
  GET DIAGNOSTICS n = ROW_COUNT;
  INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id)
  SELECT org, o.id, 'S6 품목', 1, 9000, prods[1 + (o.rn + o.k) % 3] FROM s6_orders o WHERE o.id > done;
  INSERT INTO order_returns(order_id, organization_id, requested_at, received_at, refunded_at)
  SELECT o.id, org, anchor - interval '3 days', anchor - interval '2 days', anchor - interval '1 day'
  FROM s6_orders o WHERE o.id > done AND o.status = 'PAID' AND s6_rand(o.rn, o.k, 5) < 0.02;
  RETURN n;
END $$;
SELECT format('SELECT s6_chunk(%s, %L, %s, %s)', :s6_org_id, :'s6_anchor', lo, :chunk)
FROM generate_series(0, :customers - 1, :chunk) lo \gexec
-- 상담
INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome, created_at)
SELECT :s6_org_id, c.id, 'S6 합성 상담',
       CASE WHEN r < 0.8 THEN 'CLOSED' WHEN r < 0.9 THEN 'RESOLVED' ELSE 'IN_PROGRESS' END,
       CASE WHEN r < 0.7 THEN 'CONFIRMED_RESOLVED' WHEN r < 0.8 THEN 'FAILED' END,
       :'s6_anchor'::timestamptz - make_interval(secs => floor(s6_rand(c.rn, k, 7) * 365 * 86400))
FROM s6_customers c CROSS JOIN LATERAL generate_series(1, c.n_conv) k CROSS JOIN LATERAL (SELECT s6_rand(c.rn, k, 6) AS r) x;
SELECT (SELECT count(*) FROM s6_customers) AS customers, (SELECT count(*) FROM s6_orders) AS orders,
       (SELECT count(*) FROM conversations WHERE subject = 'S6 합성 상담') AS conversations;
