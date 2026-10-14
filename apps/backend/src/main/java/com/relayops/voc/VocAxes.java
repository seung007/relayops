package com.relayops.voc;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 분류 값 목록 v2의 파생 축(설계 v6 D20·D21·D25, CONTRACTS 10.6.1·10.6.2). 결정론 계산이라 같은 입력이면 같은 값이다.
 * 여정 단계는 속성으로 정하고, 심각도는 최대(부정 의견의 속성 기본값, 구간의 CRITICAL 사전 하한, 부정 구간의 HIGH 사전 하한, AI 제안)다.
 */
@Component
public class VocAxes {
    public static final List<String> SEVERITIES = List.of("NONE", "LOW", "MEDIUM", "HIGH", "CRITICAL");
    public static final Set<String> JOURNEYS = Set.of("DISCOVERY", "ORDER", "PAYMENT", "FULFILLMENT", "DELIVERY", "USE", "RETURN", "SUPPORT", "UNKNOWN");
    private static final int NEGATION_WINDOW = 4;

    public record Axis(String journey, String defaultSeverity, List<String> ltvDrivers) {}

    public record Derived(String journeyStage, String severity, List<String> dictionaryMatches) {}

    public record Match(String expression, int start, int end) {}

    private final String version;
    private final String dictionaryVersion;
    private final Map<String, Axis> axes = new LinkedHashMap<>();
    private final List<Pattern> critical = new ArrayList<>();
    private final List<Pattern> high = new ArrayList<>();
    private final List<String> negations = new ArrayList<>();

    @Autowired
    public VocAxes(ResourceLoader resources, @Value("${relayops.voc.taxonomy-v2:classpath:config/voc-taxonomy-v2.yaml}") String location) {
        this(read(resources, location));
    }

    @SuppressWarnings("unchecked")
    VocAxes(Map<String, Object> root) {
        this.version = String.valueOf(root.get("version"));
        Map<String, Object> rawAxes = (Map<String, Object>) root.get("axes");
        if (rawAxes == null || rawAxes.isEmpty()) throw new IllegalStateException("voc-taxonomy-v2: axes가 없습니다.");
        rawAxes.forEach((key, value) -> {
            Map<String, Object> axis = (Map<String, Object>) value;
            String journey = String.valueOf(axis.get("journey"));
            String severity = String.valueOf(axis.get("defaultSeverity"));
            if (!JOURNEYS.contains(journey) || !SEVERITIES.contains(severity)) {
                throw new IllegalStateException("voc-taxonomy-v2: " + key + " 값이 목록 밖입니다.");
            }
            axes.put(key, new Axis(journey, severity, List.copyOf((List<String>) axis.getOrDefault("ltvDrivers", List.of()))));
        });
        Map<String, Object> dictionary = (Map<String, Object>) root.get("severityDictionary");
        this.dictionaryVersion = String.valueOf(dictionary.get("version"));
        for (Object item : (List<Object>) dictionary.get("CRITICAL")) critical.add(compile(String.valueOf(item)));
        for (Object item : (List<Object>) dictionary.get("HIGH")) high.add(compile(String.valueOf(item)));
        for (Object item : (List<Object>) dictionary.get("negations")) negations.add(String.valueOf(item));
    }

    /** "[이가] 샜"처럼 대괄호는 글자 하나를 고르는 묶음이고 나머지는 글자 그대로다. */
    private static Pattern compile(String expression) {
        StringBuilder regex = new StringBuilder();
        Matcher group = Pattern.compile("\\[([^\\]]+)]").matcher(expression);
        int last = 0;
        while (group.find()) {
            regex.append(Pattern.quote(expression.substring(last, group.start())));
            regex.append('[').append(group.group(1).replaceAll("[\\\\\\[\\]^-]", "")).append(']');
            last = group.end();
        }
        regex.append(Pattern.quote(expression.substring(last)));
        return Pattern.compile(regex.toString());
    }

    public String version() {
        return version;
    }

    public String derivationVersion() {
        return version + "+" + dictionaryVersion;
    }

    public String dictionaryVersion() {
        return dictionaryVersion;
    }

    public Axis axis(String subjectType, String attribute) {
        return axes.getOrDefault(subjectType + "/" + attribute, new Axis("UNKNOWN", "LOW", List.of()));
    }

    public Map<String, Axis> axes() {
        return axes;
    }

    public Derived derive(String subjectType, String attribute, String polarity, String quote, String aiSeverity) {
        Axis axis = axis(subjectType, attribute);
        boolean negative = "NEGATIVE".equals(polarity);
        String severity = negative ? axis.defaultSeverity() : "NONE";
        List<String> matched = new ArrayList<>();
        for (Match m : matches(quote, critical, true)) {
            matched.add(m.expression());
            severity = max(severity, "CRITICAL");
        }
        if (negative) {
            for (Match m : matches(quote, high, true)) {
                matched.add(m.expression());
                severity = max(severity, "HIGH");
            }
        }
        if (aiSeverity != null && SEVERITIES.contains(aiSeverity)) severity = max(severity, aiSeverity);
        return new Derived(axis.journey(), severity, matched);
    }

    /** 안전 표현 검토용: 원천 전문에 CRITICAL 사전을 제외 규칙 없이 적용한다. 위치는 코드 포인트 기준. */
    public List<Match> criticalMatches(String text) {
        return matches(text, critical, false);
    }

    private List<Match> matches(String text, List<Pattern> patterns, boolean applyNegation) {
        List<Match> found = new ArrayList<>();
        if (text == null) return found;
        for (Pattern pattern : patterns) {
            Matcher m = pattern.matcher(text);
            while (m.find()) {
                if (applyNegation && negatedAfter(text, m.end())) continue;
                found.add(new Match(m.group(), text.codePointCount(0, m.start()), text.codePointCount(0, m.end())));
            }
        }
        return found;
    }

    private boolean negatedAfter(String text, int end) {
        String after = text.substring(end);
        for (String negation : negations) {
            int at = after.indexOf(negation);
            if (at >= 0 && after.codePointCount(0, at) <= NEGATION_WINDOW) return true;
        }
        return false;
    }

    public static String max(String a, String b) {
        return SEVERITIES.indexOf(a) >= SEVERITIES.indexOf(b) ? a : b;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(ResourceLoader resources, String location) {
        try (InputStream in = resources.getResource(location).getInputStream()) {
            return (Map<String, Object>) new Yaml().load(in);
        } catch (IOException e) {
            throw new IllegalStateException("voc-taxonomy-v2를 읽지 못했습니다: " + location, e);
        }
    }
}
