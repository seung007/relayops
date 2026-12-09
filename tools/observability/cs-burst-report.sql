-- 6분 시험 뒤 결과(cs_ai_jobs). 시험 시작 시각을 :'since'로 넘긴다.
--   psql -v since="'2026-11-05 13:00:00+09'" -f tools/observability/cs-burst-report.sql
\echo '== 상태별 건수 (빠진 일 = READY·RUNNING으로 남은 것, 시험 뒤 몇 분 지나 0이어야 함)'
SELECT status, count(*) FROM cs_ai_jobs WHERE created_at >= :since GROUP BY status ORDER BY status;
\echo '== 접수부터 판정까지 (초): p50, p95, 최대'
SELECT round(percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM finished_at - created_at))::numeric, 2) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM finished_at - created_at))::numeric, 2) AS p95,
       round(max(EXTRACT(EPOCH FROM finished_at - created_at))::numeric, 2) AS max
FROM cs_ai_jobs WHERE created_at >= :since AND status = 'DONE';
\echo '== 10초 단위 접수 건수와 판정까지 평균 (몰림 구간에서 늘었다가 회복 구간에 줄어야 함)'
SELECT to_timestamp(floor(EXTRACT(EPOCH FROM created_at) / 10) * 10) AS slot, count(*) AS received,
       round(avg(EXTRACT(EPOCH FROM finished_at - created_at))::numeric, 2) AS avg_seconds
FROM cs_ai_jobs WHERE created_at >= :since GROUP BY 1 ORDER BY 1;
\echo '== 이어받기(실행 번호 2 이상)와 재시도'
SELECT count(*) FILTER (WHERE claim_no >= 2) AS reclaimed, count(*) FILTER (WHERE attempts >= 2) AS retried,
       count(*) FILTER (WHERE last_error = 'SUPERSEDED') AS superseded FROM cs_ai_jobs WHERE created_at >= :since;
\echo '== 판정 결과(이관 사유별)'
SELECT coalesce(c.handoff_reason, '자동 답변 또는 미이관') AS result, count(*) FROM cs_ai_jobs j JOIN conversations c ON c.id = j.conversation_id
WHERE j.created_at >= :since GROUP BY 1 ORDER BY 2 DESC;
