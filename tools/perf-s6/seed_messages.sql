-- R1 상담 목록 부하용 합성 메시지(seed.sql 다음에 실행). 상담마다 고객 문의 1건, 60%는 직원 공개 답변, 그중 절반(전체 30%)은 고객 재문의, 10%는 내부 메모.
-- 해시 고정값(s6_rand)이라 같은 상담 수면 같은 결과. 합성 DB(relayops-s6-db)에서만 쓴다.
WITH c AS (SELECT id, organization_id, row_number() OVER (ORDER BY id) AS rn FROM conversations WHERE subject = 'S6 합성 상담')
INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, is_internal, body)
SELECT organization_id, id, m.sender, 'HUMAN', m.internal, 'S6 합성 메시지'
FROM c CROSS JOIN LATERAL (VALUES
    (1, 'CUSTOMER', FALSE, TRUE),
    (2, 'AGENT', FALSE, s6_rand(c.rn, 1, 31) < 0.6),
    (3, 'CUSTOMER', FALSE, s6_rand(c.rn, 1, 31) < 0.3),
    (4, 'AGENT', TRUE, s6_rand(c.rn, 2, 31) < 0.1)) AS m(step, sender, internal, keep)
WHERE m.keep
ORDER BY c.id, m.step;
SELECT 'messages '||count(*) FROM messages WHERE body = 'S6 합성 메시지';
