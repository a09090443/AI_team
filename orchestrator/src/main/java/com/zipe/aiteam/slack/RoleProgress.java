package com.zipe.aiteam.slack;

import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition.Role;
import com.zipe.aiteam.review.CompletionReview;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult;
import com.zipe.aiteam.task.Task;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** 只送出固定狀態與已查證的角色 mention，不接受模型文字或操作內容。 */
public final class RoleProgress implements AutoCloseable {
    private record ThreadKey(String channel, String thread, String task) {}
    private record Key(ThreadKey thread, String node, int visit, String account) {}
    private record Work(Key key, Role role, String label, boolean stage, boolean delegated, boolean main) {}
    private static final class Card {
        String ts, handoff = "", last;
        boolean switched;
        long started;
        int calls;
    }

    private final SlackNotifier slack;
    private final ScheduledThreadPoolExecutor queue = new ScheduledThreadPoolExecutor(1,
            Thread.ofVirtual().name("slack-role-progress").factory());
    private final Semaphore capacity = new Semaphore(512);
    // 僅由單一發送執行緒存取。時間戳和交接關係不跨程序恢復。
    private final Map<Key,Card> cards = bounded();
    private final Map<ThreadKey,Work> previous = bounded();
    private static <K,V> Map<K,V> bounded() {
        return new LinkedHashMap<>(128, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K,V> e) { return size() > 1024; }
        };
    }

    RoleProgress(SlackNotifier slack, long seconds) {
        this.slack = slack;
        long interval = Math.max(30, seconds);
        queue.scheduleWithFixedDelay(this::heartbeat, interval, interval, TimeUnit.SECONDS);
    }

    private final Map<Key,Work> active = new HashMap<>();
    void flush() throws Exception { queue.submit(() -> {}).get(5,TimeUnit.SECONDS); }

    void heartbeat() {
        active.forEach((key, work) -> {
            Card card = cards.get(key);
            if (card != null) send(work, card, "執行中，已過 " +
                    TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-card.started) + " 秒。");
        });
    }

    private boolean reserve(int slots) {
        if (!capacity.tryAcquire(slots)) {
            LoggerFactory.getLogger(RoleProgress.class).warn("角色通知佇列已滿，略過本次狀態。");
            return false;
        }
        return true;
    }

    private void enqueue(Runnable action) {
        try {
            queue.execute(() -> {
                try { action.run(); }
                catch (RuntimeException e) { failure(); }
                finally { capacity.release(); }
            });
        } catch (RejectedExecutionException ignored) { capacity.release(); }
    }

    private static void failure() {
        LoggerFactory.getLogger(RoleProgress.class).warn("角色進度未送達，保留原任務結果。");
    }

    private static Work work(SlackNotifier slack, Task task, FlowRun flow, String id, String kind) {
        if (slack == null || task == null || flow == null || flow.dialogue || flow.snapshot == null
                || flow instanceof com.zipe.aiteam.review.QuestionReplay) return null;
        var team = flow.snapshot.definition();
        var node = team.nodes().get(flow.node);
        if (node == null) return null;
        var fallback = node.protectedPathFallback();
        boolean delegated = fallback != null && id.equals(fallback.role());
        Role role = team.roles().get(delegated ? node.role() : id);
        boolean main=com.zipe.aiteam.agents.AgentPolicy.system(team,id);
        if (role == null || !main && !slack.independent(role)) return null;
        String label = switch (kind) {
            case "STAGE" -> SlackAudience.stageName(node);
            case "RULES" -> "實作前準備";
            case "OBSERVER" -> "獨立核對";
            case "LIVE_REVIEW" -> com.zipe.aiteam.agents.AgentPolicy.INSPECTOR.equals(id) && main ? "五問風險分析" : "執行中複核";
            case "EVIDENCE" -> "獨立補證";
            case "DISPATCH" -> "派工核對";
            case "CONSULT", "SUPPORT" -> "協作查證";
            default -> null;
        };
        if (label == null) return null;
        var thread = new ThreadKey(task.slackChannel(), task.slackThreadTs(), task.id());
        var key = new Key(thread, flow.node, flow.visits.getOrDefault(flow.node, 0), main?id:role.botTokenEnv());
        return new Work(key,role,main?role.name()+"｜"+label:label,kind.equals("STAGE"),delegated,main);
    }

    public static final class Call implements AutoCloseable {
        private RoleProgress owner;
        private Work work;
        private boolean closed, handedBack;
        private String status = "本次執行中斷，未確認結果。";
        public void returned(RuntimeResult result) {
            if (work == null) return;
            if (result == null || result.isError()) status = "本次執行受阻，尚未完成。";
            else if (result.structuredOutput() != null && Set.of("BLOCKED","FAIL","FAILED","REJECT","UNVERIFIED")
                    .contains(result.structuredOutput().path("verdict").asText(result.structuredOutput().path("execution_status").asText())))
                status = "已回報受阻或未通過，待流程確認。";
            else {
                handedBack = true;
                status = work.delegated ? "分段工作已回報，待核對後接續。" : "已交回結果，是否通過以後續核對為準。";
            }
        }
        @Override public void close() {
            if (owner != null && !closed) {
                closed = true;
                owner.enqueue(() -> owner.finish(work,status,handedBack));
            }
        }
    }

    public static Call begin(SlackNotifier slack, Task task, FlowRun flow, String role, String kind) {
        var call = new Call();
        try {
            call.work = work(slack,task,flow,role,kind);
            if (call.work != null) {
                var owner = slack.progress();
                // 開始與結束一起保留容量，避免滿載時留下永久執行中的卡片。
                if (owner == null || !owner.reserve(2)) return call;
                call.owner = owner;
                call.owner.enqueue(() -> call.owner.start(call.work));
            }
        } catch (RuntimeException e) { failure(); }
        return call;
    }

    private void start(Work work) {
        Card card = cards.computeIfAbsent(work.key, k -> new Card());
        if (++card.calls > 1) return;
        card.started = System.nanoTime();
        active.put(work.key,work);
        Work from = previous.get(work.key.thread);
        if (work.stage) previous.remove(work.key.thread);
        if (card.handoff.isEmpty() && from != null && !from.main && !from.key.account.equals(work.key.account)) {
            String mention = slack.mentionConfigured(from.role);
            if (mention != null && mention.matches("<@[UW][A-Z0-9]+>")) card.handoff = "接續 " + mention + " 的工作。";
        }
        card.switched |= work.delegated;
        send(work,card,"已開始。");
    }

    private void finish(Work work, String status, boolean handedBack) {
        Card card = cards.get(work.key);
        if (card == null || card.calls == 0 || --card.calls > 0) return;
        active.remove(work.key);
        if (work.stage && handedBack) previous.put(work.key.thread,work);
        send(work,card,status);
    }

    private void send(Work work, Card card, String status) {
        var thread = work.key.thread;
        String text = "任務 #" + thread.task + "｜" + work.label + "\n" + card.handoff
                + (card.switched ? "因檔案操作限制，已切換工具分段處理。" : "") + status;
        if (text.equals(card.last)) return;
        try {
            if (card.ts == null) {
                card.ts = work.main ? slack.post(SlackNotifier.Identity.SYSTEM,thread.channel,thread.thread,text) : slack.postConfigured(work.role,thread.channel,thread.thread,text);
                if (card.ts == null) return;
            } else if (work.main) {
                if (!slack.updateSystemProgress(thread.channel,card.ts,text)) return;
            } else if (!slack.updateConfigured(work.role,thread.channel,card.ts,text)) {
                if (card.calls > 0 || !slack.updateConfigured(work.role,thread.channel,card.ts,text)) return;
            }
            card.last = text;
        } catch (RuntimeException e) { failure(); }
    }

    /** 只有實際呼叫獨立核對者才標記結果。以 Java 採納決定為準。 */
    public static final class Review implements CompletionReview.Observer, AutoCloseable {
        private final SlackNotifier slack;
        private final Task task;
        private final FlowRun flow;
        private final CompletionReview.Observer observer;
        private Work inspector;
        private String status = "核對中斷，尚未確認結果。";
        public Review(SlackNotifier slack,Task task,FlowRun flow,CompletionReview.Observer observer) {
            this.slack=slack; this.task=task; this.flow=flow; this.observer=observer;
        }
        @Override public RuntimeResult inspect(String actor,String data) throws Exception {
            try { if (flow.snapshot.definition().systemAgents()==null || com.zipe.aiteam.agents.AgentPolicy.INSPECTOR.equals(actor)) inspector=work(slack,task,flow,actor,"OBSERVER"); }
            catch (RuntimeException e) { failure(); }
            return observer.inspect(actor,data);
        }
        public String decided(String block) {
            status = block == null ? "本段實作核對通過，後續驗收依流程進行。" : "核對受阻，本段尚未通過。";
            return block;
        }
        @Override public void close() {
            if (inspector == null) return;
            var progress = slack.progress();
            if (progress == null || !progress.reserve(1)) return;
            progress.enqueue(() -> {
                Card card = progress.cards.get(inspector.key);
                if (card != null && card.calls == 0) progress.send(inspector,card,status);
            });
        }
    }

    @Override public void close() { queue.shutdownNow(); }
}
