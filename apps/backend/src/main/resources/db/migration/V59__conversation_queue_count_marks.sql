-- 상담 목록 첫 쪽 큐별 수(설계서 부록 B-12 측정 D2a, 통합 완료 명령 S3). 회사 메시지 전체(59.8만 건)를 매번 모으던 것을 없앤다.
-- 1) 상담마다 마지막 메시지 번호 세 가지를 트리거로 유지한다(정의는 옛 집계와 같음: 전체 최대, 지우지 않은 고객 글 최대, 지우지 않은 공개 상담원 글 최대).
-- 2) 닫힌 상담은 회사별 수(닫힌 수·메시지가 있는 닫힌 수)를 트리거로 유지해, 큐별 수는 열린 상담만 판정하고 닫힌 쪽은 수와 읽음 기록으로 계산한다.
CREATE TABLE conversation_message_marks (
    organization_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    last_message_id BIGINT NOT NULL,
    last_customer_message_id BIGINT,
    last_public_agent_message_id BIGINT,
    PRIMARY KEY (organization_id, conversation_id)
);

INSERT INTO conversation_message_marks(organization_id, conversation_id, last_message_id, last_customer_message_id, last_public_agent_message_id)
SELECT organization_id, conversation_id, max(id),
       max(id) FILTER (WHERE sender_type = 'CUSTOMER' AND deleted_at IS NULL),
       max(id) FILTER (WHERE sender_type = 'AGENT' AND is_internal = FALSE AND deleted_at IS NULL)
FROM messages GROUP BY organization_id, conversation_id;

CREATE TABLE conversation_closed_counts (
    organization_id BIGINT PRIMARY KEY,
    closed_count BIGINT NOT NULL DEFAULT 0,
    closed_with_messages BIGINT NOT NULL DEFAULT 0
);

INSERT INTO conversation_closed_counts(organization_id, closed_count, closed_with_messages)
SELECT c.organization_id, count(*), count(mk.conversation_id)
FROM conversations c LEFT JOIN conversation_message_marks mk ON mk.organization_id = c.organization_id AND mk.conversation_id = c.id
WHERE c.status = 'CLOSED' GROUP BY c.organization_id;

-- 메시지 한 건이 들어오거나 지움·공개 여부·보낸 쪽이 바뀌면 그 상담의 표시를 다시 계산한다(옛 집계와 같은 식).
CREATE FUNCTION conversation_marks_refresh() RETURNS trigger AS $$
DECLARE
    inserted INTEGER;
BEGIN
    -- 첫 메시지면 행을 만들고(동시에 들어온 다른 첫 메시지는 기다렸다가 아래 다시 계산으로 감), 아니면 그 상담만 다시 계산한다
    INSERT INTO conversation_message_marks(organization_id, conversation_id, last_message_id, last_customer_message_id, last_public_agent_message_id)
    SELECT NEW.organization_id, NEW.conversation_id, max(id),
           max(id) FILTER (WHERE sender_type = 'CUSTOMER' AND deleted_at IS NULL),
           max(id) FILTER (WHERE sender_type = 'AGENT' AND is_internal = FALSE AND deleted_at IS NULL)
    FROM messages WHERE organization_id = NEW.organization_id AND conversation_id = NEW.conversation_id
    ON CONFLICT (organization_id, conversation_id) DO NOTHING;
    GET DIAGNOSTICS inserted = ROW_COUNT;
    IF inserted = 0 THEN
        UPDATE conversation_message_marks mk SET last_message_id = m.last_id, last_customer_message_id = m.last_customer,
            last_public_agent_message_id = m.last_public
        FROM (SELECT max(id) AS last_id,
                     max(id) FILTER (WHERE sender_type = 'CUSTOMER' AND deleted_at IS NULL) AS last_customer,
                     max(id) FILTER (WHERE sender_type = 'AGENT' AND is_internal = FALSE AND deleted_at IS NULL) AS last_public
              FROM messages WHERE organization_id = NEW.organization_id AND conversation_id = NEW.conversation_id) m
        WHERE mk.organization_id = NEW.organization_id AND mk.conversation_id = NEW.conversation_id;
    ELSIF EXISTS (SELECT 1 FROM conversations WHERE organization_id = NEW.organization_id AND id = NEW.conversation_id AND status = 'CLOSED') THEN
        INSERT INTO conversation_closed_counts(organization_id, closed_with_messages) VALUES (NEW.organization_id, 1)
        ON CONFLICT (organization_id) DO UPDATE SET closed_with_messages = conversation_closed_counts.closed_with_messages + 1;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER messages_refresh_marks AFTER INSERT OR UPDATE OF deleted_at, is_internal, sender_type ON messages
    FOR EACH ROW EXECUTE FUNCTION conversation_marks_refresh();

-- 상담이 닫히는 순간(또는 닫힌 채로 들어오면) 회사의 닫힌 수를 늘린다. 닫힌 상담은 바꾸거나 지우지 못한다(V1·V10 트리거).
CREATE FUNCTION conversation_closed_count() RETURNS trigger AS $$
BEGIN
    IF NEW.status = 'CLOSED' AND (TG_OP = 'INSERT' OR OLD.status <> 'CLOSED') THEN
        INSERT INTO conversation_closed_counts(organization_id, closed_count, closed_with_messages)
        VALUES (NEW.organization_id, 1, CASE WHEN EXISTS (SELECT 1 FROM conversation_message_marks
                                                         WHERE organization_id = NEW.organization_id AND conversation_id = NEW.id) THEN 1 ELSE 0 END)
        ON CONFLICT (organization_id) DO UPDATE SET closed_count = conversation_closed_counts.closed_count + 1,
            closed_with_messages = conversation_closed_counts.closed_with_messages + EXCLUDED.closed_with_messages;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER conversations_closed_count AFTER INSERT OR UPDATE OF status ON conversations
    FOR EACH ROW EXECUTE FUNCTION conversation_closed_count();

-- 열린 상담만 훑는 큐별 수 판정용
CREATE INDEX conversations_org_open ON conversations (organization_id, id) WHERE status <> 'CLOSED';
