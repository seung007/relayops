package com.relayops.ax;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 정책 색인 판 교체(부록 B-8 "정책 색인 판 첫 구현"). 두 스택 요약값 규칙 일치, READY만 교체, 실패·다른 작업 선행 때 사용 중 판 유지,
 * 입력은 시행 중 승인 정책 전체. Python 대신 시험용 빌더를 넘긴다(실제 호출 없음).
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class PolicyIndexGenerationsTest {
    @Container @ServiceConnection
    static final org.testcontainers.containers.PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired PolicyIndexGenerations generations;
    long org;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        db.update("DELETE FROM policy_index_active WHERE organization_id = ?", org);
    }

    long policy(String title, String body, String status, String effectiveFrom) {
        long document = db.queryForObject("INSERT INTO policy_documents(organization_id, title) VALUES (?, ?) RETURNING id", Long.class, org, title);
        return db.queryForObject("""
                INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, body) VALUES (?, ?, 1, ?, now() + ?::interval, ?)
                RETURNING id""", Long.class, org, document, status, effectiveFrom, body);
    }

    static PolicyIndexGenerations.Builder ready() {
        return (o, g, digest, count, policies) -> {
            assertThat(PolicyIndexGenerations.digest(policies)).isEqualTo(digest);
            return new PolicyIndexGenerations.Built("READY", count, null);
        };
    }

    @Test
    void theDigestRuleMatchesThePythonSide() {
        // apps/ai/tests/test_policy_generations.py와 같은 입력·같은 값
        assertThat(PolicyIndexGenerations.digest(List.of(new PolicyIndexGenerations.Policy(1, 10, "v1", "취소 정책", "출고 전 주문은 취소합니다.", "policy://1/v1"))))
                .isEqualTo("fd8567f5e75ddcdf6d5bb495e3a94c11810e7dd4de713e2ba0e70b0b033baabb");
    }

    @Test
    void onlyEffectiveApprovedPoliciesAreTheInputAndAReadyGenerationIsActivated() {
        long effective = policy("출고 전 취소", "담당자 승인 후 취소합니다.", "APPROVED", "-1 day");
        long future = policy("새 정책", "다음 달 시행", "APPROVED", "1 day");
        long draft = policy("초안", "아직 승인 전", "DRAFT", "-1 day");
        AtomicReference<List<PolicyIndexGenerations.Policy>> seen = new AtomicReference<>();
        PolicyIndexGenerations.Outcome first = generations.rebuild(org, (o, g, d, c, p) -> {
            seen.set(p);
            return new PolicyIndexGenerations.Built("READY", c, null);
        });
        assertThat(first.result()).isEqualTo(PolicyIndexGenerations.Result.ACTIVATED);
        assertThat(seen.get()).extracting(PolicyIndexGenerations.Policy::policyVersionId).contains(effective).doesNotContain(future, draft);
        assertThat(generations.active(org)).contains(first.generationId());

        PolicyIndexGenerations.Outcome second = generations.rebuild(org, ready());
        assertThat(second.result()).isEqualTo(PolicyIndexGenerations.Result.ACTIVATED);
        assertThat(generations.active(org)).contains(second.generationId());
        assertThat(db.queryForObject("SELECT status FROM policy_index_generations WHERE generation_id = ?", String.class, first.generationId()))
                .isEqualTo("RETIRED");
        assertThat(db.queryForObject("SELECT expected_previous_generation_id FROM policy_index_generations WHERE generation_id = ?", String.class,
                second.generationId())).isEqualTo(first.generationId());
    }

    @Test
    void aFailedOrUnreachableBuildKeepsTheActiveGeneration() {
        policy("반품", "7일 안에 신청합니다.", "APPROVED", "-1 day");
        String active = generations.rebuild(org, ready()).generationId();

        PolicyIndexGenerations.Outcome failed = generations.rebuild(org, (o, g, d, c, p) -> new PolicyIndexGenerations.Built("FAILED", c, "MANIFEST_DIGEST_MISMATCH"));
        assertThat(failed.result()).isEqualTo(PolicyIndexGenerations.Result.FAILED);
        assertThat(failed.failureCode()).isEqualTo("MANIFEST_DIGEST_MISMATCH");
        PolicyIndexGenerations.Outcome down = generations.rebuild(org, (o, g, d, c, p) -> { throw new IllegalStateException("connection refused"); });
        assertThat(down.failureCode()).isEqualTo("BUILDER_UNAVAILABLE");
        PolicyIndexGenerations.Outcome short_ = generations.rebuild(org, (o, g, d, c, p) -> new PolicyIndexGenerations.Built("READY", c + 1, null));
        assertThat(short_.failureCode()).as("READY여도 개수가 다르면 교체 안 함").isEqualTo("DOCUMENT_COUNT_MISMATCH");
        assertThat(generations.active(org)).contains(active);
        assertThat(db.queryForObject("SELECT count(*) FROM policy_index_generations WHERE organization_id = ? AND status = 'FAILED'", Integer.class, org))
                .isGreaterThanOrEqualTo(3);
    }

    @Test
    void aSlowerRebuildCannotOverwriteANewerActivation() {
        policy("교환", "교환은 1회 무료입니다.", "APPROVED", "-1 day");
        generations.rebuild(org, ready());
        AtomicReference<String> newer = new AtomicReference<>();
        PolicyIndexGenerations.Outcome slow = generations.rebuild(org, (o, g, d, c, p) -> {
            newer.set(generations.rebuild(org, ready()).generationId()); // 느린 빌드 도중 다른 작업이 먼저 교체
            return new PolicyIndexGenerations.Built("READY", c, null);
        });
        assertThat(slow.result()).isEqualTo(PolicyIndexGenerations.Result.STALE);
        assertThat(generations.active(org)).contains(newer.get());
        assertThat(db.queryForObject("SELECT status FROM policy_index_generations WHERE generation_id = ?", String.class, slow.generationId()))
                .isEqualTo("READY");
    }
}
