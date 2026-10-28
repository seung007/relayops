package com.relayops.crm.session;

import com.relayops.api.VocController;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.improvement.ImprovementService;
import com.relayops.metrics.KpiService;
import com.relayops.security.OpenedRoute;
import com.relayops.voc.VocService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 업무 화면이 목록·현재 상태를 읽는 세션 주소(부록 B-8 "세션 업무 주소 첫 연결"). 읽기는 저장·계산·발행하지 않는다.
 * 회복 진입 목록, 흐름 현재 상태, 상품과 현재 주기, 반복 문제의 개선 제안·개선 과제 목록, 고객 의견 목록·분류 고치기, 업무 지표.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console")
class SessionWorkController {
    static final Set<String> RECOVERY_LIST = Set.of("OWNER", "MANAGER");
    static final Set<String> RECOVERY_DETAIL = Set.of("OWNER", "MANAGER", "AGENT");
    static final Set<String> FLOW_STATE = Set.of("OWNER", "ADMIN", "MARKETER");
    static final Set<String> PRODUCTS = Set.of("OWNER", "ADMIN", "MARKETER");
    static final Set<String> IMPROVEMENT_READ = Set.of("OWNER", "MANAGER", "PLANNER");
    static final Set<String> VOC_READ = Set.of("MANAGER", "PLANNER");
    static final Set<String> VOC_CORRECT = Set.of("MANAGER");
    /** 종료 상담을 고객 의견 원천으로 모으고 분석을 돌리는 일(설계서 3부 1장 "2단계" 17번: 운영 관리자·팀장). 운영 관리자는 개선 업무처럼 별도 매핑 검토라 새 주소에서 닫는다. */
    static final Set<String> VOC_RUN = Set.of("MANAGER");
    /** 운영 안전 지표(상담 처리·AI 보류·실행 실패). 고객 가치 지표는 들어 있지 않다. 기획 담당자는 합계 화면 단계 전이라 닫는다. */
    static final Set<String> KPI_READ = Set.of("OWNER", "ADMIN", "MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean OpenedRoute sessionRecoveryEntriesRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/recovery-entries"), "RECOVERY_ENTRY_READ", RECOVERY_LIST);
        }
        @Bean OpenedRoute sessionRecoveryEntryRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/recovery-entries/[^/]+"), "RECOVERY_ENTRY_DETAIL_READ", RECOVERY_DETAIL);
        }
        @Bean OpenedRoute sessionFlowStateRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/flows/CONSUMABLE_REORDER_V1"), "FLOW_STATE_READ", FLOW_STATE);
        }
        @Bean OpenedRoute sessionProductsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/products"), "PRODUCT_READ", PRODUCTS);
        }
        @Bean OpenedRoute sessionIssueProposalsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/issues/[^/]+/proposals"), "IMPROVEMENT_READ", IMPROVEMENT_READ);
        }
        @Bean OpenedRoute sessionImprovementActionsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/improvement-actions"), "IMPROVEMENT_READ", IMPROVEMENT_READ);
        }
        @Bean OpenedRoute sessionVocObservationsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/voc/observations"), "VOC_READ", VOC_READ);
        }
        @Bean OpenedRoute sessionVocCorrectionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/voc/observations/[^/]+/corrections"), "VOC_CORRECT", VOC_CORRECT);
        }
        @Bean OpenedRoute sessionVocCollectRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/voc/collections"), "VOC_COLLECT", VOC_RUN);
        }
        @Bean OpenedRoute sessionVocExtractRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/voc/extractions"), "VOC_EXTRACT", VOC_RUN);
        }
        @Bean OpenedRoute sessionKpiRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/kpis"), "KPI_READ", KPI_READ);
        }
    }

    private final SessionGate gate;
    private final JdbcTemplate db;
    private final CustomerStateService states;
    private final ImprovementService improvements;
    private final VocService voc;
    private final KpiService kpis;

    SessionWorkController(SessionGate gate, JdbcTemplate db, CustomerStateService states, ImprovementService improvements, VocService voc, KpiService kpis) {
        this.gate = gate;
        this.db = db;
        this.states = states;
        this.improvements = improvements;
        this.voc = voc;
        this.kpis = kpis;
    }

    /** 회복 진입 목록. open=true(기본)면 관측 창이 열려 있거나 끝나지 않은 사람 작업이 있는 진입. 실험군은 팀장·대표에게만 보이는 운영 정보다. */
    @GetMapping("/crm/recovery-entries")
    ResponseEntity<?> recoveryEntries(@RequestParam(name = "open", defaultValue = "true") boolean open, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, RECOVERY_LIST);
        if (staff.denied() != null) return staff.denied();
        List<Map<String, Object>> items = db.query("""
                SELECT e.*, (SELECT count(*) FROM crm_tasks t WHERE t.organization_id = e.organization_id AND t.entry_id = e.id
                                 AND t.status IN ('OPEN', 'IN_PROGRESS')) AS open_tasks
                FROM crm_recovery_entries e WHERE e.organization_id = ?""" + (open ? " " + """
                 AND (e.entered_at + interval '37 days' > now() OR EXISTS (SELECT 1 FROM crm_tasks t WHERE t.organization_id = e.organization_id
                      AND t.entry_id = e.id AND t.status IN ('OPEN', 'IN_PROGRESS')))""" : "") + " ORDER BY e.entered_at DESC, e.id DESC LIMIT 200",
                (rs, n) -> entryView(rs), staff.organizationId());
        return ResponseEntity.ok(Map.of("items", items, "asOfAt", Instant.now().toString()));
    }

    /** 진입 하나: 근거 판 이력·작업·고객 확인 사건·보상 요청. 담당자는 그 고객 근거가 있을 때만(보상 금액은 업무 금액이라 근거 고객이면 봄). */
    @GetMapping("/crm/recovery-entries/{id}")
    ResponseEntity<?> recoveryEntry(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, RECOVERY_DETAIL);
        if (staff.denied() != null) return staff.denied();
        Long entryId = SessionGate.id(id);
        List<Map<String, Object>> found = entryId == null ? List.of() : db.query("""
                SELECT e.*, 0 AS open_tasks FROM crm_recovery_entries e WHERE e.organization_id = ? AND e.id = ?""",
                (rs, n) -> entryView(rs), staff.organizationId(), entryId);
        if (found.isEmpty() || (staff.is("AGENT")
                && !states.agentHasBasis(staff.organizationId(), Long.parseLong((String) found.get(0).get("customerId")), staff.userId()))) {
            return SessionGate.error(request, HttpStatus.NOT_FOUND, "RECOVERY_NOT_FOUND", "볼 수 있는 회복 진입이 없습니다.");
        }
        Map<String, Object> view = new LinkedHashMap<>(found.get(0));
        if (staff.is("AGENT")) view.remove("experimentGroup"); // 담당자는 배정군을 몰라도 작업할 수 있다
        view.put("basisRevisions", db.query("""
                SELECT revision, conversation_ids, added_conversation_ids, reason, created_at FROM crm_recovery_basis_revisions
                WHERE organization_id = ? AND entry_id = ? ORDER BY revision""", (rs, n) -> Map.of("revision", rs.getInt("revision"),
                "conversationIds", ids(rs.getArray("conversation_ids")), "addedConversationIds", ids(rs.getArray("added_conversation_ids")),
                "reason", rs.getString("reason"), "createdAt", rs.getTimestamp("created_at").toInstant().toString()), staff.organizationId(), entryId));
        view.put("tasks", db.query("""
                SELECT id, kind, reason_code, status, due_at, assignee_user_id FROM crm_tasks WHERE organization_id = ? AND entry_id = ? ORDER BY id""",
                (rs, n) -> {
                    Map<String, Object> task = new LinkedHashMap<>();
                    task.put("id", Long.toString(rs.getLong("id")));
                    task.put("kind", rs.getString("kind"));
                    task.put("reasonCode", rs.getString("reason_code"));
                    task.put("status", rs.getString("status"));
                    task.put("dueAt", rs.getTimestamp("due_at").toInstant().toString());
                    long assignee = rs.getLong("assignee_user_id");
                    task.put("assigneeUserId", rs.wasNull() ? null : Long.toString(assignee));
                    return task;
                }, staff.organizationId(), entryId));
        view.put("confirmations", db.query("""
                SELECT basis_revision, answer, occurred_at FROM recovery_confirmation_events WHERE organization_id = ? AND entry_id = ? ORDER BY id""",
                (rs, n) -> Map.of("basisRevision", rs.getInt("basis_revision"), "answer", rs.getString("answer"),
                        "occurredAt", rs.getTimestamp("occurred_at").toInstant().toString()), staff.organizationId(), entryId));
        view.put("compensations", db.query("""
                SELECT q.id, q.kind, q.amount_krw, q.status, q.created_at FROM crm_compensation_requests q JOIN crm_tasks t
                    ON t.id = q.task_id AND t.organization_id = q.organization_id
                WHERE q.organization_id = ? AND t.entry_id = ? ORDER BY q.id""", (rs, n) -> Map.of("id", Long.toString(rs.getLong("id")),
                "kind", rs.getString("kind"), "amountKrw", rs.getLong("amount_krw"), "status", rs.getString("status"),
                "createdAt", rs.getTimestamp("created_at").toInstant().toString()), staff.organizationId(), entryId));
        return ResponseEntity.ok(view);
    }

    private static Map<String, Object> entryView(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", Long.toString(rs.getLong("id")));
        view.put("customerId", Long.toString(rs.getLong("customer_id")));
        view.put("episodeStart", rs.getObject("episode_start", java.time.LocalDate.class).toString());
        view.put("enteredAt", rs.getTimestamp("entered_at").toInstant().toString());
        view.put("observationEndsAt", rs.getTimestamp("entered_at").toInstant().plus(java.time.Duration.ofDays(37)).toString());
        view.put("experimentGroup", rs.getString("experiment_group"));
        view.put("basisRevision", rs.getInt("basis_revision"));
        view.put("basisConversationIds", ids(rs.getArray("basis_conversation_ids")));
        view.put("autoStepStatus", rs.getString("auto_step_status"));
        view.put("messageStatus", rs.getString("message_status"));
        view.put("controlGateStatus", rs.getString("control_gate_status"));
        Timestamp confirmed = rs.getTimestamp("first_confirmed_at");
        view.put("firstConfirmedAt", confirmed == null ? null : confirmed.toInstant().toString());
        view.put("openTaskCount", rs.getInt("open_tasks"));
        return view;
    }

    private static List<String> ids(Array array) throws java.sql.SQLException {
        return Arrays.stream((Long[]) array.getArray()).map(String::valueOf).toList();
    }

    /** 흐름 현재 상태 읽기. 켜기·끄기 응답과 따로이며 행이 없으면 꺼짐으로 본다(만들지 않음). */
    @GetMapping("/flows/CONSUMABLE_REORDER_V1")
    ResponseEntity<?> flowState(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, FLOW_STATE);
        if (staff.denied() != null) return staff.denied();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("flowKey", "CONSUMABLE_REORDER_V1");
        view.put("dataKind", "FAKE");
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT enabled, activated_at, control_percent, emergency_paused, row_version FROM crm_flows WHERE organization_id = ? AND flow_key = ?""",
                staff.organizationId(), "CONSUMABLE_REORDER_V1");
        Map<String, Object> row = rows.isEmpty() ? null : rows.get(0);
        view.put("enabled", row != null && Boolean.TRUE.equals(row.get("enabled")));
        view.put("activatedAt", row == null || row.get("activated_at") == null ? null : ((Timestamp) row.get("activated_at")).toInstant().toString());
        view.put("controlPercent", row == null ? 10 : row.get("control_percent"));
        view.put("emergencyPaused", row != null && Boolean.TRUE.equals(row.get("emergency_paused")));
        view.put("rowVersion", row == null ? 0 : row.get("row_version"));
        return ResponseEntity.ok(view);
    }

    /** 상품과 현재 주기 판(주기 정하기 화면의 상품 고르기). 판이 없으면 cycle = null. */
    @GetMapping("/crm/products")
    ResponseEntity<?> products(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, PRODUCTS);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("items", db.query("""
                SELECT p.id, p.sku, p.name, p.category, c.version, c.cycle_days, c.enabled FROM products p
                LEFT JOIN LATERAL (SELECT version, cycle_days, enabled FROM crm_product_cycles x WHERE x.organization_id = p.organization_id
                                   AND x.product_id = p.id ORDER BY version DESC LIMIT 1) c ON TRUE
                WHERE p.organization_id = ? ORDER BY p.name, p.id LIMIT 500""", (rs, n) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", Long.toString(rs.getLong("id")));
            item.put("sku", rs.getString("sku"));
            item.put("name", rs.getString("name"));
            item.put("category", rs.getString("category"));
            int version = rs.getInt("version");
            item.put("cycle", rs.wasNull() ? null : Map.of("version", version, "cycleDays", rs.getInt("cycle_days"), "enabled", rs.getBoolean("enabled")));
            return item;
        }, staff.organizationId())));
    }

    @GetMapping("/crm/issues/{id}/proposals")
    ResponseEntity<?> proposals(@PathVariable("id") long id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, IMPROVEMENT_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(improvements.proposals(staff.organizationId(), staff.userId(), id));
    }

    @GetMapping("/crm/improvement-actions")
    ResponseEntity<?> actions(@RequestParam(name = "includeDone", defaultValue = "false") boolean includeDone, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, IMPROVEMENT_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(improvements.actions(staff.organizationId(), staff.userId(), includeDone));
    }

    @GetMapping("/crm/voc/observations")
    ResponseEntity<?> observations(@RequestParam(name = "subjectType", required = false) String subjectType,
                                   @RequestParam(name = "attribute", required = false) String attribute,
                                   @RequestParam(name = "polarity", required = false) String polarity,
                                   @RequestParam(name = "severity", required = false) String severity,
                                   @RequestParam(name = "sourceType", required = false) String sourceType,
                                   @RequestParam(name = "from", required = false) String from, @RequestParam(name = "to", required = false) String to,
                                   @RequestParam(name = "includeDismissed", defaultValue = "false") boolean includeDismissed,
                                   @RequestParam(name = "page", required = false) Integer page, @RequestParam(name = "size", required = false) Integer size,
                                   HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, VOC_READ);
        if (staff.denied() != null) return staff.denied();
        Instant fromAt;
        Instant toAt;
        try {
            fromAt = from == null || from.isBlank() ? null : Instant.parse(from);
            toAt = to == null || to.isBlank() ? null : Instant.parse(to);
        } catch (DateTimeParseException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "from·to는 ISO 시각입니다.");
        }
        var filter = new VocService.ObservationFilter(blank(subjectType), blank(attribute), blank(polarity), null, includeDismissed, fromAt, toAt,
                blank(sourceType), null, blank(severity), null);
        return ResponseEntity.ok(voc.observations(staff.organizationId(), staff.userId(), filter, page, size));
    }

    @PostMapping("/crm/voc/observations/{id}/corrections")
    ResponseEntity<?> correct(@PathVariable("id") long id, @RequestBody VocController.Correction body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, VOC_CORRECT);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(voc.correct(staff.organizationId(), staff.userId(), id, body.type(), body.subjectType(), body.attribute(),
                body.polarity(), body.severity(), body.journeyStage(), body.reason()));
    }

    record VocRunRequest(Integer limit) {}

    /** 아직 모으지 않은 종료 상담의 고객 글을 의견 원천으로 남긴다(기존 VocService.collect 그대로, 한 번에 최대 500건). */
    @PostMapping("/crm/voc/collections")
    ResponseEntity<?> collect(@RequestBody(required = false) VocRunRequest body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, VOC_RUN);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(voc.collect(staff.organizationId(), staff.userId(), body == null ? null : body.limit()));
    }

    /** 분석 기록이 없는 원천을 오래된 순으로 분석한다(기존 VocService.extractBatch 그대로, 한 번에 최대 10건). 분석기가 없는 설정에서는 실패로 남는다. */
    @PostMapping("/crm/voc/extractions")
    ResponseEntity<?> extract(@RequestBody(required = false) VocRunRequest body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, VOC_RUN);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(voc.extractBatch(staff.organizationId(), staff.userId(), body == null ? null : body.limit()));
    }

    @GetMapping("/crm/kpis")
    ResponseEntity<?> kpis(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, KPI_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(kpis.report(staff.organizationId()));
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
