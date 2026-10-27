package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 세션 업무 주소(부록 B-8 "세션 업무 주소 첫 연결"). f0 + crm 설정, 실제 HTTP. 머리글 신원 없이 세션·역할·객체 범위로만 열리는지,
 * 읽기가 저장하지 않는지, 고객 가치·보상 금액이 허용 역할에게만 가는지, 타임라인에 회복·작업·보상이 이어지는지 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class SessionWorkApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @TestConfiguration
    static class FixedClock {
        @Bean
        Clock crmClock() {
            ZonedDateTime now = ZonedDateTime.now(SEOUL);
            ZonedDateTime eleven = now.withHour(11).withMinute(0).withSecond(0).withNano(0);
            return Clock.fixed((now.getHour() < 11 ? eleven.minusDays(1) : eleven).toInstant(), SEOUL);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired Clock clock;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply get(String path) {
            return http.get(path);
        }

        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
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

    long customer(long org) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "session-" + System.nanoTime());
    }

    long conversation(long org, long customer, Long assignee) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, assigned_user_id) VALUES (?, ?, '합성 문의', 'IN_PROGRESS', ?)
                RETURNING id""", Long.class, org, customer, assignee);
    }

    @Test
    void conversationsOpenByRoleAndScopeWithoutHeaderIdentity() {
        long agentId = userId(db, AGENT);
        long c1 = customer(orgA);
        long mine = conversation(orgA, c1, agentId);
        long others = conversation(orgA, customer(orgA), null);
        long foreign = conversation(orgB, customer(orgB), null);
        Session manager = as(MANAGER);
        Session agent = as(AGENT);

        JsonNode agentList = agent.get("/api/console/crm/conversations").json();
        List<String> agentIds = new ArrayList<>();
        agentList.get("conversations").forEach(c -> agentIds.add(c.get("id").asText()));
        assertThat(agentIds).contains(Long.toString(mine)).doesNotContain(Long.toString(others));
        assertThat(agentList.get("unassignedOpenCount").asLong()).isPositive();
        assertThat(agentList.has("queueCounts")).isFalse();
        assertThat(manager.get("/api/console/crm/conversations").json().get("conversations").toString()).contains("\"id\":" + others);

        assertThat(agent.get("/api/console/crm/conversations/" + mine).status()).isEqualTo(200);
        assertThat(agent.get("/api/console/crm/conversations/" + others).status()).as("근거 없는 상담").isEqualTo(404);
        assertThat(manager.get("/api/console/crm/conversations/" + foreign).status()).as("다른 회사").isEqualTo(404);
        assertThat(as(MARKETER).get("/api/console/crm/conversations").status()).isEqualTo(403);
        assertThat(as(PLANNER).get("/api/console/crm/conversations/" + mine).status()).isEqualTo(403);
        // 머리글로 신원을 바꾸려 해도 세션만 본다
        assertThat(agent.http().get("/api/console/crm/conversations/" + others, "X-Actor-Id", Long.toString(userId(db, MANAGER)),
                "X-Organization-Id", Long.toString(orgA)).status()).isEqualTo(404);

        Map<String, Object> note = Map.of("body", "고객에게 다시 연락드림", "internal", true);
        assertThat(agent.post("/api/console/crm/conversations/" + mine + "/messages", note).status()).isEqualTo(200);
        assertThat(agent.post("/api/console/crm/conversations/" + others + "/messages", note).status()).isEqualTo(404);
        assertThat(agent.http().post("/api/console/crm/conversations/" + mine + "/messages", note).status()).as("CSRF").isEqualTo(403);
        assertThat(agent.post("/api/console/crm/conversations/" + mine + "/assignee", Map.of("assigneeId", agentId, "reason", "x")).status())
                .as("배정은 팀장만").isEqualTo(403);
        HttpProbe.Reply assigned = manager.post("/api/console/crm/conversations/" + others + "/assignee", Map.of("assigneeId", agentId, "reason", "배정"));
        assertThat(assigned.status()).as(assigned.body()).isEqualTo(200);
        assertThat(agent.get("/api/console/crm/conversations/" + others).status()).as("배정 뒤 담당 상담").isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM messages WHERE conversation_id = ? AND is_internal", Integer.class, mine)).isEqualTo(1);
    }

    @Test
    void customerSearchAndProfileFollowTheRoleTableAndValueAllowList() {
        long agentId = userId(db, AGENT);
        long c = customer(orgA);
        String key = db.queryForObject("SELECT external_key FROM customers WHERE id = ?", String.class, c);
        Session manager = as(MANAGER);
        Session owner = as(OWNER);
        Session marketer = as(MARKETER);
        Session agent = as(AGENT);

        assertThat(manager.get("/api/console/crm/customers").status()).as("검색어 없이 목록 전체를 내리지 않음").isEqualTo(400);
        JsonNode found = manager.get("/api/console/crm/customers?q=" + key).json();
        assertThat(found.toString()).contains("\"customerId\":" + c);
        assertThat(agent.get("/api/console/crm/customers?q=" + key).status()).isEqualTo(403);
        assertThat(as(PLANNER).get("/api/console/crm/customers/" + c + "/profile").status()).isEqualTo(403);

        JsonNode managerProfile = manager.get("/api/console/crm/customers/" + c + "/profile").json();
        assertThat(managerProfile.has("value")).as("팀장에게 고객 가치 없음").isFalse();
        assertThat(owner.get("/api/console/crm/customers/" + c + "/profile").json().has("value")).as("대표는 가치 칸").isTrue();
        assertThat(marketer.get("/api/console/crm/customers/" + c + "/profile").json().has("value")).as("마케팅 담당자는 가치 칸").isTrue();
        assertThat(agent.get("/api/console/crm/customers/" + c + "/profile").status()).as("근거 없는 고객").isEqualTo(404);
        conversation(orgA, c, agentId);
        HttpProbe.Reply agentProfile = agent.get("/api/console/crm/customers/" + c + "/profile");
        assertThat(agentProfile.status()).isEqualTo(200);
        assertThat(agentProfile.json().has("value")).as("담당자에게 고객 가치 없음").isFalse();
        assertThat(manager.get("/api/console/crm/customers/" + customer(orgB) + "/profile").status()).as("다른 회사").isEqualTo(404);

        JsonNode candidates = manager.get("/api/console/crm/assignee-candidates").json().get("items");
        Set<String> roles = new HashSet<>();
        candidates.forEach(m -> roles.add(m.get("role").asText()));
        assertThat(roles).isSubsetOf("AGENT", "MANAGER").contains("AGENT");
        assertThat(candidates.toString()).doesNotContain("@");
        assertThat(agent.get("/api/console/crm/assignee-candidates").status()).isEqualTo(403);
    }

    @Test
    void flowStateAndProductsReadWithoutWritingAndImprovementVocKpiListsAreRoleGated() {
        Session marketer = as(MARKETER);
        int flowsBefore = db.queryForObject("SELECT count(*) FROM crm_flows WHERE organization_id = ?", Integer.class, orgA);
        JsonNode state = marketer.get("/api/console/flows/CONSUMABLE_REORDER_V1").json();
        assertThat(db.queryForObject("SELECT count(*) FROM crm_flows WHERE organization_id = ?", Integer.class, orgA)).as("읽기는 만들지 않음")
                .isEqualTo(flowsBefore);
        boolean enabledBefore = state.get("enabled").asBoolean();
        assertThat(marketer.post("/api/console/flows/CONSUMABLE_REORDER_V1/" + (enabledBefore ? "disable" : "enable"), Map.of("reason", "시험")).status())
                .isEqualTo(200);
        assertThat(marketer.get("/api/console/flows/CONSUMABLE_REORDER_V1").json().get("enabled").asBoolean()).isEqualTo(!enabledBefore);
        assertThat(as(AGENT).get("/api/console/flows/CONSUMABLE_REORDER_V1").status()).isEqualTo(403);

        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 샴푸', 'COSMETICS') RETURNING id",
                Long.class, orgA, "SKU-" + System.nanoTime());
        JsonNode products = marketer.get("/api/console/crm/products").json().get("items");
        assertThat(products.toString()).contains("\"productId\":\"" + product + "\"");
        assertThat(marketer.http().send("PUT", "/api/console/products/" + product + "/cycle",
                Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 0, "reason", "시험"), CSRF_HEADER, marketer.token()).status()).isEqualTo(200);
        assertThat(marketer.get("/api/console/crm/products").json().toString()).contains("\"cycleDays\":30");
        assertThat(as(PLANNER).get("/api/console/crm/products").status()).isEqualTo(403);

        assertThat(as(PLANNER).get("/api/console/crm/improvement-actions?includeDone=true").status()).isEqualTo(200);
        assertThat(marketer.get("/api/console/crm/improvement-actions").status()).isEqualTo(403);
        Session manager = as(MANAGER);
        assertThat(manager.get("/api/console/crm/voc/observations").status()).isEqualTo(200);
        assertThat(as(AGENT).get("/api/console/crm/voc/observations").status()).isEqualTo(403);
        assertThat(manager.get("/api/console/crm/voc/observations?from=yesterday").status()).isEqualTo(400);
        assertThat(as(OWNER).get("/api/console/crm/kpis").status()).isEqualTo(200);
        assertThat(as(PLANNER).get("/api/console/crm/kpis").status()).isEqualTo(403);
    }

    @Test
    void recoveryEntriesAndTimelineShowEntryTasksCompensationWithAmountsOnlyForBusinessRoles() {
        Session manager = as(MANAGER);
        long c = customer(orgA);
        for (int i = 0; i < 2; i++) { // 가 조건 근거 2건 + 동의 없음 → 처리 준비·확인 작업
            long conv = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'RESOLVED') RETURNING id",
                    Long.class, orgA, c);
            db.update("""
                    INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at)
                    VALUES (?, ?, ?, 'CUSTOMER_UNRESOLVED', 'ASSERT', ?, ?)""", orgA, c, conv, "fixture:" + conv,
                    Timestamp.from(clock.instant().minus(Duration.ofDays(3))));
        }
        JsonNode evaluated = manager.post("/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(c))).json();
        String entryId = evaluated.get("entry").get("id").asText();
        String taskId = evaluated.get("createdTaskIds").get(0).asText();

        JsonNode entries = manager.get("/api/console/crm/recovery-entries").json().get("items");
        assertThat(entries.toString()).contains("\"id\":\"" + entryId + "\"");
        Session agent = as(AGENT);
        assertThat(agent.get("/api/console/crm/recovery-entries").status()).isEqualTo(403);
        assertThat(agent.get("/api/console/crm/recovery-entries/" + entryId).status()).as("근거 없음").isEqualTo(404);

        long version = db.queryForObject("SELECT row_version FROM crm_tasks WHERE id = ?", Long.class, Long.parseLong(taskId));
        assertThat(agent.post("/api/console/tasks/" + taskId + "/claim", Map.of("expectedVersion", version)).status()).isEqualTo(200);
        JsonNode detail = agent.get("/api/console/crm/recovery-entries/" + entryId).json();
        assertThat(detail.has("experimentGroup")).as("담당자에게 배정군 없음").isFalse();
        assertThat(detail.get("tasks")).hasSize(1);
        HttpProbe.Reply compensation = agent.post("/api/console/tasks/" + taskId + "/compensation-requests",
                Map.of("kind", "COUPON", "amountKrw", 7000, "reason", "사과 쿠폰", "idempotencyKey", "s2-comp-1"));
        assertThat(compensation.status()).as(compensation.body()).isIn(200, 201);
        assertThat(manager.get("/api/console/crm/recovery-entries/" + entryId).json().get("compensations").toString()).contains("7000");

        JsonNode managerTimeline = manager.get("/api/console/customers/" + c + "/timeline?limit=100").json().get("items");
        Set<String> types = new HashSet<>();
        managerTimeline.forEach(i -> types.add(i.get("type").asText()));
        System.out.println("[S2-C05] " + types);
        assertThat(types).contains("RECOVERY_ENTERED", "RECOVERY_TASK_CREATED", "COMPENSATION_REQUESTED");
        assertThat(managerTimeline.toString()).contains("\"amountKrw\":7000");
        JsonNode marketerTimeline = as(MARKETER).get("/api/console/customers/" + c + "/timeline?limit=100").json().get("items");
        assertThat(marketerTimeline.toString()).as("마케팅 담당자에게 보상 금액 없음").contains("COMPENSATION_REQUESTED").doesNotContain("amountKrw");

        // 커서로 2건씩 넘겨도 빠짐·중복 없음
        List<String> paged = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = manager.get("/api/console/customers/" + c + "/timeline?limit=2" + (cursor == null ? "" : "&cursor=" + cursor)).json();
            page.get("items").forEach(i -> paged.add(i.get("type").asText() + "@" + i.get("occurredAt").asText()));
            cursor = page.hasNonNull("nextCursor") ? page.get("nextCursor").asText() : null;
        } while (cursor != null);
        assertThat(paged).hasSize(managerTimeline.size()).doesNotHaveDuplicates();
        assertThat(manager.get("/api/console/customers/" + c + "/timeline?eventTypes=RECOVERY_ENTERED").json().get("items")).hasSize(1);
    }
}
