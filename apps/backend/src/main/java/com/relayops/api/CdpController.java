package com.relayops.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.cdp.CdpService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** MVP 2~3 구현 단계 1 (CONTRACTS 10.2 단계 1 행·10.8.3). 권한은 서비스가 10.4 능력 표로 검사한다. */
@RestController
@RequestMapping("/api/console")
public class CdpController {
    private final CdpService service;
    private final com.relayops.summary.CustomerSummaryService summaries;

    public CdpController(CdpService service, com.relayops.summary.CustomerSummaryService summaries) {
        this.service = service;
        this.summaries = summaries;
    }

    @GetMapping("/members")
    List<CdpService.MemberView> members(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor) {
        return service.members(org, actor);
    }

    @PostMapping("/cdp/ingestions")
    JsonNode ingest(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                    @RequestBody JsonNode request) {
        return service.ingest(org, actor, request);
    }

    @GetMapping("/cdp/ingestions")
    Map<String, Object> ingestions(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                   @RequestParam(required = false) String sourceSystem,
                                   @RequestParam(required = false) String batchKey,
                                   @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.ingestionRuns(org, actor, sourceSystem, batchKey, page, size);
    }

    @GetMapping("/cdp/ingestions/{runId}")
    JsonNode ingestion(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                       @PathVariable long runId) {
        return service.ingestionRun(org, actor, runId);
    }

    @GetMapping("/customers")
    Map<String, Object> customers(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                  @RequestParam(required = false) String q,
                                  @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.customers(org, actor, q, page, size);
    }

    @GetMapping("/customers/{id}/profile")
    Map<String, Object> profile(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                @PathVariable long id) {
        Map<String, Object> profile = service.profile(org, actor, id);
        // 고객 누적 요약(단계 2, D59)은 마지막 실행과 보여 줄 결과만 싣는다(10.8.3)
        Map<String, Object> summary = summaries.summary(org, actor, id);
        Map<String, Object> brief = new java.util.LinkedHashMap<>();
        brief.put("lastRun", summary.get("lastRun"));
        brief.put("result", summary.get("result"));
        brief.put("inputChanged", summary.get("inputChanged"));
        profile.put("summary", brief);
        return profile;
    }

    @GetMapping("/identity/records")
    Map<String, Object> identityRecords(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                        @RequestParam(required = false) String sourceSystem,
                                        @RequestParam(required = false) String linkStatus,
                                        @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.identityRecords(org, actor, sourceSystem, linkStatus, page, size);
    }

    @GetMapping("/identity/reviews")
    Map<String, Object> identityReviews(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                        @RequestParam(required = false) String status,
                                        @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.identityReviews(org, actor, status, page, size);
    }

    record DecisionRequest(String decision, Long targetCustomerId, String reason) {}

    @PostMapping("/identity/reviews/records/{recordId}/decision")
    Map<String, Object> decide(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                               @PathVariable long recordId, @RequestBody DecisionRequest request) {
        return service.decide(org, actor, recordId, request.decision(), request.targetCustomerId(), request.reason());
    }
}
