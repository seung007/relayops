package com.relayops.crm.state;

import com.relayops.security.OpenedRoute;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.Set;
import java.util.regex.Pattern;

/** crm 설정에서 여는 고객 상태·타임라인 주소와 그 허용 기능(설계서 부록 B-8, 3부 1장 "고객 목록·상세 보기"). */
@Configuration
@Profile(CrmProfile.WITH_F0)
class CustomerStateRoutes {
    static final String CAPABILITY = "CUSTOMER_STATE_READ";
    static final String TIMELINE_CAPABILITY = "CUSTOMER_TIMELINE_READ";
    static final Set<String> ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "MARKETER", "AGENT");

    @Bean
    OpenedRoute customerStateRoute() {
        return new OpenedRoute("GET", Pattern.compile("/api/console/customers/[^/]+/state"), CAPABILITY, ROLES);
    }

    @Bean
    OpenedRoute customerTimelineRoute() {
        return new OpenedRoute("GET", Pattern.compile("/api/console/customers/[^/]+/timeline"), TIMELINE_CAPABILITY, ROLES);
    }
}
