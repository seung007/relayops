package com.relayops.crm.state;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.relayops.crm.lifecycle.LifecycleModel;
import com.relayops.crm.lifecycle.LifecycleModel.Facts;
import com.relayops.crm.lifecycle.LifecycleModel.Result;
import com.relayops.security.ApiErrors;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
import jakarta.servlet.http.HttpServletRequest;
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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 고객 상태·타임라인 조회(설계서 부록 B-8 "고객 상태 조회 첫 구현"). 회사·직원·역할은 서버 세션과 지금 소속 행으로만 정한다.
 * 확인 순서(3부 1장): ① 로그인·회사 → ② 역할 → ③ 고객 범위 → ④ 칸 투영(이 응답에는 고객 가치·금액·상담 원문이 없다).
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/customers")
class CustomerStateController {
    private final StaffSessions sessions;
    private final CustomerStateService states;
    private final CustomerTimelineService timelines;

    CustomerStateController(StaffSessions sessions, CustomerStateService states, CustomerTimelineService timelines) {
        this.sessions = sessions;
        this.states = states;
        this.timelines = timelines;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record AllowedFacts(int orderCount, LocalDate lastPurchaseDate, Long daysSinceLastPurchase, Integer personalCycleDays,
                        boolean personalCycleFromStore, int storeCycleDays, int churnBoundaryDays, int newDays,
                        boolean personalCycleOverChurnBoundary, LocalDate returnStartDate, LocalDate returnUntil, Integer returnCycleDays) {}

    record SourceOrderView(String orderId, LocalDate purchaseDate, boolean estimated) {}

    record Versions(String calcVersion, String settingsVersion, Integer storeCycleRevision, String inputWatermark) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record StateResponse(String customerId, LocalDate basisDate, String stage, String reasonCode, String cycleSource, Instant calculatedAt,
                         AllowedFacts allowedFacts, List<SourceOrderView> sourceOrders, Versions versions, int quarantinedFutureOrderCount) {}

    /** 확인 순서 ①~③을 통과한 요청의 회사·고객·역할. 통과하지 못하면 denied에 오류 응답. */
    record Access(long organizationId, long customerId, String role, ResponseEntity<?> denied) {}

    Access access(String id, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return denied(error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return denied(error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        String role = membership.get().role();
        if (!CustomerStateRoutes.ROLES.contains(role)) {
            return denied(error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 고객 상세를 볼 수 없습니다."));
        }
        long organizationId = membership.get().organizationId();
        Long customerId = parseId(id);
        if (customerId == null || !states.customerExists(organizationId, customerId)
                || ("AGENT".equals(role) && !states.agentHasBasis(organizationId, customerId, current.get().staff().id()))) {
            return denied(error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다."));
        }
        return new Access(organizationId, customerId, role, null);
    }

    private static Access denied(ResponseEntity<?> response) {
        return new Access(0, 0, null, response);
    }

    @GetMapping("/{id}/state")
    ResponseEntity<?> state(@PathVariable("id") String id, @RequestParam(name = "basisDate", required = false) String basisDate,
                            HttpServletRequest request) {
        Access access = access(id, request);
        if (access.denied() != null) return access.denied();
        long organizationId = access.organizationId();
        long customerId = access.customerId();

        CustomerStateService.CompanySettings company = states.settings(organizationId);
        LocalDate today = states.today(company.zone());
        LocalDate basis;
        try {
            basis = basisDate == null ? today : LocalDate.parse(basisDate);
        } catch (DateTimeParseException e) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "basisDate는 YYYY-MM-DD 형식이어야 합니다.");
        }
        if (basis.isAfter(today)) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "BASIS_DATE_IN_FUTURE", "기준일은 오늘 이후일 수 없습니다.");

        CustomerStateService.State state = states.state(organizationId, customerId, basis);
        return ResponseEntity.ok(view(state, company));
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record TimelineResponse(List<Map<String, Object>> items, String nextCursor, Instant asOfAt) {}

    @GetMapping("/{id}/timeline")
    ResponseEntity<?> timeline(@PathVariable("id") String id, @RequestParam(name = "cursor", required = false) String cursor,
                               @RequestParam(name = "limit", required = false) Integer limit,
                               @RequestParam(name = "eventTypes", required = false) String eventTypes, HttpServletRequest request) {
        Access access = access(id, request);
        if (access.denied() != null) return access.denied();
        int size = limit == null ? 50 : limit;
        if (size < 1 || size > 100) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit은 1~100입니다.");
        Set<String> kinds = new LinkedHashSet<>(CustomerTimelineService.KINDS);
        if (eventTypes != null && !eventTypes.isBlank()) {
            kinds = new LinkedHashSet<>(Arrays.stream(eventTypes.split(",")).map(String::trim).toList());
            if (!CustomerTimelineService.KINDS.containsAll(kinds)) {
                return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "알 수 없는 사건 종류가 있습니다.");
            }
        }
        CustomerTimelineService.Cursor after = null;
        if (cursor != null) {
            try {
                after = CustomerTimelineService.Cursor.decode(cursor);
            } catch (RuntimeException e) {
                return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "cursor를 읽을 수 없습니다.");
            }
        }
        CustomerTimelineService.Page page = timelines.page(access.organizationId(), access.customerId(), access.role(), kinds, after, size);
        return ResponseEntity.ok(new TimelineResponse(page.items(), page.nextCursor(), page.asOfAt()));
    }

    private static StateResponse view(CustomerStateService.State state, CustomerStateService.CompanySettings company) {
        Result result = state.result();
        Facts facts = result.facts();
        LifecycleModel.ReturnEvent returning = result.activeReturn();
        AllowedFacts allowed = new AllowedFacts(facts.orderCount(), facts.lastPurchaseDate(), facts.daysSinceLastPurchase(),
                facts.personalCycleDays(), facts.personalCycleFromStore(), facts.storeCycleDays(), facts.churnBoundaryDays(), facts.newDays(),
                result.personalCycleOverChurnBoundary(),
                returning == null ? null : returning.returnStartDate(), returning == null ? null : returning.returnUntil(),
                returning == null ? null : returning.returnCycleDays());
        Versions versions = new Versions(LifecycleModel.CALC_VERSION, Long.toString(company.settings().version()),
                result.storeCycle().revision(), Long.toString(state.inputWatermark()));
        List<SourceOrderView> sources = state.sourceOrders().stream()
                .map(o -> new SourceOrderView(Long.toString(o.orderId()), o.purchaseDate(), o.estimated())).toList();
        String stage = state.contactOnly() ? null : result.stage().name();
        String reason = state.contactOnly() ? "CONTACT_NOT_IDENTIFIED" : result.reasonCode();
        return new StateResponse(Long.toString(state.customerId()), result.basisDate(), stage, reason, result.storeCycle().source().name(),
                state.calculatedAt(), allowed, sources, versions, state.quarantinedFutureOrders());
    }

    private static Long parseId(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
