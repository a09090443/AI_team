package com.zipe.aiteam.slack;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.slack.api.model.event.AppMentionEvent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Dedicated loopback receiver. The reverse proxy exposes only /slack/events/{app_id}. */
final class SlackEvents implements AutoCloseable {
    interface Sink {
        void accept(String id, AppMentionEvent event, SlackNotifier.Identity role);
    }

    private static final int LIMIT = 1024 * 1024;
    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, Route> routes = new HashMap<>();
    private final Sink sink;
    private HttpServer server;
    private int port;

    private record Route(String app, String team, byte[] key, SlackNotifier.Identity role) {}

    SlackEvents(Sink sink) { this.sink = sink; }

    void add(String descriptor, SlackNotifier.Identity role) {
        if (!descriptor.matches("[1-9][0-9]{0,4}:A[A-Z0-9]+:T[A-Z0-9]+:[a-zA-Z0-9_-]{16,128}"))
            throw new IllegalArgumentException("Slack HTTP 角色設定格式錯誤");
        String[] fields = descriptor.split(":");
        int requested = Integer.parseInt(fields[0]);
        if (requested > 65535 || (port != 0 && requested != port))
            throw new IllegalArgumentException("同實例應使用相同的 Slack HTTP 連接埠");
        port = requested;
        Route route = new Route(fields[1], fields[2], fields[3].getBytes(UTF_8), role);
        if (routes.putIfAbsent("/slack/events/" + route.app, route) != null)
            throw new IllegalArgumentException("重複的 Slack App ID");
    }

    void start() throws IOException {
        if (routes.isEmpty()) return;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        server.createContext("/slack/events/", this::receive);
        server.start();
    }

    private void receive(HttpExchange request) throws IOException {
        try (request) {
            Route route = routes.get(request.getRequestURI().toString());
            if (route == null || !"POST".equals(request.getRequestMethod())) {
                request.sendResponseHeaders(404, -1);
                return;
            }
            byte[] body = request.getRequestBody().readNBytes(LIMIT + 1);
            if (body.length > LIMIT) {
                request.sendResponseHeaders(413, -1);
                return;
            }
            var headers = request.getRequestHeaders();
            if (!verified(route.key, headers.getFirst("X-Slack-Request-Timestamp"),
                    headers.getFirst("X-Slack-Signature"), body)) {
                request.sendResponseHeaders(401, -1);
                return;
            }
            String answer;
            try {
                var payload = mapper.readTree(body);
                String type = payload.path("type").asText();
                if ("url_verification".equals(type) && payload.path("challenge").isTextual()) {
                    answer = payload.get("challenge").textValue();
                } else {
                    var event = payload.path("event");
                    String id = payload.path("event_id").asText("");
                    if (!"event_callback".equals(type) || !route.app.equals(payload.path("api_app_id").asText())
                            || !route.team.equals(payload.path("team_id").asText())
                            || !"app_mention".equals(event.path("type").asText()) || id.isBlank()) {
                        request.sendResponseHeaders(403, -1);
                        return;
                    }
                    sink.accept(id, mapper.treeToValue(event, AppMentionEvent.class), route.role);
                    answer = "ok";
                }
            } catch (java.util.concurrent.RejectedExecutionException busy) {
                request.sendResponseHeaders(503, -1);
                return;
            } catch (IOException | RuntimeException invalid) {
                request.sendResponseHeaders(400, -1);
                return;
            }
            byte[] output = answer.getBytes(UTF_8);
            request.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            request.sendResponseHeaders(200, output.length);
            request.getResponseBody().write(output);
        }
    }

    private static boolean verified(byte[] key, String timestamp, String signature, byte[] body) {
        if (timestamp == null || !timestamp.matches("[0-9]{10}") || signature == null
                || Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) > 300) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(("v0:" + timestamp + ":").getBytes(UTF_8));
            String expected = "v0=" + HexFormat.of().formatHex(mac.doFinal(body));
            return MessageDigest.isEqual(expected.getBytes(UTF_8), signature.getBytes(UTF_8));
        } catch (GeneralSecurityException unavailable) {
            return false;
        }
    }

    public void close() {
        if (server != null) server.stop(0);
    }
}
