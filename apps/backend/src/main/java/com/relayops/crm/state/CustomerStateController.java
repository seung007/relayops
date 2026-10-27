package com.relayops.crm.state;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.security.ApiErrors;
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
import java.util.Set;

/**
 * 고객 상태·타임라인 조회(설계서 부록 B-8 "고객 상태 조회 첫 구현", 상태는 "고객 상태 조회의 발행 결과 읽기"). 회사·직원·역할은 서버 세션과 지금 소속 행으로만 정한다.
 * 확인 순서(3부 1장): ① 로그인·회사 → ② 역할 → ③ 고객 범위 → ④ 칸 투영(이 응답에는 고객 가치·금액·상담 원문이 없다).
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/customers")
class CustomerStateController {
    private final CustomerAccess access;
    private final CustomerStateService states;
    private final CustomerTimelineService timelines;
    private final PublishedCustomerStates published;

    CustomerStateController(CustomerAccess access, CustomerStateService states, CustomerTimelineService timelines, PublishedCustomerStates published) {
        this.access = access;
        this.states = states;
        this.timelines = timelines;
        this.published = published;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @JsonInclude(JsonInclude.Include.ALWAYS)
    /** inputKind: EVENT_SEQ(원천 사건 번호 경계, inputEventSeq) 또는 ORDER_ID(V45 이전 결과, inputWatermark가 주문 ID 참고값). */
    record Versions(String calcVersion, String settingsVersion, Integer storeCycleRevision, String inputWatermark, String stateRunId, String purpose,
                    int revision, String inputKind, String inputEventSeq) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Publication(String status, String requestedRunStatus, Instant publishedAt, String resultHash, String evidenceStatus) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record StateResponse(String customerId, LocalDate requestedBasisDate, LocalDate basisDate, String stage, String reasonCode, String cycleSource,
                         Instant calculatedAt, JsonNode allowedFacts, JsonNode sourceOrders, Versions versions, Integer quarantinedFutureOrderCount,
                         Publication publication) {}

    /** 발행된 활성 결과만 돌려준다(부록 B-8 "고객 상태 조회의 발행 결과 읽기"). 조회 때 다시 계산하거나 저장하지 않는다. */
    @GetMapping("/{id}/state")
    ResponseEntity<?> state(@PathVariable("id") String id, @RequestParam(name = "basisDate", required = false) String basisDate,
                            HttpServletRequest request) {
        CustomerAccess.Access access = this.access.check(id, request, CustomerStateRoutes.ROLES);
        if (access.denied() != null) return access.denied();

        LocalDate today = states.today(states.settings(access.organizationId()).zone());
        LocalDate basis;
        try {
            basis = basisDate == null ? today : LocalDate.parse(basisDate);
        } catch (DateTimeParseException e) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "basisDate는 YYYY-MM-DD 형식이어야 합니다.");
        }
        if (basis.isAfter(today)) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "BASIS_DATE_IN_FUTURE", "기준일은 오늘 이후일 수 없습니다.");

        return ResponseEntity.ok(view(access.customerId(), published.read(access.organizationId(), access.customerId(), basis)));
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record TimelineResponse(List<Map<String, Object>> items, String nextCursor, Instant asOfAt) {}

    @GetMapping("/{id}/timeline")
    ResponseEntity<?> timeline(@PathVariable("id") String id, @RequestParam(name = "cursor", required = false) String cursor,
                               @RequestParam(name = "limit", required = false) Integer limit,
                               @RequestParam(name = "eventTypes", required = false) String eventTypes, HttpServletRequest request) {
        CustomerAccess.Access access = this.access.check(id, request, CustomerStateRoutes.ROLES);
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

    private static StateResponse view(long customerId, PublishedCustomerStates.Read read) {
        PublishedCustomerStates.Published run = read.published();
        if (run == null) {
            return new StateResponse(Long.toString(customerId), read.requestedBasisDate(), null, null, null, null, null, null, JSON.createArrayNode(),
                    null, null, new Publication(read.status().name(), read.requestedRunStatus(), null, null, null));
        }
        JsonNode explanation = parse(run.explanation());
        boolean inRun = read.status() != PublishedCustomerStates.Status.NOT_IN_RUN;
        Versions versions = new Versions(text(explanation, "calcVersion"), Long.toString(run.settingsVersion()),
                explanation.hasNonNull("storeCycleRevision") ? explanation.get("storeCycleRevision").asInt() : null, Long.toString(run.inputWatermark()),
                Long.toString(run.stateRunId()), run.purpose(), run.revision(), run.inputEventSeq() == null ? "ORDER_ID" : "EVENT_SEQ",
                run.inputEventSeq() == null ? null : Long.toString(run.inputEventSeq()));
        return new StateResponse(Long.toString(customerId), read.requestedBasisDate(), run.basisDate(), inRun ? run.stage() : null,
                inRun ? run.reasonCode() : null, inRun ? run.cycleSource() : null, run.asOfAt(),
                explanation.hasNonNull("allowedFacts") ? explanation.get("allowedFacts") : null,
                explanation.hasNonNull("sourceOrders") ? explanation.get("sourceOrders") : JSON.createArrayNode(), versions,
                explanation.hasNonNull("quarantinedFutureOrderCount") ? explanation.get("quarantinedFutureOrderCount").asInt() : null,
                new Publication(read.status().name(), read.requestedRunStatus(), run.publishedAt(), run.resultHash(),
                        read.evidence() == null ? null : read.evidence().name()));
    }

    /** 근거 칸이 없는 행(V42 이전 실행·실행 뒤에 생긴 고객)은 빈 근거로 본다. 지금 원천으로 추정해 채우지 않는다. */
    private static JsonNode parse(String explanation) {
        if (explanation == null) return JSON.createObjectNode();
        try {
            return JSON.readTree(explanation);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
