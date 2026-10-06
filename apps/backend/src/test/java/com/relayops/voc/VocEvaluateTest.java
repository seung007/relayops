package com.relayops.voc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import static org.assertj.core.api.Assertions.assertThat;

/** CONTRACTS 9.3 원문 구간 검사. DB·AI 호출 없이 판정만 본다. */
class VocEvaluateTest {
    private final ObjectMapper json = new ObjectMapper();
    private final VocTaxonomy taxonomy = new VocTaxonomy(new DefaultResourceLoader(), "classpath:config/voc-taxonomy.yaml");

    @Test
    void taxonomyFileHasSevenSubjectsAndTwentyTwoAttributes() {
        assertThat(taxonomy.version()).isEqualTo("voc-taxonomy-v1");
        assertThat(taxonomy.subjectCount()).isEqualTo(7);
        assertThat(taxonomy.attributeCount()).isEqualTo(22);
        assertThat(taxonomy.valid("PACKAGING", "DAMAGE", "NEGATIVE")).isTrue();
        assertThat(taxonomy.valid("PACKAGING", "DELAY", "NEGATIVE")).isFalse();
        assertThat(taxonomy.valid("PRODUCT", "QUALITY", "MIXED")).isFalse();
    }

    @Test
    void contractExampleIsAcceptedAsIs() {
        String text = "맛은 좋은데 포장이 터져서 왔어요";
        var outcome = evaluate(text, body(
                observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE"),
                observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE")));

        assertThat(outcome.status()).isEqualTo("SUCCEEDED");
        assertThat(outcome.accepted()).hasSize(2);
        assertThat(outcome.rejected()).isEmpty();
    }

    @Test
    void spansCountCodePointsNotUtf16Units() {
        String text = "👍 좋아요";
        var codePoints = evaluate(text, body(observation(2, 5, "좋아요", "PRODUCT", "QUALITY", "POSITIVE")));
        var utf16 = evaluate(text, body(observation(3, 6, "좋아요", "PRODUCT", "QUALITY", "POSITIVE")));

        assertThat(codePoints.status()).isEqualTo("SUCCEEDED");
        assertThat(utf16.status()).isEqualTo("FAILED");
        assertThat(utf16.failureCode()).isEqualTo("VOC_ALL_REJECTED");
        assertThat(utf16.rejected().get(0).path("reason").asText()).isEqualTo("VOC_SPAN_OUT_OF_RANGE");
    }

    @Test
    void onlyBadProposalsAreRejectedWithReasons() {
        String text = "맛은 좋은데 포장이 터져서 왔어요";
        ObjectNode nullSpan = observation(0, 1, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE");
        nullSpan.putNull("spanStart");
        nullSpan.putNull("spanEnd");
        var outcome = evaluate(text, body(
                observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE"),
                observation(7, 18, "배송이 너무 늦었어요", "DELIVERY", "DELAY", "NEGATIVE"),
                observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DELAY", "NEGATIVE"),
                nullSpan,
                observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE")));

        assertThat(outcome.status()).isEqualTo("PARTIAL");
        assertThat(outcome.accepted()).hasSize(1);
        assertThat(outcome.rejected()).extracting(node -> node.path("reason").asText())
                .containsExactly("VOC_SPAN_MISMATCH", "VOC_INVALID_LABEL", "VOC_SPAN_OUT_OF_RANGE", "VOC_DUPLICATE");
        assertThat(outcome.rejected().get(0).path("proposal").path("quote").asText()).isEqualTo("배송이 너무 늦었어요");
    }

    @Test
    void emptyListIsSuccessAndWholeRunFailuresSaveNothing() {
        assertThat(evaluate("네", body()).status()).isEqualTo("SUCCEEDED");

        ObjectNode wrongVersion = body(observation(0, 1, "네", "OTHER", "GENERAL", "NEUTRAL"));
        wrongVersion.put("taxonomyVersion", "voc-taxonomy-v0");
        var mismatch = evaluate("네", wrongVersion);
        assertThat(mismatch.failureCode()).isEqualTo("VOC_TAXONOMY_MISMATCH");
        assertThat(mismatch.accepted()).isEmpty();

        ObjectNode many = body();
        for (int index = 0; index < 11; index++) {
            ((ArrayNode) many.get("observations")).add(observation(0, 1, "네", "OTHER", "GENERAL", "NEUTRAL"));
        }
        assertThat(evaluate("네", many).failureCode()).isEqualTo("VOC_TOO_MANY");

        ObjectNode noList = body();
        noList.remove("observations");
        assertThat(evaluate("네", noList).failureCode()).isEqualTo("INVALID_AI_OUTPUT");

        var providerDown = VocService.evaluate("네", VocAnalyzer.Result.failed("PROVIDER_FAILURE", 5), taxonomy, json);
        assertThat(providerDown.status()).isEqualTo("FAILED");
        assertThat(providerDown.failureCode()).isEqualTo("PROVIDER_FAILURE");
    }

    @Test
    void confidenceOutsideZeroToOneIsDropped() {
        ObjectNode odd = observation(0, 1, "네", "OTHER", "GENERAL", "NEUTRAL");
        odd.put("confidence", 1.7);
        assertThat(evaluate("네", body(odd)).accepted().get(0).confidence()).isNull();
    }

    @Test
    void messageIsFoundByStartPosition() throws Exception {
        var segments = json.readTree("""
                [{"messageId":10,"start":0,"end":5},{"messageId":11,"start":7,"end":12}]""");
        assertThat(VocService.messageAt(segments, 0)).isEqualTo(10L);
        assertThat(VocService.messageAt(segments, 4)).isEqualTo(10L);
        assertThat(VocService.messageAt(segments, 5)).isEqualTo(11L); // 메시지 사이 빈 줄
        assertThat(VocService.messageAt(segments, 7)).isEqualTo(11L);
    }

    private VocService.Outcome evaluate(String text, ObjectNode body) {
        return VocService.evaluate(text, VocAnalyzer.Result.ok(body, 1), taxonomy, json);
    }

    private ObjectNode body(ObjectNode... observations) {
        ObjectNode body = json.createObjectNode();
        body.put("provider", "fake").put("model", "fake-1").put("promptVersion", "voc-obs-test")
                .put("taxonomyVersion", "voc-taxonomy-v1");
        ArrayNode list = body.putArray("observations");
        for (ObjectNode observation : observations) list.add(observation);
        return body;
    }

    private ObjectNode observation(int start, int end, String quote, String subject, String attribute, String polarity) {
        ObjectNode node = json.createObjectNode();
        node.put("spanStart", start).put("spanEnd", end).put("quote", quote).put("subjectType", subject)
                .put("attribute", attribute).put("polarity", polarity).put("confidence", 0.8);
        return node;
    }
}
