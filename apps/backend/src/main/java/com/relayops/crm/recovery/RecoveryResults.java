package com.relayops.crm.recovery;

import com.relayops.crm.flow.NewcombeInterval;
import com.relayops.crm.risk.CustomerRiskService;
import com.relayops.crm.risk.RecoveryOutcome;
import com.relayops.crm.risk.RiskModel;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 회복 진입의 37일 관측 결과(2부 3·4장, 부록 B-8 "고객 해결 확인·37일 결과 첫 구현"). 분모는 배정된 진입 전부, 창이 닫힌 진입만 비율에 넣는다.
 * 해결 확인율의 군 차이는 "회복 메시지 추가 효과"(대조군도 같은 회복 절차, 메시지만 없음).
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RecoveryResults {
    static final int MIN_CLOSED_PER_GROUP = 30;

    private final JdbcTemplate db;
    private final CustomerRiskService risks;

    public RecoveryResults(JdbcTemplate db, CustomerRiskService risks) {
        this.db = db;
        this.risks = risks;
    }

    public Map<String, Object> results(long organizationId, Instant now) {
        Map<String, Map<String, Integer>> groups = new LinkedHashMap<>();
        for (String group : List.of("TREATMENT", "CONTROL")) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (String key : List.of("assigned", "closed", "observing", "CONFIRMED_NO_FOLLOWUP_COMPLAINT", "CONFIRMED_WITH_FOLLOWUP_COMPLAINT",
                    "UNCONFIRMED_WITH_ADDITIONAL_COMPLAINT", "UNCONFIRMED_NO_ADDITIONAL_COMPLAINT", "confirmed", "repurchased", "reinquired", "unsubscribed")) {
                counts.put(key, 0);
            }
            groups.put(group, counts);
        }
        for (Map<String, Object> entry : db.queryForList("""
                SELECT id, customer_id, experiment_group, entered_at, first_confirmed_at FROM crm_recovery_entries WHERE organization_id = ?""", organizationId)) {
            Map<String, Integer> counts = groups.get((String) entry.get("experiment_group"));
            long customer = ((Number) entry.get("customer_id")).longValue();
            Instant entered = ((Timestamp) entry.get("entered_at")).toInstant();
            Instant end = entered.plus(RecoveryOutcome.WINDOW);
            Instant confirmed = entry.get("first_confirmed_at") == null ? null : ((Timestamp) entry.get("first_confirmed_at")).toInstant();
            counts.merge("assigned", 1, Integer::sum);
            List<Instant> adverse = risks.evidence(organizationId, customer).stream().filter(e -> !e.cancelled())
                    .map(RiskModel.Evidence::experiencedAt).filter(t -> !t.isBefore(entered)).toList();
            RecoveryOutcome.Result outcome = RecoveryOutcome.classify(entered, confirmed, adverse, now);
            if (outcome == RecoveryOutcome.Result.OBSERVING) {
                counts.merge("observing", 1, Integer::sum);
                continue;
            }
            counts.merge("closed", 1, Integer::sum);
            counts.merge(outcome.name(), 1, Integer::sum);
            if (outcome.name().startsWith("CONFIRMED")) counts.merge("confirmed", 1, Integer::sum);
            Object[] window = {organizationId, customer, Timestamp.from(entered), Timestamp.from(end)};
            if (exists("""
                    SELECT EXISTS (SELECT 1 FROM orders o LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                        LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                        WHERE o.organization_id = ? AND o.customer_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID'
                          AND r.refunded_at IS NULL AND o.ordered_at >= ? AND o.ordered_at < ?)""", window)) counts.merge("repurchased", 1, Integer::sum);
            if (exists("SELECT EXISTS (SELECT 1 FROM conversations WHERE organization_id = ? AND customer_id = ? AND created_at >= ? AND created_at < ?)",
                    window)) counts.merge("reinquired", 1, Integer::sum);
            if (exists("""
                    SELECT EXISTS (SELECT 1 FROM crm_consent_events WHERE organization_id = ? AND customer_id = ? AND status = 'REVOKED'
                        AND source_occurred_at >= ? AND source_occurred_at < ?)""", window)) counts.merge("unsubscribed", 1, Integer::sum);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", "회복 메시지 추가 효과");
        out.put("dataKind", "FAKE");
        out.put("window", "[entered_at, entered_at + 37일)");
        out.put("groups", groups);
        int nT = groups.get("TREATMENT").get("closed");
        int nC = groups.get("CONTROL").get("closed");
        if (nT < MIN_CLOSED_PER_GROUP || nC < MIN_CLOSED_PER_GROUP) {
            out.put("confirmationRateDifference", Map.of("status", "INSUFFICIENT_SAMPLE", "minimumClosedPerGroup", MIN_CLOSED_PER_GROUP));
        } else {
            double[] ci = NewcombeInterval.difference(groups.get("TREATMENT").get("confirmed"), nT, groups.get("CONTROL").get("confirmed"), nC);
            out.put("confirmationRateDifference", Map.of("status", ci[1] > 0 || ci[2] < 0 ? "DIFFERENCE" : "NO_CLEAR_DIFFERENCE",
                    "difference", ci[0], "ci95Low", ci[1], "ci95High", ci[2]));
        }
        out.put("asOfAt", now.toString());
        return out;
    }

    private boolean exists(String sql, Object[] args) {
        return Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, args));
    }
}
