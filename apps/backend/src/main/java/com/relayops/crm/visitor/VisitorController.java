package com.relayops.crm.visitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 방문자 문의·주문 확인 주소(설계서 3부 5장). 신원은 서버가 발급한 방문자 토큰(`X-Visitor-Token` 머리글)뿐이라 쿠키·CSRF를 쓰지 않는다.
 * 고객 번호·주문 번호를 신원으로 받지 않는다. 다른 방문자의 상담은 404.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/customer/visitor-conversations")
class VisitorController {
    static final String TOKEN_HEADER = "X-Visitor-Token";

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute visitorStart() {
            return OpenedRoute.customer("POST", Pattern.compile("/api/customer/visitor-conversations"));
        }

        @Bean
        OpenedRoute visitorView() {
            return OpenedRoute.customer("GET", Pattern.compile("/api/customer/visitor-conversations/[^/]+"));
        }

        @Bean
        OpenedRoute visitorWrite() {
            return OpenedRoute.customer("POST", Pattern.compile("/api/customer/visitor-conversations/[^/]+/(messages|order-check/challenges|order-check/verify)"));
        }
    }

    private final VisitorService visitors;

    VisitorController(VisitorService visitors) {
        this.visitors = visitors;
    }

    @PostMapping
    ResponseEntity<?> start(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        String subject = text(body, "subject", 160);
        String message = text(body, "message", 4000);
        if (subject == null || message == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "subject(160자)·message(4000자)가 필요합니다.");
        Long organization = body.hasNonNull("organizationId") ? parse(body.get("organizationId").asText()) : null;
        VisitorService.Started started = visitors.start(organization, request.getHeader(TOKEN_HEADER), subject, message, Instant.now());
        if (started.failure() != null) return error(request, HttpStatus.NOT_FOUND, started.failure(), "문의를 받을 수 있는 회사가 아닙니다.");
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("conversationId", Long.toString(started.conversationId()));
        view.put("visitorToken", started.token());
        view.put("sessionExpiresAt", started.expiresAt() == null ? null : started.expiresAt().toString());
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    @GetMapping("/{id}")
    ResponseEntity<?> view(@PathVariable("id") String id, HttpServletRequest request) {
        Optional<VisitorService.Session> session = visitors.session(request.getHeader(TOKEN_HEADER), Instant.now());
        if (session.isEmpty()) return noSession(request);
        Long conversation = parse(id);
        Optional<Map<String, Object>> view = conversation == null ? Optional.empty() : visitors.conversation(session.get(), conversation, Instant.now());
        return view.<ResponseEntity<?>>map(ResponseEntity::ok).orElseGet(() -> notFound(request));
    }

    @PostMapping("/{id}/messages")
    ResponseEntity<?> reply(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<VisitorService.Session> session = visitors.session(request.getHeader(TOKEN_HEADER), Instant.now());
        if (session.isEmpty()) return noSession(request);
        String message = text(body, "body", 4000);
        if (message == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "body(4000자)가 필요합니다.");
        Long conversation = parse(id);
        if (conversation == null || !visitors.reply(session.get(), conversation, message)) return notFound(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("conversationId", Long.toString(conversation)));
    }

    @PostMapping("/{id}/order-check/challenges")
    ResponseEntity<?> challenge(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<VisitorService.Session> session = visitors.session(request.getHeader(TOKEN_HEADER), Instant.now());
        if (session.isEmpty()) return noSession(request);
        String number = text(body, "orderNumber", 64);
        String last4 = text(body, "phoneLast4", 4);
        if (number == null || last4 == null || !last4.matches("\\d{4}")) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "orderNumber와 연락처 끝 4자리 숫자가 필요합니다.");
        }
        Long conversation = parse(id);
        if (conversation == null) return notFound(request);
        VisitorService.Challenge challenge = visitors.challenge(session.get(), conversation, number, last4, Instant.now());
        if ("NOT_FOUND".equals(challenge.failure())) return notFound(request);
        if (challenge.failure() != null) {
            Map<String, Object> error = new LinkedHashMap<>(ApiErrors.body(request, challenge.failure(), switch (challenge.failure()) {
                case "LOCKED" -> "확인 실패가 많아 잠시 뒤에 다시 해 주세요.";
                case "RESEND_TOO_SOON" -> "코드를 다시 받으려면 잠시 기다려 주세요.";
                default -> "주문 확인 요청이 너무 많아요. 나중에 다시 해 주세요.";
            }));
            if (challenge.retryAt() != null) error.put("retryAt", challenge.retryAt().toString());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(error);
        }
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("channel", "FAKE_SMS");
        delivery.put("note", "주문에 등록된 연락처로 확인 코드를 보냈다고 가정해요(쇼핑몰 연동 전 FAKE). 주문이 맞지 않으면 코드는 통과하지 않아요.");
        if (challenge.fakeCode() != null) delivery.put("fakeInboxCode", challenge.fakeCode());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("challengeId", Long.toString(challenge.id()));
        view.put("expiresAt", challenge.expiresAt().toString());
        view.put("delivery", delivery);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(view);
    }

    @PostMapping("/{id}/order-check/verify")
    ResponseEntity<?> verify(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<VisitorService.Session> session = visitors.session(request.getHeader(TOKEN_HEADER), Instant.now());
        if (session.isEmpty()) return noSession(request);
        Long conversation = parse(id);
        Long challenge = body == null || !body.hasNonNull("challengeId") ? null : parse(body.get("challengeId").asText());
        String code = text(body, "code", 8);
        if (conversation == null) return notFound(request);
        if (challenge == null || code == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "challengeId와 code가 필요합니다.");
        VisitorService.Verified verified = visitors.verify(session.get(), conversation, challenge, code, Instant.now());
        if (verified.failure() != null) {
            return switch (verified.failure()) {
                case "NOT_FOUND" -> notFound(request);
                case "CHALLENGE_EXPIRED" -> error(request, HttpStatus.GONE, "CHALLENGE_EXPIRED", "코드 유효 시간이 지났어요. 코드를 다시 받아 주세요.");
                case "CHALLENGE_CLOSED" -> error(request, HttpStatus.CONFLICT, "CHALLENGE_CLOSED", "이미 끝난 확인이에요. 코드를 다시 받아 주세요.");
                case "LOCKED" -> error(request, HttpStatus.TOO_MANY_REQUESTS, "LOCKED", "확인 실패가 많아 잠시 뒤에 다시 해 주세요.");
                default -> {
                    Map<String, Object> error = new LinkedHashMap<>(ApiErrors.body(request, "CODE_MISMATCH", "코드가 맞지 않아요."));
                    error.put("remainingAttempts", verified.remainingAttempts());
                    yield ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(error);
                }
            };
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("verified", true);
        view.put("visitorToken", verified.token());
        view.put("order", verified.order());
        return ResponseEntity.ok(view);
    }

    private static String text(JsonNode body, String field, int max) {
        if (body == null || !body.hasNonNull(field)) return null;
        String value = body.get(field).asText().trim();
        return value.isEmpty() || value.length() > max ? null : value;
    }

    private static Long parse(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ResponseEntity<?> noSession(HttpServletRequest request) {
        return error(request, HttpStatus.UNAUTHORIZED, "VISITOR_SESSION_REQUIRED", "문의를 다시 시작해 주세요.");
    }

    private static ResponseEntity<?> notFound(HttpServletRequest request) {
        return error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 문의가 없습니다.");
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
