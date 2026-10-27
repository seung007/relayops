-- 흐름 진입 결과 판정 판(설계서 부록 B-7 `enrollment_outcome_revisions`, B-10 "관측 정의"). 추가형 변경만 한다.
-- 귀속 기간이 닫힌 진입마다 구매·다른 상품 구매·문의·수신 거부를 따로 기록하고, 원장 사실이 바뀌면 새 판을 더한다(이전 판정 보존).
CREATE TABLE crm_enrollment_outcome_revisions (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL,
    enrollment_id BIGINT NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    computed_at TIMESTAMPTZ NOT NULL,
    input_watermark BIGINT NOT NULL,
    target_purchase BOOLEAN NOT NULL,
    other_purchase BOOLEAN NOT NULL,
    inquiry BOOLEAN NOT NULL,
    unsubscribe BOOLEAN NOT NULL,
    target_order_ids JSONB NOT NULL,
    other_order_ids JSONB NOT NULL,
    inquiry_ids JSONB NOT NULL,
    unsubscribe_ids JSONB NOT NULL,
    observed_revenue_won BIGINT NOT NULL,
    reason TEXT NOT NULL CHECK (reason IN ('INITIAL', 'SOURCE_CHANGED')),
    UNIQUE (organization_id, enrollment_id, revision),
    FOREIGN KEY (organization_id, enrollment_id) REFERENCES crm_flow_enrollments(organization_id, id),
    CHECK ((revision = 1) = (reason = 'INITIAL'))
);
CREATE INDEX crm_enrollment_outcome_revisions_latest ON crm_enrollment_outcome_revisions (organization_id, enrollment_id, revision DESC);
CREATE INDEX crm_enrollment_outcome_revisions_computed ON crm_enrollment_outcome_revisions (organization_id, computed_at);
CREATE TRIGGER crm_enrollment_outcome_revisions_no_change BEFORE UPDATE OR DELETE ON crm_enrollment_outcome_revisions
    FOR EACH ROW EXECUTE FUNCTION crm_append_only();
