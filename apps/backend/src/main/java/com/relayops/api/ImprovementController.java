package com.relayops.api;

import com.relayops.improvement.ImprovementService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 개선 흐름 일부(구현 단계 5a, CONTRACTS 10.2 단계 5a 행). 초안·결과·계보·작업 의견은 아직 없다. */
@RestController
@RequestMapping("/api/console")
public class ImprovementController {
    private final ImprovementService service;
    private final com.relayops.improvement.OutcomeService outcomes;
    private final com.relayops.improvement.LineageService lineage;

    public ImprovementController(ImprovementService service, com.relayops.improvement.OutcomeService outcomes, com.relayops.improvement.LineageService lineage) {
        this.service = service;
        this.outcomes = outcomes;
        this.lineage = lineage;
    }

    record OutcomeRequest(String asOf, String externalFactors, String limitations) {}

    @PostMapping("/issues/{id}/proposal-drafts")
    Map<String, Object> draft(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.draft(org, actor, id);
    }

    @GetMapping("/issues/{id}/proposal-drafts")
    Map<String, Object> draftRuns(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.draftRuns(org, actor, id);
    }

    @PostMapping("/improvement-actions/{id}/outcome")
    Map<String, Object> outcome(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                                @RequestBody OutcomeRequest b) {
        return outcomes.record(org, actor, id, b.asOf(), b.externalFactors(), b.limitations());
    }

    @GetMapping("/improvement-actions/{id}/outcome")
    Map<String, Object> latestOutcome(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        Map<String, Object> v = outcomes.latestFor(org, id);
        return v == null ? Map.of("state", "NONE") : v;
    }

    @GetMapping("/lineage")
    Map<String, Object> lineage(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                @RequestParam String from, @RequestParam long id) {
        return lineage.lineage(org, actor, from, id);
    }

    record ImpactRequest(String asOf, List<String> drivers, String expectedEffect, String verificationMetricCode) {}

    record ProposalRequest(String problem, String scope, String rootCauseHypothesis, String proposedAction, List<String> ltvDrivers,
                           String businessImpactHypothesis, String metricCode, Long impactAnalysisId, Long supersedesProposalId, List<Long> evidenceIds) {
        ImprovementService.Content content() {
            return new ImprovementService.Content(problem, scope, rootCauseHypothesis, proposedAction, ltvDrivers, businessImpactHypothesis, metricCode);
        }
    }

    record StatusRequest(String status, String reason) {}

    record DeliveryRequest(List<String> targets, String format) {}

    record StageRequest(Integer stage, String reason) {}

    @PostMapping("/issues/{id}/impacts")
    Map<String, Object> impact(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                               @RequestBody ImpactRequest b) {
        return service.impact(org, actor, id, b.asOf(), b.drivers(), b.expectedEffect(), b.verificationMetricCode());
    }

    @GetMapping("/issues/{id}/impacts")
    Map<String, Object> impacts(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.impacts(org, actor, id);
    }

    @GetMapping("/issues/{id}/proposals")
    Map<String, Object> proposals(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.proposals(org, actor, id);
    }

    @GetMapping("/proposals/{id}")
    Map<String, Object> proposal(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.proposal(org, actor, id);
    }

    @GetMapping("/proposals/{id}/report")
    Map<String, Object> report(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.report(org, actor, id);
    }

    @GetMapping("/improvement-actions")
    Map<String, Object> actions(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                @RequestParam(required = false) Boolean includeDone) {
        return service.actions(org, actor, Boolean.TRUE.equals(includeDone));
    }

    @PostMapping("/issues/{id}/proposals")
    Map<String, Object> propose(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                                @RequestBody ProposalRequest b) {
        return service.propose(org, actor, id, b.content(), b.impactAnalysisId(), b.supersedesProposalId(), b.evidenceIds());
    }

    @PostMapping("/proposals/{id}/revisions")
    Map<String, Object> revise(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                               @RequestBody ProposalRequest b) {
        return service.revise(org, actor, id, b.content(), b.impactAnalysisId(), b.evidenceIds());
    }

    @PostMapping("/proposals/{id}/approval-requests")
    Map<String, Object> requestApproval(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.requestApproval(org, actor, id);
    }

    @PostMapping("/proposals/{id}/decision")
    Map<String, Object> decide(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                               @RequestBody ImprovementService.Approval b) {
        return service.decide(org, actor, id, b);
    }

    @PostMapping("/improvement-actions/{id}/status")
    Map<String, Object> status(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                               @RequestBody StatusRequest b) {
        return service.actionStatus(org, actor, id, b.status(), b.reason());
    }

    @GetMapping("/improvement-actions/{id}")
    Map<String, Object> action(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id) {
        return service.actionView(org, id);
    }

    @PostMapping("/proposals/{id}/report-deliveries")
    Map<String, Object> deliver(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @PathVariable long id,
                                @RequestBody DeliveryRequest b) {
        return service.deliver(org, actor, id, b.targets(), b.format());
    }

    @GetMapping("/report-inbox")
    Map<String, Object> inbox(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestParam String target) {
        return service.inbox(org, actor, target);
    }

    @GetMapping("/settings/report-review-stage")
    Map<String, Object> stage(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor) {
        return service.reviewStage(org, actor);
    }

    @PostMapping("/settings/report-review-stage")
    Map<String, Object> changeStage(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestBody StageRequest b) {
        return service.changeReviewStage(org, actor, b.stage() == null ? 0 : b.stage(), b.reason());
    }
}
