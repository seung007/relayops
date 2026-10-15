package com.relayops.voc;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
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

/**
 * VOC 분류 값 목록 (ADR-051, CONTRACTS 9.5). Java가 단일 기준을 갖고 요청마다 Python에 넘긴다.
 * 기동 시 검증해 잘못된 목록으로는 서버가 뜨지 않게 한다.
 */
@Component
public class VocTaxonomy {
    public static final Set<String> POLARITIES = Set.of("POSITIVE", "NEGATIVE", "NEUTRAL");

    public record Attribute(String code, String name, String example) {}

    public record Subject(String code, String name, String note, Map<String, Attribute> attributes) {}

    private final String version;
    private final Map<String, Subject> subjects;
    private final Map<String, String> polarityNotes;
    private final Map<String, String> polarityNames;

    @Autowired
    public VocTaxonomy(ResourceLoader resources,
                       @Value("${relayops.voc.taxonomy:classpath:config/voc-taxonomy.yaml}") String location) {
        this(read(resources.getResource(location), location));
    }

    VocTaxonomy(Map<String, Object> root) {
        Object version = root.get("version");
        if (!(version instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("voc-taxonomy: version이 없습니다.");
        }
        this.version = text;
        this.polarityNotes = new LinkedHashMap<>();
        this.polarityNames = new LinkedHashMap<>();
        Map<String, Object> polarities = map(root.get("polarities"), "polarities");
        if (!polarities.keySet().equals(POLARITIES)) {
            throw new IllegalStateException("voc-taxonomy: polarities는 " + POLARITIES + "여야 합니다.");
        }
        polarities.forEach((code, value) -> {
            polarityNotes.put(code, string(map(value, code).get("note")));
            polarityNames.put(code, required(map(value, code), "name", code));
        });
        this.subjects = new LinkedHashMap<>();
        Map<String, Object> rawSubjects = map(root.get("subjects"), "subjects");
        if (rawSubjects.isEmpty()) throw new IllegalStateException("voc-taxonomy: subjects가 비었습니다.");
        rawSubjects.forEach((code, value) -> {
            Map<String, Object> subject = map(value, code);
            Map<String, Object> rawAttributes = map(subject.get("attributes"), code + ".attributes");
            if (rawAttributes.isEmpty()) throw new IllegalStateException("voc-taxonomy: " + code + " 속성이 없습니다.");
            Map<String, Attribute> attributes = new LinkedHashMap<>();
            rawAttributes.forEach((attributeCode, attributeValue) -> {
                Map<String, Object> attribute = map(attributeValue, code + "." + attributeCode);
                attributes.put(attributeCode, new Attribute(attributeCode, required(attribute, "name", attributeCode),
                        string(attribute.get("example"))));
            });
            subjects.put(code, new Subject(code, required(subject, "name", code), string(subject.get("note")),
                    java.util.Collections.unmodifiableMap(attributes)));
        });
    }

    public String version() {
        return version;
    }

    public boolean valid(String subjectType, String attribute, String polarity) {
        Subject subject = subjectType == null ? null : subjects.get(subjectType);
        return subject != null && attribute != null && subject.attributes().containsKey(attribute)
                && polarity != null && POLARITIES.contains(polarity);
    }

    /** 화면·제목용 한글 이름. 목록에 없는 코드는 코드 그대로 돌려준다. */
    public String subjectName(String subjectType) {
        Subject subject = subjectType == null ? null : subjects.get(subjectType);
        return subject == null ? String.valueOf(subjectType) : subject.name();
    }

    public String attributeName(String subjectType, String attribute) {
        Subject subject = subjectType == null ? null : subjects.get(subjectType);
        Attribute value = subject == null || attribute == null ? null : subject.attributes().get(attribute);
        return value == null ? String.valueOf(attribute) : value.name();
    }

    public int attributeCount() {
        return subjects.values().stream().mapToInt(subject -> subject.attributes().size()).sum();
    }

    public int subjectCount() {
        return subjects.size();
    }

    /** CONTRACTS 9.2 요청의 `taxonomy`. 뜻과 예시를 함께 넘겨 Provider가 같은 기준을 쓰게 한다. */
    public Map<String, Object> requestPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Subject subject : subjects.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("code", subject.code());
            entry.put("name", subject.name());
            if (!subject.note().isBlank()) entry.put("note", subject.note());
            entry.put("attributes", List.copyOf(subject.attributes().keySet()));
            Map<String, String> guide = new LinkedHashMap<>();
            subject.attributes().values().forEach(attribute -> guide.put(attribute.code(),
                    attribute.example().isBlank() ? attribute.name() : attribute.name() + " (예: " + attribute.example() + ")"));
            entry.put("attributeGuide", guide);
            list.add(entry);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", version);
        payload.put("subjects", list);
        payload.put("polarities", List.of("POSITIVE", "NEGATIVE", "NEUTRAL"));
        payload.put("polarityGuide", Map.copyOf(polarityNotes));
        return payload;
    }

    /** 화면용 이름 목록 (CONTRACTS 9.1 `GET /api/console/voc/taxonomy`). 값 검사는 하지 않고 보여 주기만 한다. */
    public Map<String, Object> view() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Subject subject : subjects.values()) {
            List<Map<String, String>> attributes = new ArrayList<>();
            subject.attributes().values().forEach(attribute -> attributes.add(Map.of("code", attribute.code(),
                    "name", attribute.name())));
            list.add(Map.of("code", subject.code(), "name", subject.name(), "attributes", attributes));
        }
        List<Map<String, String>> polarities = new ArrayList<>();
        polarityNames.forEach((code, name) -> polarities.add(Map.of("code", code, "name", name)));
        return Map.of("version", version, "subjects", list, "polarities", polarities);
    }

    private static Map<String, Object> read(Resource resource, String location) {
        try (InputStream input = resource.getInputStream()) {
            Object loaded = new Yaml().load(input);
            return map(loaded, location);
        } catch (IOException exception) {
            throw new IllegalStateException("voc-taxonomy를 읽을 수 없습니다: " + location, exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value, String name) {
        if (!(value instanceof Map<?, ?> raw)) throw new IllegalStateException("voc-taxonomy: " + name + " 형식이 잘못됐습니다.");
        return (Map<String, Object>) raw;
    }

    private static String required(Map<String, Object> node, String key, String name) {
        String value = string(node.get(key));
        if (value.isBlank()) throw new IllegalStateException("voc-taxonomy: " + name + "." + key + "가 없습니다.");
        return value;
    }

    private static String string(Object value) {
        return value == null ? "" : value.toString();
    }
}
