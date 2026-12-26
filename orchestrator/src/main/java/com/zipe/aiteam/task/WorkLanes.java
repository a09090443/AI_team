package com.zipe.aiteam.task;

import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition;
import com.zipe.aiteam.flow.TeamDefinition.Gate;
import com.zipe.aiteam.flow.TeamDefinition.Kind;
import com.zipe.aiteam.flow.TeamDefinition.Scope;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 多個任務同時執行時的通道與共用資源。
 *
 * 每個任務有自己的工作區，分析與寫程式可以同時進行；部署驗收環境與建置資源是同一份，由這裡輪流分配。
 * 判斷只看流程節點的契約（gate、scope、serviceTarget），不看專案名稱或需求文字。
 * 鎖以任務編號持有，同一任務重複取得不會卡住自己；{@link TaskOrchestrator} 在每一輪結束時一律釋放。
 * 取得順序固定為 DEPLOY、PUBLISH、BUILD：後兩者只在單一動作期間持有，持有時不會回頭等前面的，所以不會互等。
 */
public final class WorkLanes {
    public enum Lane { MAIN, READ }

    enum Resource {
        /** 從部署開始到驗收結束都要保留，否則驗收途中服務會被別的任務換掉。 */
        DEPLOY("部署驗收環境"),
        /** 推分支與開 PR。 */
        PUBLISH("發布通道"),
        /** 獨立驗證、基準驗證與驗收：每件上限 4 GB，且共用同一份套件快取。 */
        BUILD("建置與驗證資源");
        final String label;
        Resource(String label) { this.label = label; }
    }

    /** 等待資源時通知任務討論串；holder 為 null 代表在等記憶體。 */
    public interface Waiting { void on(Task task, String resource, String holder); }
    /** 把這一輪交回主通道；回傳 true 代表已交出，這一輪到此為止。 */
    public interface HandOff { boolean to(Task task, Runnable rerun); }

    /** 其他任務也在執行時，寫程式的階段開始前至少要有的可用記憶體。 */
    static final long MIN_FREE_MB = 3072;
    private static final int MAX_SLOTS = 4;

    private final int main, read;
    private final Waiting waiting;
    private final HandOff handOff;
    private final ThreadLocal<Lane> lane = ThreadLocal.withInitial(() -> Lane.MAIN);
    private final Map<Resource, String> holders = new EnumMap<>(Resource.class);
    private final Map<Resource, Deque<String>> queues = new EnumMap<>(Resource.class);
    /** 正在寫程式的任務；記憶體不足時只等它們與 BUILD 的持有者。 */
    private final Set<String> writers = new LinkedHashSet<>();
    LongSupplier freeMemoryMb = WorkLanes::availableMemoryMb;
    long pollMillis = 1000;

    public WorkLanes(int main, int read, Waiting waiting, HandOff handOff) {
        this.main = Math.clamp(main, 1, MAX_SLOTS);
        this.read = Math.clamp(read, 0, MAX_SLOTS);
        this.waiting = waiting;
        this.handOff = handOff;
        for (Resource r : Resource.values()) queues.put(r, new ArrayDeque<>());
    }

    /** 預設：一次一件，沒有唯讀通道。 */
    public static WorkLanes serial() { return new WorkLanes(1, 0, (task, resource, holder) -> {}, (task, rerun) -> false); }

    public int main() { return main; }
    public int read() { return read; }
    /** 目前執行緒之後的工作都屬於這條通道。 */
    public void enter(Lane value) { lane.set(value); }
    Lane lane() { return lane.get(); }

    /** 可從唯讀通道開始：還在流程入口，而且入口是不需要工作區的唯讀節點。 */
    static boolean startsReadOnly(FlowRun flow) {
        if (flow == null || flow.dialogue || flow.snapshot == null || flow.workspaceReady) return false;
        TeamDefinition team = flow.snapshot.definition();
        if (flow.node == null || !flow.node.equals(team.entry())) return false;
        var node = team.nodes().get(flow.node);
        return node != null && node.kind() == Kind.AGENT && node.scope() == Scope.READ_ONLY && !node.workspace();
    }

    private static boolean finished(FlowRun flow) {
        if ("end".equals(flow.node)) return true;
        var node = flow.snapshot.definition().nodes().get(flow.node);
        return node != null && node.kind() == Kind.END;
    }

    /**
     * 每一步開始前呼叫。唯讀通道遇到入口分流以外的工作就交回主通道（回傳 true，呼叫端結束這一輪）；
     * 主通道則依節點契約取得或釋放部署環境。stopped 代表任務被中止或中斷，此時不再等待，交回呼叫端照原流程停下。
     */
    public boolean yields(Task task, FlowRun flow, BooleanSupplier stopped, Runnable rerun) {
        if (flow.snapshot == null || flow.dialogue || main + read == 1) return false;
        if (lane() == Lane.READ && !startsReadOnly(flow) && !finished(flow))
            return !stopped.getAsBoolean() && handOff.to(task, rerun);
        var node = flow.snapshot.definition().nodes().get(flow.node);
        if (node == null || main == 1) return false;
        boolean target = flow.snapshot.definition().project().serviceTarget() != null;
        boolean writes = node.scope() == Scope.WORKSPACE;
        // 上一個寫程式的階段已結束。要先離開再等部署環境，否則會與「持有部署環境、在等記憶體」的任務互等。
        leaveWriter(task.id());
        if (target && (node.gate() == Gate.SERVICE || node.gate() == Gate.VERIFICATION)) acquire(Resource.DEPLOY, task, stopped);
        // 回到寫程式或已進入審查：這一版不再需要沙箱；之後若要驗收，會先核對部署是否被取代。
        else if (writes || node.gate() == Gate.REVIEW) release(Resource.DEPLOY, task.id());
        if (writes) admitWriter(task, stopped);
        return false;
    }

    /** 執行期間獨占建置與驗證資源。 */
    public <T> T build(Task task, BooleanSupplier stopped, Callable<T> action) throws Exception {
        return holding(Resource.BUILD, task, stopped, action);
    }

    /** needed 為 false 時直接執行；讓呼叫端不必依節點種類分支。 */
    public <T> T build(boolean needed, Task task, BooleanSupplier stopped, Callable<T> action) throws Exception {
        return needed ? build(task, stopped, action) : action.call();
    }

    /** 執行期間保留部署環境；角色對話的服務修復也會動到沙箱。 */
    public <T> T deploying(Task task, BooleanSupplier stopped, java.util.function.Supplier<T> action) {
        try { return holding(Resource.DEPLOY, task, stopped, action::get); }
        catch (RuntimeException e) { throw e; }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** 推分支、開 PR 一次一件。回傳 false 代表等待時任務已停止、沒有發布，由呼叫端決定停在哪個狀態。 */
    public boolean publishing(Task task, BooleanSupplier stopped, Runnable action) {
        boolean free = main == 1 || holds(Resource.PUBLISH, task.id());
        if (!free && !acquire(Resource.PUBLISH, task, stopped)) return false;
        try { action.run(); return true; }
        finally { if (!free) release(Resource.PUBLISH, task.id()); }
    }

    /** 同一任務已持有時不重複取得，也不提前釋放。一次一件時沒有競爭，直接執行。 */
    private <T> T holding(Resource resource, Task task, BooleanSupplier stopped, Callable<T> action) throws Exception {
        if (main == 1 || holds(resource, task.id())) return action.call();
        if (!acquire(resource, task, stopped))
            throw new IllegalStateException("等待" + resource.label + "時任務已停止，本次沒有執行");
        try { return action.call(); }
        finally { release(resource, task.id()); }
    }

    private synchronized boolean holds(Resource resource, String id) { return id.equals(holders.get(resource)); }

    /** 先到先得。回傳 false 代表等待期間任務已停止，沒有取得。 */
    boolean acquire(Resource resource, Task task, BooleanSupplier stopped) {
        String id = task.id(), holder;
        synchronized (this) {
            if (id.equals(holders.get(resource))) return true;
            queues.get(resource).addLast(id);
            if (grant(resource, id)) return true;
            holder = holders.get(resource);
        }
        boolean granted = false;
        try {
            waiting.on(task, resource.label, holder);
            // 停止狀態要查資料庫，放在鎖外查。
            while (!stopped.getAsBoolean()) {
                synchronized (this) {
                    if (grant(resource, id)) return granted = true;
                    pause();
                }
            }
            return false;
        } finally {
            if (!granted) synchronized (this) { queues.get(resource).remove(id); notifyAll(); }
        }
    }

    private boolean grant(Resource resource, String id) {
        var queue = queues.get(resource);
        if (holders.containsKey(resource) || !id.equals(queue.peekFirst())) return false;
        queue.removeFirst();
        holders.put(resource, id);
        return true;
    }

    private synchronized void release(Resource resource, String id) {
        if (holders.remove(resource, id)) notifyAll();
    }

    /** 一輪結束（完成、等人、等額度或出錯）時釋放這個任務持有的一切。 */
    synchronized void releaseAll(String id) {
        holders.values().removeIf(id::equals);
        writers.remove(id);
        notifyAll();
    }

    /** 別的任務正在寫程式或建置、而可用記憶體不足時先等；沒有別人在跑就不等，避免單一任務被自己的上限卡住。 */
    private void admitWriter(Task task, BooleanSupplier stopped) {
        boolean told = false;
        while (true) {
            synchronized (this) {
                if (writers.contains(task.id())) return;
                boolean others = !writers.isEmpty() || holders.containsKey(Resource.BUILD);
                if (!others || freeMemoryMb.getAsLong() >= MIN_FREE_MB) { writers.add(task.id()); return; }
            }
            if (stopped.getAsBoolean()) return;
            if (!told) { waiting.on(task, "足夠的記憶體", null); told = true; }
            synchronized (this) { pause(); }
        }
    }

    private synchronized void leaveWriter(String id) { if (writers.remove(id)) notifyAll(); }

    /** 呼叫端須持有本物件的鎖。 */
    private void pause() {
        try { wait(pollMillis); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待共用資源時服務停止，保留現場", e);
        }
    }

    /** 非 Linux 或讀不到時不以記憶體擋工作。 */
    private static long availableMemoryMb() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo")))
                if (line.startsWith("MemAvailable:")) return Long.parseLong(line.replaceAll("\\D", "")) / 1024;
        } catch (Exception unavailable) { return Long.MAX_VALUE; }
        return Long.MAX_VALUE;
    }
}
