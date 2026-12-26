package com.zipe.aiteam.task;

import com.zipe.aiteam.agent.StageRunner;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.publish.PullRequestPublisher;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.slack.SlackNotifier;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真正的工作執行緒：唯讀通道不被長工作擋住、同一工作區不並行、回收不碰執行中的任務。 */
class ParallelQueueTest {
    @TempDir Path tmp;
    TaskStore store;
    TaskOrchestrator app;
    TeamDefinition.Snapshot snapshot;
    final SlackNotifier slack = mock(SlackNotifier.class);
    final AiTeamProperties props = mock(AiTeamProperties.class);
    final WorkspaceManager workspaces = mock(WorkspaceManager.class);
    final CountDownLatch release = new CountDownLatch(1);

    void start(int main, int read) throws Exception {
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + tmp.resolve("test.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        store = new TaskStore(new JdbcTemplate(ds));
        when(props.maxConcurrency()).thenReturn(1); when(props.logsPath()).thenReturn(tmp);
        when(props.parallelTasks()).thenReturn(main); when(props.readOnlySlots()).thenReturn(read);
        app = new TaskOrchestrator(props, mock(StageRunner.class), slack, store, mock(AuditLog.class),
                mock(ExecutionSandbox.class), workspaces, mock(PullRequestPublisher.class));
        ReflectionTestUtils.setField(app, "flowEngine", mock(FlowEngine.class));
        Files.createDirectories(tmp.resolve("repo/.git"));
        snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("repo").toString());
    }
    @AfterEach void close() { release.countDown(); app.shutdown(); }

    Task task(String id, String node, String dialogueParent) {
        Task t = new Task(id, "c", "t" + id, "u", "需求"); store.save(t);
        var flow = new FlowRun(snapshot); flow.node = node;
        flow.dialogue = dialogueParent != null; flow.parentId = dialogueParent;
        store.saveFlow(id, flow);
        return t;
    }
    CountDownLatch longJob(Task t) {
        var entered = new CountDownLatch(1);
        app.enqueue(new TaskOrchestrator.QueuedTask(t, () -> { entered.countDown(); await(release); }));
        return entered;
    }
    static void await(CountDownLatch latch) {
        try { latch.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Test void questionIsAnsweredWhileALongJobHoldsTheMainLane() throws Exception {
        start(1, 1);
        // 基準驗證沒有流程快照，只能走主通道。
        assertThat(longJob(new Task("0", "c", "t0", "u", "基準驗證")).await(3, TimeUnit.SECONDS)).isTrue();
        Task development = task("10", "implementation", null);
        var developed = longJob(development);
        assertThat(longJob(task("11", "intake", null)).await(3, TimeUnit.SECONDS)).as("問答不等主通道").isTrue();
        assertThat(developed.await(200, TimeUnit.MILLISECONDS)).as("開發工作仍依序").isFalse();
        verify(slack).post(eq(Identity.SYSTEM), eq("c"), eq("t11"), contains("將同時開始執行"));
        assertThat(app.cancelQueued(development, "u")).isTrue();
    }

    @Test void twoDevelopmentTasksRunTogetherAndTheThirdWaits() throws Exception {
        start(2, 0);
        assertThat(longJob(task("20", "implementation", null)).await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(longJob(task("21", "implementation", null)).await(3, TimeUnit.SECONDS)).isTrue();
        var third = longJob(task("22", "implementation", null));
        assertThat(third.await(200, TimeUnit.MILLISECONDS)).isFalse();
        verify(slack).post(eq(Identity.SYSTEM), eq("c"), eq("t22"), contains("#20、#21"), anyList());
        assertThat(app.cancelQueued(store.find("20").orElseThrow(), "u")).as("執行中不可取消").isFalse();
        release.countDown();
        assertThat(third.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test void dialogueDoesNotReadAWorkspaceThatItsParentIsWriting() throws Exception {
        start(2, 1);
        assertThat(longJob(task("30", "implementation", null)).await(3, TimeUnit.SECONDS)).isTrue();
        var dialogue = longJob(task("31", "dialogue", "30"));
        assertThat(dialogue.await(200, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(longJob(task("32", "implementation", null)).await(3, TimeUnit.SECONDS)).as("後面不相干的任務先做").isTrue();
        release.countDown();
        assertThat(dialogue.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test void handedOffTaskNeverRunsOnBothLanesAtOnce() throws Exception {
        start(1, 1);
        Task t = task("40", "intake", null);
        var second = new CountDownLatch(1); var overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        var firstDone = new java.util.concurrent.atomic.AtomicBoolean();
        app.enqueue(new TaskOrchestrator.QueuedTask(t, () -> {
            app.enqueue(new TaskOrchestrator.QueuedTask(t, () -> { overlapped.set(!firstDone.get()); second.countDown(); }));
            try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            firstDone.set(true);
        }));
        assertThat(second.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(overlapped).isFalse();
    }

    @Test void developmentLeavesTheReadLaneThroughTheRealQueue() throws Exception {
        start(1, 1);
        var lanes = (WorkLanes) ReflectionTestUtils.getField(app, "lanes");
        Task t = task("45", "intake", null);
        t.state(Task.State.STAGE_RUNNING); store.save(t);
        var threads = new CopyOnWriteArrayList<String>(); var states = new CopyOnWriteArrayList<Task.State>();
        var done = new CountDownLatch(1);
        // 主通道先被占住，才能確定入口由唯讀通道執行。
        assertThat(longJob(new Task("0", "c", "t0", "u", "基準驗證")).await(3, TimeUnit.SECONDS)).isTrue();
        app.enqueue(new TaskOrchestrator.QueuedTask(t, () -> {
            threads.add(Thread.currentThread().getName());
            FlowRun flow = store.flow("45").orElseThrow(); flow.node = "plan"; store.saveFlow("45", flow);
            assertThat(lanes.yields(t, flow, () -> false, () -> {
                threads.add(Thread.currentThread().getName()); states.add(store.find("45").orElseThrow().state()); done.countDown();
            })).isTrue();
        }));
        assertThat(done.await(200, TimeUnit.MILLISECONDS)).as("主通道仍忙").isFalse();
        assertThat(store.find("45").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        release.countDown();
        assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(threads).containsExactly("ai-team-reader-1", "ai-team-worker");
        assertThat(states).containsExactly(Task.State.RESUME_QUEUED);
    }

    @Test void diskReclaimKeepsWorkspacesOfEveryRunningTask() throws Exception {
        start(2, 0);
        assertThat(longJob(task("50", "implementation", null)).await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(longJob(task("51", "dialogue", "52")).await(3, TimeUnit.SECONDS)).isTrue();
        for (String id : List.of("52", "53")) { Task done = task(id, "end", null); done.state(Task.State.COMPLETED); store.save(done); }
        Task running = task("54", "implementation", null); running.state(Task.State.STAGE_RUNNING); store.save(running);
        when(workspaces.listTaskIds()).thenReturn(List.of("50", "52", "53", "54"));
        ReflectionTestUtils.invokeMethod(app, "purgeWorkspaces", Set.of(), "磁碟不足自動回收");
        verify(workspaces).discard("53");
        verify(workspaces, times(1)).discard(anyString());
    }
}
