package com.relayops.api;

import com.relayops.value.CustomerValueService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 고객 가치(구현 단계 4, CONTRACTS 10.2 단계 4 행). 예측은 보류(ADR-053). */
@RestController
@RequestMapping("/api/console/customer-values/runs")
public class CustomerValueController {
    private final CustomerValueService service;

    public CustomerValueController(CustomerValueService service) {
        this.service = service;
    }

    record RunRequest(String asOf, String inputFrom) {}

    @PostMapping
    Map<String, Object> run(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestBody RunRequest body) {
        return service.run(org, actor, body.asOf(), body.inputFrom());
    }

    @PostMapping("/{id}/recalculations")
    Map<String, Object> recalculate(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.recalculate(org, actor, id);
    }

    @GetMapping("/latest")
    Map<String, Object> latest(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor) {
        return service.latest(org, actor);
    }

    @GetMapping("/{id}/snapshots")
    Map<String, Object> snapshots(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                                  @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.snapshots(org, actor, id, page, size);
    }
}
