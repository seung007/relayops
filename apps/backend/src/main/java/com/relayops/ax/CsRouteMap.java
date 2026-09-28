package com.relayops.ax;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * CS 유형 → 처리 경로 표 (계약 변경 CC-03).
 *
 * <p>AI는 csType만 제안하고 경로는 서버가 이 표로 정한다. 표는 자동화를 좁힐 수만 있다.
 * 기동 시 표를 검증하고, 잘못된 표로는 서버가 뜨지 않게 한다.
 */
@Component
public class CsRouteMap {
    private static final Logger log = LoggerFactory.getLogger(CsRouteMap.class);

    public static final String UNKNOWN = "UNKNOWN";
    public static final Set<String> CS_TYPES = Set.of(
            "A1", "A2", "A3",
            "B1", "B2", "B3", "B4", "B5",
            "C1", "C2", "C3", "C4", "C5", "C6",
            "D1", "D2", "D3", "D4", "D5", "D6", "D7",
            "E1", "E2", "E3", "E4", "E5", "E6");

    public enum Route { AUTO_ANSWER, GUIDE_ONLY, ASK_ONCE_THEN_HUMAN, HUMAN_HANDOFF }

    public enum Priority { NORMAL, URGENT }

    public record Entry(String code, String name, Route route, Priority priority) {}

    /**
     * @param listed 표에 있는 유형이면 true. UNKNOWN이나 표에 없는 값이면 false
     */
    public record Resolution(String csType, Route route, Priority priority, boolean listed) {
        public boolean automatable() {
            return route == Route.AUTO_ANSWER || route == Route.GUIDE_ONLY;
        }
    }

    private final int version;
    private final Route defaultRoute;
    private final Route unknownRoute;
    private final Map<String, Entry> types;

    @Autowired
    public CsRouteMap(ResourceLoader resources,
                      @Value("${relayops.ax.cs-route-map:classpath:config/cs-route-map.yaml}") String location) {
        this(read(resources.getResource(location), location));
    }

    CsRouteMap(Map<String, Object> document) {
        this.version = integer(document.get("version"), "version");
        this.defaultRoute = route(document.get("default_route"), "default_route");
        this.unknownRoute = route(document.get("unknown_route"), "unknown_route");
        if (isAutomatic(defaultRoute) || isAutomatic(unknownRoute)) {
            throw invalid("default_route와 unknown_route는 자동 경로일 수 없습니다");
        }

        Object rawTypes = document.get("types");
        if (!(rawTypes instanceof Map<?, ?> typeMap)) throw invalid("types가 없습니다");
        Map<String, Entry> parsed = new LinkedHashMap<>();
        for (Map.Entry<?, ?> item : typeMap.entrySet()) {
            String code = String.valueOf(item.getKey());
            if (!CS_TYPES.contains(code)) throw invalid("알 수 없는 유형 코드: " + code);
            if (!(item.getValue() instanceof Map<?, ?> fields)) throw invalid(code + " 항목 형식이 잘못됐습니다");
            Route route = route(fields.get("route"), code + ".route");
            if (route == Route.ASK_ONCE_THEN_HUMAN) throw invalid(code + "에는 ASK_ONCE_THEN_HUMAN을 쓸 수 없습니다");
            Priority priority = priority(fields.get("priority"), code + ".priority");
            if (priority == Priority.URGENT && route != Route.HUMAN_HANDOFF) {
                throw invalid(code + ": URGENT는 HUMAN_HANDOFF에만 쓸 수 있습니다");
            }
            Object name = fields.get("name");
            parsed.put(code, new Entry(code, name == null ? code : String.valueOf(name), route, priority));
        }
        Set<String> missing = new TreeSet<>(CS_TYPES);
        missing.removeAll(parsed.keySet());
        if (!missing.isEmpty()) throw invalid("누락된 유형: " + missing);
        this.types = Map.copyOf(parsed);
    }

    public static CsRouteMap fromYaml(String yaml) {
        return new CsRouteMap(parse(yaml));
    }

    public Resolution resolve(String csType) {
        if (csType == null || csType.isBlank() || UNKNOWN.equals(csType)) {
            return new Resolution(UNKNOWN, unknownRoute, Priority.NORMAL, false);
        }
        Entry entry = types.get(csType);
        if (entry == null) {
            log.warn("cs-route-map v{}에 없는 csType '{}' → default_route {}", version, csType, defaultRoute);
            return new Resolution(csType, defaultRoute, Priority.NORMAL, false);
        }
        return new Resolution(csType, entry.route(), entry.priority(), true);
    }

    public int version() {
        return version;
    }

    public Map<String, Entry> types() {
        return types;
    }

    private static boolean isAutomatic(Route route) {
        return route == Route.AUTO_ANSWER || route == Route.GUIDE_ONLY;
    }

    private static Map<String, Object> read(Resource resource, String location) {
        try (InputStream input = resource.getInputStream()) {
            return parse(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalStateException("cs-route-map을 읽을 수 없습니다: " + location, exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String yaml) {
        Object loaded = new Yaml().load(yaml);
        if (!(loaded instanceof Map<?, ?> map)) throw invalid("최상위가 맵이 아닙니다");
        return (Map<String, Object>) map;
    }

    private static int integer(Object value, String field) {
        if (value instanceof Number number) return number.intValue();
        throw invalid(field + "가 없습니다");
    }

    private static Route route(Object value, String field) {
        try {
            return Route.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw invalid(field + " 값이 잘못됐습니다: " + value);
        }
    }

    private static Priority priority(Object value, String field) {
        if (value == null) return Priority.NORMAL;
        try {
            return Priority.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw invalid(field + " 값이 잘못됐습니다: " + value);
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("cs-route-map 검증 실패: " + message);
    }
}
