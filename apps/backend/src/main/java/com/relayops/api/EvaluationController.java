package com.relayops.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.evaluation.EvaluationService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 평가 환류(CONTRACTS 10.2 단계 5b 행, 설계 v6 D51). */
@RestController
@RequestMapping("/api/console")
public class EvaluationController {
    private final EvaluationService service;

    public EvaluationController(EvaluationService service) {
        this.service = service;
    }

    record DecisionRequest(String decision, String reason) {}

    record SetRequest(String label) {}

    @GetMapping("/evaluation-candidates")
    Map<String, Object> candidates(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                   @RequestParam(required = false) String status) {
        return service.candidates(org, actor, status);
    }

    @PostMapping("/evaluation-candidates/{id}/decision")
    Map<String, Object> decide(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                               @RequestBody DecisionRequest b) {
        return service.decide(org, actor, id, b.decision(), b.reason());
    }

    @GetMapping("/evaluation-sets")
    Map<String, Object> sets(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor) {
        return service.sets(org, actor);
    }

    @PostMapping("/evaluation-sets")
    Map<String, Object> create(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestBody SetRequest b) {
        return service.createSet(org, actor, b.label());
    }

    @GetMapping("/evaluation-sets/{label}/export")
    JsonNode export(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable String label) {
        return service.export(org, actor, label);
    }
}
