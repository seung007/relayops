-- 비회원 방문자 문의와 FAKE 주문 증명(설계서 2부 7장, 3부 5·6장, 결정 D34). 추가형 변경만 한다.
-- 원문 연락처·확인 코드는 저장하지 않는다. 세션 토큰은 해시만, 코드는 서버 비밀키 기반 검증값만 둔다.

-- 방문자 세션: 회사 범위. 방문자마다 식별 전 고객 행(CONTACT, 자동화 제외)에 상담을 단다. 증명에 성공하면 새 세션으로 바꾸고 옛 세션은 폐기.
CREATE TABLE visitor_sessions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    customer_id BIGINT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    revoke_reason TEXT CHECK (revoke_reason IN ('ROTATED_AFTER_PROOF')),
    previous_session_id BIGINT REFERENCES visitor_sessions(id),
    UNIQUE (organization_id, id),
    FOREIGN KEY (customer_id, organization_id) REFERENCES customers(id, organization_id),
    CHECK (expires_at > created_at),
    CHECK ((revoked_at IS NULL) = (revoke_reason IS NULL))
);
CREATE INDEX visitor_sessions_customer ON visitor_sessions (organization_id, customer_id);

-- 주문 확인 도전: 후보 주문이 없거나 끝 4자리가 틀려도 같은 모양으로 만들고(order_id 없음) 그 도전은 항상 실패한다(존재 노출 방지).
CREATE TABLE order_verification_challenges (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    session_id BIGINT NOT NULL,
    order_id BIGINT,
    order_number_hash TEXT NOT NULL,
    contact_ref TEXT,
    delivery_channel TEXT NOT NULL CHECK (delivery_channel IN ('FAKE_SMS')),
    code_mac TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'VERIFIED', 'FAILED', 'EXPIRED')),
    failed_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts BETWEEN 0 AND 5),
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    closed_at TIMESTAMPTZ,
    FOREIGN KEY (organization_id, session_id) REFERENCES visitor_sessions(organization_id, id),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id),
    CHECK ((status = 'PENDING') = (closed_at IS NULL)),
    CHECK (status <> 'VERIFIED' OR order_id IS NOT NULL)
);
CREATE INDEX order_verification_challenges_session ON order_verification_challenges (organization_id, session_id, created_at DESC);
CREATE INDEX order_verification_challenges_order ON order_verification_challenges (organization_id, order_number_hash, created_at DESC);

-- 증명된 주문 열람 권한: 회사·세션·주문 하나. 만료·폐기가 있고 다른 주문·다른 고객 주문을 열지 않는다.
CREATE TABLE customer_order_claims (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    session_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    challenge_id BIGINT NOT NULL REFERENCES order_verification_challenges(id),
    method TEXT NOT NULL CHECK (method IN ('FAKE_OTP')),
    issued_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    FOREIGN KEY (organization_id, session_id) REFERENCES visitor_sessions(organization_id, id),
    FOREIGN KEY (order_id, organization_id) REFERENCES orders(id, organization_id),
    UNIQUE (challenge_id),
    CHECK (expires_at > issued_at)
);
CREATE INDEX customer_order_claims_session ON customer_order_claims (organization_id, session_id);
