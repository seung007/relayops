package com.relayops.ax;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 정책 색인 판 교체(설계서 3부 "회사 정책 색인 새 약속" 2·4·5번, 부록 B-8 "정책 색인 판 첫 구현").
 * 입력(시행 중 승인 정책 전체)을 고정해 판을 STAGING으로 기록하고, Python이 READY를 돌려주고 요약값·개수가 맞을 때만
 * 직전 사용 중 판과 비교해 포인터를 한 번에 바꾼다. 실패하거나 다른 작업이 먼저 바꿨으면 사용 중 판을 덮지 않는다.
 * 이 조각은 판 기록과 교체 규칙만 둔다. Python을 실제로 부르는 연결과 주소는 검색 경로를 crm 설정에서 열 때 붙인다.
 */
@Service
public class PolicyIndexGenerations {
    public record Policy(long policyId, long policyVersionId, String version, String title, String body, String sourceRef) {}

    /** Python 판 빌드 응답. */
    public record Built(String status, int documentCount, String failureCode) {}

    @FunctionalInterface
    public interface Builder {
        Built build(long organizationId, String generationId, String manifestDigest, int expectedCount, List<Policy> policies);
    }

    public enum Result { ACTIVATED, FAILED, STALE }

    public record Outcome(String generationId, Result result, String failureCode, String activeGenerationId) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public PolicyIndexGenerations(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    /** Python `manifest_digest`와 같은 규칙: 정책 판 번호 순, 제목·본문은 각자 sha256, 줄마다 `|`로 잇고 전체 sha256. */
    public static String digest(List<Policy> policies) {
        StringBuilder lines = new StringBuilder();
        policies.stream().sorted(Comparator.comparingLong(Policy::policyVersionId).thenComparingLong(Policy::policyId)).forEach(p ->
                lines.append(p.policyId()).append('|').append(p.policyVersionId()).append('|').append(p.version()).append('|')
                        .append(p.sourceRef()).append('|').append(sha256(p.title())).append('|').append(sha256(p.body())).append('\n'));
        return sha256(lines.toString());
    }

    public Optional<String> active(long organizationId) {
        return db.queryForList("SELECT generation_id FROM policy_index_active WHERE organization_id = ?", String.class, organizationId).stream().findFirst();
    }

    /** 시행 중 승인 정책 전체(회사 하나). 변경분이 아니라 전체 집합이 판의 입력이다. */
    List<Policy> effectivePolicies(long organizationId) {
        return db.query("""
                SELECT pd.id AS policy_id, pv.id AS policy_version_id, pv.version, pd.title, pv.body
                FROM policy_versions pv JOIN policy_documents pd ON pd.id = pv.policy_id AND pd.organization_id = pv.organization_id
                WHERE pv.organization_id = ? AND pv.status = 'APPROVED' AND pv.effective_from <= CURRENT_TIMESTAMP
                  AND (pv.effective_until IS NULL OR pv.effective_until > CURRENT_TIMESTAMP)
                ORDER BY pv.id""", (rs, i) -> new Policy(rs.getLong("policy_id"), rs.getLong("policy_version_id"), "v" + rs.getInt("version"),
                rs.getString("title"), rs.getString("body"), "policy://" + rs.getLong("policy_id") + "/v" + rs.getInt("version")), organizationId);
    }

    public Outcome rebuild(long organizationId, Builder builder) {
        String generationId = "pig-" + organizationId + "-" + UUID.randomUUID().toString().substring(0, 12);
        record Staged(String previous, List<Policy> policies, String digest) {}
        Staged staged = transaction.execute(status -> {
            String previous = active(organizationId).orElse(null);
            List<Policy> policies = effectivePolicies(organizationId);
            String digest = digest(policies);
            db.update("""
                    INSERT INTO policy_index_generations(organization_id, generation_id, manifest_digest, document_count, policy_version_ids,
                        expected_previous_generation_id) VALUES (?, ?, ?, ?, ?, ?)""", organizationId, generationId, digest, policies.size(),
                    policies.stream().map(Policy::policyVersionId).toArray(Long[]::new), previous);
            return new Staged(previous, policies, digest);
        });

        Built built;
        try {
            built = builder.build(organizationId, generationId, staged.digest(), staged.policies().size(), staged.policies());
        } catch (RuntimeException unavailable) {
            return fail(organizationId, generationId, "BUILDER_UNAVAILABLE");
        }
        if (built == null || !"READY".equals(built.status())) {
            return fail(organizationId, generationId, built == null || built.failureCode() == null ? "NOT_READY" : built.failureCode());
        }
        if (built.documentCount() != staged.policies().size()) return fail(organizationId, generationId, "DOCUMENT_COUNT_MISMATCH");

        return transaction.execute(status -> {
            db.update("UPDATE policy_index_generations SET status = 'READY', decided_at = now() WHERE organization_id = ? AND generation_id = ?",
                    organizationId, generationId);
            int switched = staged.previous() == null
                    ? db.update("INSERT INTO policy_index_active(organization_id, generation_id) VALUES (?, ?) ON CONFLICT (organization_id) DO NOTHING",
                            organizationId, generationId)
                    : db.update("""
                            UPDATE policy_index_active SET generation_id = ?, switched_at = now(), row_version = row_version + 1
                            WHERE organization_id = ? AND generation_id = ?""", generationId, organizationId, staged.previous());
            if (switched == 0) {
                // 다른 작업이 먼저 바꿨다. 이 판은 READY로 남기고 사용 중 판을 덮지 않는다.
                return new Outcome(generationId, Result.STALE, "PREVIOUS_GENERATION_CHANGED", active(organizationId).orElse(null));
            }
            if (staged.previous() != null) {
                db.update("UPDATE policy_index_generations SET status = 'RETIRED' WHERE organization_id = ? AND generation_id = ?",
                        organizationId, staged.previous());
            }
            db.update("""
                    INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                    VALUES (?, 'POLICY_INDEX', ?, 'POLICY_INDEX_ACTIVATED', 'SYSTEM', NULL, ?)""", organizationId, organizationId,
                    generationId + " ← " + (staged.previous() == null ? "없음" : staged.previous()));
            return new Outcome(generationId, Result.ACTIVATED, null, generationId);
        });
    }

    private Outcome fail(long organizationId, String generationId, String code) {
        db.update("""
                UPDATE policy_index_generations SET status = 'FAILED', failure_code = ?, decided_at = now()
                WHERE organization_id = ? AND generation_id = ?""", code, organizationId, generationId);
        return new Outcome(generationId, Result.FAILED, code, active(organizationId).orElse(null));
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
