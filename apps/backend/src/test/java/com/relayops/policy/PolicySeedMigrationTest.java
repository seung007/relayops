package com.relayops.policy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@Testcontainers
class PolicySeedMigrationTest { // 설계서 7절 고객 안내 정책 6개 (V9)
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;

    @Test
    void demoOrganizationHasSixApprovedIndexedPolicyMessages() {
        List<String> codes = db.queryForList("""
                SELECT d.code FROM policy_documents d
                JOIN policy_versions v ON v.policy_id=d.id AND v.status='APPROVED'
                JOIN policy_index_entries i ON i.policy_version_id=v.id AND i.status='ACTIVE'
                WHERE d.organization_id=1 AND d.code IS NOT NULL ORDER BY d.code
                """, String.class);
        assertThat(codes).containsExactly("POL-CAN-01", "POL-REF-01", "POL-RET-01", "POL-RET-02", "POL-SHIP-01", "POL-SHIP-02");
    }

    @Test
    void policyTextsFollowTheFinalDesign() {
        assertThat(body("POL-REF-01")).contains("도착한 날부터").doesNotContain("확인되면");
        assertThat(body("POL-SHIP-01")).doesNotContain("결제 완료일부터").doesNotContain("도착 예정");
        assertThat(body("POL-CAN-01")).contains("요청하실 수 있습니다").doesNotContain("취소해 드리겠습니다");
        assertThat(db.queryForObject("""
                SELECT v.allows_cancellation FROM policy_versions v JOIN policy_documents d ON d.id=v.policy_id
                WHERE d.code='POL-CAN-01'
                """, Boolean.class)).isTrue();
    }

    @Test
    void eachGuideTypeHasExactlyOneLinkedPolicyAndOldDemoPolicyIsRetired() {
        assertThat(db.queryForList("SELECT cs_type FROM policy_cs_types WHERE organization_id=1 ORDER BY cs_type", String.class))
                .containsExactly("B1", "B5", "C1", "C3", "C4");
        assertThat(db.queryForList("""
                SELECT DISTINCT v.status FROM policy_versions v JOIN policy_documents d ON d.id=v.policy_id
                WHERE d.organization_id=1 AND d.code IS NULL
                """, String.class)).containsExactly("RETIRED");
    }

    private String body(String code) {
        return db.queryForObject("""
                SELECT v.body FROM policy_versions v JOIN policy_documents d ON d.id=v.policy_id WHERE d.code=?
                """, String.class, code);
    }
}
