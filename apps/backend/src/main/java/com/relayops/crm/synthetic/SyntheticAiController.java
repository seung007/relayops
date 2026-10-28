package com.relayops.crm.synthetic;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.ax.PolicyEvidenceVerifier;
import com.relayops.ax.PolicyIndexGenerations;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 합성 설정에서만 여는 로컬 Python 경로(부록 B-8 "정책 내용 검증 첫 구현", 5부 3장). 정책 색인 판 다시 만들기·정책 검색(최종 검사 통과 근거만)·
 * 상담 유형 그림자 실행. 순수 f0·f0+crm에는 이 주소가 없다.
 */
@RestController
@Profile(CrmSynthetic.WITH_F0_CRM)
@RequestMapping("/api/console/crm")
class SyntheticAiController {
    static final Set<String> TECHNICAL = Set.of("ADMIN");
    static final Set<String> SEARCH = Set.of("MANAGER", "AGENT");

    @Configuration
    @Profile(CrmSynthetic.WITH_F0_CRM)
    static class Routes {
        @Bean OpenedRoute policyIndexRebuildRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/policy-index/rebuild"), "POLICY_INDEX_REBUILD", TECHNICAL);
        }
        @Bean OpenedRoute policySearchRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/policy-search"), "POLICY_SEARCH", SEARCH);
        }
        @Bean OpenedRoute mlScopeReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/ml/suggest-scope"), "ML_SCOPE_READ", TECHNICAL);
        }
        @Bean OpenedRoute mlScopeSetRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/ml/suggest-scope"), "ML_SCOPE_SET", TECHNICAL);
        }
        @Bean OpenedRoute typeShadowRunRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/type-shadow-runs"), "TYPE_SHADOW_RUN", TECHNICAL);
        }
    }

    private final StaffSessions sessions;
    private final PolicyIndexGenerations generations;
    private final PolicyEvidenceVerifier verifier;
    private final LocalPythonClient python;
    private final ShadowClassifications shadow;
    private final SyntheticSuggestScope scope;

    SyntheticAiController(StaffSessions sessions, PolicyIndexGenerations generations, PolicyEvidenceVerifier verifier, LocalPythonClient python,
                          ShadowClassifications shadow, SyntheticSuggestScope scope) {
        this.scope = scope;
        this.sessions = sessions;
        this.generations = generations;
        this.verifier = verifier;
        this.python = python;
        this.shadow = shadow;
    }

    record Staff(long organizationId, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) return new Staff(0, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        return new Staff(membership.get().organizationId(), null);
    }

    @PostMapping("/policy-index/rebuild")
    ResponseEntity<?> rebuild(HttpServletRequest request) {
        Staff staff = staff(request, TECHNICAL);
        if (staff.denied() != null) return staff.denied();
        PolicyIndexGenerations.Outcome outcome = generations.rebuild(staff.organizationId(), python);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("generationId", outcome.generationId());
        body.put("result", outcome.result().name());
        body.put("failureCode", outcome.failureCode());
        body.put("activeGenerationId", outcome.activeGenerationId());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/policy-search")
    ResponseEntity<?> search(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, SEARCH);
        if (staff.denied() != null) return staff.denied();
        String query = body == null || !body.hasNonNull("query") ? "" : body.get("query").asText().trim();
        if (query.isEmpty() || query.length() > 500) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "query(1~500자)가 필요합니다.");
        Optional<String> active = generations.active(staff.organizationId());
        if (active.isEmpty()) return error(request, HttpStatus.CONFLICT, "NO_ACTIVE_GENERATION", "사용 중인 정책 색인 판이 없습니다.");
        LocalPythonClient.Search found;
        try {
            found = python.search(staff.organizationId(), active.get(), query);
        } catch (RestClientException unavailable) {
            return error(request, HttpStatus.SERVICE_UNAVAILABLE, "POLICY_SEARCH_UNAVAILABLE", "정책 검색을 지금 쓸 수 없습니다. 사람이 확인해 주세요.");
        }
        PolicyEvidenceVerifier.Result checked = verifier.verify(staff.organizationId(), found.hits());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("generationId", active.get());
        view.put("evidence", checked.verified());
        view.put("rejectedByRelevance", found.rejectedByRelevance());
        view.put("rejectedByVerification", checked.rejected());
        return ResponseEntity.ok(view);
    }

    @GetMapping("/ml/suggest-scope")
    ResponseEntity<?> suggestScope(HttpServletRequest request) {
        Staff staff = staff(request, TECHNICAL);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(scope.view(staff.organizationId()));
    }

    /** 합성 회사 하나의 제안 범위 바꾸기. 평가 요약은 브라우저가 아니라 서버가 Python 묶음에서 직접 받아 함께 남긴다. */
    @PostMapping("/ml/suggest-scope")
    ResponseEntity<?> changeSuggestScope(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        Staff staff = staff(request, TECHNICAL);
        if (staff.denied() != null) return staff.denied();
        String model = body == null || !body.hasNonNull("modelVersion") ? null : body.get("modelVersion").asText().trim();
        String stage = body == null || !body.hasNonNull("stage") ? null : body.get("stage").asText().trim();
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        if (model == null || !Set.of("SHADOW", "SUGGEST").contains(stage) || reason.isEmpty() || reason.length() > 300) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "modelVersion, stage(SHADOW·SUGGEST), reason(1~300자)이 필요합니다.");
        }
        JsonNode evaluation = null;
        if ("SUGGEST".equals(stage)) {
            try {
                evaluation = python.evaluation();
            } catch (RestClientException unavailable) {
                return error(request, HttpStatus.SERVICE_UNAVAILABLE, "EVALUATION_UNAVAILABLE", "모델 평가 요약을 읽지 못해 제안을 켜지 않았습니다.");
            }
        }
        String failure = scope.change(staff.organizationId(), current.orElseThrow().staff().id(), model, stage, reason, evaluation);
        if (failure != null) return error(request, HttpStatus.CONFLICT, failure, "이 모델 판은 지금 제안 범위로 바꿀 수 없습니다.");
        return ResponseEntity.ok(scope.view(staff.organizationId()));
    }

    @PostMapping("/type-shadow-runs")
    ResponseEntity<?> shadowRun(HttpServletRequest request) {
        Staff staff = staff(request, TECHNICAL);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("results", shadow.runOnce(staff.organizationId())));
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
