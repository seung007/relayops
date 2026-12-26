package com.relayops.ddaiga;

import com.relayops.security.F0Profile;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `DDAIGA_SYNC_URL`이 없으면 지금 동작 그대로(설계서 2부 10장): 연결 워커 빈이 없고, 사이트를 부르지 않으며, 고객사 행만 있고 받은 문의·이력은 없다.
 * 기본값은 "꺼짐"이라 다른 시험·다른 고객사·합성 묶음은 이 기능을 모른다.
 */
@SpringBootTest
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class DdaigaDisabledByDefaultTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate db;
    @Autowired DdaigaSiteClient site;
    @Autowired HumanOnlyTenants tenants;

    @Test
    void withoutUrlNothingRunsAndNothingIsFetched() {
        assertThat(context.getBeanProvider(DdaigaSyncWorker.class).getIfAvailable()).isNull();
        assertThat(site.configured()).isFalse();
        long org = tenants.organizationId(HumanOnlyTenants.DDAIGA).orElseThrow();
        assertThat(tenants.isHumanOnly(org)).isTrue();
        assertThat(db.queryForObject("SELECT count(*) FROM ddaiga_inbound_items", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM ddaiga_sync_log", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM conversations WHERE organization_id = ?", Integer.class, org)).isZero();
        // 다른 고객사는 사람 전용이 아니다
        long orgA = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        assertThat(tenants.isHumanOnly(orgA)).isFalse();
        // 고객사 설정 행은 자동 답변 0회로 만들어져 있다
        assertThat(db.queryForObject("SELECT max_auto_replies_per_case FROM organization_settings WHERE organization_id = ?", Integer.class, org)).isZero();
    }
}
