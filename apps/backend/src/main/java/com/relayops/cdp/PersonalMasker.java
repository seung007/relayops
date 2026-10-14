package com.relayops.cdp;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 기획자 화면 등 가린 값이 필요한 곳의 원문 가림(설계 v6 D4, AC-VOC-24).
 * 개인정보 형태(이메일·전화)와 고객 이름 일치 구간을 같은 길이의 `*`로 바꾼다. 길이를 지켜 원문 구간(코드 포인트) 위치가 그대로 맞는다.
 * 이름은 원문을 저장하지 않으므로 원문의 2~4자 구간을 같은 키로 해시해 원천 레코드의 이름 해시와 비교한다.
 */
@Component
public class PersonalMasker {
    private static final Pattern EMAIL = Pattern.compile("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+\\.[\\p{L}]{2,}");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(\\+?82[ -]?)?0?1[016789][ -]?\\d{3,4}[ -]?\\d{4}(?!\\d)|(?<!\\d)0\\d{1,2}-\\d{3,4}-\\d{4}(?!\\d)");

    private final IdentityHasher hasher;

    public PersonalMasker(IdentityHasher hasher) {
        this.hasher = hasher;
    }

    /**
     * @param plainNames  원문 이름을 가진 MVP 1 고객의 이름(`customers.name`, D4 정합성 점검)
     * @param nameHashes  원천 레코드의 이름 해시
     */
    public String mask(String text, Collection<String> plainNames, Collection<String> nameHashes) {
        if (text == null || text.isEmpty()) return text;
        int[] cps = text.codePoints().toArray();
        boolean[] hide = new boolean[cps.length];
        markPattern(text, cps, hide, EMAIL);
        markPattern(text, cps, hide, PHONE);
        for (String name : plainNames) {
            String normalized = IdentityHasher.normalizeName(name);
            if (normalized == null || normalized.contains("*")) continue;
            int[] target = normalized.codePoints().toArray();
            for (int i = 0; i + target.length <= cps.length; i++) {
                boolean same = true;
                for (int j = 0; j < target.length && same; j++) same = cps[i + j] == target[j];
                if (same) for (int j = 0; j < target.length; j++) hide[i + j] = true;
            }
        }
        if (!nameHashes.isEmpty()) {
            for (int len = 2; len <= 4; len++) {
                for (int i = 0; i + len <= cps.length; i++) {
                    String window = new String(cps, i, len);
                    if (nameHashes.contains(hasher.name(window).hash())) for (int j = 0; j < len; j++) hide[i + j] = true;
                }
            }
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cps.length; i++) {
            if (hide[i] && !Character.isWhitespace(cps[i])) out.append('*');
            else out.appendCodePoint(cps[i]);
        }
        return out.toString();
    }

    private static void markPattern(String text, int[] cps, boolean[] hide, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            int start = text.codePointCount(0, matcher.start());
            int end = start + text.codePointCount(matcher.start(), matcher.end());
            for (int i = start; i < end && i < cps.length; i++) hide[i] = true;
        }
    }
}
