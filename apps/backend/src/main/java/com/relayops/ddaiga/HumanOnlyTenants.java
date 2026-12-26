package com.relayops.ddaiga;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 사람 전용 고객사(V61 human_only_tenants, 설계서 2부 10장, ADR-063). 여기 오른 회사의 상담은 AI 분석 대기열·경로 판정·시스템 안내 글·
 * 자동 종결·합성 하루 실행에서 빠진다. 모든 설정에서 빈이 있고, 표에 없는 회사에는 아무것도 바꾸지 않는다.
 */
@Component
public class HumanOnlyTenants {
    /** 러닝화 사이트 "뛰다가 아메리카노"(정의 밖 고객사). */
    public static final String DDAIGA = "ddaiga-americano";

    private final JdbcTemplate db;

    public HumanOnlyTenants(JdbcTemplate db) {
        this.db = db;
    }

    public boolean isHumanOnly(long organizationId) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM human_only_tenants WHERE organization_id = ?)", Boolean.class, organizationId));
    }

    public Optional<Long> organizationId(String tenantKey) {
        return db.queryForList("SELECT organization_id FROM human_only_tenants WHERE tenant_key = ?", Long.class, tenantKey)
                .stream().findFirst();
    }
}
