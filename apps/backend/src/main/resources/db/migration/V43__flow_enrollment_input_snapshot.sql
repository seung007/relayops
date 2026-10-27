-- 흐름 진입 때 실제로 쓴 입력과 통과한 조건(설계서 3부 B-3 flow_enrollments.input_snapshot·decision_reasons, 부록 B-8 "흐름 진입 선정 근거 기록").
-- 추가형 변경만 한다. 진입 때 한 번 쓰고 고치지 않는다. 이전 진입은 NULL(근거 미보존)로 남는다.
ALTER TABLE crm_flow_enrollments ADD COLUMN input_snapshot JSONB, ADD COLUMN decision_reasons JSONB;
