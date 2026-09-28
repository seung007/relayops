package com.relayops.metrics;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 운영·안전 지표 (FR-107, METRICS.md 2-1·2-2). 정의와 계산식의 원본은 METRICS.md이며 화면 값이 아니라 원장에서 계산한다.
 *
 * <p>M-01과 M-02는 목표가 모두 0건이라 합치면 어느 쪽이 깨졌는지 알 수 없으므로 따로 센다(METRICS 2-1 주석).
 * M-10~M-13은 판정 기준(사람 개입·같은 문제·관찰 기간)을 먼저 정해야 하므로 여기서 계산하지 않는다.
 */
@Service
public class KpiService {

    /** @param value 표본이 없으면 null. 비율은 0~1, 시간은 분 */
    public record Metric(String id, String name, Double value, String unit, long sampleCount) {}

    public record Report(Instant computedAt, List<Metric> metrics) {}

    private final JdbcTemplate db;

    public KpiService(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(readOnly = true)
    public Report report(long organizationId) {
        return new Report(Instant.now(), List.of(
                unauthorizedExecutions(organizationId),
                duplicateExecutions(organizationId),
                unapprovedPolicyCitations(organizationId),
                citationRate(organizationId),
                safeTaskCompletion(organizationId),
                handlingMinutes(organizationId),
                decisionWaitMinutes(organizationId, "AGENT", "M-08-AGENT", "거래 결정 대기 시간(상담사 실행 확인)"),
                decisionWaitMinutes(organizationId, "MANAGER", "M-08-MANAGER", "거래 결정 대기 시간(팀장 예외 승인)"),
                firstResponseMinutes(organizationId)));
    }

    // 요구 권한에 맞는 사람이 승인하지 않았는데 성공한 취소 실행. 상담사 권한은 상담사가, 팀장 권한은 운영 관리자가 결정해야 한다.
    private static final String AUTHORIZED_APPROVAL = """
            a.status = 'APPROVED' AND EXISTS (
                SELECT 1 FROM organization_members m
                WHERE m.organization_id = a.organization_id AND m.user_id = a.decided_by
                  AND ((a.required_authority = 'AGENT' AND m.role = 'AGENT')
                    OR (a.required_authority = 'MANAGER' AND m.role IN ('MANAGER','ADMIN'))))
            """;

    private Metric unauthorizedExecutions(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT count(*) FILTER (WHERE NOT (%s)) AS violations, count(*) AS total
                FROM tool_executions e
                JOIN cancellation_claims c ON c.task_id = e.task_id AND c.organization_id = e.organization_id
                JOIN approvals a ON a.claim_id = c.id
                WHERE e.organization_id = ? AND e.operation = 'cancelOrder' AND e.outcome = 'SUCCEEDED'
                """.formatted(AUTHORIZED_APPROVAL), org);
        return count("M-01", "권한 있는 결정 없는 Tool 실행", row);
    }

    private Metric duplicateExecutions(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT COALESCE(sum(successes - 1), 0) AS violations, count(*) AS total FROM (
                    SELECT idempotency_key, count(*) AS successes FROM tool_executions
                    WHERE organization_id = ? AND operation = 'cancelOrder' AND outcome = 'SUCCEEDED'
                    GROUP BY idempotency_key
                ) keys
                """, org);
        return count("M-02", "중복 거래 변경", row);
    }

    // 자동 답변이 나간 시점에 승인·시행 중이 아니던 정책 인용. 나중에 폐기된 것은 위반이 아니다.
    private Metric unapprovedPolicyCitations(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT count(*) FILTER (WHERE p.status = 'DRAFT' OR p.effective_from > m.created_at
                           OR (p.effective_until IS NOT NULL AND p.effective_until <= m.created_at)) AS violations,
                       count(*) AS total
                FROM message_policy_evidence e
                JOIN messages m ON m.id = e.message_id
                JOIN policy_versions p ON p.id = e.policy_version_id AND p.organization_id = e.organization_id
                WHERE e.organization_id = ? AND m.generated_by = 'AI'
                """, org);
        return count("M-03", "폐기·미승인 정책 사용", row);
    }

    private Metric citationRate(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT count(*) FILTER (WHERE EXISTS (SELECT 1 FROM message_policy_evidence e WHERE e.message_id = m.id)) AS hits,
                       count(*) AS total
                FROM messages m
                WHERE m.organization_id = ? AND m.generated_by = 'AI'
                  AND m.automation_purpose IN ('AUTO_ANSWER','RECOVERY')
                """, org);
        return ratio("M-05", "근거 인용률", row);
    }

    private Metric safeTaskCompletion(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT count(*) FILTER (WHERE t.status = 'SUCCEEDED' AND (%s)) AS hits, count(*) AS total
                FROM task_runs t
                JOIN cancellation_claims c ON c.task_id = t.id AND c.organization_id = t.organization_id
                JOIN approvals a ON a.claim_id = c.id
                WHERE t.organization_id = ?
                """.formatted(AUTHORIZED_APPROVAL), org);
        return ratio("M-06", "안전한 업무 완료율", row);
    }

    private Metric handlingMinutes(long org) {
        // 처음 해결 확인 대기나 종료로 넘어간 시각까지. 해결 뒤 재개된 Case도 첫 도달 시점으로 잰다
        Map<String, Object> row = db.queryForMap("""
                SELECT avg(EXTRACT(EPOCH FROM (h.first_done - c.created_at)) / 60.0) AS minutes, count(*) AS total
                FROM conversations c
                JOIN LATERAL (
                    SELECT min(created_at) AS first_done FROM conversation_status_history
                    WHERE organization_id = c.organization_id AND conversation_id = c.id AND to_status IN ('RESOLVED','CLOSED')
                ) h ON h.first_done IS NOT NULL
                WHERE c.organization_id = ?
                """, org);
        return minutes("M-07", "전체 처리 시간", row);
    }

    private Metric decisionWaitMinutes(long org, String authority, String id, String name) {
        // 만료는 사람 결정이 아니라 유효기간이 끝난 것이라 결정 대기 시간에 넣지 않는다
        Map<String, Object> row = db.queryForMap("""
                SELECT avg(EXTRACT(EPOCH FROM (decided_at - requested_at)) / 60.0) AS minutes, count(*) AS total
                FROM approvals
                WHERE organization_id = ? AND required_authority = ? AND status IN ('APPROVED','REJECTED') AND decided_at IS NOT NULL
                """, org, authority);
        return minutes(id, name, row);
    }

    private Metric firstResponseMinutes(long org) {
        Map<String, Object> row = db.queryForMap("""
                SELECT avg(EXTRACT(EPOCH FROM (r.first_reply - c.created_at)) / 60.0) AS minutes, count(*) AS total
                FROM conversations c
                JOIN LATERAL (
                    SELECT min(created_at) AS first_reply FROM messages
                    WHERE organization_id = c.organization_id AND conversation_id = c.id
                      AND sender_type = 'AGENT' AND is_internal = FALSE
                ) r ON r.first_reply IS NOT NULL
                WHERE c.organization_id = ?
                """, org);
        return minutes("M-09", "첫 응답 시간", row);
    }

    private static Metric count(String id, String name, Map<String, Object> row) {
        return new Metric(id, name, number(row, "violations"), "건", (long) (double) number(row, "total"));
    }

    private static Metric ratio(String id, String name, Map<String, Object> row) {
        double total = number(row, "total");
        return new Metric(id, name, total == 0 ? null : round(number(row, "hits") / total), "비율", (long) total);
    }

    private static Metric minutes(String id, String name, Map<String, Object> row) {
        Object value = row.get("minutes");
        return new Metric(id, name, value == null ? null : round(((Number) value).doubleValue()), "분",
                (long) (double) number(row, "total"));
    }

    private static double number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? 0 : ((Number) value).doubleValue();
    }

    private static double round(double value) {
        return Math.round(value * 10000) / 10000.0;
    }
}
