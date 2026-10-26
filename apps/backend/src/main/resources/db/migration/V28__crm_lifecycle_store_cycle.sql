-- 고객 생애 단계 첫 구현(설계서 2부 1장, 부록 B-8 "고객 상태 조회 첫 구현"). 추가형 변경만 한다.

-- 회사값: 이탈 배수(시작 2), 신규 일수(시작 90), 표본 부족 때 상점 주기(시작 60, 7 이상). 설정 판은 기존 version 칸.
ALTER TABLE organization_settings ADD COLUMN lifecycle_churn_multiplier INTEGER NOT NULL DEFAULT 2
    CHECK (lifecycle_churn_multiplier BETWEEN 1 AND 10);
ALTER TABLE organization_settings ADD COLUMN lifecycle_new_days INTEGER NOT NULL DEFAULT 90
    CHECK (lifecycle_new_days BETWEEN 1 AND 3650);
ALTER TABLE organization_settings ADD COLUMN lifecycle_default_store_cycle_days INTEGER NOT NULL DEFAULT 60
    CHECK (lifecycle_default_store_cycle_days >= 7);

-- 일별 상점 주기. d 행은 구매일이 [d − 365, d − 1]인 주문만으로 계산한다. 정기 0, 정정마다 revision +1, 활성 행은 날짜당 1개.
CREATE TABLE crm_store_cycle_daily (
    id BIGSERIAL PRIMARY KEY,
    organization_id BIGINT NOT NULL REFERENCES organizations(id),
    cycle_date DATE NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 0),
    cycle_days INTEGER NOT NULL CHECK (cycle_days >= 7),
    raw_mean_days NUMERIC(12, 6),
    source TEXT NOT NULL CHECK (source IN ('STORE', 'DEFAULT')),
    interval_count INTEGER NOT NULL CHECK (interval_count >= 0),
    customer_count INTEGER NOT NULL CHECK (customer_count >= 0),
    window_start DATE NOT NULL,
    window_end DATE NOT NULL,
    as_of_at TIMESTAMPTZ NOT NULL,
    input_watermark BIGINT NOT NULL,
    settings_version_id BIGINT NOT NULL,
    calc_version TEXT NOT NULL,
    job_run_id BIGINT,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, cycle_date, revision),
    CHECK (window_start = cycle_date - 365 AND window_end = cycle_date - 1),
    CHECK (source <> 'STORE' OR interval_count >= 30)
);
CREATE UNIQUE INDEX crm_store_cycle_daily_active ON crm_store_cycle_daily (organization_id, cycle_date) WHERE is_active;

-- 생애 단계 계산이 회사의 유효 주문을 날짜 순으로 읽는다.
CREATE INDEX orders_org_customer_ordered ON orders (organization_id, customer_id, ordered_at);
