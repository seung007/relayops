package com.relayops.ax;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 상담사 참고 지식 (CS_AI_POLICY 4절, 용도 ③).
 *
 * <p>사람에게 넘어간 Case의 상담사 화면에만 붙인다. 고객 안내 정책(용도 ②)과 달리 고객에게 보내지 않으므로
 * 정책 원장과 검색 인덱스에 넣지 않는다. 잘못된 표로는 서버가 뜨지 않게 기동 시 검증한다.
 */
@Component
public class AgentReferenceKnowledge {

    public record Group(String id, String name, List<String> csTypes, String evidence, String standard,
                       String nextSteps) {}

    private record Entry(Group group, Set<String> reasonCodes) {}

    private final List<Entry> entries;

    @Autowired
    public AgentReferenceKnowledge(ResourceLoader resources,
                                   @Value("${relayops.ax.agent-reference-knowledge:classpath:config/agent-reference-knowledge.yaml}")
                                   String location) {
        this(read(resources, location));
    }

    AgentReferenceKnowledge(String yaml) {
        Object loaded = new Yaml().load(yaml);
        if (!(loaded instanceof Map<?, ?> document)) throw invalid("최상위가 맵이 아닙니다");
        if (!(document.get("groups") instanceof List<?> groups) || groups.isEmpty()) throw invalid("groups가 없습니다");
        List<Entry> parsed = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> seenTypes = new HashSet<>();
        for (Object raw : groups) {
            if (!(raw instanceof Map<?, ?> fields)) throw invalid("묶음 형식이 잘못됐습니다");
            String id = required(fields, "id", "?");
            if (!ids.add(id)) throw invalid("중복된 묶음 id: " + id);
            List<String> csTypes = codes(fields.get("csTypes"), id + ".csTypes");
            Set<String> reasonCodes = Set.copyOf(codes(fields.get("reasonCodes"), id + ".reasonCodes"));
            if (csTypes.isEmpty() && reasonCodes.isEmpty()) throw invalid(id + ": csTypes나 reasonCodes가 필요합니다");
            for (String csType : csTypes) {
                if (!CsRouteMap.CS_TYPES.contains(csType)) throw invalid(id + ": 알 수 없는 유형 코드 " + csType);
                // 한 유형이 두 묶음에 걸리면 상담사가 어느 기준을 따를지 알 수 없다
                if (!seenTypes.add(csType)) throw invalid(csType + "가 두 묶음에 들어 있습니다");
            }
            parsed.add(new Entry(new Group(id, required(fields, "name", id), csTypes,
                    required(fields, "evidence", id), required(fields, "standard", id),
                    required(fields, "nextSteps", id)), reasonCodes));
        }
        this.entries = List.copyOf(parsed);
    }

    /** 분석이 제안한 유형과 이관 사유에 해당하는 묶음. 유형을 모르면 사유로만 찾는다. */
    public List<Group> find(String csType, String reasonCode) {
        return entries.stream()
                .filter(entry -> (csType != null && entry.group().csTypes().contains(csType))
                        || (reasonCode != null && entry.reasonCodes().contains(reasonCode)))
                .map(Entry::group)
                .toList();
    }

    private static List<String> codes(Object value, String field) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw invalid(field + "는 목록이어야 합니다");
        return list.stream().map(String::valueOf).toList();
    }

    private static String required(Map<?, ?> fields, String key, String id) {
        Object value = fields.get(key);
        if (value == null || String.valueOf(value).isBlank()) throw invalid(id + "." + key + "가 비어 있습니다");
        return String.valueOf(value).strip();
    }

    private static String read(ResourceLoader resources, String location) {
        try (InputStream input = resources.getResource(location).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("agent-reference-knowledge를 읽을 수 없습니다: " + location, exception);
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("agent-reference-knowledge 검증 실패: " + message);
    }
}
