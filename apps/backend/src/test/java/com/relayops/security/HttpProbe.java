package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 실제 HTTP로 서버를 부르는 시험용 클라이언트. 세션 쿠키를 직접 들고 다녀서 쿠키 교체·폐기를 그대로 본다. */
final class HttpProbe {
    static final String SESSION_COOKIE = "RELAYOPS_SESSION";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String base;
    private final Map<String, String> cookies = new LinkedHashMap<>();

    HttpProbe(int port) {
        this.base = "http://127.0.0.1:" + port;
    }

    record Reply(int status, Map<String, List<String>> headers, String body) {
        JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (Exception e) {
                throw new AssertionError("JSON이 아닌 본문: " + body, e);
            }
        }

        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .flatMap(e -> e.getValue().stream()).findFirst().orElse(null);
        }

        List<String> setCookies() {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("set-cookie"))
                    .flatMap(e -> e.getValue().stream()).toList();
        }
    }

    String sessionCookie() {
        return cookies.get(SESSION_COOKIE);
    }

    void dropCookies() {
        cookies.clear();
    }

    void putCookie(String name, String value) {
        cookies.put(name, value);
    }

    Reply get(String path, String... headerPairs) {
        return send("GET", path, null, headerPairs);
    }

    Reply post(String path, Object body, String... headerPairs) {
        return send("POST", path, body, headerPairs);
    }

    Reply send(String method, String path, Object body, String... headerPairs) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
            String payload = body == null ? null : (body instanceof String s ? s : JSON.writeValueAsString(body));
            request.method(method, payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(payload));
            if (payload != null) request.header("Content-Type", "application/json");
            for (int i = 0; i + 1 < headerPairs.length; i += 2) request.header(headerPairs[i], headerPairs[i + 1]);
            if (!cookies.isEmpty()) {
                request.header("Cookie", String.join("; ", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList()));
            }
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            Reply reply = new Reply(response.statusCode(), response.headers().map(), response.body());
            for (String setCookie : reply.setCookies()) remember(setCookie);
            return reply;
        } catch (Exception e) {
            throw new AssertionError(method + " " + path + " 호출 실패", e);
        }
    }

    private void remember(String setCookie) {
        String first = setCookie.split(";", 2)[0];
        int eq = first.indexOf('=');
        String name = first.substring(0, eq).trim();
        String value = first.substring(eq + 1).trim();
        boolean expired = setCookie.toLowerCase().contains("max-age=0") || value.isEmpty();
        if (expired) cookies.remove(name);
        else cookies.put(name, value);
    }
}
