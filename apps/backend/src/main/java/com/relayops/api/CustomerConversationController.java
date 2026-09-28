package com.relayops.api;

import com.relayops.conversation.ConversationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/customer/conversations")
public class CustomerConversationController {
    private final ConversationService service;

    public CustomerConversationController(ConversationService service) {
        this.service = service;
    }

    @GetMapping("/bootstrap")
    ConversationService.CustomerBootstrap bootstrap(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId) {
        return service.customerBootstrap(organizationId, customerId);
    }

    @PostMapping
    CustomerConversationView create(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId,
            @Valid @RequestBody CreateConversationRequest request) {
        return CustomerConversationView.of(service.create(organizationId, customerId, request.subject(),
                request.message(), request.relatedConversationId()));
    }

    @GetMapping("/{conversationId}")
    CustomerConversationView detail(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId,
            @PathVariable long conversationId) {
        return CustomerConversationView.of(service.customerDetail(organizationId, customerId, conversationId));
    }

    @PostMapping("/{conversationId}/messages")
    CustomerConversationView addMessage(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId,
            @PathVariable long conversationId,
            @Valid @RequestBody MessageRequest request) {
        return CustomerConversationView.of(service.addCustomerMessage(organizationId, customerId, conversationId,
                request.body()));
    }

    @PostMapping("/{conversationId}/resolution")
    CustomerConversationView resolution(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId,
            @PathVariable long conversationId,
            @Valid @RequestBody ResolutionRequest request) {
        return CustomerConversationView.of(service.confirmResolution(organizationId, customerId, conversationId,
                request.resolved(), request.reason()));
    }

    @PostMapping("/{conversationId}/satisfaction")
    ConversationService.SatisfactionResponse satisfaction(
            @RequestHeader("X-Organization-Id") long organizationId,
            @RequestHeader("X-Customer-Id") long customerId,
            @PathVariable long conversationId,
            @Valid @RequestBody SatisfactionRequest request) {
        return service.submitSatisfaction(organizationId, customerId, conversationId,
                request.score(), request.comment());
    }

    public record CreateConversationRequest(
            @NotBlank @Size(max = 160) String subject,
            @NotBlank @Size(max = 4000) String message,
            Long relatedConversationId
    ) {
    }

    public record MessageRequest(@NotBlank @Size(max = 4000) String body) {
    }

    public record ResolutionRequest(boolean resolved, @Size(max = 300) String reason) {
    }

    public record SatisfactionRequest(@Min(1) @Max(5) int score, @Size(max = 1000) String comment) {
    }
}
