package com.relayops.ax;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 정책 근거 최종 검사(설계서 부록 B-8 "정책 내용 검증 첫 구현"). Python이 돌려준 근거를 Java 원장으로 다시 대조한다:
 * 사용 중 판, 판 입력 목록, 승인·시행 상태, 판 이름, 지금 원문의 같은 위치(유니코드 글자 단위)를 잘라 만든 sha256.
 * 하나라도 아니면 그 근거는 쓰지 않는다. 판 요약값·개수는 판이 온전하다는 증거일 뿐 내용 대조를 대신하지 않는다.
 */
@Service
public class PolicyEvidenceVerifier {
    public record Hit(long policyId, long policyVersionId, String version, String generationId, String sourceRef, int chunkNumber, int spanStart,
                      int spanEnd, String chunkSha256, double coverage, String excerpt) {}

    public record Rejection(String sourceRef, String reason) {}

    public record Result(List<Hit> verified, List<Rejection> rejected) {}

    private final JdbcTemplate db;

    public PolicyEvidenceVerifier(JdbcTemplate db) {
        this.db = db;
    }

    public Result verify(long organizationId, List<Hit> hits) {
        String active = db.queryForList("SELECT generation_id FROM policy_index_active WHERE organization_id = ?", String.class, organizationId)
                .stream().findFirst().orElse(null);
        Set<Long> inGeneration = active == null ? Set.of() : db.query(
                "SELECT policy_version_ids FROM policy_index_generations WHERE organization_id = ? AND generation_id = ?", (rs, n) -> ids(rs.getArray(1)),
                organizationId, active).stream().findFirst().orElse(Set.of());
        List<Hit> verified = new ArrayList<>();
        List<Rejection> rejected = new ArrayList<>();
        for (Hit hit : hits) {
            String reason = reason(organizationId, active, inGeneration, hit);
            if (reason == null) verified.add(hit);
            else rejected.add(new Rejection(hit.sourceRef(), reason));
        }
        return new Result(verified, rejected);
    }

    private String reason(long organizationId, String active, Set<Long> inGeneration, Hit hit) {
        if (active == null || !active.equals(hit.generationId())) return "NOT_ACTIVE_GENERATION";
        if (!inGeneration.contains(hit.policyVersionId())) return "NOT_IN_GENERATION";
        Map<String, Object> row = db.queryForList("""
                SELECT pv.policy_id, pv.version, pv.status, pv.body,
                       (pv.effective_from <= CURRENT_TIMESTAMP AND (pv.effective_until IS NULL OR pv.effective_until > CURRENT_TIMESTAMP)) AS effective
                FROM policy_versions pv WHERE pv.organization_id = ? AND pv.id = ?""", organizationId, hit.policyVersionId()).stream().findFirst().orElse(null);
        if (row == null || ((Number) row.get("policy_id")).longValue() != hit.policyId()) return "NOT_IN_GENERATION";
        if (!"APPROVED".equals(row.get("status")) || !Boolean.TRUE.equals(row.get("effective"))) return "NOT_EFFECTIVE";
        if (!("v" + row.get("version")).equals(hit.version())) return "VERSION_MISMATCH";
        String body = (String) row.get("body");
        int length = body.codePointCount(0, body.length());
        if (hit.spanStart() < 0 || hit.spanEnd() <= hit.spanStart() || hit.spanEnd() > length) return "SOURCE_CHANGED";
        String piece = body.substring(body.offsetByCodePoints(0, hit.spanStart()), body.offsetByCodePoints(0, hit.spanEnd()));
        if (!PolicyIndexGenerations.sha256(piece).equals(hit.chunkSha256())) return "SOURCE_CHANGED";
        return null;
    }

    private static Set<Long> ids(Array array) throws SQLException {
        return array == null ? Set.of() : Arrays.stream((Long[]) array.getArray()).collect(Collectors.toSet());
    }
}
