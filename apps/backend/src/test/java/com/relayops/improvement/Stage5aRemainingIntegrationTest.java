package com.relayops.improvement;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.issue.IssueService;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 단계 5a 남은 것: AI 초안 검사(D42, AC-VOC-27), 결과 기록·지표·성숙 지연(D46·D47, AC-VOC-11), 반영 대상(D48), 계보(D49, AC-VOC-26), 검수 자동 되돌림(D57). */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage5aRemainingIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static Function<Map<String, Object>, JsonNode> vocAnswer = request -> null;
    static Function<Map<String, Object>, JsonNode> draftAnswer = request -> null;

    @TestConfiguration
    static class Fakes {
        @Bean @Primary
        VocAnalyzer fakeVoc() {
            return request -> new VocAnalyzer.Result(vocAnswer.apply(request), null, 1);
        }

        @Bean @Primary
        DraftAnalyzer fakeDraft() {
            return request -> new DraftAnalyzer.Result(draftAnswer.apply(request), null);
        }
    }

    @Autowired CdpService cdp;
    @Autowired VocService voc;
    @Autowired IssueService issues;
    @Autowired ImprovementService improvements;
    @Autowired OutcomeService outcomes;
    @Autowired LineageService lineage;
    @Autowired com.relayops.evaluation.EvaluationService evaluation;
    @Autowired JdbcTemplate db;

    static Instant ago(int days) {
        return Instant.now().minus(Duration.ofDays(days));
    }

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
    }

    /** 상품 P: 210일 전 주문 o1(배송·반품), 205일 전 그 주문의 위험 후기 → 200일 전 기준 탐지·확정. 140일 전 주문 o2(반품)·o3. */
    long confirmedIssue() throws Exception {
        String text = "먹고 나서 배탈이 났어요";
        String orders = """
                {"sourceOrderId":"o-1","sourceCustomerId":"c-1","orderedAt":"%s","items":[{"sku":"P-1","quantity":1,"unitPrice":30000}],"payment":{"amount":30000},
                 "fulfillment":{"status":"DELIVERED","shippedAt":"%s","deliveredAt":"%s"},"return":{"requestedAt":"%s","reasonCode":"DEFECT"}},
                {"sourceOrderId":"o-2","sourceCustomerId":"c-2","orderedAt":"%s","items":[{"sku":"P-1","quantity":1,"unitPrice":30000}],"payment":{"amount":30000},
                 "fulfillment":{"status":"DELIVERED","shippedAt":"%s","deliveredAt":"%s"},"return":{"requestedAt":"%s","reasonCode":"DEFECT"}},
                {"sourceOrderId":"o-3","sourceCustomerId":"c-3","orderedAt":"%s","items":[{"sku":"P-1","quantity":1,"unitPrice":30000}],"payment":{"amount":30000},
                 "fulfillment":{"status":"DELIVERED","shippedAt":"%s","deliveredAt":"%s"}}""".formatted(
                ago(210), ago(209), ago(208), ago(206), ago(140), ago(139), ago(138), ago(135), ago(140), ago(139), ago(138));
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"b-1","products":[{"sku":"P-1","name":"시험 믹서","category":"KITCHEN","unitCost":10000}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"가","email":"a@example.com"},
                              {"sourceCustomerId":"c-2","recordKind":"MEMBER","displayName":"나","email":"b@example.com"},
                              {"sourceCustomerId":"c-3","recordKind":"MEMBER","displayName":"다","email":"c@example.com"}],
                 "orders":[%s],
                 "reviews":[{"sourceReviewId":"r-1","sourceOrderId":"o-1","sku":"P-1","sourceCustomerId":"c-1","rating":1,"text":"%s","writtenAt":"%s"}]}"""
                .formatted(orders, text, ago(205))));
        long source = db.queryForObject("SELECT id FROM voc_sources WHERE original_text=?", Long.class, text);
        vocAnswer = r -> {
            ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake").put("taxonomyVersion", "voc-taxonomy-v1");
            body.putArray("observations").addObject().put("spanStart", 0).put("spanEnd", text.length()).put("quote", text)
                    .put("subjectType", "PRODUCT").put("attribute", "QUALITY").put("polarity", "NEGATIVE");
            return body;
        };
        voc.extractSource(1, 1, source);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hits = (List<Map<String, Object>>) issues.detect(1, 1, ago(200).toString(), false).get("items");
        long issue = ((Number) hits.get(0).get("issueId")).longValue();
        issues.decide(1, 3, issue, "CONFIRMED", "확인", ago(199).toString());
        return issue;
    }

    JsonNode draftBody(long observation, Long evidence) {
        ObjectNode b = JSON.createObjectNode().put("provider", "gemini").put("model", "fake").put("promptVersion", "proposal-draft-v1")
                .put("problem", "배탈 후기").put("scope", "시험 믹서").put("rootCauseHypothesis", "보관 가설").put("proposedAction", "검사 강화")
                .put("businessImpactHypothesis", "재구매 유지 가설").put("metricCode", "PRODUCT_RETURN_RATE");
        b.putArray("ltvDrivers").add("RETENTION");
        b.putArray("citedObservationIds").add(observation);
        if (evidence != null) b.putArray("citedEvidenceIds").add(evidence);
        return b;
    }

    @Test
    void aiDraftIsCheckedBeforeSaving_AC_VOC_27() throws Exception {
        long issue = confirmedIssue();
        long observation = db.queryForObject("SELECT observation_id FROM issue_observation_links WHERE issue_id=?", Long.class, issue);
        draftAnswer = r -> draftBody(9999, null);
        Map<String, Object> failed = improvements.draft(1, 3, issue);
        assertThat(failed.get("status")).isEqualTo("FAILED");
        assertThat(failed.get("failureReason")).isEqualTo("DRAFT_CITATION_OUT_OF_INPUT");
        assertThat(db.queryForObject("SELECT count(*) FROM improvement_proposals", Integer.class)).as("저장 안 됨").isZero();
        draftAnswer = r -> { ObjectNode b = (ObjectNode) draftBody(observation, null); b.putArray("citedObservationIds"); return b; };
        assertThat(improvements.draft(1, 3, issue).get("failureReason")).isEqualTo("DRAFT_NO_OBSERVATION_CITED");
        draftAnswer = r -> ((ObjectNode) draftBody(observation, null)).put("metricCode", "NPS");
        assertThat(improvements.draft(1, 3, issue).get("failureReason")).isEqualTo("DRAFT_INVALID_CODE");
        assertThat(db.queryForList("SELECT failure_reason FROM improvement_draft_runs ORDER BY id", String.class))
                .containsExactly("DRAFT_CITATION_OUT_OF_INPUT", "DRAFT_NO_OBSERVATION_CITED", "DRAFT_INVALID_CODE");

        long evidence = db.queryForObject("""
                INSERT INTO evidence_items(organization_id, evidence_type, title, url, collected_at, published_at_unknown, claim, applicability,
                    similarities, differences, side_effects, limitations, created_by)
                VALUES (1,'BENCHMARK','벤치마크','https://example.com',now(),true,'재구매 83%% 증가','대형 몰',
                    '{"text":"","status":"UNVERIFIED"}','{"text":"","status":"UNVERIFIED"}','{"text":"","status":"UNVERIFIED"}','{"text":"","status":"UNVERIFIED"}',1) RETURNING id"""
                .replace("%%", "%"), Long.class);
        draftAnswer = r -> {
            assertThat(((Map<?, ?>) r.get("issue")).get("productName")).isEqualTo("시험 믹서");
            return draftBody(observation, evidence);
        };
        Map<String, Object> saved = improvements.draft(1, 3, issue);
        assertThat(saved.get("draftStatus")).isEqualTo("SUCCEEDED");
        long proposal = ((Number) saved.get("proposalId")).longValue();
        assertThat(((List<?>) improvements.proposal(1, 1, proposal).get("revisions"))).extracting("origin").containsExactly("AI");
        assertThat(db.queryForObject("SELECT count(*) FROM proposal_revision_citations", Integer.class)).isEqualTo(2);
        improvements.decide(1, 1, proposal, new ImprovementService.Approval("APPROVED", "검토", 3L, "PRODUCT", List.of(), "PRODUCT_RETURN_RATE", 28,
                ago(150).toString(), ago(198).toString()));
        assertThat((List<?>) improvements.report(1, 1, proposal).get("evidence")).as("인용한 근거 자료가 보고서 7칸에").hasSize(1);
        assertThatThrownBy(() -> improvements.draft(1, 2, issue)).isInstanceOf(ApiException.class);
    }

    @Test
    void humanProposalLinksEvidenceAndRejectsUnknownOnes_D50() throws Exception {
        long issue = confirmedIssue();
        long evidence = db.queryForObject("""
                INSERT INTO evidence_items(organization_id, evidence_type, title, internal_metric_code, claim, published_at_unknown, created_by)
                VALUES (1,'INTERNAL_METRIC','반품률','PRODUCT_RETURN_RATE','지난달 반품 2건',true,1) RETURNING id""", Long.class);
        ImprovementService.Content content = new ImprovementService.Content("배탈 후기", "시험 믹서", "보관 가설", "검사 강화", List.of("RETENTION"),
                "재구매 유지 가설", "PRODUCT_RETURN_RATE");
        assertThatThrownBy(() -> improvements.propose(1, 3, issue, content, null, null, List.of(99999L))).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("EVIDENCE_NOT_FOUND");
        assertThat(db.queryForObject("SELECT count(*) FROM improvement_proposals", Integer.class)).as("근거 오류면 제안도 저장 안 됨").isZero();
        long proposal = ((Number) improvements.propose(1, 3, issue, content, null, null, List.of(evidence)).get("proposalId")).longValue();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> revisions = (List<Map<String, Object>>) improvements.proposal(1, 1, proposal).get("revisions");
        assertThat(revisions.get(0).get("evidenceIds")).isEqualTo(List.of(evidence));
        improvements.decide(1, 1, proposal, new ImprovementService.Approval("APPROVED", "검토", 3L, "PRODUCT", List.of(), "PRODUCT_RETURN_RATE", 28,
                ago(150).toString(), ago(198).toString()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cited = (List<Map<String, Object>>) improvements.report(1, 1, proposal).get("evidence");
        assertThat(cited).hasSize(1);
        assertThat(cited.get(0).get("internalMetricCode")).as("보고서 7칸에 내부 근거가 가리키는 지표가 온다(지표 undefined 회귀)").isEqualTo("PRODUCT_RETURN_RATE");
        assertThat(cited.get(0)).as("근거 자료 목록과 같은 모양").containsKeys("similarities", "differences", "sideEffects", "limitations", "publishedAtUnknown");
    }

    @Test
    void outcomeRecomputesBothPeriodsAndUnlocksCompletion_D46_D47_AC_VOC_11_andLineage_AC_VOC_26() throws Exception {
        long issue = confirmedIssue();
        long proposal = ((Number) improvements.propose(1, 3, issue, new ImprovementService.Content("배탈 후기", "시험 믹서", "보관 가설", "검사 강화",
                List.of("RETENTION"), "재구매 유지 가설", "PRODUCT_RETURN_RATE"), null, null).get("proposalId")).longValue();
        long action = ((Number) improvements.decide(1, 1, proposal, new ImprovementService.Approval("APPROVED", "검토", 3L, "PRODUCT", List.of("SUPPORT_POLICY"),
                "PRODUCT_RETURN_RATE", 28, ago(150).toString(), ago(198).toString())).get("actionId")).longValue();
        improvements.actionStatus(1, 3, action, "IN_PROGRESS", null);
        improvements.actionStatus(1, 3, action, "MEASURING", null);
        assertThatThrownBy(() -> outcomes.record(1, 3, action, ago(100).toString(), "계절 영향", "합성 데이터"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("OUTCOME_TOO_EARLY");
        assertThatThrownBy(() -> outcomes.record(1, 3, action, ago(1).toString(), " ", "합성 데이터"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("OUTCOME_FIELDS_REQUIRED");
        assertThatThrownBy(() -> outcomes.record(1, 4, action, ago(1).toString(), "계절", "한계")).as("기획자는 담당 과제만").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.actionStatus(1, 1, action, "COMPLETED", null))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("OUTCOME_REQUIRED");

        Map<String, Object> outcome = outcomes.record(1, 3, action, ago(1).toString(), "계절 영향", "합성 데이터·표본 작음");
        Map<?, ?> base = (Map<?, ?>) outcome.get("baseline"), result = (Map<?, ?>) outcome.get("result");
        assertThat(new BigDecimal(base.get("numerator").toString())).isEqualByComparingTo("1");
        assertThat(new BigDecimal(base.get("denominator").toString())).isEqualByComparingTo("1");
        assertThat(new BigDecimal(result.get("numerator").toString())).isEqualByComparingTo("1");
        assertThat(new BigDecimal(result.get("denominator").toString())).isEqualByComparingTo("2");
        assertThat(new BigDecimal(result.get("value").toString())).isEqualByComparingTo("0.5");
        assertThat(outcome.get("interpretation")).isEqualTo("BEFORE_AFTER_ONLY");
        assertThat(outcome.get("fixedNote").toString()).contains("평균 회귀");

        Map<String, Object> done = improvements.actionStatus(1, 1, action, "COMPLETED", null);
        assertThat(done.get("policyReviewNeeded")).as("D48 상담 정책 보조 대상 완료 → 정책 검토 필요").isEqualTo(true);

        long outcomeId = ((Number) outcome.get("outcomeId")).longValue();
        Map<String, Object> down = lineage.lineage(1, 1, "OUTCOME", outcomeId);
        assertThat((List<?>) down.get("issues")).hasSize(1);
        assertThat((List<?>) down.get("observations")).hasSize(1);
        assertThat((List<?>) down.get("orders")).extracting("orderNumber").isNotEmpty();
        assertThat((List<?>) down.get("sourceRecords")).hasSize(1);
        long record = ((Number) ((Map<?, ?>) ((List<?>) down.get("sourceRecords")).get(0)).get("recordId")).longValue();
        Map<String, Object> up = lineage.lineage(1, 3, "SOURCE_RECORD", record);
        assertThat((List<?>) up.get("outcomes")).extracting("outcomeId").containsExactly(outcomeId);
        assertThat(lineage.lineage(1, 4, "ISSUE", issue).get("masked")).isEqualTo(true);
        assertThatThrownBy(() -> lineage.lineage(1, 2, "ISSUE", issue)).isInstanceOf(ApiException.class);
    }

    @Test
    void productAndLogisticsActionChangesNothingInSupportPolicyOrAiEvaluation_AC_VOC_10() throws Exception {
        long issue = confirmedIssue();
        long proposal = ((Number) improvements.propose(1, 3, issue, new ImprovementService.Content("포장 파손", "시험 믹서", "완충재 부족 가설", "포장 변경",
                List.of("RETENTION"), "재구매 유지 가설", "PRODUCT_RETURN_RATE"), null, null).get("proposalId")).longValue();
        long action = ((Number) improvements.decide(1, 1, proposal, new ImprovementService.Approval("APPROVED", "검토", 3L, "PRODUCT", List.of("LOGISTICS"),
                "PRODUCT_RETURN_RATE", 28, ago(150).toString(), ago(198).toString())).get("actionId")).longValue();
        String policyBefore = db.queryForObject("SELECT count(*) || ':' || coalesce(max(id),0) FROM policy_versions", String.class);
        improvements.actionStatus(1, 3, action, "IN_PROGRESS", null);
        improvements.actionStatus(1, 3, action, "MEASURING", null);
        outcomes.record(1, 3, action, ago(1).toString(), "계절 영향", "합성 데이터");
        Map<String, Object> done = improvements.actionStatus(1, 1, action, "COMPLETED", null);
        assertThat(done.get("primaryTarget")).isEqualTo("PRODUCT");
        assertThat(done.get("policyReviewNeeded")).isEqualTo(false);
        assertThat(done.get("supportAnalysisEvaluationTarget")).isEqualTo(false);
        assertThat(db.queryForObject("SELECT count(*) || ':' || coalesce(max(id),0) FROM policy_versions", String.class)).as("상담 정책 자동 변경 없음").isEqualTo(policyBefore);
        evaluation.candidates(1, 3, null); // 후보 맞춤을 돌린 뒤에도
        assertThat(db.queryForObject("SELECT count(*) FROM evaluation_case_candidates WHERE reason='AI_EVALUATION_ACTION'", Integer.class)).as("AI 평가 후보 없음").isZero();
    }

    @Test
    void notMeasurableWhenDenominatorIsZero_D47() throws Exception {
        long issue = confirmedIssue();
        Map<String, Object> key = db.queryForMap("SELECT id, subject_type, attribute, product_id FROM issues WHERE id=?", issue);
        OutcomeService.Value support = outcomes.compute(1, "ISSUE_SUPPORT_CASE_RATE", key, ago(300), ago(1), 30, Instant.now());
        assertThat(support.denominator()).isEqualByComparingTo("0");
        assertThat(OutcomeService.notMeasurableReason("측정 기간", support)).contains("분모가 0");
    }

    @Test
    void reviewStageRevertsAutomaticallyWhenAiDraftIsRejected_D57() throws Exception {
        long issue = confirmedIssue();
        long observation = db.queryForObject("SELECT observation_id FROM issue_observation_links WHERE issue_id=?", Long.class, issue);
        db.update("UPDATE organization_settings SET report_review_thresholds='{\"m59\":0.1}'::jsonb WHERE organization_id=1");
        improvements.changeReviewStage(1, 1, 2, "기준값 설정 뒤 올림");
        draftAnswer = r -> draftBody(observation, null);
        long proposal = ((Number) improvements.draft(1, 3, issue).get("proposalId")).longValue();
        improvements.decide(1, 1, proposal, new ImprovementService.Approval("REJECTED", "근거 부족", null, null, null, null, null, null, ago(1).toString()));
        assertThat(((Number) improvements.reviewStage(1, 1).get("stage")).intValue()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT actor_type FROM report_review_stage_changes ORDER BY id DESC LIMIT 1", String.class)).isEqualTo("SYSTEM");
    }
}
