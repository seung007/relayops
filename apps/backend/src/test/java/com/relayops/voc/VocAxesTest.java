package com.relayops.voc;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import static org.assertj.core.api.Assertions.assertThat;

/** CONTRACTS 10.6.2 심각도 표현 사전과 10.6.1 기본값(설계 v6 D20·D21). */
class VocAxesTest {
    private final VocAxes axes = new VocAxes(new DefaultResourceLoader(), "classpath:config/voc-taxonomy-v2.yaml");

    @Test
    void defaultSeverityOnlyForNegativeAndJourneyByAttribute() {
        assertThat(axes.derive("PACKAGING", "DAMAGE", "NEGATIVE", "포장이 터졌어요", null))
                .isEqualTo(new VocAxes.Derived("DELIVERY", "MEDIUM", java.util.List.of()));
        assertThat(axes.derive("PACKAGING", "DAMAGE", "NEUTRAL", "포장은 어떤가요", null).severity()).isEqualTo("NONE");
        assertThat(axes.derive("ORDER", "PAYMENT", "NEGATIVE", "결제 오류", null).severity()).isEqualTo("HIGH");
        assertThat(axes.derive("PRODUCT", "QUALITY", "NEGATIVE", "별로", "CRITICAL").severity()).isEqualTo("CRITICAL");
        assertThat(axes.derive("PRODUCT", "QUALITY", "NEGATIVE", "별로", "NONE").severity()).isEqualTo("LOW");
    }

    @Test
    void criticalRegardlessOfPolarityWithNegationExclusion() {
        assertThat(axes.derive("PRODUCT", "QUALITY", "NEUTRAL", "과자에서 이물질이 나왔어요", null).severity()).isEqualTo("CRITICAL");
        assertThat(axes.derive("PRODUCT", "QUALITY", "POSITIVE", "이물질은 없었지만 맛있어요", null).severity()).isEqualTo("NONE");
        // 안전 표현 검토는 제외 규칙 없이 본다
        assertThat(axes.criticalMatches("이물질은 없었지만 맛있어요")).hasSize(1);
    }

    @Test
    void highOnlyInNegativeAndHomonymsDoNotMatch() {
        assertThat(axes.derive("ORDER", "ORDER_CHANGE", "NEGATIVE", "환불이 안 돼요", null).severity()).isEqualTo("HIGH");
        assertThat(axes.derive("ORDER", "ORDER_CHANGE", "NEUTRAL", "환불이 안 되나요", null).severity()).isEqualTo("NONE");
        assertThat(axes.derive("PACKAGING", "DAMAGE", "NEGATIVE", "물이 샜어요", null).severity()).isEqualTo("HIGH");
        for (String text : new String[]{"배송이 연기됐어요", "화상 상담 했어요", "밤새서 기다렸어요", "사기 그릇이 예뻐요"}) {
            assertThat(axes.derive("SERVICE", "ATTITUDE", "NEGATIVE", text, null).severity()).as(text).isEqualTo("LOW");
        }
    }
}
