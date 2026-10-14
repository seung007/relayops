package com.relayops.api;

import com.relayops.issue.IssueService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 반복 문제(구현 단계 3, CONTRACTS 10.2 단계 3 행). */
@RestController
@RequestMapping("/api/console/issues")
public class IssueController {
    private final IssueService service;

    public IssueController(IssueService service) {
        this.service = service;
    }

    record DetectionRequest(String asOf, Boolean preview) {}

    record DecisionRequest(String decision, String reason, String decidedAsOf) {}

    @PostMapping("/detections")
    Map<String, Object> detect(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                               @RequestBody DetectionRequest body) {
        return service.detect(org, actor, body.asOf(), Boolean.TRUE.equals(body.preview()));
    }

    @PostMapping("/detections/{runId}/recalculations")
    Map<String, Object> recalculate(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long runId) {
        return service.recalculate(org, actor, runId);
    }

    @GetMapping
    Map<String, Object> list(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                             @RequestParam(required = false) String status,
                             @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.list(org, actor, status, page, size);
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.get(org, actor, id);
    }

    @GetMapping("/{id}/evidence")
    Map<String, Object> evidence(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.evidence(org, actor, id);
    }

    @PostMapping("/{id}/decision")
    Map<String, Object> decide(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                               @PathVariable long id, @RequestBody DecisionRequest body) {
        return service.decide(org, actor, id, body.decision(), body.reason(), body.decidedAsOf());
    }
}
