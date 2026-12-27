package com.relayops.ddaiga;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 사이트(뛰다가 아메리카노) 연결 주소를 부르는 HTTP 클라이언트(설계서 2부 10장 "두 서버 사이의 약속"). 머리글 `Authorization: Bearer <비밀값>`.
 * 비밀값은 로그·예외 메시지에 넣지 않는다. 응답이 없으면(연결 실패·시간 초과) IOException, 응답이 오면 상태와 본문을 돌려준다.
 */
@Component
public class DdaigaSiteClient {
    public record Reply(int status, String body) {}

    private final String baseUrl;
    private final String secret;
    private final Duration timeout;
    private final HttpClient http;

    public DdaigaSiteClient(@Value("${relayops.ddaiga.sync-url:}") String baseUrl,
                            @Value("${relayops.ddaiga.sync-secret:}") String secret,
                            @Value("${relayops.ddaiga.timeout:PT20S}") Duration timeout) {
        String trimmed = baseUrl == null ? "" : baseUrl.strip();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        this.baseUrl = trimmed;
        this.secret = secret == null ? "" : secret.strip();
        this.timeout = timeout;
        // 리다이렉트를 따라가지 않는다(비밀값 머리글이 다른 주소로 가지 않게). 3xx는 그 항목을 멈추는 응답으로 다룬다.
        // HTTP/1.1로 고정한다. 기본값(HTTP/2)은 http 주소에서 업그레이드 머리글을 붙이는데 사이트의 Next 서버는 그 요청의 연결을 끊는다.
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 주소와 비밀값이 둘 다 있을 때만 연결을 켠다. */
    public boolean configured() {
        return !baseUrl.isEmpty() && !secret.isEmpty();
    }

    public Reply fetch(String after, int limit) throws IOException {
        StringBuilder uri = new StringBuilder(baseUrl).append("/api/contact/sync?limit=").append(limit);
        if (after != null) uri.append("&after=").append(URLEncoder.encode(after, StandardCharsets.UTF_8));
        return send(HttpRequest.newBuilder(URI.create(uri.toString())).GET());
    }

    public Reply postReply(String json) throws IOException {
        return post("/api/contact/sync/replies", json);
    }

    public Reply postLabel(String json) throws IOException {
        return post("/api/contact/sync/labels", json);
    }

    private Reply post(String path, String json) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)));
    }

    private Reply send(HttpRequest.Builder request) throws IOException {
        HttpRequest built = request.timeout(timeout).header("Authorization", "Bearer " + secret).header("Accept", "application/json").build();
        try {
            HttpResponse<String> response = http.send(built, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Reply(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } catch (IllegalArgumentException badUri) {
            throw new IOException("invalid sync url");
        }
    }
}
