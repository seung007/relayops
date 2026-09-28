package com.relayops.ax;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CsRouteMapTest {
    private final CsRouteMap map = new CsRouteMap(new DefaultResourceLoader(), "classpath:config/cs-route-map.yaml");

    @Test
    void bundledMapMatchesApprovedContract() {
        assertThat(map.version()).isEqualTo(1);
        assertThat(map.types()).hasSize(27);
        Map<String, Long> byRoute = map.types().values().stream()
                .collect(Collectors.groupingBy(entry -> entry.route() + "/" + entry.priority(), Collectors.counting()));
        assertThat(byRoute).containsExactlyInAnyOrderEntriesOf(Map.of(
                "AUTO_ANSWER/NORMAL", 1L,
                "GUIDE_ONLY/NORMAL", 4L,
                "HUMAN_HANDOFF/NORMAL", 16L,
                "HUMAN_HANDOFF/URGENT", 6L));
        assertThat(map.resolve("B1").route()).isEqualTo(CsRouteMap.Route.AUTO_ANSWER);
        assertThat(map.resolve("D2").priority()).isEqualTo(CsRouteMap.Priority.URGENT);
    }

    @Test
    void unknownAndUnlistedValuesNeverAutomate() {
        assertThat(map.resolve("UNKNOWN").route()).isEqualTo(CsRouteMap.Route.ASK_ONCE_THEN_HUMAN);
        assertThat(map.resolve(null).route()).isEqualTo(CsRouteMap.Route.ASK_ONCE_THEN_HUMAN);
        CsRouteMap.Resolution unlisted = map.resolve("Z9");
        assertThat(unlisted.route()).isEqualTo(CsRouteMap.Route.HUMAN_HANDOFF);
        assertThat(unlisted.listed()).isFalse();
        assertThat(unlisted.automatable()).isFalse();
    }

    @Test
    void invalidMapsFailAtStartup() {
        String header = "version: 1\ndefault_route: HUMAN_HANDOFF\nunknown_route: ASK_ONCE_THEN_HUMAN\ntypes:\n";
        assertThatThrownBy(() -> CsRouteMap.fromYaml(header + "  B1: { route: AUTO_ANSWER }\n"))
                .hasMessageContaining("누락된 유형");
        assertThatThrownBy(() -> CsRouteMap.fromYaml(header.replace("default_route: HUMAN_HANDOFF", "default_route: AUTO_ANSWER")
                + "  B1: { route: AUTO_ANSWER }\n"))
                .hasMessageContaining("자동 경로");
        assertThatThrownBy(() -> CsRouteMap.fromYaml(header + "  D2: { route: GUIDE_ONLY, priority: URGENT }\n"))
                .hasMessageContaining("URGENT");
        assertThatThrownBy(() -> CsRouteMap.fromYaml(header + "  Z9: { route: HUMAN_HANDOFF }\n"))
                .hasMessageContaining("알 수 없는 유형");
    }
}
