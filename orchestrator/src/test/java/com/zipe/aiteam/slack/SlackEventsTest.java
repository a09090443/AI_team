package com.zipe.aiteam.slack;

import org.junit.jupiter.api.Test;
import com.slack.api.bolt.socket_mode.SocketModeApp;
import com.slack.api.socket_mode.SocketModeClient;
import static org.mockito.Mockito.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

class SlackEventsTest {
    @Test void readinessRequiresMainAndEveryEnabledRole() {
        var main = mock(SocketModeApp.class);
        var role = mock(SocketModeApp.class);
        var client = mock(SocketModeClient.class);
        var roleClient = mock(SocketModeClient.class);
        when(main.getClient()).thenReturn(client);
        when(role.getClient()).thenReturn(roleClient);
        assertThat(SlackListener.socketsReady(main, java.util.List.of())).isFalse();
        when(client.verifyConnection()).thenReturn(true);
        assertThat(SlackListener.socketsReady(main, java.util.List.of())).isTrue();
        assertThat(SlackListener.socketsReady(main, java.util.List.of(role))).isFalse();
        when(roleClient.verifyConnection()).thenReturn(true);
        assertThat(SlackListener.socketsReady(main, java.util.List.of(role))).isTrue();
    }

    private static final String SECRET = "test-only-secret-123";
    private int port;
    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> post(String path, String body, long age, String key) throws Exception {
        long time = Instant.now().getEpochSecond() - age;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(UTF_8), "HmacSHA256"));
        String sig = HexFormat.of().formatHex(mac.doFinal(("v0:" + time + ":" + body).getBytes(UTF_8)));
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/slack/events/" + path))
                .header("X-Slack-Request-Timestamp", Long.toString(time))
                .header("X-Slack-Signature", "v0=" + sig)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test void signedChallengeAndMentionRespectRoleTeamAndFreshness() throws Exception {
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        var count = new AtomicInteger();
        try (var events = new SlackEvents((id, event, role) -> {
            assertThat(role).isEqualTo(SlackNotifier.Identity.QA);
            assertThat(event.getThreadTs()).isEqualTo("123.1");
            assertThat(event.getText()).isEqualTo("<@U1> 測試");
            assertThat(id).isEqualTo("Ev1");
            count.incrementAndGet();
        })) {
            events.add(port + ":A1:T1:" + SECRET, SlackNotifier.Identity.QA);
            assertThatThrownBy(() -> events.add(port + ":A1:T1:" + SECRET, SlackNotifier.Identity.PM))
                    .isInstanceOf(IllegalArgumentException.class);
            events.start();
            String challenge = """
                    {"type":"url_verification","challenge":"test-value"}""";
            String body = """
                    {"type":"event_callback","event_id":"Ev1","api_app_id":"A1","team_id":"T1",
                     "event":{"type":"app_mention","thread_ts":"123.1","text":"<@U1> 測試"}}""";
            assertThat(post("A1", challenge, 0, SECRET).body()).isEqualTo("test-value");
            assertThat(post("A1", body, 301, SECRET).statusCode()).isEqualTo(401);
            assertThat(post("A1", body, 0, "wrong").statusCode()).isEqualTo(401);
            assertThat(post("A2", body, 0, SECRET).statusCode()).isEqualTo(404);
            assertThat(post("A1", body.replace("A1","A2"), 0, SECRET).statusCode()).isEqualTo(403);
            assertThat(post("A1", body.replace("T1","T2"), 0, SECRET).statusCode()).isEqualTo(403);
            assertThat(post("A1", body, 0, SECRET).statusCode()).isEqualTo(200);
            assertThat(count.get()).isOne();
        }
    }
}
