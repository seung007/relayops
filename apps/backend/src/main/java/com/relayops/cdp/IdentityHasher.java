package com.relayops.cdp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * 원천 이메일·전화·이름을 받자마자 정규화하고 조직 비밀키 HMAC-SHA256 해시와 가린 값으로 바꾼다(설계 v6 D4·D5).
 * 원문은 저장·기록하지 않는다. 자리표시 값과 050 안심번호는 가린 값은 남기되 자동 연결에 쓰지 않는다.
 */
@Component
public class IdentityHasher {
    public static final String KEY_VERSION = "v1";
    private static final Set<String> PLACEHOLDER_EMAIL_LOCALS = Set.of("test", "noreply", "no-reply");

    private final byte[] key;

    public IdentityHasher(@Value("${RELAYOPS_IDENTITY_HASH_KEY:relayops-local-demo-identity-key}") String key) {
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    public record Hashed(String hash, String masked, boolean autoLink) {
        static final Hashed NONE = new Hashed(null, null, false);
    }

    /** NFKC 후 공백 제거·소문자. `@` 1개·도메인 점 1개 이상이 아니면 없음. */
    public static String normalizeEmail(String raw) {
        if (raw == null) return null;
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        int at = value.indexOf('@');
        if (at <= 0 || at != value.lastIndexOf('@')) return null;
        String domain = value.substring(at + 1);
        if (!domain.contains(".") || domain.startsWith(".") || domain.endsWith(".")) return null;
        return value;
    }

    /** 숫자만, +82·82 접두는 0으로. 9~11자리가 아니면 없음. */
    public static String normalizePhone(String raw) {
        if (raw == null) return null;
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        boolean international = value.strip().startsWith("+");
        String digits = value.replaceAll("[^0-9]", "");
        if (international || digits.startsWith("82")) {
            if (digits.startsWith("82")) {
                digits = digits.substring(2);
                // "+82 (0)10…"처럼 국내 앞자리 0을 함께 적은 경우
                if (!digits.startsWith("0")) digits = "0" + digits;
            }
        }
        return digits.length() >= 9 && digits.length() <= 11 ? digits : null;
    }

    public static String normalizeName(String raw) {
        if (raw == null) return null;
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ");
        return value.isEmpty() ? null : value;
    }

    public Hashed email(String raw) {
        String value = normalizeEmail(raw);
        if (value == null) return Hashed.NONE;
        String local = value.substring(0, value.indexOf('@'));
        boolean placeholder = PLACEHOLDER_EMAIL_LOCALS.contains(local);
        return new Hashed(hmac("email:" + value), maskEmail(value), !placeholder);
    }

    public Hashed phone(String raw) {
        String value = normalizePhone(raw);
        if (value == null) return Hashed.NONE;
        boolean placeholder = value.chars().allMatch(c -> c == '0') || value.startsWith("050");
        return new Hashed(hmac("phone:" + value), maskPhone(value), !placeholder);
    }

    public Hashed name(String raw) {
        String value = normalizeName(raw);
        if (value == null) return Hashed.NONE;
        return new Hashed(hmac("name:" + value), maskName(value), false);
    }

    static String maskEmail(String normalized) {
        int at = normalized.indexOf('@');
        return normalized.charAt(0) + "*" + normalized.substring(at);
    }

    static String maskPhone(String digits) {
        String last = digits.substring(digits.length() - 4);
        return digits.substring(0, 3) + "-****-" + last;
    }

    /** "김민수" → "김*수", "김민" → "김*", 한 글자는 "*". */
    public static String maskName(String normalized) {
        int[] cps = normalized.codePoints().toArray();
        if (cps.length == 1) return "*";
        if (cps.length == 2) return new String(cps, 0, 1) + "*";
        return new String(cps, 0, 1) + "*".repeat(cps.length - 2) + new String(cps, cps.length - 1, 1);
    }

    private String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
