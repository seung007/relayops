package com.relayops.crm.session;

import com.relayops.cdp.CdpService;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 고객 찾기·고객 기본 정보·담당 후보의 세션 주소(부록 B-8 "세션 업무 주소 첫 연결"). 기존 고객 서비스를 그대로 부른다.
 * 검색은 회사 전체를 보는 역할만(담당자는 근거 고객만 볼 수 있어 검색 대신 담당 상담·작업에서 들어감). 고객 가치는 기존 서비스가
 * 대표·운영 관리자·마케팅 담당자에게만 싣는다(허용 목록). 기획 담당자는 고객 목록·상세를 보지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class SessionCustomerController {
    static final Set<String> SEARCH = Set.of("OWNER", "ADMIN", "MANAGER", "MARKETER");
    static final Set<String> PROFILE = Set.of("OWNER", "ADMIN", "MANAGER", "MARKETER", "AGENT");
    static final Set<String> MEMBERS = Set.of("OWNER", "MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute sessionCustomerSearchRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/customers"), "CUSTOMER_SEARCH", SEARCH);
        }

        @Bean
        OpenedRoute sessionCustomerProfileRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/customers/[^/]+/profile"), "CUSTOMER_PROFILE_READ", PROFILE);
        }

        @Bean
        OpenedRoute sessionAssigneeCandidatesRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/assignee-candidates"), "ASSIGNEE_CANDIDATES_READ", MEMBERS);
        }
    }

    private final SessionGate gate;
    private final CdpService cdp;
    private final CustomerStateService states;
    private final JdbcTemplate db;

    SessionCustomerController(SessionGate gate, CdpService cdp, CustomerStateService states, JdbcTemplate db) {
        this.gate = gate;
        this.cdp = cdp;
        this.states = states;
        this.db = db;
    }

    /** 원천 고객 ID·external_key 또는 가린 이름이 같은 고객. 검색어가 없으면 400(목록 전체를 내리지 않음). */
    @GetMapping("/customers")
    ResponseEntity<?> search(@RequestParam(name = "q", required = false) String q, @RequestParam(name = "page", required = false) Integer page,
                             @RequestParam(name = "size", required = false) Integer size, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, SEARCH);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(cdp.customers(staff.organizationId(), staff.userId(), q, page, size));
    }

    @GetMapping("/customers/{id}/profile")
    ResponseEntity<?> profile(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, PROFILE);
        if (staff.denied() != null) return staff.denied();
        Long customer = SessionGate.id(id);
        if (customer == null || !states.customerExists(staff.organizationId(), customer)
                || (staff.is("AGENT") && !states.agentHasBasis(staff.organizationId(), customer, staff.userId()))) {
            return SessionGate.error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
        }
        return ResponseEntity.ok(cdp.profile(staff.organizationId(), staff.userId(), customer));
    }

    /** 작업·상담 담당 후보: 같은 회사의 사용 중 CS·고객경험 담당자·CS 팀장(배정 주소가 받는 대상과 같음). 연락처는 넣지 않는다. */
    @GetMapping("/assignee-candidates")
    ResponseEntity<?> candidates(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MEMBERS);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("items", db.query("""
                SELECT u.id, u.display_name, m.role, m.available_for_assignment FROM organization_members m JOIN users u ON u.id = m.user_id
                WHERE m.organization_id = ? AND m.role IN ('AGENT', 'MANAGER') AND u.enabled ORDER BY m.role, u.display_name, u.id""",
                (rs, n) -> Map.of("userId", Long.toString(rs.getLong("id")), "displayName", rs.getString("display_name"), "role", rs.getString("role"),
                        "availableForAssignment", rs.getBoolean("available_for_assignment"))
                , staff.organizationId())));
    }
}
