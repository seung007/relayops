package com.relayops.evidence;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 구현 단계 5b 일부: 외부 근거 자료(설계 v6 D50, AC-VOC-14, 10.8.4 P5). */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage5bIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    @Autowired EvidenceService evidence;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
    }

    static String vendor(String extra) {
        return """
                {"type":"VENDOR_CASE","title":"벤더 사례","url":"https://example.com/case","collectedAt":"2026-10-01T00:00:00Z",
                 "publishedAtUnknown":true,"claim":"도입 뒤 재구매 83%% 증가","applicability":"대형 몰, 자체 물류",
                 "similarities":{"text":"같은 업종"},"differences":{"text":""},"sideEffects":{"text":"","status":"VERIFIED"},"limitations":{"text":"벤더 발표"}%s}"""
                .formatted(extra);
    }

    @Test
    void externalNumberStaysAsClaimOnly_AC_VOC_14() throws Exception {
        Map<String, Object> item = evidence.register(1, 4, JSON.readTree(vendor("")));
        assertThat(item.get("claim")).isEqualTo("도입 뒤 재구매 83% 증가");
        assertThat(item.get("type")).isEqualTo("VENDOR_CASE");
        assertThat(((com.fasterxml.jackson.databind.JsonNode) item.get("differences")).path("status").asText()).isEqualTo("UNVERIFIED");
        assertThat(((com.fasterxml.jackson.databind.JsonNode) item.get("sideEffects")).path("status").asText()).as("빈 글은 확인 상태가 될 수 없음").isEqualTo("UNVERIFIED");
        // 수치를 옮길 열이 없다: 예상 효과·결과 값 테이블과 연결 열 없음
        List<String> columns = db.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name='evidence_items'", String.class);
        assertThat(columns).doesNotContain("expected_effect", "outcome_value", "issue_value_impact_id", "proposal_id");
        assertThat(db.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name IN ('issue_value_impacts','improvement_proposal_revisions') AND column_name LIKE 'evidence%'", Integer.class)).isZero();
        assertThatThrownBy(() -> db.update("UPDATE evidence_items SET claim='x'")).hasMessageContaining("append-only");
    }

    @Test
    void requiredFieldsAndPermissions_D50_P5() throws Exception {
        assertThatThrownBy(() -> evidence.register(1, 2, JSON.readTree(vendor("")))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> evidence.register(1, 1, JSON.readTree(vendor("").replace("\"publishedAtUnknown\":true,", ""))))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("EVIDENCE_FIELD_REQUIRED");
        assertThatThrownBy(() -> evidence.register(1, 1, JSON.readTree(vendor("").replace("\"limitations\":{\"text\":\"벤더 발표\"}", "\"x\":1"))))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("EVIDENCE_FIELD_REQUIRED");
        assertThatThrownBy(() -> evidence.register(1, 1, JSON.readTree(vendor("").replace("VENDOR_CASE", "MAGAZINE"))))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("EVIDENCE_TYPE_NOT_AVAILABLE");
        // 내부 유형은 내부 참조가 필수(D50)
        assertThatThrownBy(() -> evidence.register(1, 1, JSON.readTree("{\"type\":\"INTERNAL_METRIC\",\"title\":\"재문의율\",\"claim\":\"3%\"}")))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("INTERNAL_REF_REQUIRED");
        Map<String, Object> metric = evidence.register(1, 3, JSON.readTree("{\"type\":\"INTERNAL_METRIC\",\"title\":\"재문의율\",\"claim\":\"지난달 3%\",\"internalMetricCode\":\"M-12\"}"));
        assertThat(metric.get("internalMetricCode")).isEqualTo("M-12");
        assertThat(metric.get("similarities")).isNull();
        assertThatThrownBy(() -> evidence.register(1, 1, JSON.readTree("{\"type\":\"INTERNAL_CASE\",\"title\":\"사례\",\"claim\":\"x\",\"internalConversationId\":99999}")))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("INTERNAL_REF_REQUIRED");
    }
}
