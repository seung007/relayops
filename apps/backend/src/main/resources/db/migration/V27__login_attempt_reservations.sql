-- F0 인수 보강: 로그인 실패 제한을 "예약 → 확정"으로 나눈다(설계서 부록 B-4, F0 인수 보강 검토 2-1절).
-- 비밀번호 확인 전에 짧은 트랜잭션에서 실패 수를 세고 자리를 예약(PENDING)하고, 확인 뒤 예약 행만 결과로 확정한다.
-- 추가형 변경만 한다. V24·V25는 고치지 않는다.
ALTER TABLE login_attempts ADD COLUMN status TEXT;
ALTER TABLE login_attempts ADD COLUMN expires_at TIMESTAMPTZ;
ALTER TABLE login_attempts ADD COLUMN decided_at TIMESTAMPTZ;

-- 기존 행은 succeeded로 채운다(참 → SUCCEEDED, 거짓 → FAILED). 확정 시각은 시도 시각과 같게 둔다.
UPDATE login_attempts SET status = CASE WHEN succeeded THEN 'SUCCEEDED' ELSE 'FAILED' END, decided_at = attempted_at;

ALTER TABLE login_attempts ALTER COLUMN status SET NOT NULL;
ALTER TABLE login_attempts ADD CONSTRAINT login_attempts_status_check
    CHECK (status IN ('PENDING', 'FAILED', 'SUCCEEDED', 'ABANDONED'));
ALTER TABLE login_attempts ADD CONSTRAINT login_attempts_pending_expires
    CHECK (status <> 'PENDING' OR expires_at IS NOT NULL);

-- succeeded는 상태에서 파생한 값으로만 남긴다. 결론이 난 시도(SUCCEEDED·FAILED)에만 참·거짓이 있고 예약·중단은 NULL이다.
-- 판정 쿼리는 모두 status를 쓴다. succeeded만 넣는 옛 방식의 직접 삽입(운영 DB 작업·기존 시험)은 status로 바꿔 받는다.
ALTER TABLE login_attempts ALTER COLUMN succeeded DROP NOT NULL;
ALTER TABLE login_attempts ADD CONSTRAINT login_attempts_succeeded_derived
    CHECK (succeeded IS NOT DISTINCT FROM (CASE status WHEN 'SUCCEEDED' THEN TRUE WHEN 'FAILED' THEN FALSE END));

CREATE FUNCTION login_attempt_status_rules() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' AND NEW.status IS NULL THEN
        IF NEW.succeeded IS NULL THEN
            RAISE EXCEPTION 'login_attempts needs status' USING ERRCODE = 'not_null_violation';
        END IF;
        NEW.status := CASE WHEN NEW.succeeded THEN 'SUCCEEDED' ELSE 'FAILED' END;
        NEW.decided_at := COALESCE(NEW.decided_at, NEW.attempted_at);
    END IF;
    -- 확정은 예약(PENDING)에서 한 번만 한다. 이미 결론 난 행의 상태는 바꾸지 않는다.
    IF TG_OP = 'UPDATE' AND OLD.status <> 'PENDING' AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'login attempt % is already decided', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    NEW.succeeded := CASE NEW.status WHEN 'SUCCEEDED' THEN TRUE WHEN 'FAILED' THEN FALSE END;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER login_attempts_status_rules
    BEFORE INSERT OR UPDATE ON login_attempts
    FOR EACH ROW EXECUTE FUNCTION login_attempt_status_rules();

CREATE INDEX login_attempts_status_lookup ON login_attempts (scope, key_hash, status, attempted_at DESC);
