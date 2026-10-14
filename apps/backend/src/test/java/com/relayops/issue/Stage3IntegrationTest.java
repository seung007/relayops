package com.relayops.issue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.voc.VocAnalyzer;
import com.relayops.voc.VocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 구현 단계 3 반복 문제(설계 v6 D27~D33, AC-VOC-06·07·08·23). 규칙 동작 확인이며 탐지 성능 근거가 아니다(ADR-056). */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage3IntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static Function<Map<String, Object>, JsonNode> vocAnswer = request -> null;

    @TestConfiguration
    static class Fakes {
        @Bean @Primary
        VocAnalyzer fakeVoc() {
            return request -> new VocAnalyzer.Result(vocAnswer.apply(request), null, 1);
        }
    }

    @Autowired CdpService cdp;
    @Autowired VocService voc;
    @Autowired IssueService issues;
    @Autowired JdbcTemplate db;
    int seq;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,3,'CX_MANAGER'),(1,4,'PLANNER')");
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
    }

    /** 고객 customerNo의 글 있는 후기 하나를 수집하고, 가짜 분석기로 글 전체를 subject/attribute/polarity 조각 하나로 저장한다. */
    long review(int customerNo, String text, Instant writtenAt, String subject, String attribute, String polarity) throws Exception {
        int n = ++seq;
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"b-%d","products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-%d","recordKind":"MEMBER","displayName":"고객%d","email":"c%d@example.com"}],
                 "reviews":[{"sourceReviewId":"r-%d","sku":"F-1","sourceCustomerId":"c-%d","rating":1,"text":"%s","writtenAt":"%s"}]}"""
                .formatted(n, customerNo, customerNo, customerNo, n, customerNo, text, writtenAt.toString())));
        long source = db.queryForObject("SELECT max(id) FROM voc_sources", Long.class);
        vocAnswer = r -> {
            ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake")
                    .put("taxonomyVersion", "voc-taxonomy-v1");
            body.putArray("observations").addObject().put("spanStart", 0).put("spanEnd", text.length()).put("quote", text)
                    .put("subjectType", subject).put("attribute", attribute).put("polarity", polarity);
            return body;
        };
        voc.extractSource(1, 1, source);
        return source;
    }

    static Instant daysAgo(int d) {
        return Instant.now().minus(Duration.ofDays(d));
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> items(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("items");
    }

    @Test
    void productKeyRepeatNeedsFiveSourcesAndThreeCustomers_AC_VOC_06_andOneOpenIssuePerKey_AC_VOC_23() throws Exception {
        for (int i = 0; i < 4; i++) review(1 + i % 3, "포장이 터져서 왔어요 " + i, daysAgo(10 + i), "PACKAGING", "DAMAGE", "NEGATIVE");
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), true))).as("4건은 후보 아님").isEmpty();
        review(2, "포장이 또 터졌어요", daysAgo(5), "PACKAGING", "DAMAGE", "NEGATIVE");

        Map<String, Object> first = issues.detect(1, 3, Instant.now().toString(), false);
        assertThat(first.get("preview")).isEqualTo(false);
        assertThat(items(first)).hasSize(1);
        Map<String, Object> hit = items(first).get(0);
        assertThat(hit.get("rules")).isEqualTo(List.of("REPEAT"));
        assertThat(hit.get("sourceCount")).isEqualTo(5);
        assertThat(hit.get("customerCount")).isEqualTo(3);
        assertThat(hit.get("created")).isEqualTo(true);
        long issueId = ((Number) hit.get("issueId")).longValue();
        assertThat(db.queryForObject("SELECT count(DISTINCT source_id) FROM issue_observation_links WHERE issue_id=?", Integer.class, issueId)).isEqualTo(5);

        // 두 번째 탐지: 같은 키는 새 Issue가 아니라 새 근거만 연결(AC-VOC-23)
        review(3, "포장 파손 세 번째", daysAgo(1), "PACKAGING", "DAMAGE", "NEGATIVE");
        Map<String, Object> second = issues.detect(1, 1, Instant.now().toString(), false);
        assertThat(items(second).get(0).get("issueId")).isEqualTo(issueId);
        assertThat(items(second).get(0).get("created")).isEqualTo(false);
        assertThat(db.queryForObject("SELECT count(*) FROM issues", Integer.class)).isEqualTo(1);
        assertThat(issues.get(1, 2, issueId).get("sourceCount")).as("상담사는 읽기").isEqualTo(6);

        // 마지막 저장 asOf보다 이른 asOf는 저장하지 않는 미리보기(D30)
        int runs = db.queryForObject("SELECT count(*) FROM issue_detection_runs", Integer.class);
        Map<String, Object> earlier = issues.detect(1, 1, daysAgo(3).toString(), false);
        assertThat(earlier.get("preview")).isEqualTo(true);
        assertThat(db.queryForObject("SELECT count(*) FROM issue_detection_runs", Integer.class)).isEqualTo(runs);
        assertThatThrownBy(() -> db.update("UPDATE issue_observation_links SET run_id=run_id")).hasMessageContaining("append-only");
    }

    @Test
    void criticalExpressionMakesHighSeverityCandidateFromOneSource_AC_VOC_07() throws Exception {
        review(1, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEGATIVE");
        Map<String, Object> run = issues.detect(1, 1, Instant.now().toString(), false);
        assertThat(items(run)).hasSize(1);
        assertThat(items(run).get(0).get("rules")).isEqualTo(List.of("HIGH_SEVERITY"));
        assertThat(items(run).get(0).get("sourceCount")).isEqualTo(1);
    }

    @Test
    void confirmWithoutValidEvidenceIsRejectedAndLeavesNoReason_AC_VOC_08() throws Exception {
        review(1, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEGATIVE");
        long issueId = ((Number) items(issues.detect(1, 1, Instant.now().toString(), false)).get(0).get("issueId")).longValue();
        long observation = db.queryForObject("SELECT observation_id FROM issue_observation_links WHERE issue_id=?", Long.class, issueId);
        voc.correct(1, 1, observation, "DISMISS", null, null, null, "의견 아님");
        assertThat(issues.get(1, 1, issueId).get("hasNoEvidence")).isEqualTo(true);
        assertThatThrownBy(() -> issues.decide(1, 3, issueId, "CONFIRMED", "확정", Instant.now().toString()))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("ISSUE_HAS_NO_EVIDENCE");
        assertThat(db.queryForObject("SELECT count(*) FROM issue_status_history WHERE issue_id=? AND to_status='CONFIRMED'", Integer.class, issueId)).isZero();
        assertThat(db.queryForObject("SELECT status FROM issues WHERE id=?", String.class, issueId)).isEqualTo("CANDIDATE");
    }

    @Test
    void permissionsTransitionsAndRejectedKeyUsesOnlyLaterSources_D30_D31_D33() throws Exception {
        review(1, "먹고 나서 배탈이 났어요", daysAgo(3), "PRODUCT", "QUALITY", "NEGATIVE");
        assertThatThrownBy(() -> issues.detect(1, 2, Instant.now().toString(), false))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("PERMISSION_DENIED");
        assertThatThrownBy(() -> issues.detect(1, 4, Instant.now().toString(), false)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> issues.detect(1, 1, null, false))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("AS_OF_REQUIRED");
        long issueId = ((Number) items(issues.detect(1, 1, Instant.now().toString(), false)).get(0).get("issueId")).longValue();
        assertThatThrownBy(() -> issues.decide(1, 1, issueId, "REJECTED", " ", Instant.now().toString()))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("REASON_REQUIRED");
        assertThatThrownBy(() -> issues.decide(1, 1, issueId, "CLOSED", "종결", Instant.now().toString()))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("INVALID_STATUS_TRANSITION");
        assertThatThrownBy(() -> issues.decide(1, 1, issueId, "REJECTED", "일회성", daysAgo(10).toString()))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("INVALID_DECIDED_AS_OF");
        issues.decide(1, 3, issueId, "REJECTED", "일회성", Instant.now().toString());
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), false))).as("반려 키는 결정 뒤 원천만").isEmpty();
        assertThatThrownBy(() -> db.update("UPDATE issues SET status='CANDIDATE' WHERE id=?", issueId)).hasMessageContaining("invalid issue transition");
    }

    @Test
    void usualRateThresholdFollowsPoisson_D29() {
        assertThat(IssueService.poissonThreshold(1.5, 0.001)).as("설계 예: 평소 28일 1.5건 → 7건부터").isEqualTo(7);
        assertThat(IssueService.poissonThreshold(0, 0.001)).isEqualTo(1);
    }
}
