package com.relayops.api;

import com.relayops.voc.VocService;
import com.relayops.voc.VocTaxonomy;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** CONTRACTS 9.1. 권한·사유·구간 검사는 서비스가 계약의 오류 코드로 돌려준다. */
@RestController
@RequestMapping("/api/console/voc")
public class VocController {
    private final VocService service;
    private final VocTaxonomy taxonomy;

    public VocController(VocService service, VocTaxonomy taxonomy) {
        this.service = service;
        this.taxonomy = taxonomy;
    }

    @GetMapping("/taxonomy")
    Map<String, Object> taxonomy(@RequestHeader("X-Organization-Id") long org,
                                 @RequestHeader("X-Actor-Id") long actor) {
        service.requireMember(org, actor);
        return taxonomy.view();
    }

    @PostMapping("/collections")
    VocService.CollectResult collect(@RequestHeader("X-Organization-Id") long org,
                                     @RequestHeader("X-Actor-Id") long actor,
                                     @RequestBody(required = false) Limit body) {
        return service.collect(org, actor, body == null ? null : body.limit());
    }

    @PostMapping("/extractions")
    VocService.ExtractBatchResult extract(@RequestHeader("X-Organization-Id") long org,
                                          @RequestHeader("X-Actor-Id") long actor,
                                          @RequestBody(required = false) Limit body) {
        return service.extractBatch(org, actor, body == null ? null : body.limit());
    }

    @PostMapping("/sources/{id}/extractions")
    VocService.RunView extractSource(@RequestHeader("X-Organization-Id") long org,
                                     @RequestHeader("X-Actor-Id") long actor,
                                     @PathVariable long id) {
        return service.extractSource(org, actor, id);
    }

    @GetMapping("/observations")
    VocService.ObservationPage observations(@RequestHeader("X-Organization-Id") long org,
                                            @RequestHeader("X-Actor-Id") long actor,
                                            @RequestParam(required = false) String subjectType,
                                            @RequestParam(required = false) String attribute,
                                            @RequestParam(required = false) String polarity,
                                            @RequestParam(required = false) String origin,
                                            @RequestParam(defaultValue = "false") boolean includeDismissed,
                                            @RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to,
                                            @RequestParam(required = false) String sourceType,
                                            @RequestParam(required = false) Long productId,
                                            @RequestParam(required = false) String severity,
                                            @RequestParam(required = false) String journeyStage,
                                            @RequestParam(required = false) Integer page,
                                            @RequestParam(required = false) Integer size) {
        var filter = new VocService.ObservationFilter(blank(subjectType), blank(attribute), blank(polarity),
                blank(origin), includeDismissed, time(from, "from"), time(to, "to"), blank(sourceType), productId,
                blank(severity), blank(journeyStage));
        return service.observations(org, actor, filter, page, size);
    }

    @GetMapping("/sources/{id}")
    VocService.SourceView source(@RequestHeader("X-Organization-Id") long org,
                                 @RequestHeader("X-Actor-Id") long actor,
                                 @PathVariable long id) {
        return service.source(org, actor, id);
    }

    @PostMapping("/observations/{id}/corrections")
    VocService.ObservationView correct(@RequestHeader("X-Organization-Id") long org,
                                       @RequestHeader("X-Actor-Id") long actor,
                                       @PathVariable long id,
                                       @RequestBody Correction body) {
        return service.correct(org, actor, id, body.type(), body.subjectType(), body.attribute(), body.polarity(),
                body.severity(), body.journeyStage(), body.reason());
    }

    @PostMapping("/sources/{id}/observations")
    @ResponseStatus(HttpStatus.CREATED)
    VocService.ObservationView add(@RequestHeader("X-Organization-Id") long org,
                                   @RequestHeader("X-Actor-Id") long actor,
                                   @PathVariable long id,
                                   @RequestBody HumanObservation body) {
        return service.addHuman(org, actor, id, body.spanStart(), body.spanEnd(), body.subjectType(), body.attribute(),
                body.polarity(), body.reason());
    }

    public record Limit(Integer limit) {}

    public record Correction(String type, String subjectType, String attribute, String polarity, String severity,
                             String journeyStage, String reason) {}

    // 안전 표현 검토 (CONTRACTS 10.2 단계 2, 설계 v6 D21)
    @org.springframework.web.bind.annotation.GetMapping("/safety-flags")
    VocService.SafetyFlagPage safetyFlags(@RequestHeader("X-Organization-Id") long org,
                                          @RequestHeader("X-Actor-Id") long actor,
                                          @RequestParam(required = false) Integer page,
                                          @RequestParam(required = false) Integer size) {
        return service.safetyFlags(org, actor, page, size);
    }

    public record SafetyDecision(String decision, String reason) {}

    @PostMapping("/safety-flags/{id}/decision")
    Map<String, Object> decideSafety(@RequestHeader("X-Organization-Id") long org, @RequestHeader("X-Actor-Id") long actor,
                                     @PathVariable long id, @RequestBody SafetyDecision body) {
        return service.decideSafetyFlag(org, actor, id, body.decision(), body.reason());
    }

    public record HumanObservation(Integer spanStart, Integer spanEnd, String subjectType, String attribute,
                                   String polarity, String reason) {}

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 시간대가 붙은 ISO-8601만 받는다. 시간대 없는 값은 서버 시간대에 따라 뜻이 바뀌기 때문이다. */
    private static Instant time(String value, String name) {
        if (value == null || value.isBlank()) return null;
        try {
            // 주소에서 인코딩하지 않은 "+09:00"의 '+'는 공백으로 들어온다. 시각 문자열에는 공백이 없으므로 되돌린다
            return OffsetDateTime.parse(value.strip().replace(' ', '+')).toInstant();
        } catch (DateTimeParseException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    name + "는 시간대를 포함한 ISO-8601이어야 합니다. 예: 2026-10-01T00:00:00+09:00");
        }
    }
}
