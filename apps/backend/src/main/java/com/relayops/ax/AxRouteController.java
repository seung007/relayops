package com.relayops.ax;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/conversations")
public class AxRouteController {
    private final AxRoutingService service;

    public AxRouteController(AxRoutingService service) {
        this.service = service;
    }

    @PostMapping("/{conversationId}/ax-route")
    AxRoutingService.Decision route(
            @RequestHeader("X-Organization-Id") long organizationId,
            @PathVariable long conversationId,
            @RequestBody JsonNode request) {
        return service.route(organizationId, conversationId, request);
    }
}
