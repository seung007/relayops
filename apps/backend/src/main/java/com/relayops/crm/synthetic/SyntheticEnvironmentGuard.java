package com.relayops.crm.synthetic;

import com.relayops.security.F0SyntheticSeed;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.List;
import java.util.Set;

/**
 * 합성 설정이 실제 회사 DB나 원격 AI 서버에 붙어 뜨지 않게 시작할 때 막는다. 명시 확인 값, 합성·시연 회사만 있는 DB,
 * 로컬(loopback) Python 주소 세 가지가 모두 맞아야 한다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
public class SyntheticEnvironmentGuard {
    static final Set<String> SYNTHETIC_ORGANIZATIONS = Set.of("RelayOps Demo", F0SyntheticSeed.ORGANIZATION_A, F0SyntheticSeed.ORGANIZATION_B);
    static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    public SyntheticEnvironmentGuard(JdbcTemplate db, Environment environment) {
        check(db.queryForList("SELECT name FROM organizations", String.class), environment.getProperty("relayops.crm.synthetic.acknowledged"),
                environment.getProperty("relayops.ai.base-url", "http://localhost:8000"));
    }

    static void check(List<String> organizations, String acknowledged, String aiBaseUrl) {
        if (!"true".equals(acknowledged)) {
            throw new IllegalStateException("crm-synthetic 설정은 relayops.crm.synthetic.acknowledged=true일 때만 시작합니다.");
        }
        List<String> foreign = organizations.stream().filter(name -> !SYNTHETIC_ORGANIZATIONS.contains(name)).toList();
        if (!foreign.isEmpty()) {
            throw new IllegalStateException("crm-synthetic 설정은 합성·시연 회사만 있는 DB에서만 시작합니다. 다른 회사 " + foreign.size() + "곳");
        }
        String host = URI.create(aiBaseUrl).getHost();
        if (host == null || !LOOPBACK.contains(host)) {
            throw new IllegalStateException("crm-synthetic 설정의 Python 주소는 로컬(loopback)만 허용합니다.");
        }
    }
}
