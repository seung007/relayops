package com.relayops.api;

import com.relayops.improvement.CommentService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 작업 의견(CONTRACTS 10.2 `POST /api/console/comments`, 10.8.4 P4). */
@RestController
@RequestMapping("/api/console/comments")
public class CommentController {
    private final CommentService service;

    public CommentController(CommentService service) {
        this.service = service;
    }

    record CommentRequest(String targetType, Long targetId, String body, String onBehalfOfTarget) {}

    @PostMapping
    Map<String, Object> create(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor, @RequestBody CommentRequest b) {
        return service.create(org, actor, b.targetType(), b.targetId(), b.body(), b.onBehalfOfTarget());
    }

    @GetMapping
    Map<String, Object> list(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                             @RequestParam String targetType, @RequestParam long targetId) {
        return service.list(org, actor, targetType, targetId);
    }
}
