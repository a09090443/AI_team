package com.zipe.aiteam.monitor;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/**
 * SSE 推送。事件在任務執行緒發布，這裡只放進有上限的佇列後立即返回，
 * 由單一背景執行緒送出：慢或斷線的瀏覽器不能拖慢任務。佇列滿時丟棄（前端每次收到事件都會重拉最新資料，漏一筆不影響正確性）。
 */
@Component
@ConditionalOnWebApplication
public class MonitorStream {
    private static final Logger log = LoggerFactory.getLogger(MonitorStream.class);
    static final int MAX_CLIENTS = 20;
    private static final long TIMEOUT_MS = 30 * 60 * 1000L;

    private final List<SseEmitter> clients = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(500), daemon("monitor-sse"), new ThreadPoolExecutor.DiscardPolicy());
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(daemon("monitor-sse-heartbeat"));

    public MonitorStream() {
        heartbeat.scheduleAtFixedRate(() -> sender.execute(() -> broadcast("ping", Map.of())), 20, 20, TimeUnit.SECONDS);
    }

    public SseEmitter open() {
        if (clients.size() >= MAX_CLIENTS) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "監控連線數已達上限");
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        clients.add(emitter);
        emitter.onCompletion(() -> clients.remove(emitter));
        emitter.onTimeout(() -> clients.remove(emitter));
        emitter.onError(e -> clients.remove(emitter));
        return emitter;
    }

    @EventListener
    public void onAudit(MonitorEvents.AuditAppended event) {
        sender.execute(() -> broadcast("audit", Map.of("taskId", String.valueOf(event.taskId()), "action", String.valueOf(event.action()))));
    }

    @EventListener
    public void onFlow(MonitorEvents.FlowSaved event) {
        sender.execute(() -> broadcast("flow", Map.of("taskId", String.valueOf(event.taskId()))));
    }

    int clientCount() { return clients.size(); }

    private void broadcast(String name, Map<String, String> data) {
        for (SseEmitter emitter : clients) {
            try { emitter.send(SseEmitter.event().name(name).data(data)); }
            catch (Exception e) {
                clients.remove(emitter);
                try { emitter.completeWithError(e); } catch (Exception ignored) { /* 已斷線 */ }
                log.debug("監控 SSE 連線中斷：{}", e.toString());
            }
        }
    }

    @PreDestroy
    void close() {
        heartbeat.shutdownNow();
        sender.shutdownNow();
        clients.forEach(SseEmitter::complete);
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> { Thread t = new Thread(runnable, name); t.setDaemon(true); return t; };
    }
}
