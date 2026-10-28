package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.ax.PolicyIndexGenerations;
import com.relayops.crm.policy.PolicyWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 정책 최소 업무(E16). 텍스트 원문 등록 → 유형별 승인자(사업 정책은 대표, 상담 운영 정책은 CS 팀장)·자기 승인 금지 → 승인과 같은 트랜잭션의 색인 발행 요청 →
 * 판 빌드·전환 → 검색 가능 표시. 새 판 시행 시각과 만료 시각이 지나면 유효 집합 차이로 요청이 생기고, 빌드 실패면 사용 중 판이 그대로다.
 * 다른 회사 정책은 보이지 않고 상담·마케팅 직책은 막힌다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class PolicyWorkflowApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String BASE = "/api/console/crm/policies";
    static final PolicyIndexGenerations.Builder READY = (org, gen, digest, count, policies) -> new PolicyIndexGenerations.Built("READY", count, null);
    static final PolicyIndexGenerations.Builder BROKEN = (org, gen, digest, count, policies) -> new PolicyIndexGenerations.Built("FAILED", 0, "EMPTY_BODY");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PolicyWorkflow workflow;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }
        JsonNode get(String path) {
            return http.get(path).json();
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void businessPolicyGoesFromTextDraftThroughOwnerApprovalToTheSearchIndexAndFollowsEffectiveTimes() {
        Session admin = as(ADMIN);
        Session owner = as(OWNER);
        Session manager = as(MANAGER);
        HttpProbe.Reply created = admin.post(BASE, Map.of("title", "합성 환불 기준", "kind", "BUSINESS", "body", "출고 전 취소는 전액 환불합니다.\n| 구분 | 기한 |",
                "effectiveFrom", Instant.now().minus(1, ChronoUnit.HOURS).toString()));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String policy = created.json().get("policyId").asText();
        String v1 = created.json().get("versionId").asText();
        assertThat(admin.post(BASE, Map.of("title", "빈 원문", "kind", "BUSINESS", "body", " ", "effectiveFrom", "2026-10-01")).status()).isEqualTo(422);

        // 승인 경계: 운영 관리자는 등록만, CS 팀장은 사업 정책 승인자가 아님
        assertThat(admin.post(BASE + "/" + policy + "/versions/" + v1 + "/decision", Map.of("decision", "APPROVE", "reason", "x")).status()).isEqualTo(403);
        HttpProbe.Reply notApprover = manager.post(BASE + "/" + policy + "/versions/" + v1 + "/decision", Map.of("decision", "APPROVE", "reason", "x"));
        assertThat(notApprover.status()).isEqualTo(403);
        assertThat(notApprover.json().get("code").asText()).isEqualTo("NOT_APPROVER");
        JsonNode queue = owner.get("/api/console/crm/policy-approvals").get("items");
        assertThat(queue).hasSize(1);
        assertThat(queue.get(0).get("body").asText()).contains("| 구분 | 기한 |");
        assertThat(!queue.get(0).hasNonNull("before")).as("첫 판은 비교할 앞 판 없음").isTrue();
        assertThat(manager.get("/api/console/crm/policy-approvals").get("items")).as("CS 팀장 승인함에는 사업 정책 없음").isEmpty();

        HttpProbe.Reply approved = owner.post(BASE + "/" + policy + "/versions/" + v1 + "/decision", Map.of("decision", "APPROVE", "reason", "법무 검토 끝"));
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        assertThat(approved.json().get("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.json().get("inForce").asBoolean()).isTrue();
        assertThat(db.queryForObject("SELECT count(*) FROM policy_index_requests WHERE organization_id = ? AND reason = 'APPROVED' AND status = 'PENDING'",
                Integer.class, orgA)).as("승인과 같은 트랜잭션의 발행 요청").isEqualTo(1);
        JsonNode index = admin.get("/api/console/crm/policy-index");
        assertThat(index.get("behind").asBoolean()).as("아직 색인 전: 늦음").isTrue();
        assertThat(index.get("pendingRequests").asInt()).isEqualTo(1);

        PolicyWorkflow.Processed done = workflow.process(orgA, READY);
        assertThat(done.outcome().result()).isEqualTo(PolicyIndexGenerations.Result.ACTIVATED);
        index = admin.get("/api/console/crm/policy-index");
        assertThat(index.get("behind").asBoolean()).isFalse();
        assertThat(texts(index.get("activeVersionIds"))).contains(v1);
        assertThat(admin.get(BASE).get("items").findValues("id").stream().map(JsonNode::asText).toList()).contains(policy);
        assertThat(admin.get(BASE + "/" + policy).get("versions").get(0).get("searchable").asBoolean()).isTrue();

        // 새 판(내일 시행): 승인해도 오늘은 v1이 유효, 앞 판은 새 판 시행 시각에 끝남
        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        HttpProbe.Reply draft = manager.post(BASE + "/" + policy + "/versions", Map.of("body", "출고 전 취소는 전액, 출고 뒤는 왕복 배송비를 뺍니다.", "effectiveFrom", tomorrow.toString()));
        assertThat(draft.status()).as(draft.body()).isEqualTo(201);
        String v2 = draft.json().get("versionId").asText();
        assertThat(manager.post(BASE + "/" + policy + "/versions", Map.of("body", "또", "effectiveFrom", tomorrow.toString())).json().get("code").asText())
                .isEqualTo("DRAFT_EXISTS");
        JsonNode pending = owner.get("/api/console/crm/policy-approvals").get("items").get(0);
        assertThat(pending.get("before").get("body").asText()).as("승인자는 전후 원문을 함께 봄").startsWith("출고 전 취소는 전액 환불");
        assertThat(owner.post(BASE + "/" + policy + "/versions/" + v2 + "/decision", Map.of("decision", "APPROVE", "reason", "배송비 기준 추가")).status()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT effective_until FROM policy_versions WHERE id = ?", java.sql.Timestamp.class, Long.parseLong(v1)).toInstant())
                .isEqualTo(tomorrow);
        workflow.process(orgA, READY);
        assertThat(workflow.enqueueIfChanged(orgA)).as("유효 집합이 같으면 요청 없음").isFalse();

        // 시행 시각 도달(시간을 당겨 흉내): 유효 집합이 바뀌어 요청 → 새 판에 v2만
        db.update("UPDATE policy_versions SET effective_until = now() - interval '1 second' WHERE id = ?", Long.parseLong(v1));
        db.update("UPDATE policy_versions SET effective_from = now() - interval '1 second' WHERE id = ?", Long.parseLong(v2));
        assertThat(admin.get("/api/console/crm/policy-index").get("behind").asBoolean()).isTrue();
        assertThat(workflow.enqueueIfChanged(orgA)).isTrue();
        assertThat(workflow.enqueueIfChanged(orgA)).as("대기 요청이 있으면 또 만들지 않음").isFalse();
        workflow.process(orgA, READY);
        assertThat(texts(admin.get("/api/console/crm/policy-index").get("activeVersionIds"))).contains(v2).doesNotContain(v1);

        // 만료 뒤 빌드가 실패하면 사용 중 판은 그대로이고 실패는 기록되며 곧바로 다시 요청하지 않음
        db.update("UPDATE policy_versions SET effective_until = now() - interval '1 second' WHERE id = ?", Long.parseLong(v2));
        String activeBefore = admin.get("/api/console/crm/policy-index").get("activeGenerationId").asText();
        assertThat(workflow.enqueueIfChanged(orgA)).isTrue();
        PolicyWorkflow.Processed failed = workflow.process(orgA, BROKEN);
        assertThat(failed.outcome().result()).isEqualTo(PolicyIndexGenerations.Result.FAILED);
        JsonNode after = admin.get("/api/console/crm/policy-index");
        assertThat(after.get("activeGenerationId").asText()).isEqualTo(activeBefore);
        assertThat(after.get("behind").asBoolean()).as("만료된 판이 아직 색인에: 늦음으로 보임").isTrue();
        assertThat(after.get("requests").get(0).get("status").asText()).isEqualTo("FAILED");
        assertThat(after.get("requests").get(0).get("failureCode").asText()).isEqualTo("EMPTY_BODY");
        assertThat(workflow.enqueueIfChanged(orgA)).isFalse();
        db.update("UPDATE policy_index_requests SET processed_at = now() - interval '10 minutes' WHERE organization_id = ? AND status = 'FAILED'", orgA);
        assertThat(workflow.enqueueIfChanged(orgA)).isTrue();
        workflow.process(orgA, READY);
        assertThat(texts(admin.get("/api/console/crm/policy-index").get("activeVersionIds"))).doesNotContain(v1, v2);
    }

    @Test
    void csOperationsPolicyIsApprovedByAnotherManagerOnlyAndRetiringRequestsAnIndexChange() {
        Session admin = as(ADMIN);
        Session owner = as(OWNER);
        Session manager = as(MANAGER);
        HttpProbe.Reply own = manager.post(BASE, Map.of("title", "합성 상담 응대 순서", "kind", "CS_OPERATIONS", "body", "주문 확인 뒤 안내합니다.",
                "effectiveFrom", "2026-10-01"));
        assertThat(own.status()).isEqualTo(201);
        HttpProbe.Reply self = manager.post(BASE + "/" + own.json().get("policyId").asText() + "/versions/" + own.json().get("versionId").asText() + "/decision",
                Map.of("decision", "APPROVE", "reason", "내 문서"));
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.json().get("code").asText()).as("다른 승인자가 없으면 대기").isEqualTo("SELF_DECISION_FORBIDDEN");
        assertThat(owner.post(BASE + "/" + own.json().get("policyId").asText() + "/versions/" + own.json().get("versionId").asText() + "/decision",
                Map.of("decision", "APPROVE", "reason", "대신")).json().get("code").asText()).as("대표가 대신 승인하지 않음").isEqualTo("NOT_APPROVER");

        HttpProbe.Reply byAdmin = admin.post(BASE, Map.of("title", "합성 교환 응대", "kind", "CS_OPERATIONS", "body", "교환은 회수 뒤 발송합니다.",
                "effectiveFrom", "2026-10-01"));
        String policy = byAdmin.json().get("policyId").asText();
        HttpProbe.Reply rejected = manager.post(BASE + "/" + policy + "/versions/" + byAdmin.json().get("versionId").asText() + "/decision",
                Map.of("decision", "REJECT", "reason", "회수 기한이 빠짐"));
        assertThat(rejected.json().get("status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.json().get("decisionReason").asText()).isEqualTo("회수 기한이 빠짐");
        String v2 = admin.post(BASE + "/" + policy + "/versions", Map.of("body", "교환은 회수 뒤 3일 안에 발송합니다.", "effectiveFrom", "2026-10-01"))
                .json().get("versionId").asText();
        assertThat(manager.post(BASE + "/" + policy + "/versions/" + v2 + "/decision", Map.of("decision", "APPROVE", "reason", "기한 반영")).status()).isEqualTo(200);
        workflow.process(orgA, READY);

        assertThat(owner.post(BASE + "/" + policy + "/retire", Map.of("reason", "x")).status()).as("상담 운영 정책 폐기는 CS 팀장").isEqualTo(403);
        HttpProbe.Reply retired = manager.post(BASE + "/" + policy + "/retire", Map.of("reason", "새 교환 절차로 대체"));
        assertThat(retired.status()).as(retired.body()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM policy_index_requests WHERE organization_id = ? AND reason = 'RETIRED' AND status = 'PENDING'",
                Integer.class, orgA)).isEqualTo(1);
        workflow.process(orgA, READY);
        assertThat(texts(admin.get("/api/console/crm/policy-index").get("activeVersionIds"))).doesNotContain(v2);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE organization_id = ? AND aggregate_type = 'POLICY' AND event_type = 'POLICY_RETIRED'",
                Integer.class, orgA)).isEqualTo(1);
    }

    @Test
    void otherCompaniesAndOtherRolesCannotSeePolicies() {
        long foreign = db.queryForObject("INSERT INTO policy_documents(organization_id, title) VALUES (?, '다른 회사 정책') RETURNING id", Long.class, orgB);
        assertThat(as(ADMIN).http().get(BASE + "/" + foreign).status()).isEqualTo(404);
        assertThat(as(AGENT).http().get(BASE).status()).isEqualTo(403);
        assertThat(as(MARKETER).http().get("/api/console/crm/policy-index").status()).isEqualTo(403);
        assertThat(as(PLANNER).post(BASE, Map.of("title", "x", "kind", "BUSINESS", "body", "x", "effectiveFrom", "2026-10-01")).status()).isEqualTo(403);
    }
}
