package com.relayops.crm.risk;

import com.relayops.crm.risk.RiskModel.Condition;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 고객 한 명의 관계 위험 근거를 원천에서 모은다(설계서 부록 B-8 "관계 위험 조회 첫 구현").
 * 다·라는 기존 표에서 파생하고, 가·나·마는 crm_risk_evidence_events의 ASSERT로만 센다. 원천 참조마다 마지막 사건이 유효 revision이며
 * CANCEL이면 그 근거는 취소다(파생 근거도 같은 원천 참조로 취소할 수 있음).
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CustomerRiskService {
    /** 조건별 원천 상태. 0점이 "신호 없음"인지 "원천 없음"인지 구분하려고 응답에 함께 준다. */
    public static final Map<Condition, String> COVERAGE = Map.of(
            Condition.CUSTOMER_UNRESOLVED, "EVENTS_ONLY",
            Condition.SAME_ISSUE_REINQUIRY, "EVENTS_ONLY",
            Condition.FAILED_CLOSE, "DERIVED",
            Condition.LOW_SATISFACTION, "DERIVED",
            Condition.CONFIRMED_HIGH_VOC, "EVENTS_ONLY");

    private final JdbcTemplate db;

    public CustomerRiskService(JdbcTemplate db) {
        this.db = db;
    }

    public List<Evidence> evidence(long organizationId, long customerId) {
        Map<String, Evidence> bySource = new LinkedHashMap<>();
        db.query("""
                SELECT c.id, COALESCE((SELECT max(h.created_at) FROM conversation_status_history h
                                       WHERE h.organization_id = c.organization_id AND h.conversation_id = c.id AND h.to_status = 'CLOSED'),
                                      c.updated_at) AS experienced_at
                FROM conversations c WHERE c.organization_id = ? AND c.customer_id = ? AND c.resolution_outcome = 'FAILED'""", rs -> {
            String ref = "conversation:" + rs.getLong("id") + ":FAILED";
            bySource.put(key(Condition.FAILED_CLOSE, ref), new Evidence(rs.getLong("id"), Condition.FAILED_CLOSE, ref,
                    rs.getTimestamp("experienced_at").toInstant(), false));
        }, organizationId, customerId);
        db.query("""
                SELECT id, conversation_id, submitted_at FROM customer_satisfaction_responses
                WHERE organization_id = ? AND customer_id = ? AND score BETWEEN 1 AND 2""", rs -> {
            String ref = "satisfaction:" + rs.getLong("id");
            bySource.put(key(Condition.LOW_SATISFACTION, ref), new Evidence(rs.getLong("conversation_id"), Condition.LOW_SATISFACTION, ref,
                    rs.getTimestamp("submitted_at").toInstant(), false));
        }, organizationId, customerId);
        db.query("""
                SELECT DISTINCT ON (condition, source_ref) conversation_id, condition, source_ref, action, experienced_at
                FROM crm_risk_evidence_events WHERE organization_id = ? AND customer_id = ?
                ORDER BY condition, source_ref, id DESC""", rs -> {
            Condition condition = Condition.valueOf(rs.getString("condition"));
            String ref = rs.getString("source_ref");
            String key = key(condition, ref);
            if ("CANCEL".equals(rs.getString("action"))) {
                Evidence existing = bySource.get(key);
                if (existing != null) bySource.put(key, new Evidence(existing.conversationId(), condition, ref, existing.experiencedAt(), true));
                return;
            }
            bySource.put(key, new Evidence(rs.getLong("conversation_id"), condition, ref, rs.getTimestamp("experienced_at").toInstant(), false));
        }, organizationId, customerId);
        return new ArrayList<>(bySource.values());
    }

    private static String key(Condition condition, String ref) {
        return condition.name() + "|" + ref;
    }

    public static Set<String> fullDetailRoles() {
        return Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");
    }
}
