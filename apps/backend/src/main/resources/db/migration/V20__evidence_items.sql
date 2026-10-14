-- MVP 2~3 구현 단계 5b 일부: 근거 자료(외부 4유형) (ADR-053·054, 설계 v6 D50, CONTRACTS 10.8.4 P5)
-- 이번 범위 밖(2026-10-15 시간 제한·설계 값 미확인): 내부 3유형, evidence_links, 평가 후보·평가셋 버전(D51)
-- 외부 수치는 주장 글(claim)로만 저장하고 예상 효과·결과 값과 연결하는 열을 두지 않는다(AC-VOC-14)

CREATE TABLE evidence_items (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    evidence_type VARCHAR(30) NOT NULL CHECK (evidence_type IN ('OFFICIAL_SOURCE', 'BENCHMARK', 'SIMILAR_CASE', 'VENDOR_CASE')),
    title VARCHAR(300) NOT NULL,
    url VARCHAR(1000) NOT NULL,
    collected_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ,
    published_at_unknown BOOLEAN NOT NULL,
    claim TEXT NOT NULL,
    applicability TEXT NOT NULL,
    similarities JSONB NOT NULL,
    differences JSONB NOT NULL,
    side_effects JSONB NOT NULL,
    limitations JSONB NOT NULL,
    created_by BIGINT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((published_at IS NULL) = published_at_unknown),
    UNIQUE (id, organization_id)
);
CREATE TRIGGER trg_evidence_items_append_only BEFORE UPDATE OR DELETE ON evidence_items FOR EACH ROW EXECUTE FUNCTION reject_cdp_mutation();
