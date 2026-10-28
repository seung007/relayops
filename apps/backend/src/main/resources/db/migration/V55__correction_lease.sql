-- 과거 날짜 정정 묶음의 실행권(긴 작업 202+runId, 설계서 4부). 직원 요청은 접수만 기다리고 실행은 정해진 실행기에서 돈다.
-- 서버가 도중에 꺼지면 실행권이 지난 뒤 이어 가기 요청이 끝난 날짜 다음부터 한다. 추가형 변경만 한다.
ALTER TABLE crm_state_corrections ADD COLUMN lease_owner TEXT;
ALTER TABLE crm_state_corrections ADD COLUMN lease_until TIMESTAMPTZ;
