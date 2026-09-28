package com.relayops.api;

import com.relayops.conversation.ConversationService;
import com.relayops.commerce.CancellationService;
import java.util.Map;
import com.relayops.conversation.ConversationStatus;
import com.relayops.conversation.ResolutionOutcome;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/console")
public class ConsoleConversationController {
    private final ConversationService service;
    private final CancellationService cancellations;

    public ConsoleConversationController(ConversationService service, CancellationService cancellations) {
        this.service = service;
        this.cancellations = cancellations;
    }

    @GetMapping("/bootstrap")
    ConversationService.ConsoleBootstrap bootstrap(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @RequestParam(defaultValue = "ALL") ConversationService.QueueKey queue) {
        return service.consoleBootstrap(organizationId, actorId, queue);
    }

    @GetMapping("/queues")
    Map<String, Long> queues(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId) {
        return service.queues(organizationId, actorId);
    }

    @GetMapping("/conversations/{conversationId}")
    Map<String, Object> detail(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long conversationId) {
        var detail = service.consoleDetail(organizationId, actorId, conversationId);
        return Map.of("conversation", detail.conversation(), "messages", detail.messages(),
                "commerce", cancellations.context(organizationId, conversationId));
    }

    @PatchMapping("/conversations/{conversationId}/status")
    ConversationService.ConversationDetail transition(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long conversationId,
            @Valid @RequestBody TransitionRequest request) {
        return service.transition(organizationId, actorId, conversationId, request.status(), request.reason(),
                request.waitReason(), request.snoozeUntil(), request.resolutionOutcome());
    }

    @PatchMapping("/conversations/{conversationId}/assignee")
    ConversationService.ConversationDetail assign(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long conversationId,
            @Valid @RequestBody AssignmentRequest request) {
        return service.assign(organizationId, actorId, conversationId, request.assigneeId(), request.reason());
    }

    @PostMapping("/conversations/{conversationId}/messages")
    ConversationService.ConversationDetail addMessage(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long conversationId,
            @Valid @RequestBody AgentMessageRequest request) {
        return service.addAgentMessage(organizationId, actorId, conversationId, request.body(), request.internal());
    }

    public record TransitionRequest(
            @NotNull ConversationStatus status,
            @NotBlank @Size(max = 300) String reason,
            @Size(max = 300) String waitReason,
            Instant snoozeUntil,
            ResolutionOutcome resolutionOutcome
    ) {
    }

    public record AgentMessageRequest(@NotBlank @Size(max = 4000) String body, boolean internal) {
    }

    @PatchMapping("/messages/{messageId}")
    ConversationService.ConversationDetail editMessage(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long messageId,
            @Valid @RequestBody EditMessageRequest request) {
        return service.editMessage(organizationId, actorId, messageId, request.body());
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/messages/{messageId}")
    ConversationService.ConversationDetail deleteMessage(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Actor-Id") long actorId,
            @PathVariable long messageId) {
        return service.deleteMessage(organizationId, actorId, messageId);
    }

    public record AssignmentRequest(Long assigneeId, @NotBlank @Size(max = 300) String reason) {
    }

    public record EditMessageRequest(@NotBlank @Size(max = 4000) String body) {
    }
}
