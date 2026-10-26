package com.relayops.evaluation;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.voc.VocAnalyzer;
import com.relayops.voc.VocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 평가 환류(설계 v6 D51, AC-VOC-25·28): 교정이 있는 원천이 후보가 되고, 승인 전에는 어떤 평가셋에도 없다. */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage5bEvaluationIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static Function<Map<String, Object>, JsonNode> vocAnswer = request -> null;

    @TestConfiguration
    static class Fakes {
        @Bean @Primary
        VocAnalyzer fakeVoc() {
            return request -> new VocAnalyzer.Result(vocAnswer.apply(request), null, 1);
        }
    }

    @Autowired CdpService cdp;
    @Autowired VocService voc;
    @Autowired EvaluationService evaluation;
    @Autowired JdbcTemplate db;
    int seq;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
    }

    long reviewWithObservation(String text) throws Exception {
        int n = ++seq;
        cdp.ingest(1, 1, JSON.readTree("""
                {"sourceSystem":"COMMERCE","batchKey":"b-%d","products":[{"sku":"F-1","name":"과자","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-%d","recordKind":"MEMBER","displayName":"김민수"}],
                 "reviews":[{"sourceReviewId":"r-%d","sku":"F-1","sourceCustomerId":"c-%d","rating":2,"text":"%s","writtenAt":"2026-02-04T10:00:00+09:00"}]}"""
                .formatted(n, n, n, n, text)));
        long source = db.queryForObject("SELECT max(id) FROM voc_sources", Long.class);
        vocAnswer = r -> {
            ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake").put("taxonomyVersion", "voc-taxonomy-v1");
            body.putArray("observations").addObject().put("spanStart", 0).put("spanEnd", 11).put("quote", text.substring(0, 11))
                    .put("subjectType", "PACKAGING").put("attribute", "DAMAGE").put("polarity", "NEGATIVE");
            return body;
        };
        voc.extractSource(1, 1, source);
        return source;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    @Test
    void correctedSourceBecomesCandidateAndOnlyApprovedOnesEnterAVersion_AC_VOC_25_28() throws Exception {
        long corrected = reviewWithObservation("포장이 터져서 왔어요 김민수 010-1234-5678");
        long rejected = reviewWithObservation("포장이 터져서 왔어요 다시 주문함");
        reviewWithObservation("포장이 터져서 왔어요 교정 없음");
        long obs1 = db.queryForObject("SELECT id FROM voc_observations WHERE source_id=?", Long.class, corrected);
        long obs2 = db.queryForObject("SELECT id FROM voc_observations WHERE source_id=?", Long.class, rejected);
        voc.correct(1, 1, obs1, "RELABEL", "PACKAGING", "DAMAGE", "NEUTRAL", "감정 교정");
        voc.correct(1, 1, obs2, "DISMISS", null, null, null, "의견 아님");

        List<Map<String, Object>> pending = items(evaluation.candidates(1, 3, null));
        assertThat(pending).extracting("sourceId").containsExactlyInAnyOrder(corrected, rejected);
        Map<String, Object> first = pending.stream().filter(c -> ((Number) c.get("sourceId")).longValue() == corrected).findFirst().orElseThrow();
        assertThat((String) first.get("maskedText")).as("이름·전화는 같은 길이 *").doesNotContain("010-1234-5678").doesNotContain("김민수")
                .hasSize("포장이 터져서 왔어요 김민수 010-1234-5678".length());
        assertThatThrownBy(() -> evaluation.candidates(1, 4, null)).as("기획자 403").isInstanceOf(ApiException.class);

        // 승인 전에는 어떤 평가셋에도 없다
        assertThatThrownBy(() -> evaluation.createSet(1, 1, "fb-1")).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("NO_APPROVED_CANDIDATES");
        long candidate1 = ((Number) first.get("candidateId")).longValue();
        long candidate2 = ((Number) pending.stream().filter(c -> ((Number) c.get("sourceId")).longValue() == rejected).findFirst().orElseThrow().get("candidateId")).longValue();
        assertThatThrownBy(() -> evaluation.decide(1, 3, candidate2, "REJECTED", " ")).isInstanceOf(ApiException.class);
        evaluation.decide(1, 3, candidate2, "REJECTED", "정답 판단 어려움");
        evaluation.decide(1, 3, candidate1, "APPROVED", null);
        assertThatThrownBy(() -> evaluation.decide(1, 3, candidate1, "APPROVED", null)).isInstanceOf(ApiException.class);
        assertThat(items(evaluation.candidates(1, 3, null))).isEmpty();

        Map<String, Object> set = evaluation.createSet(1, 1, "fb-1");
        assertThat(set.get("itemCount")).isEqualTo(1);
        assertThatThrownBy(() -> evaluation.createSet(1, 1, "fb-1")).isInstanceOf(ApiException.class);
        JsonNode exported = evaluation.export(1, 3, "fb-1");
        assertThat(exported.size()).isEqualTo(1);
        JsonNode c = exported.get(0);
        assertThat(c.path("id").asText()).isEqualTo("fb-1:" + candidate1);
        assertThat(c.path("datasetVersion").asText()).isEqualTo("fb-1");
        assertThat(c.path("messages").get(0).asText()).doesNotContain("010-1234-5678");
        assertThat(c.path("expected").get(0).path("polarity").asText()).isEqualTo("NEUTRAL");
        assertThat(c.path("messages").get(0).asText()).contains(c.path("expected").get(0).path("quote").asText());
        assertThatThrownBy(() -> db.update("UPDATE evaluation_dataset_items SET case_body='{}'")).hasMessageContaining("append-only");
    }
}
