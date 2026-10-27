package com.relayops.crm.risk;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.relayops.crm.risk.RiskModel.Episode;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.risk.RiskModel.Score;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerAccess;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 관계 위험 조회(설계서 부록 B-8 "관계 위험 조회 첫 구현"). 칸 투영은 3부 1장 "관계 위험 점수·근거" 행:
 * OWNER·ADMIN·MANAGER는 점수·근거, AGENT는 근거 고객의 사실, MARKETER는 점수와 조건 코드만, PLANNER는 403(합계만).
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/customers")
class CustomerRiskController {
    static final String CAPABILITY = "CUSTOMER_RISK_READ";
    static final Set<String> ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT", "MARKETER");
    static final int EPISODE_LOOKBACK_DAYS = 365;

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute customerRiskRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/customers/[^/]+/risk"), CAPABILITY, ROLES);
        }
    }

    private final CustomerAccess access;
    private final CustomerStateService states;
    private final CustomerRiskService risks;

    CustomerRiskController(CustomerAccess access, CustomerStateService states, CustomerRiskService risks) {
        this.access = access;
        this.states = states;
        this.risks = risks;
    }

    /** sourceRef: 근거 하나를 가리키는 원천 참조(근거 취소에 씀). 상담 ID·시각과 같은 범위의 역할에게만 간다. */
    record EvidenceView(String conversationId, String condition, Instant experiencedAt, String sourceRef) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record RiskResponse(String customerId, LocalDate basisDate, int score, int threshold, LocalDate episodeStart, List<String> conditions,
                        List<EvidenceView> evidence, List<EvidenceView> severeReview, Map<String, String> coverage, Instant calculatedAt) {}

    @GetMapping("/{id}/risk")
    ResponseEntity<?> risk(@PathVariable("id") String id, @RequestParam(name = "basisDate", required = false) String basisDate,
                           HttpServletRequest request) {
        CustomerAccess.Access allowed = access.check(id, request, ROLES);
        if (allowed.denied() != null) return allowed.denied();
        CustomerStateService.CompanySettings company = states.settings(allowed.organizationId());
        LocalDate today = states.today(company.zone());
        LocalDate basis;
        try {
            basis = basisDate == null ? today : LocalDate.parse(basisDate);
        } catch (DateTimeParseException e) {
            return ResponseEntity.badRequest().body(ApiErrors.body(request, "INVALID_REQUEST", "basisDate는 YYYY-MM-DD 형식이어야 합니다."));
        }
        if (basis.isAfter(today)) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                    .body(ApiErrors.body(request, "BASIS_DATE_IN_FUTURE", "기준일은 오늘 이후일 수 없습니다."));
        }

        List<Evidence> evidence = risks.evidence(allowed.organizationId(), allowed.customerId());
        Score score = RiskScorer.score(evidence, basis, company.zone());
        List<Episode> episodes = RiskScorer.episodes(evidence, basis.minusDays(EPISODE_LOOKBACK_DAYS), basis, company.zone());
        LocalDate episodeStart = episodes.stream().filter(e -> e.end() == null).map(Episode::start).findFirst().orElse(null);
        List<String> conditions = score.counted().stream().map(e -> e.condition().name()).distinct().sorted().toList();
        Map<String, String> coverage = new TreeMap<>();
        CustomerRiskService.COVERAGE.forEach((condition, status) -> coverage.put(condition.name(), status));

        boolean detail = CustomerRiskService.fullDetailRoles().contains(allowed.role());
        return ResponseEntity.ok(new RiskResponse(Long.toString(allowed.customerId()), basis, score.score(), RiskModel.EPISODE_THRESHOLD,
                episodeStart, conditions, detail ? views(score.counted()) : null, detail ? views(score.severeReview()) : null, coverage,
                Instant.now()));
    }

    private static List<EvidenceView> views(List<Evidence> evidence) {
        return evidence.stream().map(e -> new EvidenceView(Long.toString(e.conversationId()), e.condition().name(), e.experiencedAt(), e.sourceRef())).toList();
    }
}
