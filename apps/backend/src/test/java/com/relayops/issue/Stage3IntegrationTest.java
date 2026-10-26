package com.relayops.issue;

import com.relayops.support.LegacyCxManagerFixture;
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
    @Autowired com.relayops.improvement.CommentService comments;
    int seq;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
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

    /** 두 상품 주문의 반품 사유 글(상품 미상 원천). severity가 있으면 AI 제안 심각도로 싣는다. */
    long unknownProductReturn(int customerNo, String text, Instant at, String subject, String attribute, String polarity) throws Exception {
        int n = ++seq;
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"u-%d","products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"},{"sku":"F-2","name":"사탕","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-%d","recordKind":"MEMBER","displayName":"고객%d","email":"c%d@example.com"}],
                 "orders":[{"sourceOrderId":"uo-%d","sourceCustomerId":"c-%d","orderedAt":"%s","items":[{"sku":"F-1","quantity":1,"unitPrice":1000},{"sku":"F-2","quantity":1,"unitPrice":1000}],
                   "payment":{"amount":2000},"return":{"requestedAt":"%s","reasonText":"%s"}}]}"""
                .formatted(n, customerNo, customerNo, customerNo, n, customerNo, at.minus(Duration.ofDays(1)), at, text)));
        long source = db.queryForObject("SELECT id FROM voc_sources WHERE source_record_id=?", Long.class, "return:uo-" + n);
        assertThat(db.queryForObject("SELECT product_id FROM voc_sources WHERE id=?", Long.class, source)).as("상품 미상").isNull();
        answerWith(text, subject, attribute, polarity, null);
        voc.extractSource(1, 1, source);
        return source;
    }

    void answerWith(String text, String subject, String attribute, String polarity, String severity) {
        vocAnswer = r -> {
            ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake")
                    .put("taxonomyVersion", "voc-taxonomy-v1");
            ObjectNode o = body.putArray("observations").addObject().put("spanStart", 0).put("spanEnd", text.length()).put("quote", text)
                    .put("subjectType", subject).put("attribute", attribute).put("polarity", polarity);
            if (severity != null) o.put("severity", severity);
            return body;
        };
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

    /** TEST-PLAN 4.5 단계 3 경계값: 상품 키 5원천이어도 고객 2명이면 후보 아님, 한 고객 5건도 후보 아님. */
    @Test
    void repeatNeedsThreeCustomersNotJustFiveSources() throws Exception {
        for (int i = 0; i < 5; i++) review(1 + i % 2, "포장 터짐 " + i, daysAgo(10 + i), "PACKAGING", "DAMAGE", "NEGATIVE");
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), true))).as("5원천·2명").isEmpty();
        reset();
        for (int i = 0; i < 5; i++) review(7, "포장 또 터짐 " + i, daysAgo(10 + i), "PACKAGING", "DAMAGE", "NEGATIVE");
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), true))).as("한 고객 5건").isEmpty();
    }

    /** 급증(SURGE): 직전 8주 평균이 0이면 건수·고객 조건만(D29). 상품 무관 키라 REPEAT의 평소 대비 하한 5에는 못 미침. */
    @Test
    void surgeWithZeroPriorAverageUsesCountAndCustomersOnly() throws Exception {
        for (int i = 0; i < 4; i++) review(1 + i % 3, "배송이 너무 늦어요 " + i, daysAgo(1 + i), "DELIVERY", "DELAY", "NEGATIVE");
        List<Map<String, Object>> hits = items(issues.detect(1, 1, Instant.now().toString(), true));
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("rules")).isEqualTo(List.of("SURGE"));
    }

    /** 고위험 규칙은 올린 심각도만 센다: 속성 기본 HIGH(결제) 2건은 후보 아님(D29). */
    @Test
    void attributeDefaultHighAloneIsNotHighSeverity() throws Exception {
        review(1, "결제 화면이 불편해요", daysAgo(2), "ORDER", "PAYMENT", "NEGATIVE");
        review(2, "결제 단계가 복잡해요", daysAgo(3), "ORDER", "PAYMENT", "NEGATIVE");
        assertThat(db.queryForList("SELECT DISTINCT severity FROM voc_observation_axes", String.class)).containsExactly("HIGH");
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), true))).isEmpty();
    }

    /** AC-VOC-23 후반: 탐지 뒤 교정이 있어도 그 실행의 재계산 결과는 그대로(기록 시점 이후 교정은 보지 않음). */
    @Test
    void recalculationOfPastRunIgnoresLaterCorrections_AC_VOC_23() throws Exception {
        review(1, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEGATIVE");
        Map<String, Object> run = issues.detect(1, 1, Instant.now().toString(), false);
        long runId = ((Number) run.get("runId")).longValue();
        long observation = db.queryForObject("SELECT max(id) FROM voc_observations", Long.class);
        voc.correct(1, 1, observation, "DISMISS", null, null, null, "의견 아님");
        Map<String, Object> again = issues.recalculate(1, 3, runId);
        assertThat(again.get("same")).isEqualTo(true);
        assertThat(items(again)).hasSize(1);
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), true))).as("지금 다시 탐지하면 근거가 빠져 후보 없음").isEmpty();
        assertThatThrownBy(() -> issues.recalculate(1, 2, runId)).isInstanceOf(ApiException.class);
    }

    /** 작업 의견(D45, 10.4): 상담사는 제안에만, 나머지는 Issue에도. D32 지표는 RelayOps 상담 근거가 없으면 비율 없음. */
    @Test
    void commentsFollowPermissionTableAndResolutionMetricIsEmptyWithoutCases() throws Exception {
        review(1, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEGATIVE");
        long issueId = ((Number) items(issues.detect(1, 1, Instant.now().toString(), false)).get(0).get("issueId")).longValue();
        assertThatThrownBy(() -> comments.create(1, 2, "ISSUE", issueId, "상담사 의견", null)).isInstanceOf(ApiException.class);
        comments.create(1, 4, "ISSUE", issueId, "기획 검토 필요", null);
        comments.create(1, 3, "ISSUE", issueId, "상품팀 회신: 로트 확인 중", "PRODUCT");
        assertThatThrownBy(() -> comments.create(1, 3, "ISSUE", issueId, "x", "WAREHOUSE")).isInstanceOf(ApiException.class);
        List<?> list = (List<?>) comments.list(1, 2, "ISSUE", issueId).get("items");
        assertThat(list).hasSize(2);
        assertThat(((Map<?, ?>) list.get(1)).get("onBehalfOfTarget")).isEqualTo("PRODUCT");
        assertThatThrownBy(() -> db.update("UPDATE comments SET body='x'")).hasMessageContaining("append-only");
        Map<?, ?> resolution = (Map<?, ?>) issues.get(1, 1, issueId).get("resolution");
        assertThat(resolution.get("relayopsCases")).isEqualTo(0);
        assertThat(resolution.get("resolvedRate")).isNull();
    }

    @Test
    void dictionaryExpressionInNeutralObservationStillBecomesCritical_AC_VOC_29() throws Exception {
        long source = review(1, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEUTRAL");
        assertThat(voc.source(1, 1, source).observations().get(0).severity()).isEqualTo("CRITICAL");
        List<Map<String, Object>> hits = items(issues.detect(1, 1, Instant.now().toString(), false));
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("rules")).isEqualTo(List.of("HIGH_SEVERITY"));
    }

    @Test
    void nonDictionarySafetyIssueIsCandidateOnlyWhenAiSuggestsSeverity_AC_VOC_31() throws Exception {
        String text = "손잡이가 녹아서 손에 물집이 생겼어요";
        int n = ++seq;
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"b-%d","products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"고객1","email":"c1@example.com"}],
                 "reviews":[{"sourceReviewId":"r-%d","sku":"F-1","sourceCustomerId":"c-1","rating":1,"text":"%s","writtenAt":"%s"},
                            {"sourceReviewId":"r-%d-b","sku":"F-1","sourceCustomerId":"c-1","rating":1,"text":"%s 두번째","writtenAt":"%s"}]}"""
                .formatted(n, n, text, daysAgo(2), n, text, daysAgo(2))));
        long withSuggestion = db.queryForObject("SELECT id FROM voc_sources WHERE source_record_id=?", Long.class, "review:r-" + n);
        long withoutSuggestion = db.queryForObject("SELECT id FROM voc_sources WHERE source_record_id=?", Long.class, "review:r-" + n + "-b");
        assertThat(voc.safetyFlags(1, 3, 0, 50).items()).as("사전에 없는 표현은 안전 표현 검토에도 없다").isEmpty();
        // 제안 없음: 속성 기본값만 → 후보 아님. 조각은 그대로 보인다(숨기지 않음, M-52 미탐은 평가 도구가 센다)
        answerWith(text, "PRODUCT", "QUALITY", "NEGATIVE", null);
        voc.extractSource(1, 1, withoutSuggestion);
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), false))).isEmpty();
        assertThat(voc.source(1, 1, withoutSuggestion).observations()).hasSize(1);
        // AI가 CRITICAL을 제안하면 1원천으로 고위험 후보
        answerWith(text, "PRODUCT", "QUALITY", "NEGATIVE", "CRITICAL");
        voc.extractSource(1, 1, withSuggestion);
        assertThat(voc.source(1, 1, withSuggestion).observations().get(0).severity()).isEqualTo("CRITICAL");
        List<Map<String, Object>> hits = items(issues.detect(1, 1, Instant.now().toString(), false));
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("rules")).isEqualTo(List.of("HIGH_SEVERITY"));
        assertThat(hits.get(0).get("sourceCount")).isEqualTo(1);
    }

    @Test
    void productUnknownGroupFiresOnlyHighSeverityCountedBySources() throws Exception {
        for (int i = 0; i < 6; i++) unknownProductReturn(i % 3 + 1, "맛이 이상해요 " + i, daysAgo(3 + i), "PRODUCT", "QUALITY", "NEGATIVE");
        assertThat(items(issues.detect(1, 1, Instant.now().toString(), false))).as("상품 미상 묶음은 반복·급증 규칙을 쓰지 않는다").isEmpty();
        unknownProductReturn(4, "먹고 나서 배탈이 났어요", daysAgo(2), "PRODUCT", "QUALITY", "NEGATIVE");
        List<Map<String, Object>> hits = items(issues.detect(1, 1, Instant.now().toString(), false));
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("rules")).isEqualTo(List.of("HIGH_SEVERITY"));
        assertThat(hits.get(0).get("productId")).isNull();
        assertThat(hits.get(0).get("sourceCount")).as("근거는 고위험 원천만").isEqualTo(1);
    }
}
