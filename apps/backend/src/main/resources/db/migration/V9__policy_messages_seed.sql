-- MVP 1 설계서 7절 고객 안내 정책 6개. 자동 답변은 이 원문을 그대로 인용한다 (문구를 풀어 쓰지 않는다).
-- 정책과 CS 유형을 연결해, 인용할 정책이 없는 유형은 자동 발송 조건(R1-4)에서 막는다.
ALTER TABLE policy_documents ADD COLUMN code VARCHAR(30);
ALTER TABLE policy_documents ADD CONSTRAINT uq_policy_code UNIQUE (organization_id, code);

CREATE TABLE policy_cs_types (
    organization_id BIGINT NOT NULL,
    policy_id BIGINT NOT NULL,
    cs_type VARCHAR(20) NOT NULL,
    PRIMARY KEY (organization_id, policy_id, cs_type),
    FOREIGN KEY (policy_id, organization_id) REFERENCES policy_documents(id, organization_id)
);

-- 데모 조직(1) 시드. 예전 데모 정책 2건(V2·V4)은 아래 POL-CAN-01·POL-SHIP-01로 대체하므로 퇴역시킨다.
-- 고객에게 그대로 나가는 문장은 이 6개만 남긴다.
UPDATE policy_index_entries SET status='RETIRED'
WHERE organization_id=1 AND policy_version_id IN (
    SELECT v.id FROM policy_versions v JOIN policy_documents d ON d.id=v.policy_id
    WHERE d.organization_id=1 AND d.code IS NULL
      AND d.title IN ('Demo cancellation policy', '출고 전 주문 취소 정책', '배송 조회 정책'));
UPDATE policy_versions SET status='RETIRED'
WHERE organization_id=1 AND policy_id IN (
    SELECT id FROM policy_documents WHERE organization_id=1 AND code IS NULL
      AND title IN ('Demo cancellation policy', '출고 전 주문 취소 정책', '배송 조회 정책'));

INSERT INTO policy_documents(organization_id, code, title)
SELECT 1, code, title FROM (VALUES
    ('POL-SHIP-01', '배송 지연 안내'),
    ('POL-SHIP-02', '배송 요금 안내'),
    ('POL-RET-01',  '단순변심 반품 안내'),
    ('POL-RET-02',  '반품 비용 안내'),
    ('POL-REF-01',  '환불 시점 안내'),
    ('POL-CAN-01',  '출고 전 전체 취소 안내')
) AS seed(code, title)
WHERE EXISTS (SELECT 1 FROM organizations WHERE id=1);

INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, allows_cancellation, body)
SELECT 1, d.id, 1, 'APPROVED', TIMESTAMPTZ '2026-01-01T00:00:00Z', seed.allows_cancellation, seed.body
FROM policy_documents d JOIN (VALUES
    ('POL-SHIP-01', FALSE, '(출고 전 · 확인된 발송 예정일이 있을 때) 주문하신 상품의 발송 예정일은 {발송예정일}입니다. 발송이 완료되면 송장번호로 배송 상태를 확인하실 수 있습니다. (출고 후 배송 중) 주문하신 상품은 {출고일}에 출고되었습니다. {택배사} 송장번호 {송장번호}로 현재 배송 위치를 확인하실 수 있습니다.'),
    ('POL-SHIP-02', FALSE, '기본 배송비는 주문 시 표시된 금액이며, 제주·도서산간 지역은 추가 배송비가 발생합니다.'),
    ('POL-RET-01',  FALSE, '단순변심 반품은 상품을 받으신 날부터 7일 이내 신청하실 수 있습니다. 사용하셨거나 훼손되어 상품 가치가 떨어진 경우에는 제한될 수 있으며, 반품 접수는 상담사가 도와드립니다.'),
    ('POL-RET-02',  FALSE, '단순변심으로 반품하시는 경우 왕복 배송비는 고객님 부담이며, 상품 하자나 오배송인 경우에는 회사가 부담합니다.'),
    ('POL-REF-01',  FALSE, '반품 상품이 회사에 도착한 날부터 영업일 기준 3일 이내 환불해 드립니다. 카드 결제의 경우 카드사 처리 일정에 따라 시간이 더 걸릴 수 있습니다.'),
    ('POL-CAN-01',  TRUE,  '출고 전 주문은 전체 취소를 요청하실 수 있습니다. 담당자 확인 후 결과를 안내해 드리겠습니다.')
) AS seed(code, allows_cancellation, body) ON seed.code = d.code
WHERE d.organization_id = 1;

INSERT INTO policy_cs_types(organization_id, policy_id, cs_type)
SELECT 1, d.id, seed.cs_type FROM policy_documents d JOIN (VALUES
    ('POL-SHIP-01', 'B1'), ('POL-SHIP-02', 'B5'), ('POL-RET-01', 'C1'),
    ('POL-RET-02', 'C3'), ('POL-REF-01', 'C4')
) AS seed(code, cs_type) ON seed.code = d.code
WHERE d.organization_id = 1;

INSERT INTO policy_index_entries(organization_id, policy_version_id, index_version, status)
SELECT v.organization_id, v.id, 'policy-index-v1', 'ACTIVE'
FROM policy_versions v JOIN policy_documents d ON d.id = v.policy_id
WHERE d.organization_id = 1 AND d.code IS NOT NULL;
