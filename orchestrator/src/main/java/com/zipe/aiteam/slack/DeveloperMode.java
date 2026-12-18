package com.zipe.aiteam.slack;

import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.request.chat.ChatPostEphemeralRequest;
import com.zipe.aiteam.config.AiTeamProperties;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

/** 訂閱只存在這個實例。每次重新開啟都換一個識別物件，丟棄舊佇列。 */
final class DeveloperMode {
    private record Recipient(String channel, String user) {}
    private final ConcurrentMap<Recipient,Object> subscriptions = new ConcurrentHashMap<>();
    private final AiTeamProperties props;
    private final Supplier<MethodsClient> client;
    private final Executor queue;

    DeveloperMode(AiTeamProperties props, Supplier<MethodsClient> client, Executor queue) {
        this.props = props;
        this.client = client;
        this.queue = queue;
    }

    private boolean allowed(Recipient r) {
        String channel = props.channelId();
        return r.channel() != null && !r.channel().isBlank() && r.user() != null
                && props.allowedUsers().contains(r.user())
                && (channel == null || channel.isBlank() || channel.equals(r.channel()));
    }

    void command(String channel, String user, String thread, String option) {
        var recipient = new Recipient(channel, user);
        if (!allowed(recipient)) return;
        switch (option) {
            case "開啟" -> subscriptions.computeIfAbsent(recipient, ignored -> new Object());
            case "關閉" -> subscriptions.remove(recipient);
            case "", "狀態" -> { }
            default -> {
                send(recipient, thread, "請使用「開發者模式 開啟」、「開發者模式 關閉」或「開發者模式 狀態」。");
                return;
            }
        }
        send(recipient, thread, subscriptions.containsKey(recipient)
                ? "已開啟開發者模式。本頻道的額外統計只有你看得到，服務重啟後關閉。"
                : "本頻道的個人開發者模式已關閉。");
    }

    void progress(String channel, String thread, Supplier<String> summary) {
        if (subscriptions.isEmpty() || thread == null || thread.isBlank()) return;
        subscriptions.forEach((recipient, generation) -> {
            if (!recipient.channel().equals(channel)) return;
            String text = summary.get();
            queue.execute(() -> {
                if (subscriptions.get(recipient) == generation && allowed(recipient)) send(recipient, thread, text);
            });
        });
    }

    private void send(Recipient recipient, String thread, String text) {
        try {
            var request = ChatPostEphemeralRequest.builder().channel(recipient.channel()).user(recipient.user())
                    .threadTs(thread).text(SlackAudience.outbound(text)).build();
            if (client.get().chatPostEphemeral(request).isOk()) return;
        } catch (Exception ignored) {
            // 不轉貼、不記錄 SDK 回應或例外內容。
        }
        LoggerFactory.getLogger(DeveloperMode.class).warn("個人模式通知未送達");
    }
}
