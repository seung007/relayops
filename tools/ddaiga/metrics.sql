-- 뛰다가 아메리카노(정의 밖 사람 전용 고객사) 연결 측정(설계서 2부 10장 "측정", ADR-063).
-- 글 원문은 읽지 않는다. 번호·시각·유형·결과 코드만 센다. 값은 실행한 시점의 실제 DB에서 나온 것만 성과로 쓴다(측정 전 수치를 적지 않음).
-- 실행: docker exec -i relayops-synthetic-postgres-1 psql -U relayops -d relayops < tools/ddaiga/metrics.sql
-- 기간은 최근 30일이다. 바꾸려면 interval '30 days'를 모두 같은 값으로 고친다.

\set ON_ERROR_STOP on

-- 1) 가져온 문의: 날마다 새 문의·이어 쓴 글·문의 번호를 몰라 상담에 못 붙인 글(ORPHAN)
SELECT date_trunc('day', i.received_at AT TIME ZONE 'Asia/Seoul')::date AS day_kst,
       count(*) FILTER (WHERE i.kind = 'inquiry' AND i.outcome = 'STORED') AS new_inquiries,
       count(*) FILTER (WHERE i.kind = 'message' AND i.outcome = 'STORED') AS follow_ups,
       count(*) FILTER (WHERE i.outcome = 'ORPHAN') AS orphans
FROM ddaiga_inbound_items i
JOIN human_only_tenants t ON t.organization_id = i.organization_id AND t.tenant_key = 'ddaiga-americano'
WHERE i.received_at >= now() - interval '30 days'
GROUP BY 1 ORDER BY 1;

-- 2) 첫 답까지 걸린 시간: 상담의 첫 방문자 글(사이트에 저장된 시각) → 첫 상담사 공개 답. 답이 없는 상담은 따로 센다
WITH first_in AS (
    SELECT i.conversation_id, min(i.site_created_at) AS asked_at
    FROM ddaiga_inbound_items i
    JOIN human_only_tenants t ON t.organization_id = i.organization_id AND t.tenant_key = 'ddaiga-americano'
    WHERE i.outcome = 'STORED' AND i.received_at >= now() - interval '30 days'
    GROUP BY i.conversation_id
), first_out AS (
    SELECT m.conversation_id, min(m.created_at) AS answered_at
    FROM messages m JOIN first_in f ON f.conversation_id = m.conversation_id
    WHERE m.sender_type = 'AGENT' AND m.generated_by = 'HUMAN' AND NOT m.is_internal AND m.sender_id IS NOT NULL
    GROUP BY m.conversation_id
)
SELECT count(*) AS conversations,
       count(o.answered_at) AS answered,
       count(*) - count(o.answered_at) AS not_answered_yet,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM o.answered_at - f.asked_at)) / 60)::numeric, 1) AS median_minutes,
       round((percentile_cont(0.9) WITHIN GROUP (ORDER BY extract(epoch FROM o.answered_at - f.asked_at)) / 60)::numeric, 1) AS p90_minutes
FROM first_in f LEFT JOIN first_out o ON o.conversation_id = f.conversation_id;

-- 3) 유형 제안 분포와 넘김 비율. 넘김 = 분류기가 스스로 거절(rejected)한 제안, 즉 정의 안 고객사였다면 사람에게 넘겼을 몫.
--    이 고객사는 모든 문의를 사람이 답하므로 이 비율은 "경계 확인용 관측"이지 자동 처리 비율이 아니다. 오래된 제안(STALE)은 뺀다
SELECT p.suggested_type,
       count(*) AS suggestions,
       count(*) FILTER (WHERE p.rejected) AS rejected,
       round(100.0 * count(*) FILTER (WHERE p.rejected) / nullif(count(*), 0), 1) AS handoff_pct
FROM ml_predictions p
JOIN ddaiga_conversations d ON d.conversation_id = p.conversation_id AND d.organization_id = p.organization_id
WHERE p.status IN ('SHADOW', 'SUGGESTED') AND p.created_at >= now() - interval '30 days'
GROUP BY ROLLUP (p.suggested_type)
ORDER BY p.suggested_type NULLS LAST;

-- 3-1) 제안과 상담사 확정이 같았나(확정이 있는 제안만). 정답 자료가 쌓이기 전에는 건수만 본다
SELECT count(*) AS decided,
       count(*) FILTER (WHERE td.decided_type = p.suggested_type) AS same_as_suggestion,
       count(*) FILTER (WHERE td.decided_type <> p.suggested_type) AS changed_by_agent
FROM ml_type_decisions td
JOIN ml_predictions p ON p.id = td.prediction_id AND p.organization_id = td.organization_id
JOIN ddaiga_conversations d ON d.conversation_id = td.conversation_id AND d.organization_id = td.organization_id
WHERE td.created_at >= now() - interval '30 days';

-- 4) 돌려보내기 성공률과 재시도: 연결 이력의 시도별 결과(REPLY·LABEL), 지금 멈춰 있는 항목과 누적 재시도
SELECT l.direction,
       count(*) AS attempts,
       count(*) FILTER (WHERE l.result_code = 'OK') AS ok,
       round(100.0 * count(*) FILTER (WHERE l.result_code = 'OK') / nullif(count(*), 0), 1) AS success_pct,
       count(*) FILTER (WHERE l.result_code LIKE 'RETRY%') AS retried,
       count(*) FILTER (WHERE l.result_code LIKE 'STOP%' OR l.result_code LIKE 'HALT%') AS stopped
FROM ddaiga_sync_log l
JOIN human_only_tenants t ON t.organization_id = l.organization_id AND t.tenant_key = 'ddaiga-americano'
WHERE l.direction IN ('INBOUND', 'REPLY', 'LABEL') AND l.created_at >= now() - interval '30 days'
GROUP BY l.direction ORDER BY l.direction;

SELECT 'replies' AS kind, count(*) FILTER (WHERE stopped_reason IS NOT NULL AND stopped_reason <> 'TEST_RESET') AS stopped_now,
       coalesce(sum(retries_total), 0) AS retries_total
FROM ddaiga_outbound_replies
UNION ALL
SELECT 'labels', count(*) FILTER (WHERE stopped_reason IS NOT NULL AND stopped_reason <> 'TEST_RESET'), coalesce(sum(retries_total), 0)
FROM ddaiga_outbound_labels;

-- 5) 멈춤 뒤 몰려 들어온 문의: 사이트 저장 → RelayOps 수신이 10분을 넘긴 항목(평소 간격 3분 + 사이트 10초 지연을 넘김).
--    같은 분에 받은 묶음으로 모아 언제 얼마나 몰렸는지 본다
SELECT date_trunc('minute', i.received_at AT TIME ZONE 'Asia/Seoul') AS received_minute_kst,
       count(*) AS items,
       round((max(extract(epoch FROM i.received_at - i.site_created_at)) / 60)::numeric, 1) AS max_lag_minutes
FROM ddaiga_inbound_items i
JOIN human_only_tenants t ON t.organization_id = i.organization_id AND t.tenant_key = 'ddaiga-americano'
WHERE i.received_at - i.site_created_at > interval '10 minutes' AND i.received_at >= now() - interval '30 days'
GROUP BY 1 ORDER BY 1;

-- 6) 연결 상태: 커서가 마지막으로 움직인 시각과 멈춤 사유(멈췄으면 배포 문서 17장의 풀기 절차)
SELECT s.last_inbound_at, s.inbound_halted_reason, s.outbound_halted_reason, s.halted_at
FROM ddaiga_sync_state s JOIN human_only_tenants t ON t.organization_id = s.organization_id AND t.tenant_key = 'ddaiga-americano';
