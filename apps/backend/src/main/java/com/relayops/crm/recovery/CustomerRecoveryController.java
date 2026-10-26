package com.relayops.crm.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 고객 회복 근거 확인(3부 5장, 부록 B-8 "고객 해결 확인·37일 결과 첫 구현"). 신원은 머리글 토큰으로만 정한다. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/customer/recoveries")
class CustomerRecoveryController {
    static final String TOKEN_HEADER = "X-Customer-Token";
    static final Set<String> ANSWERS = Set.of("RESOLVED", "NOT_RESOLVED");
    /** 토큰 신원 응답은 공유 캐시에 남기지 않고, 이 페이지에서 다른 곳으로 갈 때 주소를 넘기지 않는다. */
    static final HttpHeaders PRIVATE = new HttpHeaders();

    static {
        PRIVATE.setCacheControl(CacheControl.noStore().cachePrivate());
        PRIVATE.set("Referrer-Policy", "no-referrer");
    }

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute customerRecoveryView() {
            return OpenedRoute.customer("GET", Pattern.compile("/api/customer/recoveries/[^/]+"));
        }

        @Bean
        OpenedRoute customerRecoveryConfirm() {
            return OpenedRoute.customer("POST", Pattern.compile("/api/customer/recoveries/[^/]+/confirmation"));
        }
    }

    private final RecoveryConfirmations confirmations;

    CustomerRecoveryController(RecoveryConfirmations confirmations) {
        this.confirmations = confirmations;
    }

    private Optional<RecoveryConfirmations.Grant> grant(String id, String token) {
        try {
            return confirmations.verify(token, Long.parseLong(id.trim()), Instant.now());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    @GetMapping("/{id}")
    ResponseEntity<?> view(@PathVariable("id") String id, @RequestHeader(name = TOKEN_HEADER, required = false) String token, HttpServletRequest request) {
        Optional<RecoveryConfirmations.Grant> grant = grant(id, token);
        if (grant.isEmpty()) return error(request, HttpStatus.NOT_FOUND, "RECOVERY_NOT_FOUND", "확인할 수 있는 내용이 없어요.");
        return ResponseEntity.ok().headers(PRIVATE).body(confirmations.view(grant.get()));
    }

    @PostMapping("/{id}/confirmation")
    ResponseEntity<?> confirm(@PathVariable("id") String id, @RequestHeader(name = TOKEN_HEADER, required = false) String token,
                              @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<RecoveryConfirmations.Grant> grant = grant(id, token);
        if (grant.isEmpty()) return error(request, HttpStatus.NOT_FOUND, "RECOVERY_NOT_FOUND", "확인할 수 있는 내용이 없어요.");
        if (body == null || !body.hasNonNull("basisRevision") || !body.get("basisRevision").canConvertToInt() || !body.hasNonNull("answer")
                || !ANSWERS.contains(body.get("answer").asText()) || !body.hasNonNull("idempotencyKey") || body.get("idempotencyKey").asText().isBlank()
                || body.get("idempotencyKey").asText().length() > 100) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "basisRevision·answer(RESOLVED/NOT_RESOLVED)·idempotencyKey가 필요해요.");
        }
        RecoveryConfirmations.Result result = confirmations.confirm(grant.get(), body.get("basisRevision").asInt(), body.get("answer").asText(),
                body.get("idempotencyKey").asText(), Instant.now());
        if (result.failure() == null) return ResponseEntity.ok().headers(PRIVATE).body(result.view());
        Map<String, Object> error = new LinkedHashMap<>(ApiErrors.body(request, switch (result.failure()) {
            case STALE_BASIS -> "STALE_BASIS";
            case IDEMPOTENCY_CONFLICT -> "IDEMPOTENCY_CONFLICT";
            case TOKEN_USED -> "TOKEN_USED";
        }, switch (result.failure()) {
            case STALE_BASIS -> "확인할 내용이 바뀌었어요. 새 내용을 보고 다시 확인해 주세요.";
            case IDEMPOTENCY_CONFLICT -> "같은 요청 키로 다른 응답을 보낼 수 없어요.";
            case TOKEN_USED -> "이미 응답했어요.";
        }));
        error.put("details", result.view());
        return ResponseEntity.status(result.failure() == RecoveryConfirmations.Failure.TOKEN_USED ? HttpStatus.GONE : HttpStatus.CONFLICT).headers(PRIVATE).body(error);
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).headers(PRIVATE).body(ApiErrors.body(request, code, message));
    }
}
