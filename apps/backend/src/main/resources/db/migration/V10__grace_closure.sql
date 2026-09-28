-- FR-121 유예 종결: 고객 정보 대기(SNOOZED)가 만료되면 ABANDONED_NO_RESPONSE로 바로 종결할 수 있게 한다.
-- 해결 확인 대기(RESOLVED)의 무응답 종결(ASSUMED_RESOLVED)은 기존 RESOLVED → CLOSED 전이를 쓴다.
CREATE OR REPLACE FUNCTION enforce_conversation_transition()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = NEW.status THEN
        RETURN NEW;
    END IF;

    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'CLOSED_CASE_IMMUTABLE';
    END IF;

    IF NOT (
        (OLD.status = 'IN_PROGRESS' AND NEW.status IN ('SNOOZED', 'RESOLVED')) OR
        (OLD.status = 'SNOOZED' AND NEW.status IN ('IN_PROGRESS', 'RESOLVED')) OR
        (OLD.status = 'SNOOZED' AND NEW.status = 'CLOSED' AND NEW.resolution_outcome = 'ABANDONED_NO_RESPONSE') OR
        (OLD.status = 'RESOLVED' AND NEW.status IN ('IN_PROGRESS', 'CLOSED'))
    ) THEN
        RAISE EXCEPTION 'INVALID_CONVERSATION_TRANSITION: % -> %', OLD.status, NEW.status;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- 고객 정보 대기는 만료 전에 한 번 안내한다 (REQUIREMENTS 3.6)
ALTER TABLE conversations ADD COLUMN snooze_reminded_at TIMESTAMPTZ;
