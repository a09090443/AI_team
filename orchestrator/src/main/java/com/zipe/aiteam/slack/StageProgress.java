package com.zipe.aiteam.slack;

import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.task.TaipeiTime;
import com.zipe.aiteam.store.TaskStore;
import java.time.Instant;
import java.util.concurrent.*;

/** 系統觀察的階段心跳；不將等待時間當成產品完成進度。 */
public final class StageProgress implements AutoCloseable {
    private final SlackNotifier slack;
    private final TaskStore store;
    private final Task task;
    private final String label;
    /** 執行中是否附「中斷這一輪」按鈕；只有流程引擎能接住中斷的階段才開。 */
    private final boolean interruptible;
    private final long started = System.nanoTime();
    private final ScheduledExecutorService scheduler;
    private String messageTs;
    private boolean closed;
    private String recentTs;

    /** Keep the original status card and a single recent control per active stage. */
    public static StageProgress stage(SlackNotifier slack, TaskStore store, Task task, String label, long seconds) {
        var progress=new StageProgress(slack,store,task,label,seconds,true);
        if (!progress.closed && task.statusMessageTs()!=null) {
            String text="任務 #"+task.id()+"｜"+label+" 進行中";
            progress.recentTs=slack.post(SlackNotifier.Identity.SYSTEM,task.slackChannel(),task.slackThreadTs(),
                    text,SlackBlocks.progressBlocks(task.id(),text));
        }
        return progress;
    }

    public StageProgress(SlackNotifier slack, TaskStore store, Task task, String label, long seconds) {
        this(slack, store, task, label, seconds, false);
    }

    public StageProgress(SlackNotifier slack, TaskStore store, Task task, String label, long seconds, boolean interruptible) {
        this.slack = slack; this.store = store; this.task = task; this.label = label;
        this.messageTs = task.statusMessageTs(); this.interruptible = interruptible;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "stage-progress-" + task.id());
            thread.setDaemon(true); return thread;
        });
        tick();
        if (!closed) scheduler.scheduleWithFixedDelay(this::tick, Math.max(30, seconds), Math.max(30, seconds), TimeUnit.SECONDS);
    }

    synchronized void tick() {
        if (closed || slack == null || store == null) return;
        try {
            var current = store.find(task.id());
            if (current.isEmpty() || !current.get().state().isRunning()) {
                close(); return;
            }
            publish("進行中，尚未核實完成。" + (interruptible ? " 中斷本輪後任務不會被中止。" : ""), interruptible);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(StageProgress.class).warn("任務 {} 定期回報失敗：{}",
                    task.id(), e.getClass().getSimpleName());
        }
    }

    private void publish(String status, boolean withInterrupt) {
        String text = "任務 #" + task.id() + "｜" + label + "\n" + status
                + "\n本次階段耗時：" + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)
                + " 秒\n狀態更新時間：" + TaipeiTime.seconds(Instant.now());
        // 結束時以 null blocks 更新，按鈕隨之消失，避免之後誤按到舊訊息。
        var blocks = withInterrupt ? SlackBlocks.progressBlocks(task.id(), text) : null;
        if (messageTs == null) messageTs = blocks == null
                ? slack.post(SlackNotifier.Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text)
                : slack.post(SlackNotifier.Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text, blocks);
        else slack.update(SlackNotifier.Identity.SYSTEM, task.slackChannel(), messageTs, text, blocks);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        scheduler.shutdownNow();
        try {
            if (recentTs!=null) slack.update(SlackNotifier.Identity.SYSTEM,task.slackChannel(),recentTs,
                    "任務 #"+task.id()+"｜本輪執行已結束，結果請見後續通知。",null);
            if (slack != null && messageTs != null && (task.statusMessageTs() == null
                    || store.find(task.id()).map(t -> t.state().isRunning()).orElse(false))) {
                publish("正在確認本階段結果。", false);
            }
        } catch (Exception ignored) { /* 通知失敗不得蓋掉原本執行結果。 */ }
    }
}
