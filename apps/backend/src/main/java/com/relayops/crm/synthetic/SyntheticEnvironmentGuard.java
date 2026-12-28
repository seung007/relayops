package com.relayops.crm.synthetic;

import com.relayops.security.F0SyntheticSeed;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 합성 설정이 실제 회사 DB나 원격 AI 서버에 붙어 뜨지 않게 시작할 때 막는다. 명시 확인 값, 합성·시연 회사만 있는 DB(사람 전용 고객사는 제외하고 셈),
 * 내부 Python 주소 세 가지가 모두 맞아야 한다. Python 주소는 loopback이거나, 컨테이너 묶음 안 이름을 명시 허용 목록
 * (`relayops.crm.synthetic.internal-ai-hosts`)에 적고 그 이름이 사설·loopback 주소로만 풀리며 서비스 토큰(16자 이상)이 있을 때만 허용한다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
public class SyntheticEnvironmentGuard {
    static final Set<String> SYNTHETIC_ORGANIZATIONS = Set.of("RelayOps Demo", F0SyntheticSeed.ORGANIZATION_A, F0SyntheticSeed.ORGANIZATION_B);
    static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    public SyntheticEnvironmentGuard(JdbcTemplate db, Environment environment) {
        // 사람 전용 고객사(human_only_tenants, 설계서 2부 10장)는 합성 실행·발송에서 빠지므로 "다른 회사"로 세지 않는다
        check(db.queryForList("""
                        SELECT o.name FROM organizations o
                        WHERE NOT EXISTS (SELECT 1 FROM human_only_tenants h WHERE h.organization_id = o.id)""", String.class),
                environment.getProperty("relayops.crm.synthetic.acknowledged"),
                environment.getProperty("relayops.ai.base-url", "http://localhost:8000"),
                environment.getProperty("relayops.crm.synthetic.internal-ai-hosts", ""), environment.getProperty("relayops.ai.service-token", ""),
                SyntheticEnvironmentGuard::resolve);
    }

    static InetAddress[] resolve(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return new InetAddress[0];
        }
    }

    static void check(List<String> organizations, String acknowledged, String aiBaseUrl) {
        check(organizations, acknowledged, aiBaseUrl, "", "", SyntheticEnvironmentGuard::resolve);
    }

    static void check(List<String> organizations, String acknowledged, String aiBaseUrl, String internalHosts, String serviceToken,
                      Function<String, InetAddress[]> resolver) {
        if (!"true".equals(acknowledged)) {
            throw new IllegalStateException("crm-synthetic 설정은 relayops.crm.synthetic.acknowledged=true일 때만 시작합니다.");
        }
        List<String> foreign = organizations.stream().filter(name -> !SYNTHETIC_ORGANIZATIONS.contains(name)).toList();
        if (!foreign.isEmpty()) {
            throw new IllegalStateException("crm-synthetic 설정은 합성·시연 회사만 있는 DB에서만 시작합니다. 다른 회사 " + foreign.size() + "곳");
        }
        String host = URI.create(aiBaseUrl).getHost();
        if (host != null && LOOPBACK.contains(host)) return;
        Set<String> allowed = Set.copyOf(Arrays.stream(internalHosts == null ? new String[0] : internalHosts.split(","))
                .map(String::trim).filter(h -> !h.isEmpty()).toList());
        if (host == null || !allowed.contains(host)) {
            throw new IllegalStateException("crm-synthetic 설정의 Python 주소는 로컬(loopback) 또는 명시한 내부 이름(internal-ai-hosts)만 허용합니다.");
        }
        InetAddress[] addresses = resolver.apply(host);
        if (addresses.length == 0 || !Arrays.stream(addresses).allMatch(a -> a.isLoopbackAddress() || a.isSiteLocalAddress())) {
            throw new IllegalStateException("crm-synthetic 설정의 내부 Python 이름은 사설·loopback 주소로만 풀려야 합니다.");
        }
        if (serviceToken == null || serviceToken.length() < 16) {
            throw new IllegalStateException("crm-synthetic 설정에서 내부 Python을 부르려면 16자 이상 서비스 토큰이 필요합니다.");
        }
    }
}
