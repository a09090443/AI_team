package com.zipe.aiteam.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamCatalog;
import com.zipe.aiteam.flow.TeamDefinition;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;

/** 通道與共用資源：部署到驗收獨占、建置一次一件、等待可中止、一次一件時完全不介入。 */
class WorkLanesTest {
    @TempDir Path tmp;
    final List<String> notices = new CopyOnWriteArrayList<>();
    final AtomicInteger handed = new AtomicInteger();

    WorkLanes lanes(int main, int read) {
        var lanes = new WorkLanes(main, read, (t, r, h) -> notices.add(t.id() + ":" + r + ":" + h),
                (t, rerun) -> { handed.incrementAndGet(); return true; });
        lanes.pollMillis = 10;
        lanes.freeMemoryMb = () -> Long.MAX_VALUE;
        return lanes;
    }
    static Task task(String id) { return new Task(id, "c", "t" + id, "u", "需求"); }

    FlowRun flow(String file, String node, boolean target) throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        var snapshot = TeamCatalog.load(Path.of("teams/" + file), key -> tmp.resolve("repo").toString());
        var json = new ObjectMapper();
        ObjectNode def = json.valueToTree(snapshot.definition());
        ObjectNode project = (ObjectNode) def.path("project");
        if (!target) project.remove("serviceTarget");
        else if (!project.hasNonNull("serviceTarget"))
            project.set("serviceTarget", json.readTree("{\"name\":\"box\",\"checks\":{\"start\":\"service-start\"}}"));
        var flow = new FlowRun(new TeamDefinition.Snapshot("r", json.treeToValue(def, TeamDefinition.class), snapshot.repository(), snapshot.assets()));
        flow.node = node;
        return flow;
    }
    boolean yields(WorkLanes lanes, Task task, FlowRun flow) { return lanes.yields(task, flow, () -> false, () -> {}); }

    @Test void onlyTheReadOnlyEntryOfAnyTeamMayStartOnTheReadLane() throws Exception {
        for (String file : List.of("node-web.json", "gradle-fullstack.json", "maven-library.json", "node-web-dynamic.json")) {
            assertThat(WorkLanes.startsReadOnly(flow(file, "intake", false))).as(file).isTrue();
            assertThat(WorkLanes.startsReadOnly(flow(file, "triage", false))).as(file).isFalse();
        }
        assertThat(WorkLanes.startsReadOnly(flow("node-web.json", "implementation", false))).isFalse();
        var dialogue = flow("node-web.json", "intake", false); dialogue.dialogue = true;
        assertThat(WorkLanes.startsReadOnly(dialogue)).as("角色對話可能修復服務，不走唯讀通道").isFalse();
    }

    @Test void readLaneFinishesQuestionsButHandsDevelopmentBack() throws Exception {
        var lanes = lanes(1, 1); lanes.enter(WorkLanes.Lane.READ);
        assertThat(yields(lanes, task("1"), flow("node-web.json", "intake", false))).isFalse();
        assertThat(yields(lanes, task("1"), flow("node-web.json", "end", false))).isFalse();
        assertThat(handed).hasValue(0);
        assertThat(yields(lanes, task("1"), flow("node-web.json", "plan", false))).isTrue();
        assertThat(handed).hasValue(1);
        assertThat(lanes.yields(task("1"), flow("node-web.json", "plan", false), () -> true, () -> {}))
                .as("已要求中斷時交回原流程停下，不重新排隊").isFalse();
        assertThat(handed).hasValue(1);
    }

    @Test void deploymentStaysReservedUntilVerificationIsOver() throws Exception {
        var lanes = lanes(2, 0);
        Task a = task("1"), b = task("2");
        yields(lanes, a, flow("gradle-fullstack.json", "deploy", true));
        var entered = new CompletableFuture<Void>();
        var deploy = flow("gradle-fullstack.json", "deploy", true);
        Thread other = Thread.startVirtualThread(() -> { yields(lanes, b, deploy); entered.complete(null); });
        yields(lanes, a, flow("gradle-fullstack.json", "verification", true));
        yields(lanes, a, flow("gradle-fullstack.json", "triage", true));
        assertThatThrownBy(() -> entered.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        assertThat(notices).containsExactly("2:部署驗收環境:1");
        yields(lanes, a, flow("gradle-fullstack.json", "review", true));
        entered.get(2, TimeUnit.SECONDS); other.join();
    }

    @Test void codingRunsTogetherAndProjectsWithoutATargetNeverWaitForDeployment() throws Exception {
        var lanes = lanes(2, 0);
        for (String id : List.of("1", "2")) {
            assertThat(yields(lanes, task(id), flow("node-web.json", "implementation", false))).isFalse();
            assertThat(yields(lanes, task(id), flow("node-web.json", "verification", false))).isFalse();
        }
        assertThat(notices).isEmpty();
    }

    @Test void endingARoundFreesEverythingForTheNextTask() throws Exception {
        var lanes = lanes(2, 0);
        var deploy = flow("gradle-fullstack.json", "deploy", true);
        yields(lanes, task("1"), deploy);
        lanes.releaseAll("1");
        yields(lanes, task("2"), deploy);
        assertThat(notices).isEmpty();
    }

    @Test void abortedWaiterLeavesTheQueueAndDoesNotRun() throws Exception {
        var lanes = lanes(2, 0);
        var stopped = new AtomicBoolean(); var ran = new AtomicBoolean();
        var hold = new CountDownLatch(1); var held = new CountDownLatch(1);
        Thread holder = Thread.startVirtualThread(() -> build(lanes, "1", () -> false, () -> { held.countDown(); hold.await(); return null; }));
        held.await();
        var failure = new CompletableFuture<Throwable>();
        Thread waiter = Thread.startVirtualThread(() -> {
            try { lanes.build(task("2"), stopped::get, () -> { ran.set(true); return null; }); failure.complete(null); }
            catch (Exception e) { failure.complete(e); }
        });
        stopped.set(true);
        assertThat(failure.get(2, TimeUnit.SECONDS)).hasMessageContaining("任務已停止");
        hold.countDown(); holder.join(); waiter.join();
        assertThat(ran).isFalse();
        assertThat(lanes.<String>build(task("3"), () -> false, () -> "ok")).isEqualTo("ok");
    }
    private void build(WorkLanes lanes, String id, java.util.function.BooleanSupplier stopped, Callable<Object> action) {
        try { lanes.build(task(id), stopped, action); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void buildsNeverOverlapAndANestedBuildDoesNotDeadlock() throws Exception {
        var lanes = lanes(4, 0);
        var now = new AtomicInteger(); var most = new AtomicInteger();
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 20; i++) {
            String id = String.valueOf(i);
            threads.add(Thread.startVirtualThread(() -> build(lanes, id, () -> false, () -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                Task same = task(id);
                lanes.build(same, () -> false, () -> { Thread.sleep(2); return null; });
                most.accumulateAndGet(now.get(), Math::max);
                now.decrementAndGet();
                return null;
            })));
        }
        for (Thread t : threads) assertThat(t.join(java.time.Duration.ofSeconds(10))).isTrue();
        assertThat(most).hasValue(1);
    }

    @Test void publishingIsOneAtATimeAndAStoppedTaskIsNotPublished() throws Exception {
        var lanes = lanes(2, 0);
        var hold = new CountDownLatch(1); var held = new CountDownLatch(1); var published = new CopyOnWriteArrayList<String>();
        Thread first = Thread.startVirtualThread(() -> lanes.publishing(task("1"), () -> false, () -> {
            held.countDown();
            try { hold.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            published.add("1");
        }));
        held.await();
        assertThat(lanes.publishing(task("2"), () -> true, () -> published.add("2"))).as("呼叫端要知道沒有發布").isFalse();
        Thread third = Thread.startVirtualThread(() -> lanes.publishing(task("3"), () -> false, () -> published.add("3")));
        hold.countDown(); first.join(); third.join();
        assertThat(published).containsExactly("1", "3");
    }

    @Test void secondWriterWaitsForMemoryButASingleTaskIsNeverBlocked() throws Exception {
        var lanes = lanes(2, 0);
        var free = new AtomicLong(100);
        lanes.freeMemoryMb = free::get;
        var coding = flow("node-web.json", "implementation", false);
        yields(lanes, task("1"), coding);
        var entered = new CompletableFuture<Void>();
        Thread.startVirtualThread(() -> { yields(lanes, task("2"), coding); entered.complete(null); });
        assertThatThrownBy(() -> entered.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        free.set(WorkLanes.MIN_FREE_MB);
        entered.get(2, TimeUnit.SECONDS);
        assertThat(notices).containsExactly("2:足夠的記憶體:null");
    }

    @Test void waitingForDeploymentDoesNotBlockTheHolderThatWaitsForMemory() throws Exception {
        var lanes = lanes(2, 0);
        lanes.freeMemoryMb = () -> 100;
        var coding = flow("gradle-fullstack.json", "implementation", true);
        var verifying = flow("gradle-fullstack.json", "verification", true);
        var deploying = flow("gradle-fullstack.json", "deploy", true);
        yields(lanes, task("2"), coding);
        yields(lanes, task("1"), verifying);
        var second = new CompletableFuture<Void>(); var first = new CompletableFuture<Void>();
        Thread.startVirtualThread(() -> { yields(lanes, task("2"), deploying); second.complete(null); });
        Thread.startVirtualThread(() -> { yields(lanes, task("1"), coding); first.complete(null); });
        first.get(2, TimeUnit.SECONDS);
        lanes.releaseAll("1");
        second.get(2, TimeUnit.SECONDS);
    }

    @Test void serialSettingsNeverReserveOrWait() throws Exception {
        var lanes = lanes(1, 0);
        var deploy = flow("gradle-fullstack.json", "deploy", true);
        for (String id : List.of("1", "2")) assertThat(yields(lanes, task(id), deploy)).isFalse();
        assertThat(lanes.<Integer>build(task("1"), () -> true, () -> 1)).isEqualTo(1);
        assertThat(notices).isEmpty();
    }

    @Test void deploymentIsReplacedOnlyByALaterChangeFromAnotherTask() throws Exception {
        assertThat(DeploymentLedger.replacedReason(tmp, "box", 100, "1")).isNull();
        job("1", "start", "box", 200, ""); job("2", "start", "box", 90, ""); job("2", "health", "box", 200, "");
        job("2", "start", "other", 200, ""); job("2", "exec", "box", 200, "generation");
        assertThat(DeploymentLedger.replacedReason(tmp, "box", 100, "1")).isNull();
        job("2", "start", "box", 101, "");
        assertThat(DeploymentLedger.replacedReason(tmp, "box", 100, "1")).contains("任務 #2", "重新執行 start");
        assertThat(DeploymentLedger.replacedReason(tmp, "box", 101, "1")).isNull();
    }
    private void job(String task, String action, String target, long updated, String generation) throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        Path dir = Files.createDirectories(tmp.resolve("operation-jobs").resolve(task));
        Files.writeString(dir.resolve(id + ".json"), new ObjectMapper().createObjectNode().put("id", id).put("action", action)
                .put("target", target).put("updated", updated).put("deployment_generation", generation).toString());
    }
}
