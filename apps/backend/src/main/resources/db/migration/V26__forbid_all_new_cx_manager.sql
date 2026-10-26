-- F0 인수 보강(사용자 결정 A, 2026-10-26): 새 CX_MANAGER 소속은 로그인 정보 유무와 관계없이 모두 거부한다.
-- V24의 함수를 교체만 한다. V24·V25와 역할 CHECK(6종 + 임시 CX_MANAGER)는 그대로 둔다.
-- 이미 있는 CX_MANAGER 행(옛 시연 직원 3번)의 다른 칸 수정은 계속 허용한다. 2단계에서 이 행을 AGENT로 옮기고 값을 뺀다.
CREATE OR REPLACE FUNCTION forbid_new_cx_manager_membership() RETURNS trigger AS $$
BEGIN
    IF NEW.role <> 'CX_MANAGER' THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.role = 'CX_MANAGER' THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'CX_MANAGER is a legacy role pending migration and cannot be newly assigned'
        USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;
