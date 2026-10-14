package com.relayops.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.evidence.EvidenceService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 근거 자료(구현 단계 5b 일부, CONTRACTS 10.2 단계 5b 행·10.8.4 P5). */
@RestController
@RequestMapping("/api/console/evidence-items")
public class EvidenceController {
    private final EvidenceService service;

    public EvidenceController(EvidenceService service) {
        this.service = service;
    }

    @PostMapping
    Map<String, Object> register(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestBody JsonNode body) {
        return service.register(org, actor, body);
    }

    @GetMapping
    Map<String, Object> list(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor) {
        return service.list(org, actor);
    }
}
