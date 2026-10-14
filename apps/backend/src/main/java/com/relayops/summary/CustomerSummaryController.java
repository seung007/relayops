package com.relayops.summary;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** CONTRACTS 10.2 단계 2 고객 누적 요약 조회·만들기(D59). */
@RestController
@RequestMapping("/api/console/customers/{id}")
public class CustomerSummaryController {
    private final CustomerSummaryService service;

    public CustomerSummaryController(CustomerSummaryService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    Map<String, Object> summary(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                @PathVariable long id) {
        return service.summary(org, actor, id);
    }

    record RunRequest(String asOf) {}

    @PostMapping("/summary-runs")
    Map<String, Object> run(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                            @PathVariable long id, @RequestBody RunRequest request) {
        return service.run(org, actor, id, request.asOf());
    }
}
