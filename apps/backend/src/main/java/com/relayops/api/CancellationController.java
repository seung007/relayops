package com.relayops.api;

import com.relayops.commerce.CancellationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/console")
public class CancellationController {
    private final CancellationService service;
    public CancellationController(CancellationService service) { this.service=service; }

    @PostMapping("/conversations/{id}/cancellation-requests")
    CancellationService.View request(@RequestHeader("X-Organization-Id") long org,
            @RequestHeader("X-Actor-Id") long user,@PathVariable long id,@Valid @RequestBody Request body) {
        return service.request(org,user,id,body.orderId(),body.policyVersionId(),body.idempotencyKey(),body.reason());
    }

    @PostMapping("/approvals/{id}/decision")
    CancellationService.View decide(@RequestHeader("X-Organization-Id") long org,
            @RequestHeader("X-Actor-Id") long user,@PathVariable long id,@Valid @RequestBody Decision body) {
        var decided=service.decide(org,user,id,body.decision(),body.reasonCode(),body.reason());
        // The decision commits first. The durable task can be resumed if execution is interrupted.
        return "APPROVED".equals(decided.approvalStatus()) ? service.run(org,decided.taskId(),user) : decided;
    }

    @PostMapping("/task-runs/{id}/reconcile")
    CancellationService.View reconcile(@RequestHeader("X-Organization-Id") long org,
            @RequestHeader("X-Actor-Id") long user,@PathVariable long id) {
        return service.run(org,id,user);
    }

    public record Request(@Positive long orderId,@Positive long policyVersionId,
                          @NotBlank @Size(max=120) String idempotencyKey,@NotBlank @Size(max=300) String reason) {}
    /** @param reasonCode 거절 사유 코드(ADR-049). 거절에만 필수이며 승인에는 쓰지 않는다 */
    public record Decision(@NotBlank String decision,@Size(max=30) String reasonCode,@NotBlank @Size(max=300) String reason) {}
}
