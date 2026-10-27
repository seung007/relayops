-- 상품 주기 조정 제안과 마케팅 담당자 결정(설계서 2부 5장 "일수 조정"). 추가형 변경만 한다.
-- 제안은 계산 근거를 함께 고정하고, 승인하면 crm_product_cycles 새 판을 만든다(진행 중 진입의 일정은 진입 때 고정이라 바뀌지 않음).
CREATE TABLE crm_product_cycle_proposals (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    product_id BIGINT NOT NULL,
    basis_date DATE NOT NULL,
    calc_version TEXT NOT NULL,
    base_version INTEGER NOT NULL,
    current_days INTEGER NOT NULL,
    target_days INTEGER NOT NULL CHECK (target_days BETWEEN 7 AND 365),
    proposed_days INTEGER NOT NULL CHECK (proposed_days BETWEEN 7 AND 365),
    evidence JSONB NOT NULL,
    status TEXT NOT NULL DEFAULT 'PROPOSED' CHECK (status IN ('PROPOSED', 'APPROVED', 'REJECTED', 'STALE')),
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by BIGINT REFERENCES users(id),
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    approved_version INTEGER,
    row_version BIGINT NOT NULL DEFAULT 0,
    UNIQUE (organization_id, id),
    FOREIGN KEY (product_id, organization_id) REFERENCES products(id, organization_id),
    CHECK ((status = 'PROPOSED') = (decided_at IS NULL)),
    CHECK ((status = 'APPROVED') = (approved_version IS NOT NULL)),
    CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by IS NOT NULL)
);
CREATE UNIQUE INDEX crm_product_cycle_proposals_one_open ON crm_product_cycle_proposals (organization_id, product_id) WHERE status = 'PROPOSED';
CREATE UNIQUE INDEX crm_product_cycle_proposals_one_per_day ON crm_product_cycle_proposals (organization_id, product_id, basis_date, base_version);
