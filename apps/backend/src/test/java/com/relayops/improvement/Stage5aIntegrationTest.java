package com.relayops.improvement;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.issue.IssueService;
import com.relayops.value.CustomerValueService;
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

/** 구현 단계 5a 일부(설계 v6 D41~D44·D56~D58, AC-VOC-09·11 일부·13·32·36 뒷부분). */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage5aIntegrationTest {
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
    @Autowired CustomerValueService values;
    @Autowired ImprovementService improvements;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner'),(5,'Owner')");
        // 5: 대표. 고객 가치는 대표·운영 관리자·마케팅 담당자만 봄(결정사항 D31)
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER'),(1,5,'OWNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id, feedback_target_recipients) VALUES(1, '{\"PRODUCT\":{\"department\":\"상품팀\",\"owner\":\"담당\"}}')");
    }

    long candidateIssue() throws Exception {
        String text = "먹고 나서 배탈이 났어요";
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"b-1","products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"고객","email":"c1@example.com"}],
                 "orders":[{"sourceOrderId":"o-1","sourceCustomerId":"c-1","orderedAt":"%s","items":[{"sku":"F-1","quantity":1,"unitPrice":10000}],"payment":{"amount":10000}}],
                 "reviews":[{"sourceReviewId":"r-1","sku":"F-1","sourceCustomerId":"c-1","sourceOrderId":"o-1","rating":1,"text":"%s","writtenAt":"%s"}]}"""
                .formatted(Instant.now().minus(Duration.ofDays(5)), text, Instant.now().minus(Duration.ofDays(3)))));
        long source = db.queryForObject("SELECT max(id) FROM voc_sources", Long.class);
        vocAnswer = r -> {
            ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake").put("taxonomyVersion", "voc-taxonomy-v1");
            body.putArray("observations").addObject().put("spanStart", 0).put("spanEnd", text.length()).put("quote", text)
                    .put("subjectType", "PRODUCT").put("attribute", "QUALITY").put("polarity", "NEGATIVE");
            return body;
        };
        voc.extractSource(1, 1, source);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) issues.detect(1, 1, Instant.now().toString(), false).get("items");
        return ((Number) items.get(0).get("issueId")).longValue();
    }

    static ImprovementService.Content content() {
        return new ImprovementService.Content("배탈 후기", "과자 세트", "원료 보관 문제 가설", "입고 검사 강화", List.of("RETENTION", "SERVICE_COST"),
                "재구매 감소를 막을 수 있다는 가설", "ISSUE_SOURCES_PER_1000_ORDERS");
    }

    ImprovementService.Approval approve(String decision) {
        return new ImprovementService.Approval(decision, "검토 완료", 3L, "PRODUCT", List.of("LOGISTICS"), "ISSUE_SOURCES_PER_1000_ORDERS", 28,
                Instant.now().toString(), Instant.now().minus(Duration.ofMinutes(1)).toString());
    }

    @Test
    void flowFromConfirmedIssueToApprovedActionAndDelivery_AC_VOC_09_13_32() throws Exception {
        long issue = candidateIssue();
        assertThatThrownBy(() -> improvements.propose(1, 3, issue, content(), null, null))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("ISSUE_NOT_CONFIRMED");
        issues.decide(1, 3, issue, "CONFIRMED", "확인", Instant.now().toString());

        values.run(1, 1, Instant.now().toString(), null);
        Map<String, Object> impact = improvements.impact(1, 4, issue, Instant.now().toString(), List.of("RETENTION", "SERVICE_COST"), "재구매 유지 가설", "ISSUE_SOURCES_PER_1000_ORDERS");
        assertThat(impact.get("businessImpact")).as("AC-VOC-13 가설 표시").isEqualTo("HYPOTHESIS");
        assertThat(impact.get("drivers")).isEqualTo(List.of("RETENTION", "SERVICE_COST"));
        assertThat(((JsonNode) impact.get("comparison")).path("complainants").path("count").asInt()).isEqualTo(1);
        // 노출 고객군은 근거 기간(여기서는 근거 1건의 시각)에 그 상품을 산 고객이라, 그 2일 전 주문은 들어가지 않는다(D41)
        assertThat(((JsonNode) impact.get("comparison")).path("exposed").path("count").asInt()).isZero();
        assertThat(((JsonNode) impact.get("comparison")).path("fixedNote").asText()).contains("불량률 아님");
        long impactId = ((Number) impact.get("impactAnalysisId")).longValue();

        Map<String, Object> draft = improvements.propose(1, 3, issue, content(), impactId, null);
        long proposal = ((Number) draft.get("proposalId")).longValue();
        assertThatThrownBy(() -> improvements.propose(1, 2, issue, content(), null, null)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.revise(1, 3, proposal, content(), 9999L))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("IMPACT_ANALYSIS_MISMATCH");
        assertThat(improvements.revise(1, 4, proposal, content(), impactId).get("revisionCount")).isEqualTo(2);
        assertThatThrownBy(() -> improvements.requestApproval(1, 1, proposal)).as("10.4 팀장은 승인 요청 안 함").isInstanceOf(ApiException.class);
        improvements.requestApproval(1, 4, proposal);
        assertThat(db.queryForObject("SELECT count(*) FROM improvement_actions", Integer.class)).as("AC-VOC-09 승인 전 과제 0").isZero();

        assertThatThrownBy(() -> improvements.deliver(1, 1, proposal, List.of("PRODUCT"), "IN_APP"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("REPORT_NOT_APPROVED");
        assertThat(db.queryForObject("SELECT count(*) FROM improvement_report_deliveries", Integer.class)).as("AC-VOC-32 전달 기록 없음").isZero();
        assertThatThrownBy(() -> improvements.decide(1, 3, proposal, approve("APPROVED"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.decide(1, 4, proposal, approve("APPROVED"))).as("기획자 승인은 설정 시만").isInstanceOf(ApiException.class);

        Map<String, Object> approved = improvements.decide(1, 1, proposal, approve("APPROVED"));
        assertThat(approved.get("status")).isEqualTo("APPROVED");
        long action = ((Number) approved.get("actionId")).longValue();
        assertThat(improvements.actionView(1, action).get("status")).isEqualTo("PLANNED");

        assertThatThrownBy(() -> improvements.deliver(1, 4, proposal, List.of("PRODUCT"), "IN_APP")).as("10.4 기획자 전달은 설정 시만").isInstanceOf(ApiException.class);
        improvements.deliver(1, 3, proposal, List.of("PRODUCT"), "IN_APP");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inbox = (List<Map<String, Object>>) improvements.inbox(1, 2, "PRODUCT").get("items");
        assertThat(inbox).hasSize(1);
        assertThat(inbox.get(0).get("problem")).isEqualTo("배탈 후기");
        assertThatThrownBy(() -> db.update("UPDATE improvement_proposal_revisions SET problem='x'")).hasMessageContaining("append-only");

        // 화면용 읽기(출력물 설계 S3~S7·5.1)
        Map<String, Object> report = improvements.report(1, 1, proposal);
        assertThat(report.get("revisionNumber")).isEqualTo(2);
        assertThat(report.get("hypothesis")).isEqualTo("원료 보관 문제 가설");
        assertThat(((JsonNode) report.get("comparison")).path("fixedNote").asText()).contains("불량률 아님");
        assertThat((List<?>) report.get("excerpts")).hasSize(1);
        assertThat(((Map<?, ?>) report.get("metric")).get("maturationDays")).isEqualTo(30);
        assertThatThrownBy(() -> improvements.report(1, 2, proposal)).as("상담사 보고서 403").isInstanceOf(ApiException.class);
        Map<?, ?> plannerExcerpt = (Map<?, ?>) ((List<?>) improvements.report(1, 4, proposal).get("excerpts")).get(0);
        assertThat(plannerExcerpt.get("masked")).isEqualTo(true);
        assertThat((List<?>) improvements.proposals(1, 2, issue).get("items")).hasSize(1);
        assertThat(((List<?>) improvements.proposal(1, 1, proposal).get("revisions"))).hasSize(2);
        assertThat((List<?>) improvements.actions(1, 1, false).get("items")).hasSize(1);
        assertThat((List<?>) improvements.actions(1, 1, true).get("items")).as("완료·취소 포함 목록(예전에는 SQL 공백 누락으로 500)").hasSize(1);
        assertThat((List<?>) improvements.impacts(1, 5, issue).get("items")).hasSize(1);
        assertThatThrownBy(() -> improvements.impacts(1, 3, issue)).as("옛 CS/CX 관리자는 가치 담긴 영향 분석 403(D31)").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.impacts(1, 1, issue)).as("팀장도 403(D31)").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.impacts(1, 2, issue)).as("상담사는 가치 담긴 영향 분석 403").isInstanceOf(ApiException.class);
        Map<String, Object> page = issues.list(1, 2, null, 0, 20);
        assertThat(page.get("lastRun")).isNotNull();
        assertThat((List<?>) page.get("items")).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) issues.evidence(1, 4, issue).get("items")).get(0)).get("masked")).isEqualTo(true);
        // Customer 360: 가치 스냅샷은 팀장에게만, 상담사에게는 value 없음
        long customer = db.queryForObject("SELECT customer_id FROM voc_sources LIMIT 1", Long.class);
        assertThat(((Map<?, ?>) cdp.profile(1, 5, customer).get("value")).get("latestSnapshot")).isNotNull();
        assertThat(cdp.profile(1, 2, customer)).doesNotContainKey("value");
        assertThat(cdp.profile(1, 1, customer)).as("팀장에게는 가치 칸 없음(D31)").doesNotContainKey("value");
    }

    @Test
    void rejectedProposalCreatesNoActionAndCanBeSuperseded_U4() throws Exception {
        long issue = candidateIssue();
        issues.decide(1, 3, issue, "CONFIRMED", "확인", Instant.now().toString());
        long first = ((Number) improvements.propose(1, 3, issue, content(), null, null).get("proposalId")).longValue();
        assertThatThrownBy(() -> improvements.propose(1, 3, issue, content(), null, first))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("SUPERSEDED_PROPOSAL_MISMATCH");
        improvements.decide(1, 1, first, approve("REJECTED"));
        assertThat(db.queryForObject("SELECT count(*) FROM improvement_actions", Integer.class)).isZero();
        Map<String, Object> second = improvements.propose(1, 3, issue, content(), null, first);
        assertThat(second.get("supersedesProposalId")).isEqualTo(first);
        assertThat(db.queryForObject("SELECT status FROM improvement_proposals WHERE id=?", String.class, first)).isEqualTo("REJECTED");
    }

    @Test
    void actionTransitionsAndCompletionNeedsOutcome_D44_AC_VOC_11() throws Exception {
        long issue = candidateIssue();
        issues.decide(1, 3, issue, "CONFIRMED", "확인", Instant.now().toString());
        long proposal = ((Number) improvements.propose(1, 3, issue, content(), null, null).get("proposalId")).longValue();
        long action = ((Number) improvements.decide(1, 1, proposal, approve("APPROVED")).get("actionId")).longValue();
        assertThatThrownBy(() -> improvements.actionStatus(1, 4, action, "IN_PROGRESS", null)).as("담당자(3)·팀장만").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> improvements.actionStatus(1, 3, action, "MEASURING", null))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("INVALID_STATUS_TRANSITION");
        improvements.actionStatus(1, 3, action, "IN_PROGRESS", null);
        improvements.actionStatus(1, 1, action, "MEASURING", null);
        assertThatThrownBy(() -> improvements.actionStatus(1, 1, action, "COMPLETED", null))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("OUTCOME_REQUIRED");
        assertThat(improvements.actionView(1, action).get("status")).isEqualTo("MEASURING");
    }

    @Test
    void reviewStageIsFixedWhileThresholdsAreEmpty_AC_VOC_36() {
        assertThat(((Number) improvements.reviewStage(1, 3).get("stage")).intValue()).isEqualTo(1);
        assertThatThrownBy(() -> improvements.changeReviewStage(1, 1, 2, "올림"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("REVIEW_THRESHOLDS_NOT_SET");
        assertThatThrownBy(() -> improvements.changeReviewStage(1, 3, 2, "올림")).isInstanceOf(ApiException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM report_review_stage_changes", Integer.class)).isZero();
    }
}
