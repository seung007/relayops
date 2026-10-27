-- 상태 값과 같은 행에 판단 근거를 남긴다(설계서 3부 B-3 customer_state_values.explanation, 부록 B-8 "고객 상태 조회의 발행 결과 읽기").
-- 조회는 이 칸을 읽어 상태·이유·근거를 같은 run/revision에서 돌려준다. 추가형 변경만 한다. 이전 행은 NULL로 남는다.
ALTER TABLE customer_state_values ADD COLUMN explanation JSONB;
