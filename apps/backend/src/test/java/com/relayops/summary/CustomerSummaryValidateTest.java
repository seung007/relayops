package com.relayops.summary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Gemini 요약 응답 모양(provider·model·promptVersion + 5칸)에 대한 Java 저장 검사(D59, CONTRACTS 10.7). */
class CustomerSummaryValidateTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Set<String> citable = Set.of("case:7", "source:3");

    private String check(String fields) throws Exception {
        return CustomerSummaryService.validate(json.readTree("""
                {"provider":"gemini","model":"fake-gemini","promptVersion":"customer-summary-v1",%s}""".formatted(fields)), citable);
    }

    private static String five(String situation) {
        return "\"situation\":" + situation + ",\"needs\":[],\"problems\":[],\"actions\":[],\"outcomes\":[]";
    }

    @Test
    void acceptsCitationsInsideInput() throws Exception {
        assertThat(check(five("[{\"text\":\"배송 지연 뒤 해결\",\"citations\":[\"case:7\",\"source:3\"]}]"))).isNull();
    }

    @Test
    void rejectsCitationOutsideInput() throws Exception {
        assertThat(check(five("[{\"text\":\"추측\",\"citations\":[\"case:999\"]}]"))).isEqualTo("SUMMARY_CITATION_OUT_OF_INPUT");
        assertThat(check(five("[{\"text\":\"다른 표기\",\"citations\":[\"7\"]}]"))).isEqualTo("SUMMARY_CITATION_OUT_OF_INPUT");
    }

    @Test
    void rejectsEmptyCitation() throws Exception {
        assertThat(check(five("[{\"text\":\"근거 없음\",\"citations\":[]}]"))).isEqualTo("SUMMARY_EMPTY_CITATION");
        assertThat(check(five("[{\"text\":\"근거 없음\"}]"))).isEqualTo("SUMMARY_EMPTY_CITATION");
    }

    @Test
    void rejectsMissingFieldTooManyLinesAndBlankText() throws Exception {
        assertThat(check("\"situation\":[]")).isEqualTo("INVALID_AI_OUTPUT");
        String line = "{\"text\":\"x\",\"citations\":[\"case:7\"]}";
        assertThat(check(five("[" + String.join(",", Collections.nCopies(6, line)) + "]"))).isEqualTo("INVALID_AI_OUTPUT");
        assertThat(check(five("[{\"text\":\" \",\"citations\":[\"case:7\"]}]"))).isEqualTo("INVALID_AI_OUTPUT");
    }
}
