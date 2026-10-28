package com.relayops.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/**
 * F0 검증용 합성 시드. f0 설정에서만 넣는다(F0 준비 문서 6절 4번). 회사 2개와 직원 6종 역할, 두 회사에 소속된 직원 1명(회사 전환 시험용).
 * 기존 시연 회사 1·직원 1~4는 건드리지 않는다. 이미 있으면 다시 넣지 않는다(비밀번호도 덮어쓰지 않음).
 * 이메일은 예약된 시험용 도메인(.test)만 쓴다. CX_MANAGER는 새 시드에 쓰지 않는다.
 */
@Component
@Profile(F0Profile.NAME)
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
public class F0SyntheticSeed implements ApplicationRunner {
    public static final String ORGANIZATION_A = "F0 시험 회사 A";
    public static final String ORGANIZATION_B = "F0 시험 회사 B";

    record SeedUser(String email, String displayName, List<String[]> memberships) {}

    static final List<SeedUser> USERS = List.of(
            new SeedUser("f0-owner@f0.relayops.test", "F0 대표", List.<String[]>of(new String[]{ORGANIZATION_A, "OWNER"})),
            new SeedUser("f0-admin@f0.relayops.test", "F0 시스템 운영 관리자", List.<String[]>of(new String[]{ORGANIZATION_A, "ADMIN"})),
            new SeedUser("f0-manager@f0.relayops.test", "F0 CS 팀장", List.of(new String[]{ORGANIZATION_A, "MANAGER"}, new String[]{ORGANIZATION_B, "AGENT"})),
            new SeedUser("f0-agent@f0.relayops.test", "F0 CS·고객경험 담당자", List.<String[]>of(new String[]{ORGANIZATION_A, "AGENT"})),
            new SeedUser("f0-marketer@f0.relayops.test", "F0 마케팅 담당자", List.<String[]>of(new String[]{ORGANIZATION_A, "MARKETER"})),
            new SeedUser("f0-planner@f0.relayops.test", "F0 상품·서비스 기획 담당자", List.<String[]>of(new String[]{ORGANIZATION_A, "PLANNER"})),
            new SeedUser("f0-b-owner@f0.relayops.test", "F0 B 회사 대표", List.<String[]>of(new String[]{ORGANIZATION_B, "OWNER"})));

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final PasswordEncoder passwords;
    private final String seedPassword;
    /** 켜면 이미 있는 시드 계정(합성 시험 직원 7명)만 지금 시드 비밀번호로 맞추고 그 계정의 기존 세션을 끊는다(비파괴 교체, 배포 문서 3장). */
    private final boolean syncPassword;

    public F0SyntheticSeed(JdbcTemplate db, TransactionTemplate transaction, PasswordEncoder passwords,
                           @Value("${relayops.f0.seed-password}") String seedPassword,
                           @Value("${relayops.f0.seed-password-sync:false}") boolean syncPassword) {
        this.db = db;
        this.transaction = transaction;
        this.passwords = passwords;
        this.seedPassword = seedPassword;
        this.syncPassword = syncPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        transaction.executeWithoutResult(status -> {
            db.execute("LOCK TABLE organizations IN SHARE ROW EXCLUSIVE MODE");
            long a = organization(ORGANIZATION_A);
            long b = organization(ORGANIZATION_B);
            // 두 시험 회사는 합성 회사다. 설정 행을 열 기본값으로 만들어 두어 설정을 읽는 기존 서비스(반복 문제 탐지 규칙·개선 보고서·취소 요약)가
            // 행이 없어 실패하지 않게 하고, 화면이 합성 데이터임을 표시하게 한다. 이미 있으면 건드리지 않는다.
            for (long organizationId : new long[]{a, b}) {
                db.update("INSERT INTO organization_settings(organization_id, synthetic_world) VALUES (?, TRUE) ON CONFLICT (organization_id) DO NOTHING",
                        organizationId);
            }
            for (SeedUser user : USERS) {
                Long id = db.query("SELECT id FROM users WHERE email_normalized=?", (rs, n) -> rs.getLong(1), user.email())
                        .stream().findFirst().orElse(null);
                if (id == null) {
                    id = db.queryForObject("""
                            INSERT INTO users(display_name, email_normalized, password_hash, enabled, credentials_changed_at)
                            VALUES (?, ?, ?, TRUE, NULL) RETURNING id""", Long.class,
                            user.displayName(), user.email(), passwords.encode(seedPassword));
                } else if (syncPassword) {
                    String current = db.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id);
                    if (current == null || !passwords.matches(seedPassword, current)) {
                        // credentials_changed_at을 지금으로 두면 그 전에 로그인한 세션은 다음 요청에서 끊긴다(StaffSessions)
                        db.update("UPDATE users SET password_hash = ?, credentials_changed_at = now() WHERE id = ?", passwords.encode(seedPassword), id);
                    }
                }
                for (String[] membership : user.memberships()) {
                    db.update("""
                            INSERT INTO organization_members(organization_id, user_id, role)
                            VALUES (?, ?, ?) ON CONFLICT (organization_id, user_id) DO NOTHING""",
                            ORGANIZATION_A.equals(membership[0]) ? a : b, id, membership[1]);
                }
            }
        });
    }

    private long organization(String name) {
        return db.query("SELECT id FROM organizations WHERE name=? ORDER BY id LIMIT 1", (rs, n) -> rs.getLong(1), name)
                .stream().findFirst()
                .orElseGet(() -> db.queryForObject("INSERT INTO organizations(name) VALUES (?) RETURNING id", Long.class, name));
    }
}
