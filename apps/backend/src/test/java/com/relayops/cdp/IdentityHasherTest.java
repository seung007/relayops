package com.relayops.cdp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 설계 v6 D4·D5 정규화·가림과 기획자용 원문 가림(AC-VOC-24). */
class IdentityHasherTest {
    private final IdentityHasher hasher = new IdentityHasher("test-key");

    @Test
    void normalizesEmailAndPhone() {
        assertThat(IdentityHasher.normalizeEmail(" Min.Su@Example.COM ")).isEqualTo("min.su@example.com");
        assertThat(IdentityHasher.normalizeEmail("bad@domain")).isNull();
        assertThat(IdentityHasher.normalizeEmail("a@@b.com")).isNull();
        assertThat(IdentityHasher.normalizePhone("+82 (0)10-1234-5678")).isEqualTo("01012345678");
        assertThat(IdentityHasher.normalizePhone("+82 10 1234 5678")).isEqualTo("01012345678");
        assertThat(IdentityHasher.normalizePhone("010-1234-5678")).isEqualTo("01012345678");
        assertThat(IdentityHasher.normalizePhone("12")).isNull();
        assertThat(hasher.email("Min.Su@example.com").hash()).isEqualTo(hasher.email("min.su@EXAMPLE.com").hash());
    }

    @Test
    void placeholderValuesAreMaskedButNotAutoLinked() {
        assertThat(hasher.email("test@example.com").autoLink()).isFalse();
        assertThat(hasher.email("noreply@example.com").autoLink()).isFalse();
        assertThat(hasher.phone("0000000000").autoLink()).isFalse();
        assertThat(hasher.phone("0505-123-4567").autoLink()).isFalse();
        assertThat(hasher.phone("0505-123-4567").masked()).isNotNull();
        assertThat(hasher.phone("010-1234-5678").autoLink()).isTrue();
    }

    @Test
    void masksNames() {
        assertThat(IdentityHasher.maskName("김민수")).isEqualTo("김*수");
        assertThat(IdentityHasher.maskName("김민")).isEqualTo("김*");
        assertThat(IdentityHasher.maskName("남궁민수")).isEqualTo("남**수");
    }

    @Test
    void masksPersonalFormsAndNameMatchesKeepingLength() {
        PersonalMasker masker = new PersonalMasker(hasher);
        String text = "김민지입니다. 메일 kim@example.com, 전화 010-1234-5678 로 연락 주세요. 홍길동 님도요";
        String masked = masker.mask(text, List.of("김민지"), Set.of(hasher.name("홍길동").hash()));
        assertThat(masked.codePointCount(0, masked.length())).isEqualTo(text.codePointCount(0, text.length()));
        assertThat(masked).doesNotContain("김민지", "kim@example.com", "010-1234-5678", "홍길동").contains("입니다", "연락 주세요");
    }
}
