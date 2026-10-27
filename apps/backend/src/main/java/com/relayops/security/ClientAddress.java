package com.relayops.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * 로그인 실패 제한에 쓰는 클라이언트 주소. 기본은 연결한 쪽 주소(remoteAddr)만 쓴다. 입구(Caddy)·화면 서버(Next.js)처럼 우리가 둔 프록시 대역을
 * `relayops.auth.trusted-proxies`(CIDR 목록)에 적은 경우에만 X-Forwarded-For를 오른쪽부터 읽어 처음 나오는 신뢰 밖 주소를 쓴다.
 * 신뢰 대역 밖에서 온 요청의 X-Forwarded-For는 무시하므로 위조 머리글로 다른 사람 자리를 쓰거나 제한을 피하지 못한다.
 */
@Component
public class ClientAddress {
    record Cidr(byte[] network, int bits) {
        boolean contains(InetAddress address) {
            byte[] raw = address.getAddress();
            if (raw.length != network.length) return false;
            BigInteger mask = BigInteger.ONE.shiftLeft(raw.length * 8).subtract(BigInteger.ONE)
                    .xor(BigInteger.ONE.shiftLeft(raw.length * 8 - bits).subtract(BigInteger.ONE));
            return new BigInteger(1, raw).and(mask).equals(new BigInteger(1, network).and(mask));
        }
    }

    private final List<Cidr> trusted;

    public ClientAddress(@Value("${relayops.auth.trusted-proxies:}") String trustedProxies) {
        this.trusted = parse(trustedProxies);
    }

    static List<Cidr> parse(String value) {
        List<Cidr> out = new ArrayList<>();
        if (value == null) return out;
        for (String part : value.split(",")) {
            String cidr = part.trim();
            if (cidr.isEmpty()) continue;
            String[] pieces = cidr.split("/");
            InetAddress address = literal(pieces[0]);
            if (address == null) throw new IllegalArgumentException("relayops.auth.trusted-proxies에 주소가 아닌 값이 있습니다: " + cidr);
            int max = address.getAddress().length * 8;
            int bits = pieces.length > 1 ? Integer.parseInt(pieces[1]) : max;
            if (bits < 0 || bits > max) throw new IllegalArgumentException("relayops.auth.trusted-proxies의 대역 길이가 맞지 않습니다: " + cidr);
            out.add(new Cidr(address.getAddress(), bits));
        }
        return out;
    }

    /** 숫자 주소만 받는다(이름 조회를 하지 않음). */
    static InetAddress literal(String value) {
        String v = value.trim();
        if (v.startsWith("[") && v.endsWith("]")) v = v.substring(1, v.length() - 1);
        if (!v.matches("[0-9a-fA-F:.]+")) return null;
        try {
            return InetAddress.getByName(v);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    boolean trusted(String value) {
        InetAddress address = literal(value);
        return address != null && trusted.stream().anyMatch(c -> c.contains(address));
    }

    public String resolve(HttpServletRequest request) {
        return resolve(request.getRemoteAddr(), request.getHeaders("X-Forwarded-For") == null ? List.of()
                : java.util.Collections.list(request.getHeaders("X-Forwarded-For")));
    }

    String resolve(String remote, List<String> forwardedHeaders) {
        if (trusted.isEmpty() || !trusted(remote)) return remote;
        List<String> hops = new ArrayList<>();
        for (String header : forwardedHeaders) {
            for (String hop : header.split(",")) if (!hop.isBlank()) hops.add(hop.trim());
        }
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (literal(hop) == null) return remote; // 주소가 아닌 값이 끼어 있으면 믿지 않는다
            if (!trusted(hop)) return literal(hop).getHostAddress();
        }
        return remote;
    }
}
