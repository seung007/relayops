package com.relayops.crm.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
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
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 문구 A/B 실험 주소(설계서 3부 2장 "A/B 실험 보기", 2부 5장). 보기는 마케팅 담당자·대표·운영 관리자, 시작은 마케팅 담당자. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/experiments")
class AbExperimentController {
    static final Set<String> START = Set.of("MARKETER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute experimentReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/experiments(/[^/]+)?"), "AB_EXPERIMENT_READ", FlowController.RESULTS);
        }

        @Bean
        OpenedRoute experimentStartRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/experiments"), "AB_EXPERIMENT_START", START);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final AbExperiments experiments;

    AbExperimentController(StaffSessions sessions, JdbcTemplate db, AbExperiments experiments) {
        this.sessions = sessions;
        this.db = db;
        this.experiments = experiments;
    }

    record Staff(long organizationId, long userId, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) {
            return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        }
        return new Staff(membership.get().organizationId(), current.get().staff().id(), null);
    }

    @GetMapping
    ResponseEntity<?> list(HttpServletRequest request) {
        Staff staff = staff(request, FlowController.RESULTS);
        if (staff.denied() != null) return staff.denied();
        AbExperiments.MessageDefault current = experiments.messageDefault(staff.organizationId());
        return ResponseEntity.ok(Map.of("items", experiments.list(staff.organizationId()),
                "templates", AbExperiments.TEMPLATES, "currentDefault", Map.of("version", current.version(), "templateKey", current.templateKey())));
    }

    @GetMapping("/{id}")
    ResponseEntity<?> one(@PathVariable("id") String id, HttpServletRequest request) {
        Staff staff = staff(request, FlowController.RESULTS);
        if (staff.denied() != null) return staff.denied();
        Long experiment = parse(id);
        Optional<Map<String, Object>> view = experiment == null ? Optional.empty() : experiments.experiment(staff.organizationId(), experiment, Instant.now());
        return view.<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> error(request, HttpStatus.NOT_FOUND, "EXPERIMENT_NOT_FOUND", "볼 수 있는 실험이 없습니다."));
    }

    @PostMapping
    ResponseEntity<?> start(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, START);
        if (staff.denied() != null) return staff.denied();
        if (body == null || !body.hasNonNull("reason") || body.get("reason").asText().isBlank() || !body.hasNonNull("variantBTemplate")) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "variantBTemplate·reason이 필요합니다.");
        }
        Integer days = body.hasNonNull("recruitDays") && body.get("recruitDays").isIntegralNumber() ? body.get("recruitDays").asInt() : null;
        if (body.hasNonNull("recruitDays") && days == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "recruitDays는 정수입니다.");
        String reason = body.get("reason").asText().trim();
        AbExperiments.Started started = experiments.start(staff.organizationId(), body.get("variantBTemplate").asText(), days,
                reason.substring(0, Math.min(300, reason.length())), staff.userId(), Instant.now());
        if (started.failure() != null) {
            return switch (started.failure()) {
                case "EXPERIMENT_ALREADY_RUNNING" -> error(request, HttpStatus.CONFLICT, started.failure(), "이미 진행 중인 실험이 있습니다.");
                case "INVALID_RECRUIT_DAYS" -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, started.failure(), "모집 기간은 1~90일입니다.");
                default -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, started.failure(), "B 변형은 지금 기본 문구와 다른 준비된 문구여야 합니다.");
            };
        }
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'AB_EXPERIMENT', ?, 'AB_EXPERIMENT_STARTED', 'USER', ?, ?)""", staff.organizationId(), started.id(), staff.userId(),
                reason.substring(0, Math.min(300, reason.length())));
        return ResponseEntity.status(HttpStatus.CREATED).body(experiments.experiment(staff.organizationId(), started.id(), Instant.now()).orElseThrow());
    }

    private static Long parse(String value) {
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
