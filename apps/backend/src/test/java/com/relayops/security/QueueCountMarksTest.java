package com.relayops.security;

import com.relayops.conversation.ConversationRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 상담 목록 큐별 수의 빠른 길(V59, 통합 완료 명령 S3)이 옛 식(회사 메시지 전체 집계)과 같은 수를 내는지. 열린·해결·닫힌 상담, 지운·내부·고객 글,
 * 읽음 기록, 닫힌 뒤 들어온 첫 메시지, 결정 대기 승인을 섞어 무작위로 만들고 매 단계 두 식을 맞댄다.
 */
@SpringBootTest
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class QueueCountMarksTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired ConversationRepository conversations;
    @Autowired DataSource dataSource;

    /** 옛 식(V58까지의 queueCounts, 유형 거르기 없음)을 그대로 옮긴 독립 계산. */
    Map<String, Long> reference(long org, long user) {
        Map<String, Object> row = db.queryForMap("""
                WITH lm AS (
                    SELECT conversation_id, max(id) AS last_id,
                           max(id) FILTER (WHERE sender_type = 'CUSTOMER' AND deleted_at IS NULL) AS last_customer,
                           max(id) FILTER (WHERE sender_type = 'AGENT' AND is_internal = FALSE AND deleted_at IS NULL) AS last_public
                    FROM messages WHERE organization_id = ? GROUP BY conversation_id),
                pend AS (SELECT conversation_id, (array_agg(required_authority ORDER BY id DESC))[1] AS authority
                         FROM approvals WHERE organization_id = ? AND status = 'PENDING' GROUP BY conversation_id),
                aip AS (SELECT DISTINCT conversation_id FROM ax_analysis_runs WHERE organization_id = ? AND decided_at IS NULL),
                tf AS (SELECT DISTINCT conversation_id FROM task_runs WHERE organization_id = ? AND status = 'FAILED')
                SELECT count(*) AS all_count,
                       count(*) FILTER (WHERE COALESCE(lm.last_id, 0) > COALESCE(cr.last_read_message_id, 0)) AS unread,
                       count(*) FILTER (WHERE aip.conversation_id IS NOT NULL) AS ai_processing,
                       count(*) FILTER (WHERE c.status = 'IN_PROGRESS' AND ((c.handoff_reason IS NOT NULL AND c.handoff_reason <> 'TOOL_FAILURE') OR
                           COALESCE(lm.last_customer, 0) > COALESCE(lm.last_public, 0))) AS human_response_required,
                       count(*) FILTER (WHERE pend.authority = 'AGENT') AS execution_confirmation,
                       count(*) FILTER (WHERE pend.authority = 'MANAGER') AS exception_approval,
                       count(*) FILTER (WHERE tf.conversation_id IS NOT NULL) AS execution_failed,
                       count(*) FILTER (WHERE c.status = 'RESOLVED') AS resolution_confirmation,
                       count(*) FILTER (WHERE c.status = 'CLOSED') AS closed
                FROM conversations c LEFT JOIN lm ON lm.conversation_id = c.id
                LEFT JOIN conversation_reads cr ON cr.organization_id = c.organization_id AND cr.conversation_id = c.id AND cr.user_id = ?
                LEFT JOIN pend ON pend.conversation_id = c.id LEFT JOIN aip ON aip.conversation_id = c.id LEFT JOIN tf ON tf.conversation_id = c.id
                WHERE c.organization_id = ?""", org, org, org, org, user, org);
        Map<String, Long> out = new LinkedHashMap<>();
        out.put("ALL", ((Number) row.get("all_count")).longValue());
        for (String k : new String[]{"UNREAD", "AI_PROCESSING", "HUMAN_RESPONSE_REQUIRED", "EXECUTION_CONFIRMATION", "EXCEPTION_APPROVAL", "EXECUTION_FAILED",
                "RESOLUTION_CONFIRMATION", "CLOSED"}) {
            out.put(k, ((Number) row.get(k.toLowerCase())).longValue());
        }
        return out;
    }

    long message(long org, long conversation, String sender, boolean internal) {
        return db.queryForObject("""
                INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, is_internal, body) VALUES (?, ?, ?, 'HUMAN', ?, '합성 글')
                RETURNING id""", Long.class, org, conversation, sender, internal);
    }

    @Test
    void theFastCountsEqualTheOldFormulaThroughOpenResolvedClosedAndLateMessages() {
        long org = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        long user = userId(db, MANAGER); // B 회사 담당자 구성원
        Random random = new Random(20261028);
        java.util.List<Long> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성') RETURNING id", Long.class,
                    org, "q-" + i + "-" + System.nanoTime());
            long c = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status, handoff_reason) VALUES (?, ?, '합성', 'IN_PROGRESS', ?) RETURNING id",
                    Long.class, org, customer, random.nextInt(5) == 0 ? (random.nextBoolean() ? "LOW_CONFIDENCE" : "TOOL_FAILURE") : null);
            ids.add(c);
            int messages = random.nextInt(4);
            for (int m = 0; m < messages; m++) {
                long id = message(org, c, random.nextBoolean() ? "CUSTOMER" : "AGENT", random.nextInt(4) == 0);
                if (random.nextInt(6) == 0) db.update("UPDATE messages SET deleted_at = now() WHERE id = ?", id);
            }
        }
        assertThat(conversations.queueCounts(org, user, null)).isEqualTo(reference(org, user));

        for (long c : ids) {
            int roll = random.nextInt(3);
            if (roll >= 1) db.update("UPDATE conversations SET status = 'RESOLVED' WHERE id = ?", c);
            if (roll == 2) db.update("UPDATE conversations SET status = 'CLOSED', resolution_outcome = 'CONFIRMED_RESOLVED' WHERE id = ?", c);
            Long last = db.queryForObject("SELECT max(id) FROM messages WHERE conversation_id = ?", Long.class, c);
            if (last != null && random.nextBoolean()) {
                db.update("INSERT INTO conversation_reads(organization_id, conversation_id, user_id, last_read_message_id) VALUES (?, ?, ?, ?)",
                        org, c, user, random.nextBoolean() ? last : last - 1);
            }
        }
        assertThat(conversations.queueCounts(org, user, null)).as("해결·닫힘·읽음 뒤").isEqualTo(reference(org, user));

        // 닫힌 뒤 들어온 글(첫 메시지 포함)과 지운 글
        for (long c : ids.subList(0, 20)) {
            if ("CLOSED".equals(db.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class, c))) {
                long id = message(org, c, "CUSTOMER", false);
                if (random.nextBoolean()) db.update("UPDATE messages SET deleted_at = now() WHERE id = ?", id);
            }
        }
        assertThat(conversations.queueCounts(org, user, null)).as("닫힌 뒤 글").isEqualTo(reference(org, user));
        assertThat(conversations.queueCounts(org, userId(db, OWNER), null)).as("읽음 기록 없는 다른 직원").isEqualTo(reference(org, userId(db, OWNER)));
    }

    /**
     * 한 응답의 큐별 수는 한 스냅샷에서 나온다(Codex 검토 R3). 집계의 첫 SQL이 실행된 바로 뒤에 다른 연결이 해결 확인 상담 하나를 닫고 커밋하게 끼워 넣는다.
     * 여러 문장으로 나눠 읽으면 그 상담을 열린 쪽과 닫힌 쪽에서 두 번 세어(ALL이 하나 늘어) 전·후 어느 쪽과도 맞지 않는다.
     */
    @Test
    void oneResponseCountsFromOneSnapshotEvenIfAConversationClosesMidway() {
        long org = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        long user = userId(db, MANAGER);
        long target = 0;
        for (int i = 0; i < 4; i++) {
            long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성') RETURNING id", Long.class,
                    org, "snap-" + i + "-" + System.nanoTime());
            long c = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'IN_PROGRESS') RETURNING id",
                    Long.class, org, customer);
            message(org, c, "CUSTOMER", false);
            if (i == 0) {
                db.update("UPDATE conversations SET status = 'RESOLVED' WHERE id = ?", c);
                target = c;
            }
        }
        long closing = target;
        Map<String, Long> before = reference(org, user);

        AtomicBoolean armed = new AtomicBoolean(true);
        Runnable closeElsewhere = () -> {
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(true);
                try (PreparedStatement update = other.prepareStatement(
                        "UPDATE conversations SET status = 'CLOSED', resolution_outcome = 'CONFIRMED_RESOLVED' WHERE id = ?")) {
                    update.setLong(1, closing);
                    update.executeUpdate();
                }
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        };
        ConversationRepository hooked = new ConversationRepository(JdbcClient.create(afterFirstQuery(dataSource, armed, closeElsewhere)));
        Map<String, Long> seen = hooked.queueCounts(org, user, null);
        Map<String, Long> after = reference(org, user);

        assertThat(armed.get()).as("끼워 넣은 커밋이 실제로 일어남").isFalse();
        assertThat(after).isNotEqualTo(before);
        assertThat(seen.get("ALL")).as("같은 상담을 두 번 세지 않음").isEqualTo(before.get("ALL"));
        assertThat(List.of(before, after)).as("전 또는 후 한쪽과 같음").contains(seen);
    }

    /** 첫 executeQuery가 끝난 바로 뒤에 hook을 한 번 실행하는 연결 공급자. */
    static DataSource afterFirstQuery(DataSource real, AtomicBoolean armed, Runnable hook) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, (dsProxy, dsMethod, dsArgs) -> {
            Object result = invoke(real, dsMethod, dsArgs);
            if (!(result instanceof Connection connection)) return result;
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (cProxy, cMethod, cArgs) -> {
                Object made = invoke(connection, cMethod, cArgs);
                if (!(made instanceof PreparedStatement statement)) return made;
                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class}, (sProxy, sMethod, sArgs) -> {
                    Object value = invoke(statement, sMethod, sArgs);
                    if ("executeQuery".equals(sMethod.getName()) && armed.getAndSet(false)) hook.run();
                    return value;
                });
            });
        });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
