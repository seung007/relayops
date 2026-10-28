package com.relayops.crm.session;

import com.relayops.crm.state.CrmProfile;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 생애 단계 이동표(설계서 4부 성과 화면, 3부 "단계 이동표" 주소, 2부 6장 "이동표는 최신 버전으로"). 새 상태 엔진이 아니라 이미 발행된 결과를 읽는다:
 * 기간 시작일과 끝날의 활성 결과(정정이 있으면 가장 높은 revision이 활성)에서 고객별 단계를 맞대어 "지난 단계 → 이번 단계" 고객 수를 센다.
 * 그날 발행이 없으면 그 이전 가장 가까운 활성 결과를 쓰고 실제로 읽은 기준일을 함께 돌려준다. 합계만 돌려주며 고객 가치·원문은 싣지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/metrics")
class StageTransitionController {
    /** 설계서 3부 1장 "성과 화면": 대표·운영 관리자·팀장·마케팅·기획(이동표는 고객 가치 지표가 아니라 모두 같은 칸). */
    static final Set<String> READ = Set.of("OWNER", "ADMIN", "MANAGER", "MARKETER", "PLANNER");
    static final int MAX_DAYS = 366;

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute stageTransitionRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/metrics/stage-transitions"), "STAGE_TRANSITIONS_READ", READ);
        }
    }

    private final SessionGate gate;
    private final JdbcTemplate db;

    StageTransitionController(SessionGate gate, JdbcTemplate db) {
        this.gate = gate;
        this.db = db;
    }

    record Snapshot(LocalDate basisDate, long stateRunId, String purpose, int revision) {}

    @GetMapping("/stage-transitions")
    ResponseEntity<?> transitions(@RequestParam(name = "from", required = false) String fromText,
                                  @RequestParam(name = "to", required = false) String toText, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        long org = staff.organizationId();
        Date latestDate = db.queryForObject("SELECT max(basis_date) FROM crm_state_active_runs WHERE organization_id = ?", Date.class, org);
        LocalDate latest = latestDate == null ? null : latestDate.toLocalDate();
        LocalDate to;
        LocalDate from;
        try {
            to = toText == null || toText.isBlank() ? latest : LocalDate.parse(toText);
            from = fromText == null || fromText.isBlank() ? (to == null ? null : to.minusDays(30)) : LocalDate.parse(fromText);
        } catch (DateTimeParseException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "from·to는 YYYY-MM-DD입니다.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timezone", db.queryForList("SELECT organization_timezone FROM organization_settings WHERE organization_id = ?", String.class, org)
                .stream().findFirst().orElse("Asia/Seoul"));
        body.put("latestPublishedDate", latest == null ? null : latest.toString());
        if (to == null) {
            body.put("status", "NOT_PUBLISHED");
            body.put("rows", List.of());
            return ResponseEntity.ok(body);
        }
        if (from.isAfter(to) || ChronoUnit.DAYS.between(from, to) > MAX_DAYS) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_RANGE", "기간은 시작 ≤ 끝, 최대 366일입니다.");
        }
        body.put("requestedFrom", from.toString());
        body.put("requestedTo", to.toString());
        Optional<Snapshot> start = snapshot(org, from);
        Optional<Snapshot> end = snapshot(org, to);
        body.put("from", start.map(this::view).orElse(null));
        body.put("to", end.map(this::view).orElse(null));
        if (end.isEmpty()) {
            body.put("status", "NOT_PUBLISHED");
            body.put("rows", List.of());
            return ResponseEntity.ok(body);
        }
        if (start.isEmpty() || start.get().stateRunId() == end.get().stateRunId()) {
            // 시작일 이전 발행이 없거나 두 날짜가 같은 결과면 이동을 말하지 않는다(첫 발행 전·하루짜리 기간)
            body.put("status", start.isEmpty() ? "NO_START_SNAPSHOT" : "SAME_SNAPSHOT");
        } else {
            body.put("status", "OK");
        }
        // 고객별로 시작·끝의 단계를 맞댄다. 한쪽에만 있으면 NONE(그 결과에 없던 고객: 새로 생김 또는 빠짐)
        List<Map<String, Object>> rows = new ArrayList<>();
        long startRun = start.map(Snapshot::stateRunId).orElse(-1L);
        db.query("""
                SELECT COALESCE(a.stage, CASE WHEN a.customer_id IS NULL THEN 'NONE' ELSE 'NO_STAGE' END) AS from_stage,
                       COALESCE(b.stage, CASE WHEN b.customer_id IS NULL THEN 'NONE' ELSE 'NO_STAGE' END) AS to_stage,
                       count(*) AS customers
                FROM (SELECT customer_id, stage FROM customer_state_values WHERE organization_id = ? AND state_run_id = ?) a
                FULL OUTER JOIN (SELECT customer_id, stage FROM customer_state_values WHERE organization_id = ? AND state_run_id = ?) b
                  ON a.customer_id = b.customer_id
                GROUP BY 1, 2 ORDER BY 1, 2""", rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fromStage", rs.getString("from_stage"));
            row.put("toStage", rs.getString("to_stage"));
            row.put("customers", rs.getLong("customers"));
            rows.add(row);
        }, org, startRun, org, end.get().stateRunId());
        body.put("rows", rows);
        body.put("customers", rows.stream().mapToLong(r -> (Long) r.get("customers")).sum());
        return ResponseEntity.ok(body);
    }

    /** 그날 또는 그 이전 가장 가까운 활성 결과(정정 revision이 이미 반영된 포인터). */
    private Optional<Snapshot> snapshot(long org, LocalDate date) {
        return db.query("""
                SELECT a.basis_date, a.state_run_id, r.purpose, r.revision FROM crm_state_active_runs a
                JOIN customer_state_runs r ON r.organization_id = a.organization_id AND r.id = a.state_run_id
                WHERE a.organization_id = ? AND a.basis_date <= ? ORDER BY a.basis_date DESC LIMIT 1""",
                (rs, n) -> new Snapshot(rs.getDate(1).toLocalDate(), rs.getLong(2), rs.getString(3), rs.getInt(4)), org, Date.valueOf(date))
                .stream().findFirst();
    }

    private Map<String, Object> view(Snapshot s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("basisDate", s.basisDate().toString());
        v.put("stateRunId", Long.toString(s.stateRunId()));
        v.put("purpose", s.purpose());
        v.put("revision", s.revision());
        return v;
    }
}
