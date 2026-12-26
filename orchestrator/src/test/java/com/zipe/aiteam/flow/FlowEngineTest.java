package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.RequirementReview;
import com.zipe.aiteam.review.RequirementMemory;
import com.zipe.aiteam.review.RiskAdvisor;
import com.zipe.aiteam.review.QuestionReplay;
import com.zipe.aiteam.review.EvidencePlan;
import com.zipe.aiteam.review.SourcePlan;
import com.zipe.aiteam.slack.InboundFiles;
import com.zipe.aiteam.review.DocumentImages;
import com.zipe.aiteam.review.DecisionHistory;
import com.zipe.aiteam.review.ResourcePolicy;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.publish.PullRequestPublisher;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.SlackNotifier;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class FlowEngineTest {
    private void enableCentralFlow() throws Exception {
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode def = mapper.valueToTree(f.snapshot.definition()); CentralDispatchTest.enable(def);
        f.snapshot = new TeamDefinition.Snapshot("central", mapper.treeToValue(def, TeamDefinition.class), f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(), f);
    }

    @Test void centralCoordinatorIssuesEveryStaticWorkOrderAndWorkersOnlyReport() throws Exception {
        enableCentralFlow(); mode = "central";
        engine.run(task);
        var f = store.flow(task.id()).orElseThrow();
        assertThat(store.find(task.id()).orElseThrow().state()).as("calls=%s; context=%s", calls, f.context).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(f.workOrders.keySet()).contains("plan", "implementation", "frontend", "verification", "review");
        assertThat(f.assignmentHistory).allSatisfy(a -> assertThat(f.snapshot.definition().nodes().get(a.source()).role()).isEqualTo("coordinator"));
        assertThat(f.pendingDispatch).isNull();
        // 每張工作單留一筆 DISPATCH，監控頁以此計算總控派工次數（workOrders 只保留最新一張）。
        for (String node : List.of("plan", "implementation", "frontend", "verification", "review"))
            verify(audit, atLeastOnce()).record(eq(task.id()), any(), eq(AuditLog.ACTION_DISPATCH), startsWith("節點=" + node + "；角色="));
        verifyNoInteractions(publisher);
    }

    @Test void workerCannotBypassTheCoordinatorByHandingOffOrDeclaringADecision() throws Exception {
        enableCentralFlow(); mode = "centralForged";
        engine.run(task);
        var f = store.flow(task.id()).orElseThrow();
        assertThat(store.find(task.id()).orElseThrow().state()).as("calls=%s; context=%s", calls, f.context).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.stream().filter("plan:tester"::equals).count()).isEqualTo(2);
        assertThat(f.issueInventory).isEmpty();
        assertThat(f.assignmentHistory).noneSatisfy(a -> assertThat(a.source()).isEqualTo("plan"));
        verify(executor, never()).consult(any(), any(), any(), anyInt());
    }

    @Test void approvedDynamicPlanCanDispatchThroughTheCoordinatorQueueWithoutExtraModelTurns() throws Exception {
        when(workspace.provision(any(), any(), any())).thenAnswer(c -> { provisioned = true; return tmp; });
        var loaded = TeamCatalog.load(Path.of("teams/node-web-dynamic.json"), key -> tmp.resolve("repo").toString());
        var def = (ObjectNode) mapper.valueToTree(loaded.definition());
        def.withObject("/project/autonomy").remove("autonomousResolution"); // 舊版工作圖沒有預檢欄位
        ((ObjectNode) def.path("project")).put("requirePlanApproval", false);
        when(executor.observe(any(), any(), any(), any(), any())).thenAnswer(c -> {
            FlowRun observed = c.getArgument(1);
            assertThat(observed.observerRole).isEqualTo("observer");
            var role = observed.snapshot.definition().roles().get(observed.observerRole);
            assertThat(role.runtime()).isEqualTo("antigravity");
            assertThat(role.model()).isEqualTo("gemini-4-neon-medium");
            return new AgentRuntime.RuntimeResult(null, "", mapper.readTree("{\"verdict\":\"ALIGNED\"}"),
                    null, false, null, null, null);
        });
        var assets = new LinkedHashMap<>(loaded.assets()); assets.remove(IssueTracker.CONTRACT);
        var f = store.flow(task.id()).orElseThrow();
        f.snapshot = new TeamDefinition.Snapshot("central-dynamic", mapper.treeToValue(def, TeamDefinition.class), loaded.repository(), assets);
        store.saveFlow(task.id(), f); mode = "dynamic";
        engine.run(task);
        f = store.flow(task.id()).orElseThrow();
        String digest = Traceability.digest(f.receipts.get("planner"));
        engine.resume(task, "核准工作圖 planner " + digest, "u", Runnable::run);
        var done = store.flow(task.id()).orElseThrow();
        assertThat(store.find(task.id()).orElseThrow().state()).as("calls=%s; context=%s", calls, done.context).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(done.workOrders).containsKeys("wp", "wi", "wv", "wr");
        assertThat(done.snapshot.definition().coordination()).isNotNull();
        assertThat(done.observerRole).isEqualTo("observer");
        verify(executor, times(2)).observe(any(), any(), any(), any(), any());
        assertThat(calls).doesNotContain("triage:coordinator");
        // 已核准工作圖的首次派發不呼叫模型，但仍各留一筆 DISPATCH。
        for (String node : List.of("wp", "wi", "wv", "wr"))
            verify(audit).record(eq(task.id()), any(), eq(AuditLog.ACTION_DISPATCH), startsWith("節點=" + node + "；角色="));
    }
    @Test void readLaneStopsAfterIntakeAndTheMainLaneContinuesWithoutRepeatingIt() throws Exception {
        var handed = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var lanes = new com.zipe.aiteam.task.WorkLanes(1, 1, (t, r, h) -> {}, (t, rerun) -> { handed.set(rerun); return true; });
        engine.lanes(lanes);
        // 交回主通道後會從資料庫重讀任務，不是同一個物件。
        when(workspace.provision(any(), any(), anyString())).thenAnswer(c -> { provisioned = true; return tmp; });
        try {
            lanes.enter(com.zipe.aiteam.task.WorkLanes.Lane.READ);
            engine.run(task);
        } finally { lanes.enter(com.zipe.aiteam.task.WorkLanes.Lane.MAIN); }
        assertThat(calls).as("唯讀通道只做入口分流").hasSize(1).first().asString().startsWith("intake:");
        assertThat(provisioned).as("沒有建立工作區").isFalse();
        assertThat(handed.get()).isNotNull();
        handed.get().run();
        assertThat(store.find(task.id()).orElseThrow().state()).as("calls=%s", calls).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.stream().filter(c -> c.startsWith("intake:")).count()).isEqualTo(1);
        assertThat(store.flow(task.id()).orElseThrow().visits.get("intake")).isEqualTo(1);
    }

    @Test void interruptWhileWaitingToPublishReturnsToApprovalAndCanBeApprovedAgain() throws Exception {
        engine.unitStopper = id -> true;
        var lanes = new com.zipe.aiteam.task.WorkLanes(2, 0,
                (t, r, h) -> engine.interrupt(store.find(task.id()).orElseThrow(), "u"), (t, rerun) -> false);
        engine.lanes(lanes);
        engine.run(task);
        var held = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
        Thread other = Thread.startVirtualThread(() -> lanes.publishing(new Task("77", "c", "t77", "u", "x"), () -> false, () -> {
            held.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }));
        held.await();
        List<Runnable> jobs = new ArrayList<>();
        engine.approve(task, "u", jobs::add); jobs.getFirst().run();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(engine.interruptRequests).as("不能留到下一輪").isEmpty();
        verifyNoInteractions(publisher);

        release.countDown(); other.join();
        engine.approve(store.find(task.id()).orElseThrow(), "u", jobs::add);
        assertThat(jobs).as("退回後仍可重新核准").hasSize(2);
        jobs.getLast().run();
        verify(publisher).publish(any(), any(), any(), any());
    }

    @Test void parallelSettingsKeepTheWholeFlowResult() throws Exception {
        var waits = new ArrayList<String>();
        engine.lanes(new com.zipe.aiteam.task.WorkLanes(2, 1, (t, r, h) -> waits.add(r), (t, rerun) -> false));
        engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).as("calls=%s", calls).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(waits).as("只有一個任務時不等待").isEmpty();
    }

    @Test void failedReadOnlyRecheckReturnsToTriageAndRequiresNewAcceptance() throws Exception {
        mode="writerRecheck";
        engine.run(task);
        assertThat(calls.stream().map(s->s.split(":")[0]).toList())
                .containsSubsequence("implementation","triage","implementation","verification","review");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().blockedFindings).doesNotContainKey("implementation");
        verify(audit,atLeastOnce()).record(eq(task.id()),eq(AuditLog.ACTOR_SYSTEM),eq(AuditLog.ACTION_REJECTED),contains("Q0 唯讀補查仍缺證"));
        verifyNoInteractions(publisher);
    }

    @Test void dispatchInputFailureUsesTheConfiguredTriageWithoutInventingAModelReport() throws Exception {
        mode = "inputRejectedOnce";
        engine.run(task);
        assertThat(calls).contains("triage:coordinator");
        assertThat(store.find(task.id()).orElseThrow().state())
                .as("calls=%s; lastBlock=%s; context=%s", calls, store.flow(task.id()).orElseThrow().lastBlockReason,
                        store.flow(task.id()).orElseThrow().context).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().receipts).containsKey("implementation");
        verify(audit, atLeastOnce()).record(eq(task.id()), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_REJECTED), contains("派工輸入核對"));
        verifyNoInteractions(publisher);
    }

    @Test void repeatedDispatchInputFailuresStillObeyExistingLimits() throws Exception {
        mode = "inputRejectedAlways";
        engine.run(task);
        var stopped = store.flow(task.id()).orElseThrow();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls.stream().filter(c -> c.startsWith("implementation:")).count()).isGreaterThan(1);
        assertThat(calls.size()).isLessThanOrEqualTo(stopped.snapshot.definition().maxTransitions());
        assertThat(FlowLimits.canStart(stopped, stopped.snapshot.definition().nodes().get(stopped.node))).isFalse();
        assertThat(stopped.blockedFindings.get("implementation").path("source").asText()).isEqualTo("dispatch-input");
        assertThat(stopped.blockedFindings.get("implementation").toString()).doesNotContain("call-");
        verifyNoInteractions(publisher);
    }
    @Test void legacyFlowJsonInitializesManualRecoveryTrackingFields() throws Exception {
        ObjectNode json=mapper.valueToTree(new FlowRun(catalog.snapshot()));
        json.remove(List.of("remediationRecoveryGrants","remediationRecoveryKeys","attemptHeads",
                "automaticHandoff","automaticHandoffs","automaticHandoffExtraBudget","automaticHandoffHops",
                "automaticHandoffKeys","automaticHandoffExtensionKeys","blockedFindings","spinoffs","spinoffOf"));
        FlowRun restored=mapper.treeToValue(json,FlowRun.class);
        assertThat(restored.spinoffs).isEmpty();
        assertThat(restored.spinoffOf).isNull();
        assertThat(restored.blockedFindings).isEmpty();
        assertThat(restored.remediationRecoveryGrants).isEmpty();
        assertThat(restored.remediationRecoveryKeys).isEmpty();
        assertThat(restored.attemptHeads).isEmpty();
        assertThat(restored.automaticHandoff).isNull();
        assertThat(restored.automaticHandoffs).isZero();
        assertThat(restored.automaticHandoffExtraBudget).isZero();
        assertThat(restored.automaticHandoffHops).isZero();
        assertThat(restored.automaticHandoffKeys).isEmpty();
        assertThat(restored.automaticHandoffExtensionKeys).isEmpty();
    }

    @Test void manualRemediationRecoveryRequiresNewCleanCommitAndFreshPlanApproval() throws Exception {
        var blocked=blockedVerificationAtLimit();
        // #1014 類型的舊快照沒有 attemptHeads，必須能從既有 beforeHead 安全判定。
        blocked.attemptHeads.clear();blocked.beforeHead="head1";store.saveFlow(task.id(),blocked);
        String revision=blocked.snapshot.revision();
        String fixed="2222222222222222222222222222222222222222";
        when(workspace.headSha("42")).thenReturn(fixed);
        List<Runnable> jobs=new ArrayList<>();

        engine.resume(task,"核准人工修復重驗 verification "+fixed,"u",jobs::add);
        var pending=store.flow(task.id()).orElseThrow();
        assertThat(pending.recoveryGrants).containsEntry("verification",revision);
        assertThat(pending.remediationRecoveryGrants).containsEntry("verification",fixed);
        assertThat(pending.remediationRecoveryKeys).containsExactly(revision+":verification:"+fixed);
        assertThat(pending.planApprovals).isEmpty();
        assertThat(pending.visits.get("verification")).isEqualTo(3);
        assertThat(jobs).isEmpty();

        engine.resume(task,"核准人工修復重驗 verification "+fixed,"u",jobs::add);
        verify(slack).post(any(),any(),any(),contains("一次重驗授權已使用"));

        engine.resume(task,"核准測試計畫 plan "+Traceability.digest(pending.receipts.get("plan")),"u",jobs::add);
        assertThat(jobs).hasSize(1); mode="normal"; jobs.getFirst().run();
        var completed=store.flow(task.id()).orElseThrow();
        assertThat(completed.visits.get("verification")).isEqualTo(4);
        assertThat(completed.recoveryGrants).isEmpty();
        assertThat(completed.remediationRecoveryGrants).isEmpty();
        assertThat(completed.remediationRecoveryKeys).containsExactly(revision+":verification:"+fixed);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test void manualRemediationRecoveryRejectsUnchangedOrDirtyWorkspace() throws Exception {
        blockedVerificationAtLimit();
        List<Runnable> jobs=new ArrayList<>();
        engine.resume(task,"核准人工修復重驗 verification head1","u",jobs::add);
        verify(slack).post(any(),any(),any(),contains("沒有新的修復 commit"));
        when(workspace.headSha("42")).thenReturn("2222222222222222222222222222222222222222");
        when(workspace.clean("42")).thenReturn(false);
        engine.resume(task,"核准人工修復重驗 verification 2222222222222222222222222222222222222222","u",jobs::add);
        verify(slack).post(any(),any(),any(),contains("未提交修改"));
        assertThat(jobs).isEmpty();
    }

    @Test void cliUsageErrorRestoresManualRemediationGrantForSameCommit() throws Exception {
        var blocked=blockedVerificationAtLimit();
        String fixed="2222222222222222222222222222222222222222";
        when(workspace.headSha("42")).thenReturn(fixed);
        List<Runnable> jobs=new ArrayList<>();
        engine.resume(task,"核准人工修復重驗 verification "+fixed,"u",jobs::add);
        var pending=store.flow(task.id()).orElseThrow();
        engine.resume(task,"核准測試計畫 plan "+Traceability.digest(pending.receipts.get("plan")),"u",jobs::add);
        mode="usage"; jobs.getFirst().run();

        var restored=store.flow(task.id()).orElseThrow();
        assertThat(restored.visits.get("verification")).isEqualTo(3);
        assertThat(restored.recoveryGrants).containsEntry("verification",blocked.snapshot.revision());
        assertThat(restored.remediationRecoveryGrants).containsEntry("verification",fixed);
        assertThat(restored.remediationRecoveryKeys).isEmpty();
        assertThat(restored.planApprovals).containsKey("plan");
    }

    @Test void blockedFindingIsKeptOutsideContextAndSurvivesSaturation() throws Exception {
        var blocked = blockedVerificationAtLimit();

        // 受阻報告不進 receipts，只有 blockedFindings 保得住。
        assertThat(blocked.receipts).doesNotContainKey("verification");
        assertThat(blocked.blockedFindings).containsKey("verification");
        assertThat(blocked.blockedFindings.get("verification").path("uncertainties").get(0).asText())
                .isEqualTo("SMTP 無法核實");

        // context 飽和後仍必須送得出最新事件，這是 #1014 卡死的直接原因。
        blocked.context = "填充".repeat(FlowContext.MAX);
        store.saveFlow(task.id(), blocked);
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "補充說明", "u", jobs::add);

        assertThat(store.flow(task.id()).orElseThrow().context).contains("補充說明");
    }

    @Test void blockedFindingClearsOnlyWhenThatNodeItselfPasses() throws Exception {
        var initial = store.flow(task.id()).orElseThrow();
        initial.blockedFindings.put("intake", mapper.readTree("{\"detail\":\"舊缺陷\"}"));
        // triage 在這條正常路徑上不會執行，代表尚未有人處理的開放缺陷。
        initial.blockedFindings.put("triage", mapper.readTree("{\"detail\":\"仍未解除\"}"));
        store.saveFlow(task.id(), initial);

        engine.run(task);

        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.blockedFindings).doesNotContainKey("intake").containsKey("triage");
    }

    // --- 工作圖重構 B2b 回歸錨點：非 dynamic 配置的行為與快照必須完全不變 ---

    @Test void nonDynamicNodeWebRunsTheStaticSequenceAndKeepsItsSnapshot() throws Exception {
        String revisionBefore = store.flow(task.id()).orElseThrow().snapshot.revision();
        engine.run(task);
        assertThat(calls).containsExactly("intake:coordinator", "plan:tester", "implementation:builder",
                "frontend:frontend", "verification:tester", "review:security_auditor");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        // B2b 守門：沒有開 dynamicPlan 的配置不得重生快照（revision 必須與建立時相同）。
        assertThat(store.flow(task.id()).orElseThrow().snapshot.revision()).isEqualTo(revisionBefore);
    }

    @Test void springNonDynamicMavenLibraryRunsTheStaticSequenceAndKeepsItsSnapshot() throws Exception {
        String revisionBefore = store.flow(task.id()).orElseThrow().snapshot.revision();
        engine.run(task);
        assertThat(calls.stream().map(c -> c.split(":")[0]).toList())
                .containsExactly("intake", "design", "plan", "implementation", "verification", "review");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().snapshot.revision()).isEqualTo(revisionBefore);
    }

    private TeamDefinition.Snapshot dynamicSkeleton() throws Exception { return dynamicSkeleton(0); }

    /** 動態拆解骨架：intake→planner→approval ＋ triage，project.dynamicPlan 帶四個以 node-web 節點為樣板的範本與觀察 budget。 */
    private TeamDefinition.Snapshot dynamicSkeleton(int observeBudget) throws Exception {
        TeamDefinition base = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("repo").toString()).definition();
        Map<String, TeamDefinition.Node> templates = new LinkedHashMap<>();
        templates.put("plan-tmpl", base.nodes().get("plan"));
        templates.put("impl-tmpl", base.nodes().get("implementation"));
        templates.put("verify-tmpl", base.nodes().get("verification"));
        templates.put("review-tmpl", base.nodes().get("review"));
        var dp = new TeamDefinition.DynamicPlanPolicy("planner", "triage", "approval", templates, observeBudget);
        Map<String, TeamDefinition.Node> nodes = new LinkedHashMap<>();
        nodes.put("intake", new TeamDefinition.Node(TeamDefinition.Kind.AGENT, "coordinator", "schemas/requirements.json",
                TeamDefinition.Scope.READ_ONLY, TeamDefinition.Gate.REQUIREMENTS, false, List.of(), null, "planner", "human",
                Map.of("question", "end", "human", "human"), List.of(), 3, 900, 40, null));
        nodes.put("planner", new TeamDefinition.Node(TeamDefinition.Kind.AGENT, "coordinator", "schemas/analysis.json",
                TeamDefinition.Scope.READ_ONLY, TeamDefinition.Gate.REPORT, false, List.of(), null, "approval", "human",
                Map.of(), List.of("intake"), 3, 900, 40, null));
        nodes.put("triage", new TeamDefinition.Node(TeamDefinition.Kind.AGENT, "coordinator", "schemas/analysis.json",
                TeamDefinition.Scope.READ_ONLY, TeamDefinition.Gate.REPORT, false, List.of(), null, "human", "human",
                Map.of("implementation", "implementation", "verification", "verification", "plan", "plan", "requirements", "intake", "human", "human"),
                List.of(), 3, 900, 40, null));
        nodes.put("approval", new TeamDefinition.Node(TeamDefinition.Kind.APPROVAL, null, null, null, null, false, List.of(),
                null, null, null, null, List.of("intake"), 1, 1, 1, null));
        var pj = base.project();
        var project = new TeamDefinition.Project(pj.name(), pj.repositoryEnv(), pj.baseBranch(), pj.buildInstructions(),
                pj.testInstructions(), pj.protectedPaths(), pj.cachePaths(), pj.requiredTools(), pj.verification(), Map.of(),
                false, false, null, null, null, null, null, null, dp);
        var def = new TeamDefinition(2, "node-web", project, base.roles(), "intake", 24, nodes);
        String repo = tmp.resolve("repo").toString();
        return new TeamDefinition.Snapshot(TeamCatalog.revision(def, repo, Map.of()), def, repo, Map.of());
    }

    @Test void dynamicPlanTaskAwaitsGraphApprovalThenRegeneratesAndDrivesWorkItems() throws Exception {
        mode = "dynamic";
        // 續跑佇列以重新載入的 Task 物件執行 run，與 setup 的 provision(eq(task),…) 參考比對不符，故放寬 matcher。
        when(workspace.provision(any(), any(), any())).thenAnswer(c -> { provisioned = true; return tmp; });
        var snapshot = dynamicSkeleton();
        when(catalog.snapshot()).thenReturn(snapshot);
        // 沿用 prepare 建立的 flow（保留 acceptanceOwner="u"），只換成動態骨架快照。
        var seed = store.flow(task.id()).orElseThrow();
        seed.snapshot = snapshot; seed.node = snapshot.definition().entry();
        store.saveFlow(task.id(), seed);

        engine.run(task);
        // intake→planner 後停在工作圖核准（尚未重生）。
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).containsExactly("intake:coordinator", "planner:coordinator");
        var pending = store.flow(task.id()).orElseThrow();
        assertThat(pending.workGraphInstantiated).isFalse();
        assertThat(pending.snapshot.definition().project().dynamicPlan()).isNotNull();
        assertThat(pending.node).isEqualTo("approval");
        assertThat(HumanOptions.options(task, pending, false, false, null, null))
                .extracting(HumanOptions.Option::label).doesNotContain("重新進入核准 PR", "繼續執行");
        verify(slack).post(any(), any(), any(), contains("工作圖待核准"), any());
        verify(slack, never()).post(any(), any(), any(), contains("請核准才會推分支與開 PR"), any());
        String skeletonRevision = pending.snapshot.revision();

        // 真人核准工作圖 → 重生快照 → 依拓樸序驅動工作項。
        String digest = Traceability.digest(pending.receipts.get("planner"));
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "核准工作圖 planner " + digest, "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();

        var done = store.flow(task.id()).orElseThrow();
        assertThat(done.workGraphInstantiated).isTrue();
        assertThat(done.snapshot.revision()).isNotEqualTo(skeletonRevision);
        assertThat(done.snapshot.definition().project().dynamicPlan()).isNull(); // 重生後已清空
        assertThat(done.snapshot.definition().nodes().keySet()).contains("wp", "wi", "wv", "wr");
        verify(executor).inspectImplementation(any(),any(),anyString(),contains("+work"));
        assertThat(done.observerChecksUsed).isZero();
        assertThat(calls).containsSubsequence("planner:coordinator", "wp:tester", "wi:builder", "wv:tester", "wr:security_auditor");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack).post(any(), any(), any(), contains("請核准才會推分支與開 PR"), any());
        // 觀察者（WorkObserver）在工作項轉移時貼出工作圖進度（第 6 點）。
        verify(slack, never()).post(any(), any(), any(), contains("工作圖 進度 4／4"));
        // 返工直接指向審查時，即使驗收仍有舊收據，也必須先補齊間接依賴的實作。
        done.node = "wr";
        done.receipts.remove("wi");
        done.receipts.remove("wr");
        store.saveFlow(task.id(), done);
        calls.clear();
        engine.run(task);
        assertThat(calls).as("前置實作應先恢復").startsWith("wi:builder");
    }

    @Test void dynamicPlanObserverRoutesDriftingWorkItemToTriage() throws Exception {
        mode = "dynamic";
        when(workspace.provision(any(), any(), any())).thenAnswer(c -> { provisioned = true; return tmp; });
        // 唯讀 AI 觀察者永遠回 DRIFTING；budget 1，第一個工作項會被判偏離並循 blocked 路由交 triage。
        when(executor.observe(any(), any(), any(), any(), any())).thenAnswer(c -> new AgentRuntime.RuntimeResult(
                "obs", "", mapper.readTree("{\"verdict\":\"DRIFTING\",\"evidence\":\"做了與目標無關的事\"}"),
                0.01, false, tmp.resolve("log"), "model", null));
        var snapshot = dynamicSkeleton(1);
        when(catalog.snapshot()).thenReturn(snapshot);
        var seed = store.flow(task.id()).orElseThrow();
        seed.snapshot = snapshot; seed.node = snapshot.definition().entry();
        store.saveFlow(task.id(), seed);

        engine.run(task);
        var pending = store.flow(task.id()).orElseThrow();
        String digest = Traceability.digest(pending.receipts.get("planner"));
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "核准工作圖 planner " + digest, "u", jobs::add);
        jobs.getFirst().run();

        var done = store.flow(task.id()).orElseThrow();
        // 觀察者被喚起一次、第一個工作項（wp）被判偏離而交 triage（drift 循既有 blocked 路由）。
        verify(executor, atLeastOnce()).observe(any(), any(), any(), any(), any());
        assertThat(done.observerChecksUsed).isEqualTo(1); // budget 1 用完
        assertThat(calls).containsSubsequence("wp:tester", "triage:coordinator");
    }

    @Test void browserE2eScreenshotsFromTheIndependentCheckArePostedToTheThread() throws Exception {
        // #1049：E2E 通過但 PR 與討論串都看不到畫面；截圖不可自動貼到討論串，失敗不影響流程。
        doAnswer(c -> {
            FlowRun f = c.getArgument(1);
            return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end",
                    List.of(), null, null, null, null, task.id(), null, 1);
        }).when(verifier).verify(any(), any());
        Path shot = Files.writeString(tmp.resolve("shot.png"), "png");
        var candidate = new Attachments.Candidate(shot, "表單空白.png", "表單空白（test-finished-1.png）");
        Path clip = Files.writeString(tmp.resolve("video.webm"), "webm");
        var video = new Attachments.Candidate(clip, "表單空白.webm", "表單空白（video.webm）");
        when(verifier.e2eScreenshots(any(), any())).thenReturn(List.of(candidate, video));
        engine.run(task);

        verify(slack, never()).post(any(), any(), any(), argThat((String t) -> t.contains("瀏覽器 E2E 已通過") && t.contains("1 張截圖、1 支影片")));
        verify(slack).uploadSystem(any(), any(), eq(List.of(candidate, video)));
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test void agentExplainsTheDecisionItselfAndTheStopMessageOffersTheChoicesAsButtons() throws Exception {
        // #1014：triage 把三件事寫在 4000 字的 summary 裡，Slack 只露出前 500 字，
        // 最後變成使用者要另外去問。需要人決定的事必須由角色本人完整說清楚，並能一鍵選擇。
        mode = "blockedDecision";
        engine.run(task);

        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verify(slack).post(any(), any(), any(), argThat((String t) ->
                t.contains("*為什麼停下來*") && t.contains("smtps 這次要一起支援嗎？")
                && t.contains("A．另開任務處理") && t.contains("重跑實作與驗收") && t.contains("建議另開任務")), any());
        verify(slack).post(any(), any(), any(), argThat((String t) ->
                t.contains("需要你決定") && !t.contains("請看上方") && t.contains("直接選一個：另開任務處理／這次一起支援")
                && t.contains("A．另開任務處理")), any());
    }

    // ---- 純詢問的發現開成新需求 ----

    @Test void questionWithFindingsOffersSpinoffButtonsAfterCompleting() {
        // #1006：PM 回答時發現文件計數錯誤，只能寫進 out_of_scope；使用者要能一鍵開成新需求。
        when(slack.post(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        mode = "question";
        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator");
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("回答時另外發現")
                && t.contains("1. *文件計數改 69*：修正文件計數：68 改為 69") && t.contains("2. *補 API 範例*：補上 API 範例")),
                argThat(blocks -> blocks != null && blocks.size() == 2));
        assertThat(FlowEngine.spinoffTitles(store.flow(task.id()).orElseThrow())).containsExactly("文件計數改 69", "補 API 範例");
    }

    @Test void spinoffTitlesFallBackToNumbersWhenMissingOrMisaligned() {
        // 舊快照沒有 out_of_scope_titles；長度對不上時無法確定對應，不可貼錯標題。
        when(slack.post(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        mode = "question";
        engine.run(task);
        var flow = store.flow(task.id()).orElseThrow();
        var report = (ObjectNode) flow.receipts.get("intake");
        report.remove("out_of_scope_titles");
        assertThat(FlowEngine.spinoffTitles(flow)).containsExactly(null, null);
        report.putArray("out_of_scope_titles").add("只有一個");
        assertThat(FlowEngine.spinoffTitles(flow)).containsExactly(null, null);
        report.putArray("out_of_scope_titles").add("文件計數改 69").add(" ");
        assertThat(FlowEngine.spinoffTitles(flow)).containsExactly("文件計數改 69", null);
    }

    @Test void noSpinoffButtonsWithoutFindingsOrForImplementationTasks() {
        when(slack.post(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        mode = "questionEmpty";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.COMPLETED);
        verify(slack, never()).post(any(), any(), any(), argThat((String t) -> t.contains("回答時另外發現")), any());
        // 實作類任務的 out_of_scope 是刻意排除的範圍，不是待處理的發現。
        assertThat(FlowEngine.spinoffItems(store.flow(task.id()).orElseThrow())).isEmpty();
        var implementation = store.flow(task.id()).orElseThrow();
        implementation.receipts.put("intake", mapper.createObjectNode().put("route", "implementation")
                .set("out_of_scope", mapper.createArrayNode().add("不做 smtps")));
        assertThat(FlowEngine.spinoffItems(implementation)).isEmpty();
    }

    @Test void spinoffOpensANewTaskInANewThreadOnlyOncePerFinding() {
        when(slack.post(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        mode = "question";
        engine.run(task);
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        List<Runnable> jobs = new ArrayList<>();

        engine.spinoff(task, 1, "u", jobs::add);

        var parent = store.flow(task.id()).orElseThrow();
        String childId = parent.spinoffs.get(1);
        assertThat(childId).isNotNull().isNotEqualTo(task.id());
        var childTask = store.find(childId).orElseThrow();
        var child = store.flow(childId).orElseThrow();
        assertThat(childTask.slackThreadTs()).isEqualTo("new-thread");
        var queuedChild = (com.zipe.aiteam.task.TaskOrchestrator.QueuedTask) jobs.getFirst();
        assertThat(queuedChild.task().id()).isEqualTo(childTask.id());
        assertThat(queuedChild.task().slackThreadTs()).isEqualTo("new-thread");
        assertThat(childTask.requestText()).isEqualTo("修正文件計數：68 改為 69");
        assertThat(childTask.requesterUserId()).isEqualTo("u");
        assertThat(child.acceptanceOwner).isEqualTo("u");
        assertThat(child.spinoffOf).isEqualTo(task.id());
        assertThat(child.node).isEqualTo(child.snapshot.definition().entry());
        assertThat(child.planApprovals).isEmpty();
        assertThat(child.context).contains("由任務 #42 的發現開立").contains("API 共 69 個，文件寫 68 個");
        assertThat(jobs).hasSize(1);
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("任務 #" + childId) && t.contains("新討論串")));

        // 重複按同一項：不建立第二個任務。
        jobs.clear();
        engine.spinoff(task, 1, "u", jobs::add);
        assertThat(jobs).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().spinoffs).containsOnlyKeys(1).containsEntry(1, childId);
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("已經開成任務 #" + childId)));
    }

    @Test void spinoffRefusesOutsidersMissingItemsAndUnfinishedTasks() {
        when(slack.post(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        mode = "question";
        engine.run(task);
        List<Runnable> jobs = new ArrayList<>();

        engine.spinoff(task, 1, "intruder", jobs::add);
        engine.spinoff(task, 3, "u", jobs::add);
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        engine.spinoff(task, 1, "u", jobs::add);

        assertThat(jobs).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().spinoffs).isEmpty();
        verify(slack, never()).post(any(), eq("c"), isNull(), anyString());
    }

    // ---- 從配置推導白話、承接成新任務 ----

    @Test void nextStepLabelsComeFromTheConfigurationNotFromHardcodedNodeNames() {
        var flow = store.flow(task.id()).orElseThrow();
        var triage = flow.snapshot.definition().nodes().get("triage");
        var labels = FlowEngine.routeLabels(flow, triage);
        String implementer = flow.snapshot.definition().roles()
                .get(flow.snapshot.definition().nodes().get(triage.routes().get("implementation")).role()).name();

        assertThat(labels.apply("implementation")).isEqualTo("交給 " + implementer + " 實作修正（implementation）");
        assertThat(labels.apply("human")).contains("需要你決定");
        assertThat(labels.apply("未配置的路線")).isEqualTo("未配置的路線");
    }

    private void exhaustAtTriage() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage";
        flow.transitions = flow.snapshot.definition().maxTransitions() + 5;
        flow.automaticHandoffExtraBudget = AutomaticHandoff.MAX_EXTRA_BUDGET;
        flow.automaticHandoffs = AutomaticHandoff.effectiveLimit(flow);
        flow.workspaceReady = true;
        flow.workspacePath = tmp.resolve("work").toAbsolutePath().normalize().toString();
        flow.context = "使用者 u 補充：核准需求變更 465 全部一起修";
        store.saveFlow(task.id(), flow);
        provisioned = true;
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
    }

    @Test void exhaustedTaskCanBeContinuedAsANewTaskFromItsLatestCommit() throws Exception {
        exhaustAtTriage();
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務", "u", jobs::add);

        var parent = store.flow(task.id()).orElseThrow();
        assertThat(parent.successor).isNotNull();
        var child = store.flow(parent.successor).orElseThrow();
        var childTask = store.find(parent.successor).orElseThrow();
        assertThat(childTask.slackThreadTs()).isEqualTo("new-thread");
        assertThat(childTask.requestText()).isEqualTo(task.requestText());
        assertThat(child.continuationOf).isEqualTo(task.id());
        assertThat(child.workspaceReady).isTrue();
        assertThat(child.planApprovals).isEmpty();
        assertThat(child.context).contains("承接自任務 #42").contains("核准需求變更 465 全部一起修");
        verify(workspace).provisionFrom(any(), any(), anyString(), eq("42"), eq("feature/task42"), eq("head1"));
        assertThat(jobs).hasSize(1);

        // 承接後原任務不再接受任何操作。
        jobs.clear();
        engine.resume(task, "續跑", "u", jobs::add);
        assertThat(jobs).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().successor).isEqualTo(parent.successor);
    }

    @Test void successorMergesLatestBaseRightAfterProvisioning() throws Exception {
        exhaustAtTriage();
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        when(workspace.baseBranch(argThat((String id) -> !"42".equals(id)))).thenReturn("master");
        when(workspace.syncSuccessorBase(argThat((String id) -> !"42".equals(id)), any(), eq("head1")))
                .thenReturn(new WorkspaceManager.BaseMerge("base2", List.of(), false));

        engine.resume(task, "承接成新任務", "u", r -> {});

        var child = store.flow(store.flow(task.id()).orElseThrow().successor).orElseThrow();
        assertThat(child.context).contains("承接時已同步最新基準").contains("base2");
        assertThat(child.comparisonBase).isEqualTo("head1");
    }

    @Test void successorKeepsParentCommitWhenLatestBaseConflicts() throws Exception {
        exhaustAtTriage();
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        when(workspace.baseBranch(argThat((String id) -> !"42".equals(id)))).thenReturn("master");
        when(workspace.syncSuccessorBase(argThat((String id) -> !"42".equals(id)), any(), eq("head1")))
                .thenReturn(new WorkspaceManager.BaseMerge("base2", List.of("README.md"), false));

        engine.resume(task, "承接成新任務", "u", r -> {});

        var child = store.flow(store.flow(task.id()).orElseThrow().successor).orElseThrow();
        assertThat(child.context).contains("承接時未併入最新基準").contains("README.md");
        assertThat(child.baseSync).isNull();
    }

    private void leaveUncommittedQaTests(List<String> paths) throws Exception {
        workspaceClean = false;
        when(workspace.uncommittedPaths("42")).thenReturn(paths);
        when(workspace.uncommittedFingerprint("42")).thenReturn("fp-seen");
        when(workspace.commitPaths(eq("42"), anyList(), anyString())).thenAnswer(c -> { workspaceClean = true; return "head2abcdef"; });
    }

    @Test void continuationWithUncommittedChangesShowsCountAndOffersToSaveAfterReview() throws Exception {
        // #1017：只回「沒有建立承接任務：IllegalArgumentException: 原任務工作區有未提交的修改，請先處理再承接」，沒有出路。
        exhaustAtTriage();
        leaveUncommittedQaTests(List.of("tests/mail-failover.test.js", "tests/mail-timeout.test.js"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務", "u", jobs::add);

        assertThat(store.flow(task.id()).orElseThrow().successor).isNull();
        assertThat(jobs).isEmpty();
        verify(workspace, never()).commitPaths(any(), any(), any());
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, atLeastOnce()).post(any(), eq("c"), eq("t"), text.capture(), any());
        assertThat(text.getAllValues()).anySatisfy(t -> assertThat(t)
                .contains("還沒有承接").contains("2 個檔案").contains("核對變更")
                .doesNotContain("tests/mail-failover.test.js", "tests/mail-timeout.test.js")
                .contains("保存未提交的修改並承接").doesNotContain("Exception"));
    }

    @Test void savingUncommittedChangesCommitsExactlyThoseFilesThenCreatesTheSuccessor() throws Exception {
        exhaustAtTriage();
        leaveUncommittedQaTests(List.of("tests/mail-failover.test.js"));
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務 保存 fp-seen", "u", jobs::add);

        verify(workspace).commitPaths(eq("42"), eq(List.of("tests/mail-failover.test.js")), contains("u 於承接時核准"));
        assertThat(store.flow(task.id()).orElseThrow().successor).isNotNull();
        assertThat(jobs).hasSize(1);
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_RECOVERY), contains("承接前保存未提交修改 1 個檔案"));
        // 停在開發流程的分流：保存的是一般成果，不當成部署檔移出。
        verify(workspace, never()).resetPathsToBase(any(), any(), any());
    }

    @Test void deploymentFilesSavedFromTheServiceStageStayOutOfTheSuccessorPullRequest() throws Exception {
        // #1008：承接 #1007 時保存的沙箱腳本被 commit 進分支，會隨開發成果進 PR。
        exhaustAtTriage();
        enableService(true);
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "service_triage"; flow.serviceCommittedPaths.add("ai-team-sandbox/start.sh");
        store.saveFlow(task.id(), flow);
        leaveUncommittedQaTests(List.of("ai-team-sandbox/diagnose.sh", "docs/sample.md"));
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        when(workspace.resetPathsToBase(argThat((String id) -> !"42".equals(id)), anyList(), anyString())).thenReturn("child-head");

        engine.resume(task, "承接成新任務 保存 fp-seen", "u", r -> {});

        var parent = store.flow(task.id()).orElseThrow();
        assertThat(parent.serviceCommittedPaths).containsExactly("ai-team-sandbox/start.sh", "ai-team-sandbox/diagnose.sh");
        verify(workspace).resetPathsToBase(eq(parent.successor), eq(List.of("ai-team-sandbox/start.sh", "ai-team-sandbox/diagnose.sh")),
                contains("承接時移出前任務部署檔"));
        assertThat(store.flow(parent.successor).orElseThrow().context)
                .contains("部署檔已移出本工作區", "git show head1:<路徑>").doesNotContain("docs/sample.md");
    }

    @Test void savingIsRefusedWhenTheChangesMovedAfterTheMessageOrTouchProtectedPaths() throws Exception {
        exhaustAtTriage();
        leaveUncommittedQaTests(List.of("tests/mail-failover.test.js"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務 保存 fp-old", "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("又變動了"));

        var protectedPath = store.flow(task.id()).orElseThrow().snapshot.definition().project().protectedPaths().getFirst()
                .replace("**", "x").replace("*", "x");
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(protectedPath));
        engine.resume(task, "承接成新任務 保存 fp-seen", "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("受保護的路徑"));

        engine.resume(task, "承接成新任務 保存 fp-seen", "someone-else", jobs::add);

        verify(workspace, never()).commitPaths(any(), any(), any());
        assertThat(store.flow(task.id()).orElseThrow().successor).isNull();
        assertThat(jobs).isEmpty();
    }

    @Test void ownerCloseEndsTheTaskDirectlyWithoutHandingBackToTriage() throws Exception {
        // #1022：「確認結案」以前只會送回分流，按了五次每次都重跑分流後又停下。
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.CLOSE_COMMAND + " 要怎麼收尾？　選擇：自己開 PR，結案", "u", jobs::add);

        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.ABORTED);
        assertThat(jobs).isEmpty();
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_OWNER_CLOSE), contains("自己開 PR，結案"));
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_OWNER_CLOSE), contains("未開 PR、未更新共用配置"));
        verify(slack).post(any(), eq("c"), eq("t"), contains("已由 <@u> 結案"));
        verify(executor, never()).execute(any(), any(), any());
    }

    @Test void ownerCloseIsRefusedForOthersAndWhenNotWaitingForAHuman() throws Exception {
        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.CLOSE_COMMAND, "someone-else", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("只有驗收負責人可以結案"));
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);

        task.state(Task.State.WAITING_QUOTA); store.save(task);
        engine.resume(task, HumanOptions.CLOSE_COMMAND, "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("只有停下等人時才能結案"));
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.WAITING_QUOTA);
        verify(audit, never()).record(any(), any(), eq(AuditLog.ACTION_OWNER_CLOSE), any());
    }

    @Test void ownerCanUndoRecentCloseWithoutResumingOrClearingPrFeedback() {
        task.state(Task.State.AWAIT_HUMAN);
        store.save(task);
        FlowRun flow = store.flow(task.id()).orElseThrow();
        flow.systemRetries.put(FlowEngine.PR_FEEDBACK_PENDING, 1);
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();
        when(audit.latestOwnerClose("42", "u")).thenAnswer(call -> store.updatedAt("42"));

        engine.resume(task, HumanOptions.CLOSE_COMMAND, "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("前撤銷結案"), anyList());
        String button = HumanOptions.REOPEN_COMMAND + " " + store.updatedAt("42").orElseThrow();
        engine.resume(task, button, "someone-else", jobs::add);
        engine.resume(task, HumanOptions.REOPEN_COMMAND + " 2020-01-01T00:00:00Z", "u", jobs::add);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.ABORTED);

        engine.resume(store.find("42").orElseThrow(), button, "u", jobs::add);
        engine.resume(task, button, "u", jobs::add);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().systemRetries).containsEntry(FlowEngine.PR_FEEDBACK_PENDING, 1);
        assertThat(jobs).isEmpty();
        verify(audit).record("42", "u", AuditLog.ACTION_RECOVERY, "撤銷負責人結案");
        verifyNoInteractions(publisher);
    }

    @Test void ownerCannotUndoExpiredClose() {
        task.state(Task.State.ABORTED);
        store.save(task);
        Instant expired = Instant.now().minus(6, ChronoUnit.HOURS);
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        new JdbcTemplate(ds).update("UPDATE task SET updated_at=? WHERE id=?", expired.toString(), "42");
        when(audit.latestOwnerClose("42", "u")).thenReturn(Optional.of(expired));

        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, HumanOptions.REOPEN_COMMAND, "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("已超過 5 小時"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.ABORTED);
        assertThat(jobs).isEmpty();
    }

    @Test void ownerCanMoveAStoppedTaskToANewTaskWithTheLatestRulesEvenBeforeItIsExhausted() throws Exception {
        // #1019：還能延長，但舊快照的審查規則只會繼續退回；改進後的規則只能透過新任務套用。
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.workspaceReady = true; flow.workspacePath = tmp.resolve("work").toString(); store.saveFlow(task.id(), flow);
        provisioned = true;
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("new-thread");
        when(workspace.provisionFrom(any(), any(), anyString(), anyString(), anyString(), anyString())).thenReturn(tmp);
        when(workspace.pathFor(argThat((String id) -> !"42".equals(id)))).thenReturn(tmp.resolve("child"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務", "someone-else", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().successor).isNull();

        engine.resume(task, "承接成新任務", "u", jobs::add);

        var parent = store.flow(task.id()).orElseThrow();
        assertThat(parent.successor).isNotNull();
        assertThat(jobs).hasSize(1);
        verify(slack).post(any(), eq("c"), isNull(), contains("決定改用新任務繼續，套用目前最新的團隊規則"));
        assertThat(store.flow(parent.successor).orElseThrow().context).contains("負責人決定以新任務、最新配置繼續原任務");
    }

    @Test void continuationRefusesADirtyWorkspace() throws Exception {
        exhaustAtTriage();
        workspaceClean = false;
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務", "u", jobs::add);

        assertThat(store.flow(task.id()).orElseThrow().successor).isNull();
        // 改為貼出含選項的停止訊息（白話說明＋保存按鈕），不再是單行例外字串。
        verify(slack).post(any(), any(), any(), contains("還沒 commit"), any());
    }

    @Test void onlyTheAcceptanceOwnerCanContinueATask() throws Exception {
        exhaustAtTriage();
        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "承接成新任務", "someone-else", jobs::add);

        assertThat(store.flow(task.id()).orElseThrow().successor).isNull();
        assertThat(jobs).isEmpty();
    }

    @Test void statusCommandRepostsOptionsWithoutChangingAnything() throws Exception {
        exhaustAtTriage();
        var before = mapper.writeValueAsString(store.flow(task.id()).orElseThrow());
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "狀態", "u", jobs::add);

        assertThat(jobs).isEmpty();
        assertThat(mapper.writeValueAsString(store.flow(task.id()).orElseThrow())).isEqualTo(before);
        verify(slack, atLeastOnce()).post(any(), any(), any(), contains("承接成新任務"));
    }

    @Test void missingLiveActionBlocksAnOtherwiseCleanReport() throws Exception {
        when(executor.supervisionBlock(task.id())).thenReturn("觀察者缺少收訖後的替代驗證");
        engine.run(task);
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.receipts).doesNotContainKey("intake");
        assertThat(flow.blockedFindings).containsKey("intake");
        assertThat(flow.lastBlockReason).contains("缺少收訖後的替代驗證");
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
    }

    @Test void deniedToolTurnsAnOtherwiseCleanReportIntoABlock() throws Exception {
        // #1014：coordinator 完全沒有 Bash，triage 卻回報查核完成並直接分流。
        var flowBefore = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flowBefore.snapshot.definition());
        ((ObjectNode) definition.path("roles").path("coordinator")).putArray("tools").add("Read").add("Grep").add("Glob");
        flowBefore.snapshot = new TeamDefinition.Snapshot(flowBefore.snapshot.revision(),
                mapper.treeToValue(definition, TeamDefinition.class), flowBefore.snapshot.repository(), flowBefore.snapshot.assets());
        store.saveFlow(task.id(), flowBefore);
        deniedAt = "intake";
        engine.run(task);

        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.blockedFindings).containsKey("intake");
        assertThat(flow.receipts).doesNotContainKey("intake");
        assertThat(flow.lastBlockReason).contains("本輪有工具呼叫遭拒").contains("Bash");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }

    @Test void callShapeMismatchDoesNotBlockAReadOnlyNode() throws Exception {
        // #1016：分流有 git 權限但用了 `git -C <路徑> log`；不該因此每輪重跑到用完次數。
        deniedAt = "intake";
        engine.run(task);

        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.receipts).containsKey("intake");
        assertThat(flow.blockedFindings).doesNotContainKey("intake");
    }

    @Test void commandFailurePreservesEvidenceAndContinuesInsteadOfInventingPermissionGap() throws Exception {
        mode = "commandFailure";
        deniedAt = "intake";
        engine.run(task);
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.receipts).containsKey("intake");
        assertThat(flow.blockedFindings).doesNotContainKey("intake");
        assertThat(flow.context).contains("不代表權限拒絕", "new blank line at EOF");
        assertThat(calls).anyMatch(c -> c.startsWith("implementation:"));
    }

    @Test void deniedToolDoesNotBlockAWorkspaceNodeWhoseOutputIsAnArtifact() throws Exception {
        // #1014：implementation 成功並提交，只因為 for 迴圈跑 mvn 被拒就被否決，導致 verification 永遠啟動不了。
        deniedAt = "implementation";
        engine.run(task);

        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.receipts).containsKey("implementation");
        assertThat(flow.blockedFindings).doesNotContainKey("implementation");
        assertThat(calls).anyMatch(c -> c.startsWith("verification:"));
    }

    @Test void deniedToolDoesNotDoubleBlockAnAlreadyBlockedReport() throws Exception {
        deniedAt = "verification";
        var blocked = blockedVerificationAtLimit();

        // 原本的阻礙原因要保留，不能被工具遭拒的訊息取代。
        assertThat(blocked.lastBlockReason).doesNotContain("本輪有工具呼叫遭拒");
    }

    private FlowRun blockedVerificationAtLimit() throws Exception {
        var initial=store.flow(task.id()).orElseThrow();
        ObjectNode def=mapper.valueToTree(initial.snapshot.definition());
        ((ObjectNode)def.path("project")).put("requirePlanApproval",true);
        initial.snapshot=new TeamDefinition.Snapshot(initial.snapshot.revision(),mapper.treeToValue(def,TeamDefinition.class),initial.snapshot.repository(),initial.snapshot.assets());
        store.saveFlow(task.id(),initial);engine.run(task);
        var waiting=store.flow(task.id()).orElseThrow();
        List<Runnable> jobs=new ArrayList<>();
        engine.resume(task,"核准測試計畫 plan "+Traceability.digest(waiting.receipts.get("plan")),"u",jobs::add);
        mode="blocked";jobs.getFirst().run();
        var blocked=store.flow(task.id()).orElseThrow();
        blocked.visits.put("verification",blocked.snapshot.definition().nodes().get("verification").maxVisits()); blocked.repeats.put("verification",blocked.snapshot.definition().nodes().get("verification").maxVisits());
        blocked.recoveryRevisions.add(blocked.snapshot.revision());
        store.saveFlow(task.id(),blocked);
        assertThat(blocked.attemptHeads).containsEntry("verification","head1");
        task=store.find(task.id()).orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        return blocked;
    }

    @Test void migratedConfigurationNeedsExplicitSingleRecoveryAndFreshPlanApproval() throws Exception {
        var initial=store.flow(task.id()).orElseThrow();
        ObjectNode def=mapper.valueToTree(initial.snapshot.definition());
        ((ObjectNode)def.path("project")).put("requirePlanApproval",true);
        initial.snapshot=new TeamDefinition.Snapshot("before",mapper.treeToValue(def,TeamDefinition.class),initial.snapshot.repository(),initial.snapshot.assets());
        store.saveFlow(task.id(),initial);engine.run(task);
        var flow=store.flow(task.id()).orElseThrow();
        ((ObjectNode)def.path("project")).put("testInstructions","fixed capability instructions");
        var target=new TeamDefinition.Snapshot("after",mapper.treeToValue(def,TeamDefinition.class),flow.snapshot.repository(),flow.snapshot.assets());
        flow.node="triage";flow.visits.put("verification",3); flow.repeats.put("verification",3);
        TeamMigration.apply(flow,target,TeamMigration.preview(flow.snapshot,target).token());store.saveFlow(task.id(),flow);
        List<Runnable> jobs=new ArrayList<>();
        engine.resume(task,"核准恢復驗收 verification wrong","u",jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().recoveryGrants).isEmpty();
        engine.resume(task,"核准恢復驗收 verification after","u",jobs::add);
        var pending=store.flow(task.id()).orElseThrow();
        assertThat(pending.recoveryGrants).containsEntry("verification","after");
        assertThat(pending.planApprovals).isEmpty();assertThat(jobs).isEmpty();
        int before=pending.transitions;
        engine.resume(task,"核准測試計畫 plan "+Traceability.digest(pending.receipts.get("plan")),"u",jobs::add);
        assertThat(jobs).hasSize(1);jobs.getFirst().run();
        var completed=store.flow(task.id()).orElseThrow();
        assertThat(completed.visits.get("verification")).isEqualTo(4);
        assertThat(completed.recoveryGrants).isEmpty();
        assertThat(completed.recoveryRevisions).containsExactly("after");
        assertThat(completed.transitions).isGreaterThan(before);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
        completed.activeNode=null;
        assertThatThrownBy(()->VerificationRecovery.authorize(completed,"verification","after","u")).hasMessageContaining("已使用");
    }
    /** 參數被 CLI 拒絕時模型完全沒跑，計數與一次性授權必須原樣還原（#1014）。 */
    @Test void cliUsageErrorRestoresVisitAndRecoveryGrantBecauseNoModelRan() throws Exception {
        var initial=store.flow(task.id()).orElseThrow();
        ObjectNode def=mapper.valueToTree(initial.snapshot.definition());
        ((ObjectNode)def.path("project")).put("requirePlanApproval",true);
        initial.snapshot=new TeamDefinition.Snapshot("before",mapper.treeToValue(def,TeamDefinition.class),initial.snapshot.repository(),initial.snapshot.assets());
        store.saveFlow(task.id(),initial);engine.run(task);
        var flow=store.flow(task.id()).orElseThrow();
        ((ObjectNode)def.path("project")).put("testInstructions","fixed capability instructions");
        var target=new TeamDefinition.Snapshot("after",mapper.treeToValue(def,TeamDefinition.class),flow.snapshot.repository(),flow.snapshot.assets());
        flow.node="triage";flow.visits.put("verification",3); flow.repeats.put("verification",3);
        TeamMigration.apply(flow,target,TeamMigration.preview(flow.snapshot,target).token());store.saveFlow(task.id(),flow);
        List<Runnable> jobs=new ArrayList<>();
        engine.resume(task,"核准恢復驗收 verification after","u",jobs::add);
        var pending=store.flow(task.id()).orElseThrow();
        int transitionsBefore=pending.transitions;
        engine.resume(task,"核准測試計畫 plan "+Traceability.digest(pending.receipts.get("plan")),"u",jobs::add);
        mode="usage";
        assertThat(jobs).hasSize(1);jobs.getFirst().run();

        var saved=store.flow(task.id()).orElseThrow();
        assertThat(saved.visits.get("verification")).isEqualTo(3);
        assertThat(saved.transitions).isEqualTo(transitionsBefore);
        assertThat(saved.recoveryGrants).containsEntry("verification","after");
        assertThat(saved.recoveryRevisions).doesNotContain("after");
        assertThat(saved.activeNode).isNull();
        assertThat(saved.planApprovals).containsKey("plan");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        // 模型根本沒被呼叫，直接續跑就是正確的下一步，因此會附「繼續執行」按鈕。
        verify(slack).post(any(),any(),any(),argThat((String t)->t.contains("本次沒有真的執行 agent")&&t.contains("已還原")
                &&t.contains("繼續執行")),any());
        verifyNoInteractions(publisher);
    }
    @Test void retryCapDoesNotConsumeAnotherVisitOrHideOriginalFailure() {
        when(props.briefReports()).thenReturn(true);
        var flow = store.flow(task.id()).orElseThrow();
        int limit = flow.snapshot.definition().nodes().get(flow.node).maxVisits();
        flow.visits.put(flow.node, limit); flow.repeats.put(flow.node, limit); flow.transitions = 9;
        flow.lastBlockReason = "QA bwrap: Can't mkdir .agents: Read-only file system";
        store.saveFlow(task.id(), flow);
        engine.run(task); engine.run(task);
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.transitions).isEqualTo(9);
        assertThat(saved.visits.get(flow.node)).isEqualTo(limit);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(executor, publisher);
        // 摘要模式下「看完整報告」是按鈕，所以走帶 blocks 的多載。
        verify(slack, times(2)).post(any(), any(), any(), argThat((String text) ->
                text.contains("自動處理已達上限") && !text.contains("QA bwrap:")
                && !text.contains("token") && !text.contains("agent")
                && text.length() < 1800 && !text.contains("具體答案")), any());
    }
    @Test void oldBlockedSnapshotCanAutomaticallyReachResponsibleTriageDespiteBothCaps() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage";
        flow.lastBlockReason = "verification：SC-04 缺少精確失敗測試";
        flow.visits.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits()); flow.repeats.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits());
        flow.transitions = flow.snapshot.definition().maxTransitions();
        store.saveFlow(task.id(), flow);

        engine.run(task);

        var saved = store.flow(task.id()).orElseThrow();
        assertThat(calls).containsExactly("triage:coordinator");
        assertThat(saved.automaticHandoffs).isEqualTo(1);
        assertThat(saved.visits.get("triage")).isEqualTo(4);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }

    @Test void boundedAutomaticHandoffRoutesRepairAndReverificationWithoutResettingHistory() {
        mode = "automaticRepair";

        engine.run(task);

        var saved = store.flow(task.id()).orElseThrow();
        assertThat(calls).containsSubsequence("verification:tester", "triage:coordinator",
                "implementation:builder", "frontend:frontend", "verification:tester", "review:security_auditor");
        assertThat(saved.automaticHandoffs).isEqualTo(1);
        assertThat(saved.automaticHandoffHops).isZero();
        assertThat(saved.transitions).isGreaterThan(saved.snapshot.definition().maxTransitions());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test void automaticHandoffBudgetStillStopsARealLoop() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage";
        flow.lastBlockReason = "同一阻礙仍未解除";
        flow.automaticHandoff = "evidence";
        flow.automaticHandoffs = AutomaticHandoff.LIMIT;
        flow.visits.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits()); flow.repeats.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits());
        store.saveFlow(task.id(), flow);

        engine.run(task);

        assertThat(calls).isEmpty();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        // 額度用完時會附延長授權按鈕，因此走的是帶 blocks 的多載。
        verify(slack).post(any(), any(), any(), contains("自動處理已達上限"), any());
    }
    @Test void legacyPerHopKeysAreCollapsedBeforeApplyingIncidentBudget() {
        var flow = store.flow(task.id()).orElseThrow();
        String first = "a".repeat(64), second = "b".repeat(64);
        flow.node = "triage"; flow.lastBlockReason = "新的可修復問題"; flow.automaticHandoff = "fresh";
        flow.automaticHandoffKeys.addAll(List.of(first + ":verification:7", first + ":triage:5",
                second + ":verification:8", second + ":triage:6",
                "incident:" + "c".repeat(64), "incident:" + "d".repeat(64)));
        flow.automaticHandoffs = 6;
        flow.visits.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits()); flow.repeats.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits());
        store.saveFlow(task.id(), flow);

        engine.run(task);

        var saved = store.flow(task.id()).orElseThrow();
        assertThat(calls).containsExactly("triage:coordinator");
        assertThat(saved.automaticHandoffs).isEqualTo(5);
        assertThat(saved.automaticHandoffKeys).contains("incident:" + first, "incident:" + second,
                "incident:" + "c".repeat(64), "incident:" + "d".repeat(64), "incident:fresh");
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY),
                contains("6→4"));
    }
    @Test void acceptanceOwnerCanGrantBoundedNonReplayableIncidentExtension() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage"; flow.lastBlockReason = "第七個獨立問題"; flow.automaticHandoff = "seventh";
        for (int i = 0; i < AutomaticHandoff.LIMIT; i++) flow.automaticHandoffKeys.add("incident:used-" + i);
        flow.automaticHandoffs = AutomaticHandoff.LIMIT;
        flow.visits.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits()); flow.repeats.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits());
        store.saveFlow(task.id(), flow); engine.run(task);
        String token = AutomaticHandoff.extensionToken(store.flow(task.id()).orElseThrow(), null);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "核准延長自動交接 " + token, "u", jobs::add);

        var extended = store.flow(task.id()).orElseThrow();
        assertThat(extended.automaticHandoffExtraBudget).isEqualTo(AutomaticHandoff.EXTENSION_SIZE);
        assertThat(AutomaticHandoff.effectiveLimit(extended)).isEqualTo(8);
        assertThat(extended.automaticHandoffExtensionKeys).containsExactly(token);
        assertThat(jobs).hasSize(1);
        engine.resume(task, "核准延長自動交接 " + token, "u", jobs::add);
        assertThat(jobs).hasSize(1);
    }
    @Test void afterConfigUpdateTheStopMessageOffersAnExtensionThatActuallyRunsTheNextStep() {
        // #1017：套用配置更新會清空 automaticHandoff 與額外額度，已用 10 件保留、上限回到 6。
        // 舊版判斷「可以延長」卻產生不出授權碼，停止訊息沒有延長也沒有承接；修正前即使有碼也要連按三次。
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage"; flow.activeNode = null; flow.automaticHandoff = null;
        flow.lastBlockReason = "review：提前停止備援的產品缺陷";
        for (int i = 0; i < 10; i++) flow.automaticHandoffKeys.add("incident:used-" + i);
        flow.automaticHandoffs = 10; flow.automaticHandoffExtraBudget = 0;
        flow.transitions = flow.snapshot.definition().maxTransitions() + 27;
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "狀態", "u", jobs::add);

        String token = AutomaticHandoff.extensionToken(store.flow(task.id()).orElseThrow(), null);
        assertThat(token).isNotNull();
        verify(slack).post(any(), eq("c"), eq("t"), anyString(),
                argThat(blocks -> blocks != null && blocks.toString().contains("核准延長自動交接 " + token)));

        engine.resume(task, "核准延長自動交接 " + token, "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();

        assertThat(calls).first().isEqualTo("triage:coordinator");
        assertThat(store.flow(task.id()).orElseThrow().automaticHandoffs).isGreaterThanOrEqualTo(11);
    }
    @Test void sameBlockedIncidentCanTraverseConfiguredNodesButStillHasHopLimit() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage"; flow.automaticHandoff = "same-incident";
        flow.automaticHandoffKeys.add("incident:same-incident");
        flow.automaticHandoffs = 4; flow.automaticHandoffHops = AutomaticHandoff.HOP_LIMIT;
        flow.visits.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits()); flow.repeats.put("triage", flow.snapshot.definition().nodes().get("triage").maxVisits());
        store.saveFlow(task.id(), flow);

        engine.run(task);

        assertThat(calls).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().automaticHandoffs).isEqualTo(4);
        verify(slack).post(any(), any(), any(), contains("自動處理已達上限"));
    }
    @Test void totalCapDoesNotIncrementNodeVisit() {
        var flow = store.flow(task.id()).orElseThrow();
        flow.transitions = flow.snapshot.definition().maxTransitions();
        store.saveFlow(task.id(), flow); engine.run(task);
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.transitions).isEqualTo(flow.transitions);
        assertThat(saved.visits).isEmpty();
        verifyNoInteractions(executor, publisher);
    }
    @Test void migrationRequiresExactApprovalAndPersistsHistoryWithoutEnqueue() throws Exception {
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var old = catalog.snapshot(); ObjectNode definition = mapper.valueToTree(old.definition());
        ((ObjectNode)definition.path("project")).put("buildInstructions", "reviewed build instructions");
        var next = new TeamDefinition.Snapshot("next", mapper.treeToValue(definition, TeamDefinition.class), old.repository(), old.assets());
        when(catalog.snapshot()).thenReturn(next);
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "檢視配置更新", "u", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().snapshot).isEqualTo(old);
        engine.resume(task, "核准配置更新 wrong", "u", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().snapshot).isEqualTo(old);
        engine.resume(task, "核准配置更新 " + TeamMigration.preview(old, next).token(), "u", jobs::add);
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.snapshot).isEqualTo(next); assertThat(saved.migrationHistory).containsExactly(old);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(jobs).isEmpty(); verifyNoInteractions(executor, publisher);
    }
    @Test void nodeStuckAtItsLimitByAConfigGapCanRunAgainAfterTheConfigIsFixed() throws Exception {
        // #1016：測試計畫節點缺少文件驗收操作，連續受阻到重試上限。按選項、補充都不會重新執行；
        // 管理者補好配置並部署後，必須有一條「檢視 → 核准 → 重新執行這一步」的路。
        var flow = store.flow(task.id()).orElseThrow();
        var old = flow.snapshot;
        flow.node = "plan";
        flow.visits.put("plan", old.definition().nodes().get("plan").maxVisits()); flow.repeats.put("plan", old.definition().nodes().get("plan").maxVisits());
        var intake=(ObjectNode)report(TeamDefinition.Gate.REQUIREMENTS);
        assertThat(FlowGates.blockingReason(old.definition().nodes().get("intake"),intake,flow)).contains("任務契約");
        intake.putObject("task_contract").put("why","收件人需要通知").put("what","寄送郵件")
                .put("done_when","收件人收到一封信").putArray("assumptions");
        assertThat(FlowGates.blockingReason(old.definition().nodes().get("intake"),intake,flow)).isNull();
        flow.receipts.put("intake",intake);
        store.saveFlow(task.id(), flow);
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        List<Runnable> jobs = new ArrayList<>();

        // 卡在上限、尚無新配置：不提供會讓人誤以為能繼續的選項。
        engine.resume(task, "狀態", "u", jobs::add);
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) ->
                t.contains("這一步已經重試到上限") && t.contains("目前沒有可用的恢復方式") && !t.contains("繼續執行")));

        ObjectNode definition = mapper.valueToTree(old.definition());
        ((ObjectNode)definition.path("project")).put("testInstructions", "補上文件驗收操作");
        var next = new TeamDefinition.Snapshot("next", mapper.treeToValue(definition, TeamDefinition.class), old.repository(), old.assets());
        when(catalog.snapshot()).thenReturn(next);

        engine.resume(task, "狀態", "u", jobs::add);
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("請先按「檢視配置更新」")), any());

        engine.resume(task, "核准配置更新 " + TeamMigration.preview(old, next).token(), "u", jobs::add);
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("重新執行這一步")), any());
        assertThat(jobs).isEmpty();

        engine.resume(task, "核准恢復驗收 plan next", "u", jobs::add);
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.recoveryGrants).containsEntry("plan", "next");
        assertThat(saved.visits.get("plan")).isEqualTo(old.definition().nodes().get("plan").maxVisits());
        assertThat(jobs).hasSize(1);
    }

    // ---- 受保護路徑改派（#1014） ----

    /** 在任務快照加入 Codex 實作角色與實作節點的改派設定；原角色 runtime 視 .claude/ 為受保護路徑。 */
    void enableProtectedPathFallback() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode json = mapper.valueToTree(flow.snapshot.definition());
        ObjectNode role = ((ObjectNode) json.path("roles").path("builder")).deepCopy();
        role.put("runtime", "codex").put("botTokenEnv", "SLACK_BOT_TOKEN_BUILDER_CODEX").put("appTokenEnv", "SLACK_APP_TOKEN_BUILDER_CODEX");
        ((ObjectNode) json.path("roles")).set("builder_codex", role);
        var fallback = ((ObjectNode) json.path("nodes").path("implementation")).putObject("protectedPathFallback");
        fallback.put("role", "builder_codex"); fallback.putArray("paths").add(".claude/rules/**");
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(json, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        AgentRuntime claude = mock(AgentRuntime.class);
        when(claude.protectedWritePaths()).thenReturn(List.of(".claude/", ".git/"));
        when(claude.isProtectedWrite(anyString())).thenCallRealMethod();
        when(executor.runtimeFor("claude-code")).thenReturn(claude);
    }

    @Test void protectedFilesGoToTheFallbackRoleThenThePrimaryImplementerFinishes() throws Exception {
        // #1020：整個節點交給 Codex 時寫不了 .agents/、跑不了 Gradle。改成只交出受保護檔案，其餘由原角色完成。
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        // 只有改派段看得到這個變更；系統代為提交後，下游節點的起始 commit 已包含它。
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());

        engine.run(task);

        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.roleOverrides).isEmpty();
        assertThat(flow.delegatedParts.get("implementation").files()).containsExactly(".claude/rules/api-endpoints.md");
        assertThat(flow.delegatedParts.get("implementation").role()).isEqualTo("builder_codex");
        verify(workspace).commitPaths(eq("42"), eq(List.of(".claude/rules/api-endpoints.md")), contains("分段改派 builder_codex"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    Path enableProgramRules() throws Exception {
        mode = "protectedRule"; enableProtectedPathFallback();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode json = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) json.path("nodes").path("implementation").path("protectedPathFallback")).put("programRules", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(json, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()); store.saveFlow(task.id(), flow);
        Path file = tmp.resolve("work/.claude/rules/api-endpoints.md");
        Files.createDirectories(file.getParent()); Files.writeString(file, "old");
        return file;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void programRulesProposalIsAppliedAndPrimaryContinuesWithoutCodex(boolean requireApproval) throws Exception {
        Path file = enableProgramRules(); String path = ".claude/rules/api-endpoints.md";
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).put("requirePlanApproval", requireApproval)
                .put("autoApprovePlanWhenValid", requireApproval);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        when(executor.proposeRules(any(), any(), any(), anyList())).thenAnswer(call -> {
            if (requireApproval) {
                assertThat(store.flow(task.id()).orElseThrow().planApprovals).containsKey("plan");
                assertThat(PlanApproval.blockingReason(call.getArgument(1), "plan")).isNull();
            }
            List<RulesProposal.Original> originals = call.getArgument(3);
            var proposal = mapper.createObjectNode();
            proposal.putArray("changes").addObject().put("path", path).put("sha256", originals.getFirst().sha256()).put("content", "new");
            return new AgentRuntime.RuntimeResult("proposal", "", proposal, 0.01, false, null, "model", null);
        });
        when(workspace.auditPaths(eq("42"), anyString())).thenAnswer(c ->
                workspaceHead.equals("head1") && Files.readString(file).equals("new") ? List.of(path) : List.of());
        when(workspace.uncommittedPaths("42")).thenAnswer(c ->
                workspaceHead.equals("head1") && Files.readString(file).equals("new") ? List.of(path) : List.of());
        engine.run(task);
        assertThat(Files.readString(file)).isEqualTo("new");
        assertThat(calls).contains("implementation:builder").doesNotContain("implementation:builder_codex");
        assertThat(store.flow("42").orElseThrow().delegatedParts.get("implementation").role()).isEqualTo("builder");
        verify(workspace).commitPaths(eq("42"), eq(List.of(path)), anyString());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void invalidProgramRulesProposalFallsBackWithoutWriting() throws Exception {
        Path file = enableProgramRules();
        when(executor.proposeRules(any(), any(), any(), anyList())).thenReturn(
                new AgentRuntime.RuntimeResult("proposal", "", mapper.createObjectNode(), null, false, null, "model", null));
        engine.run(task);
        assertThat(Files.readString(file)).isEqualTo("old");
        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void programRulesQuotaKeepsCurrentNodeWithoutResumingTheProposalSession() throws Exception {
        Path file = enableProgramRules();
        store.saveCheckpoint(new Checkpoint("42", "plan", "codex", "old-model", "previous-session", "old plan", "head1", null));
        when(executor.proposeRules(any(), any(), any(), anyList())).thenThrow(new com.zipe.aiteam.runtime.QuotaExceeded("usage limit reached"));
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.WAITING_QUOTA);
        var checkpoint = store.checkpoint("42").orElseThrow();
        assertThat(checkpoint.role()).isEqualTo("implementation");
        assertThat(checkpoint.runtime()).isEqualTo("claude-code");
        assertThat(checkpoint.sessionId()).isNull();
        assertThat(Files.readString(file)).isEqualTo("old");
        assertThat(calls).doesNotContain("implementation:builder_codex");
    }

    @Test void oldSnapshotDoesNotInvokeProgramWriter() throws Exception {
        mode = "protectedRule"; enableProtectedPathFallback(); engine.run(task);
        verify(executor, never()).proposeRules(any(), any(), any(), anyList());
        assertThat(calls).contains("implementation:builder_codex");
    }

    @Test void programWriterDoesNotOverrideProjectProtectedPaths() throws Exception {
        Path file = enableProgramRules(); var flow = store.flow("42").orElseThrow();
        ObjectNode tree = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) tree.path("project")).putArray("protectedPaths").add(".claude/rules/**");
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()); store.saveFlow("42", flow);
        engine.run(task);
        verify(executor, never()).proposeRules(any(), any(), any(), anyList());
        assertThat(Files.readString(file)).isEqualTo("old");
    }

    @Test void completedDelegationSurvivesUnrelatedHeadChangeButChangedTargetIsDelegatedAgain() throws Exception {
        mode = "protectedRule"; enableProtectedPathFallback(); engine.run(task);
        calls.clear(); workspaceHead = "head2";
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "implementation"; flow.activeNode = null;
        flow.receipts.remove("implementation"); flow.priorReceipts.clear();
        when(workspace.compareFiles(eq("42"), anyString(), eq("head2"), anyList()))
                .thenReturn(List.of(new WorkspaceManager.FileIdentity(".claude/rules/api-endpoints.md", "blob1", "blob1")));
        store.saveFlow(task.id(), flow); engine.run(task);
        assertThat(calls).contains("implementation:builder").doesNotContain("implementation:builder_codex");

        calls.clear(); flow = store.flow(task.id()).orElseThrow();
        flow.node = "implementation"; flow.activeNode = null;
        flow.receipts.remove("implementation"); flow.priorReceipts.clear();
        workspaceHead = "head3";
        when(workspace.compareFiles(eq("42"), anyString(), eq("head3"), anyList()))
                .thenReturn(List.of(new WorkspaceManager.FileIdentity(".claude/rules/api-endpoints.md", "blob1", "blob2")));
        store.saveFlow(task.id(), flow); engine.run(task);
        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
    }

    private void enableCapabilityPlanning() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        definition.withObject("/project/autonomy").put("autonomousResolution", true)
                .put("capabilityPlanning", true).put("deferUnverifiable", true);
        flow.snapshot = new TeamDefinition.Snapshot("capabilities", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }

    @Test void intakeConsultsBeforeFreezingThePlanAndKeepsTheMissingOperationBlocked() throws Exception {
        enableCollaboration();
        enableCapabilityPlanning();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        definition.withObject("/nodes/intake").putArray("consultRoles").add("builder");
        var team = mapper.treeToValue(definition, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot("intake-repair", team, flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        mode = "capabilityMissing";
        engine.run(task);
        flow = store.flow(task.id()).orElseThrow();
        assertThat(consults).containsExactly("builder");
        assertThat(flow.consultations.getFirst().node()).isEqualTo("intake");
        assertThat(flow.blockedFindings).containsKey("plan");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void pmRequestsOneRepairProposalForBothMissingOperationsBeforeEscalating() throws Exception {
        enableCollaboration();
        enableCapabilityPlanning();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        definition.withObject("/nodes/triage").putArray("consultRoles").add("builder");
        var team = mapper.treeToValue(definition, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot("repair", team, flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        mode = "capabilityMissing";
        engine.run(task);
        assertThat(consults).containsExactly("builder");
        flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.consultations.getFirst().question()).contains("service-stop", "service-stopped", "獨立重驗");
        assertThat(flow.consultUsed).isEqualTo(1);
        assertThat(flow.consultations.getFirst().evidence()).contains("配置草案", "proposed-op");
        assertThat(flow.snapshot.definition().project().operations()).doesNotContainKey("proposed-op");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void missingRequiredOperationsReachPmBeforeImplementation() throws Exception {
        enableCapabilityPlanning();
        mode = "capabilityMissing";
        engine.run(task);
        assertThat(calls).containsSubsequence("plan:tester", "triage:coordinator")
                .noneMatch(c -> c.startsWith("implementation:") || c.startsWith("deploy:"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.blockedFindings).containsKey("plan");
        assertThat(flow.context).contains("deploy/service-stop", "deploy/service-stopped", "R1-A1", "重新核對收據");
        verifyNoInteractions(publisher);
    }

    @Test void rejectedDispatchConsultsOnceAcrossVisitsWithoutGrantingAccess() throws Exception {
        enableAgentDispatch();
        enableCollaboration();
        enableCapabilityPlanning();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        definition.withObject("/nodes/triage").putArray("consultRoles").add("builder");
        var team = mapper.treeToValue(definition, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot("repair", team, flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        mode = "dispatchRejectedPlan";
        engine.run(task);
        flow = store.flow(task.id()).orElseThrow();
        assertThat(consults).containsExactly("builder");
        assertThat(flow.consultUsed).isEqualTo(1);
        assertThat(flow.receipts).doesNotContainKeys("plan", "implementation");
        assertThat(calls.stream().filter(c -> c.startsWith("plan:"))).hasSize(1);
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void rejectedReadyPlanCannotBounceBetweenDispatchAndImplementation() throws Exception {
        enableAgentDispatch();
        enableCapabilityPlanning();
        mode = "dispatchRejectedPlan";
        engine.run(task);
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.blockedFindings.get("plan").path("status").asText()).isEqualTo("READY");
        assertThat(flow.receipts).doesNotContainKeys("plan", "implementation");
        assertThat(calls.stream().filter(c -> c.startsWith("plan:"))).hasSize(1);
        assertThat(calls.stream().filter(c -> c.startsWith("triage:"))).hasSize(2);
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
        assertThat(flow.context).contains("計畫 plan 未獲系統採納", "deploy/service-stop");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void pmReassignsAuthorizedRepairAndRechecksBeforeApproval() throws Exception {
        enableAgentDispatch();
        enableCapabilityPlanning();
        mode = "dispatchCapability";
        engine.run(task);
        assertThat(calls).containsSubsequence("implementation:infrastructure", "verification:tester",
                "triage:coordinator", "implementation:infrastructure", "verification:tester", "review:security_auditor");
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.assignments.get("implementation").source()).isEqualTo("triage");
        assertThat(flow.blockedFindings).doesNotContainKey("verification");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test void conflictingDeferredPlanIsCorrectedOnceWithoutTriage() throws Exception {
        enablePlanDeferral(); mode = "planConflictOnce"; engine.run(task);
        assertThat(calls.stream().filter(v -> v.startsWith("plan:"))).hasSize(2);
        assertThat(calls).doesNotContain("triage:coordinator");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().visits.get("plan")).isEqualTo(1);
    }

    @Test void recurringPlanConflictUsesNormalBlockedRouteAfterOneCorrection() throws Exception {
        enablePlanDeferral(); mode = "planConflictAlways"; engine.run(task);
        assertThat(calls).contains("triage:coordinator");
        assertThat(store.flow(task.id()).orElseThrow().systemRetries).containsEntry("plan#plan-format", 1);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }

    /** #1071：角色回報受阻、交給人時，原始原因先經說明 agent（帶任務近期紀錄）翻成白話，不直接貼系統字串。 */
    @Test void blockedReportStopIsExplainedWithTheTasksRecentHistory() throws Exception {
        when(audit.recent("42", 20)).thenReturn(List.of("12-05 20:00 system REJECTED：服務檢查引用未知驗收項目"));
        when(explainer.explainStop(any(), any(), any(), any(), any())).thenReturn("*結論：需要你決定下一步*\n白話說明");
        enablePlanDeferral(); mode = "planConflictAlways"; engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verify(explainer).explainStop(eq(task), contains("這一步停下"), anyString(),
                argThat(options -> options != null && !options.isEmpty()),
                argThat(context -> context.history().contains("12-05 20:00 system REJECTED：服務檢查引用未知驗收項目")));
        verify(slack, atLeastOnce()).post(any(), eq("c"), eq("t"), contains("白話說明"), any());
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_STATE), startsWith("停給人："));
        // 受阻原因進稽核，下次停止的說明才看得出經過。
        verify(audit, atLeastOnce()).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_REJECTED), startsWith("節點 plan："));
    }

    void enablePlanDeferral() throws Exception {
        enableAutonomy();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project").path("autonomy")).put("deferUnverifiable", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }

    @Test void delegatedPartReportingPartialStillHandsOverToThePrimaryImplementer() throws Exception {
        // #1054：codex 兩次都改好並提交受保護檔案，卻因 PARTIAL 被當成整個實作的結果，主實作段一次都沒跑。
        mode = "protectedRulePartial";
        enableProtectedPathFallback();
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());

        engine.run(task);

        verify(executor,atLeast(2)).inspectImplementation(any(),any(),anyString(),contains("+work"));
        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
        assertThat(store.flow(task.id()).orElseThrow().delegatedParts).containsKey("implementation");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test void partialDelegatedPartThatChangedNothingIsNotTreatedAsDone() throws Exception {
        mode = "protectedRulePartial";
        enableProtectedPathFallback();
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of());

        engine.run(task);

        assertThat(calls).contains("implementation:builder_codex").doesNotContain("implementation:builder");
        assertThat(store.flow(task.id()).orElseThrow().delegatedParts).doesNotContainKey("implementation");
    }

    @Test void delegatedPartTouchingAnythingOutsideTheAllowedPathsStops() throws Exception {
        // 改派段只准動允許範圍：連一般檔案（例如 .agents/ 的 skill）也不行，那是原角色的工作。
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md", ".agents/skills/x/SKILL.md"));

        engine.run(task);

        assertThat(calls).contains("implementation:builder_codex").doesNotContain("implementation:builder")
                .noneMatch(c -> c.startsWith("verification:"));
        assertThat(task.state()).isNotEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(workspace, never()).commitPaths(eq("42"), anyList(), contains("改派"));
        verify(audit).record(eq("42"), any(), eq(AuditLog.ACTION_DENIED), contains(".agents/skills/x/SKILL.md"));
    }

    @Test void leftoverChangesFromThePreviousRoundAreNotCountedAsTheDelegatedPart() throws Exception {
        // dynamic-api #1002：上一輪實作留下未提交的 Dockerfile 等修改，改派段只改 .claude/rules，卻被判越權。
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.uncommittedStates("42")).thenReturn(Map.of("backend/Dockerfile", "h1", "README.md", "h2"));
        when(workspace.contentStates(eq("42"), anyCollection())).thenReturn(Map.of("backend/Dockerfile", "h1", "README.md", "h2"));
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md", "README.md", "backend/Dockerfile"), List.of());
        when(workspace.auditPaths(eq("42"), anyString()))
                .thenReturn(List.of(".claude/rules/api-endpoints.md", "README.md", "backend/Dockerfile"), List.of());

        engine.run(task);

        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
        assertThat(store.flow(task.id()).orElseThrow().delegatedParts.get("implementation").files()).containsExactly(".claude/rules/api-endpoints.md");
        verify(workspace).commitPaths(eq("42"), eq(List.of(".claude/rules/api-endpoints.md")), contains("分段改派 builder_codex"));
    }

    @Test void leftoverProtectedFileFromAnEarlierDelegatedPartIsStillCommittedByIt() throws Exception {
        // #1002：上一次改派段改好 .claude/rules 卻沒提交；重跑時內容沒變，仍要由改派段提交，原角色寫不了 .claude/。
        mode = "protectedRule";
        enableProtectedPathFallback();
        Map<String, String> states = Map.of(".claude/rules/api-endpoints.md", "h0", "backend/Dockerfile", "h1");
        when(workspace.uncommittedStates("42")).thenReturn(states);
        when(workspace.contentStates(eq("42"), anyCollection())).thenReturn(states);
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md", "backend/Dockerfile"), List.of());
        when(workspace.auditPaths(eq("42"), anyString()))
                .thenReturn(List.of(".claude/rules/api-endpoints.md", "backend/Dockerfile"), List.of());

        engine.run(task);

        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");
        verify(workspace).commitPaths(eq("42"), eq(List.of(".claude/rules/api-endpoints.md")), contains("分段改派 builder_codex"));
    }

    @Test void delegatedPartEditingALeftoverFileOutsideTheAllowedPathsStillStops() throws Exception {
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.uncommittedStates("42")).thenReturn(Map.of("backend/Dockerfile", "h1"));
        when(workspace.contentStates(eq("42"), anyCollection())).thenReturn(Map.of("backend/Dockerfile", "h9"));
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md", "backend/Dockerfile"));

        engine.run(task);

        assertThat(calls).contains("implementation:builder_codex").doesNotContain("implementation:builder");
        verify(workspace, never()).commitPaths(eq("42"), anyList(), contains("改派"));
        verify(audit).record(eq("42"), any(), eq(AuditLog.ACTION_DENIED), contains("backend/Dockerfile"));
    }

    @Test void delegatedPartCannotEditAnotherFileInTheSameAllowedDirectory() throws Exception {
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/not-requested.md"));
        engine.run(task);
        assertThat(calls).contains("implementation:builder_codex").doesNotContain("implementation:builder")
                .noneMatch(c -> c.startsWith("verification:"));
        verify(workspace, never()).commitPaths(eq("42"), anyList(), contains("改派"));
    }

    @Test void reassignedImplementerTouchingSettingsStopsBeforeAnyDownstreamStep() throws Exception {
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md", ".claude/settings.json"));

        engine.run(task);

        assertThat(calls).contains("implementation:builder_codex").noneMatch(c -> c.startsWith("verification:"));
        assertThat(task.state()).isNotEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(workspace, never()).commitPaths(eq("42"), anyList(), contains("改派"));
        verify(audit).record(eq("42"), any(), eq(AuditLog.ACTION_DENIED), contains(".claude/settings.json"));
    }

    @Test void resumingAfterQuotaSkipsTheCompletedDelegatedPart() throws Exception {
        // 改派段已提交、原角色跑到一半額度用完：續跑只接原角色的 session，不重跑改派段。
        mode = "protectedRuleQuota";
        enableProtectedPathFallback();
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.WAITING_QUOTA);
        assertThat(calls).containsSubsequence("implementation:builder_codex", "implementation:builder");

        calls.clear(); mode = "protectedRule"; List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, null, "u", jobs::add); jobs.get(0).run();

        assertThat(calls).first().isEqualTo("implementation:builder");
        assertThat(calls).doesNotContain("implementation:builder_codex");
        verify(workspace, times(1)).commitPaths(eq("42"), anyList(), contains("分段改派"));
    }

    @Test void legacyWholeNodeReassignmentIsKeptForTasksThatAlreadyChoseIt() throws Exception {
        // 部署前已整節點改派的任務（例如 #1020）中途不換規則。
        mode = "protectedRule";
        enableProtectedPathFallback();
        var flow = store.flow(task.id()).orElseThrow();
        flow.roleOverrides.put("implementation", "builder_codex"); store.saveFlow(task.id(), flow);
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());

        engine.run(task);

        assertThat(calls).contains("implementation:builder_codex").doesNotContain("implementation:builder");
        assertThat(store.flow(task.id()).orElseThrow().delegatedParts).isEmpty();
        verify(workspace).commitPaths(eq("42"), eq(List.of(".claude/rules/api-endpoints.md")), contains("改派 builder_codex"));
    }

    @Test void ordinaryChangesStayWithTheConfiguredImplementer() throws Exception {
        enableProtectedPathFallback();
        engine.run(task);
        assertThat(calls).contains("implementation:builder").doesNotContain("implementation:builder_codex");
        assertThat(store.flow(task.id()).orElseThrow().roleOverrides).isEmpty();
    }

    @Test void approvedPlanCanBeViewedWhileTheTaskIsRunningWithoutApprovalButtons() {
        // 自動核准後的訊息叫人「檢視測試計畫」，但當時任務在執行，以前一律被「目前為 STAGE_RUNNING」擋掉。
        engine.run(task);
        task.state(Task.State.STAGE_RUNNING); store.save(task);
        when(slack.post(any(), any(), any(), anyString())).thenReturn("sent");
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "檢視測試計畫", "u", jobs::add);
        assertThat(jobs).isEmpty();
        verify(slack).post(any(), any(), any(), contains("這份計畫已核准"));
        verify(slack, never()).post(any(), any(), any(), contains("測試計畫已完整列出"), anyList());
        verify(slack, never()).post(any(), any(), any(), contains("不能新增續跑"));
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.STAGE_RUNNING);
    }
    @Test void automaticApprovalRejectsStalePlanAndReturnsToPlanner() throws Exception {
        var f = store.flow("42").orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project").put("requirePlanApproval",true);
        f.snapshot = new TeamDefinition.Snapshot("manual",mapper.treeToValue(d,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        store.saveFlow("42",f);
        engine.run(task);
        f = store.flow("42").orElseThrow();
        assertThat(f.node).isEqualTo("verification");
        d.withObject("/project").put("autoApprovePlanWhenValid",true);
        f.snapshot = new TeamDefinition.Snapshot("auto",mapper.treeToValue(d,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        ((ObjectNode)f.receipts.get("plan")).put("baseline_revision","obsolete");
        Object action=org.springframework.test.util.ReflectionTestUtils.invokeMethod(engine,"enterNode",task,f,
                f.snapshot.definition().nodes().get(f.node));
        assertThat(action).isEqualTo(FlowEngine.StepAction.RECHECK);
        assertThat(f.node).isEqualTo("plan");
        assertThat(f.receipts).doesNotContainKey("plan");
        assertThat(f.planApprovals).isEmpty();
        assertThat(f.context).contains("測試計畫引用的需求基準版本不符");
        verifyNoInteractions(publisher);
    }

    @Test void planApprovalQueuesExactlyOnceButDoesNotPublish() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode)definition.path("project")).put("requirePlanApproval", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).doesNotContain("verification:tester", "review:security_auditor");
        var waiting = store.flow(task.id()).orElseThrow();
        waiting.visits.put("triage", 3); waiting.repeats.put("triage", 3); store.saveFlow(task.id(), waiting);
        when(slack.post(any(), any(), any(), anyString())).thenReturn("sent");
        List<Runnable> displayJobs = new ArrayList<>();
        engine.resume(task, "檢視測試計畫", "u", displayJobs::add);
        assertThat(displayJobs).isEmpty();
        verify(slack).post(any(), any(), any(), contains("測試計畫已完整列出"), anyList());
        assertThat(store.flow(task.id()).orElseThrow().visits.get("triage")).isEqualTo(3);
        String digest = Traceability.digest(waiting.receipts.get("plan"));
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "核准測試計畫 plan wrong", "u", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().planApprovals).isEmpty();
        var decision = new com.zipe.aiteam.slack.PlanReview.Decision(task.id(), "plan", digest, waiting.snapshot.revision(), waiting.baselineRevision);
        engine.planDecision(task, "u", decision, true, "wrong-channel", task.slackThreadTs(), jobs::add);
        engine.planDecision(task, "stranger", decision, true, task.slackChannel(), task.slackThreadTs(), jobs::add);
        engine.planDecision(task, "u", new com.zipe.aiteam.slack.PlanReview.Decision(task.id(), "plan", digest, "stale", waiting.baselineRevision), true, task.slackChannel(), task.slackThreadTs(), jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().planApprovals).isEmpty();
        assertThat(jobs).isEmpty();
        engine.planDecision(task, "u", decision, false, task.slackChannel(), task.slackThreadTs(), jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().planApprovals).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().pendingPlanRevision).isEqualTo("plan");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(jobs).isEmpty();
        engine.planDecision(task, "u", decision, true, task.slackChannel(), task.slackThreadTs(), jobs::add);
        engine.planDecision(task, "u", decision, true, task.slackChannel(), task.slackThreadTs(), jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().pendingPlanRevision).isNull();
        assertThat(jobs).hasSize(1);
        assertThat(store.flow(task.id()).orElseThrow().planApprovals).containsKey("plan");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        engine.resume(task, "核准測試計畫 plan " + digest, "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().visits.get("triage")).isEqualTo(3);
        verifyNoInteractions(publisher);
    }
    @Test void explicitRecoveryRequiresValidApprovalAndQueuesOnlyOnce() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode)definition.path("project")).put("requirePlanApproval", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow); engine.run(task);
        List<Runnable> jobs = new ArrayList<>();
        assertThatThrownBy(() -> engine.resumeApprovedPlan(task, jobs::add)).hasMessageContaining("沒有有效");
        var waiting = store.flow(task.id()).orElseThrow();
        var approval = PlanApproval.approve(waiting, "plan", Traceability.digest(waiting.receipts.get("plan")), "u");
        waiting.planApprovals.put("plan", approval); store.saveFlow(task.id(), waiting);
        engine.resumeApprovedPlan(task, jobs::add); engine.resumeApprovedPlan(task, jobs::add);
        assertThat(jobs).hasSize(1);
        assertThat(store.flow(task.id()).orElseThrow().planApprovals.get("plan")).isEqualTo(approval);
        jobs.getFirst().run();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }
    private Path operationJob(FlowRun f, String state) throws Exception { return operationJob(f, state, "a".repeat(32), 1); }
    private Path operationJob(FlowRun f, String state, String id, long updated) throws Exception {
        when(props.homePath()).thenReturn(tmp);
        f.workspaceReady=true; f.activeNode=f.node;
        Path dir=tmp.resolve("operation-jobs/42");Files.createDirectories(dir);
        ObjectNode record=mapper.createObjectNode();
        record.put("version",1).put("id",id).put("task","42").put("node",f.node)
                .put("action","start").put("target","test-host").put("source_head","head1")
                .put("state",state).put("verified",true).put("updated",updated).put("deadline",java.time.Instant.now().getEpochSecond()+60);
        if (Set.of("SUCCEEDED", "FAILED").contains(state)) record.putObject("result").put("id",id)
                .put("action","start").put("target","test-host").put("exit_code",state.equals("SUCCEEDED") ? 0 : 1);
        Path file=dir.resolve(id+".json");Files.writeString(file,record.toString());return file;
    }
    @Test void pendingOperationWaitsWithoutAnotherModelOrNodeCount() throws Exception {
        FlowRun f=new FlowRun(catalog.snapshot());operationJob(f,"RUNNING");f.transitions=8;
        task.state(Task.State.STAGE_RUNNING);store.save(task);store.saveFlow(task.id(),f);
        engine.operationPoll=()->{try{operationJob(f,"SUCCEEDED");}catch(Exception e){throw new RuntimeException(e);}};
        assertThat(engine.reconcileOperations(task,f,f.snapshot.definition().nodes().get(f.node),null,false))
                .isEqualTo(FlowEngine.OperationDisposition.RESUME);
        assertThat(f.transitions).isEqualTo(8);assertThat(f.activeNode).isEqualTo(f.node);
        assertThat(f.context).contains("SUCCEEDED","只接續剩餘步驟");
        verifyNoInteractions(executor,publisher);
    }
    @Test void modelTimeoutReconcilesLateSuccessOnceWithoutNewStart() throws Exception {
        FlowRun f=new FlowRun(catalog.snapshot());operationJob(f,"SUCCEEDED");
        task.state(Task.State.STAGE_RUNNING);store.save(task);store.saveFlow(task.id(),f);
        assertThat(engine.reconcileOperations(task,f,f.snapshot.definition().nodes().get(f.node),null,true))
                .isEqualTo(FlowEngine.OperationDisposition.RESUME);
        assertThat(engine.reconcileOperations(task,f,f.snapshot.definition().nodes().get(f.node),null,true))
                .isEqualTo(FlowEngine.OperationDisposition.NONE);
        verifyNoInteractions(executor,publisher);
    }
    @Test void completedJobReferencedByPendingReportResumesOnlyOnce() throws Exception {
        enableService(true);
        FlowRun f = store.flow(task.id()).orElseThrow(); f.node = "deploy";
        operationJob(f, "SUCCEEDED");
        task.state(Task.State.STAGE_RUNNING); store.save(task);
        var node = f.snapshot.definition().nodes().get(f.node);
        ObjectNode report = mapper.createObjectNode().put("execution_status", "BLOCKED");
        ObjectNode failure = report.putObject("failure_report").put("observed_error", "OPERATION_PENDING");
        failure.put("evidence", "job=" + "b".repeat(32));
        assertThat(engine.reconcileOperations(task, f, node, report, false)).isEqualTo(FlowEngine.OperationDisposition.NONE);
        failure.put("evidence", "job=" + "a".repeat(32));
        assertThat(engine.reconcileOperations(task, f, node, report, false)).isEqualTo(FlowEngine.OperationDisposition.RESUME);
        assertThat(engine.reconcileOperations(task, f, node, report, false)).isEqualTo(FlowEngine.OperationDisposition.NONE);
        assertThat(f.context).contains("SUCCEEDED", "只接續剩餘步驟");
        verifyNoInteractions(executor, publisher);
    }
    @Test void failedJobReferencedByPendingReportRoutesUsingRealExitCode() throws Exception {
        enableService(true);
        FlowRun f = store.flow(task.id()).orElseThrow(); f.node = "deploy";
        operationJob(f, "FAILED");
        task.state(Task.State.STAGE_RUNNING); store.save(task);
        ObjectNode report = mapper.createObjectNode().put("execution_status", "BLOCKED");
        report.putObject("failure_report").put("observed_error", "OPERATION_PENDING").put("evidence", "a".repeat(32));
        assertThat(engine.reconcileOperations(task, f, f.snapshot.definition().nodes().get(f.node), report, false))
                .isEqualTo(FlowEngine.OperationDisposition.FAILED);
        assertThat(f.lastBlockReason).contains("固定執行器確認作業失敗", "exit=1");
    }
    @Test void pendingReportCitingSeveralJobsReconcilesTheOneNamedInFailureReport() throws Exception {
        // #1056：checks 同時引用已成功的 prepare 與前一次失敗的 job，真正回報「還在跑」的那個已經失敗。
        enableService(true);
        FlowRun f = store.flow(task.id()).orElseThrow(); f.node = "deploy";
        operationJob(f, "SUCCEEDED", "b".repeat(32), 1);
        operationJob(f, "FAILED", "c".repeat(32), 2);
        operationJob(f, "FAILED", "a".repeat(32), 3);
        task.state(Task.State.STAGE_RUNNING); store.save(task);
        ObjectNode report = mapper.createObjectNode().put("execution_status", "BLOCKED");
        report.putObject("failure_report").put("observed_error", "OPERATION_PENDING").put("evidence", "遠端 job ID：" + "c".repeat(32) + "。");
        report.putArray("checks").addObject().put("evidence", "prepare " + "b".repeat(32) + "；前一次 " + "a".repeat(32));
        assertThat(engine.reconcileOperations(task, f, f.snapshot.definition().nodes().get(f.node), report, false))
                .isEqualTo(FlowEngine.OperationDisposition.FAILED);
        assertThat(f.lastBlockReason).contains("固定執行器確認作業失敗", "c".repeat(32));
    }
    @Test void restartWithTrustedOperationQueuesSameTaskAndSnapshot() throws Exception {
        FlowRun f=new FlowRun(catalog.snapshot());operationJob(f,"RUNNING");
        task.state(Task.State.STAGE_RUNNING);store.save(task);store.saveFlow(task.id(),f);
        List<Runnable> queued=new ArrayList<>();engine.recover(task,queued::add);
        assertThat(queued).hasSize(1);assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        assertThat(store.flow(task.id()).orElseThrow().snapshot.revision()).isEqualTo(f.snapshot.revision());
        verifyNoInteractions(executor,publisher);
    }
    @Test void abortedTaskNeverAutomaticallyResumesAnOperation() throws Exception {
        FlowRun f=new FlowRun(catalog.snapshot());operationJob(f,"RUNNING");
        task.state(Task.State.ABORTED);store.save(task);store.saveFlow(task.id(),f);
        assertThat(engine.reconcileOperations(task,f,f.snapshot.definition().nodes().get(f.node),null,false))
                .isEqualTo(FlowEngine.OperationDisposition.STOP);
        verifyNoInteractions(executor,publisher);
    }
    @Test void closedParentRejectsUnsupportedExecutionAdviceForAnyQuestion() {
        var parent=new Task("1048","c","t","u","deploy");parent.state(Task.State.PR_CREATED);store.save(parent);
        FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.parentId="1048";
        assertThat(engine.dialogueReplyReason(task,f,"請輸入 @QA Agent 執行 重跑測試")).contains("已結案");
        assertThat(engine.dialogueReplyReason(task,f,"原任務已完成，未進行新的部署。")).isNull();
    }
    @Test void restartQueuesPersistedServiceDialogueWithoutChangingParentOrCounts() throws Exception {
        enableService(true);when(props.homePath()).thenReturn(tmp);
        FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.dialogueRole="builder";f.parentId="1048";f.node="dialogue";
        f.transitions=12;store.saveFlow(task.id(),f);task.state(Task.State.STAGE_RUNNING);store.save(task);
        var target=f.snapshot.definition().project().serviceTarget().name();
        var context=tmp.resolve("service-context");Files.createDirectories(context);
        var registration=mapper.createObjectNode().put("target",target);registration.putArray("access_endpoints").addObject();
        Files.writeString(context.resolve(target+".json"),registration.toString());
        var path=tmp.resolve("service-support/42/job.json");Files.createDirectories(path.getParent());
        Files.writeString(path,mapper.createObjectNode().put("version",1).put("task","42").put("parent","1048").put("target",target)
                .put("state","RUNNING").put("generation",engine.supportGeneration(task,f)).put("deadline",java.time.Instant.now().getEpochSecond()+60).toString());
        List<Runnable> queued=new ArrayList<>();engine.recover(task,queued::add);
        assertThat(queued).hasSize(1);assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        assertThat(store.flow("42").orElseThrow().transitions).isEqualTo(12);
        verifyNoInteractions(executor,publisher);
    }
    @Test void serviceDiagnosticRestartRequiresSameCleanSource() throws Exception {
        enableService(true);when(props.homePath()).thenReturn(tmp);
        FlowRun f=store.flow(task.id()).orElseThrow();f.node="service";f.activeNode="service";f.workspaceReady=true;
        f.transitions=8;f.visits.put("service",1);store.saveFlow(task.id(),f);
        task.state(Task.State.STAGE_RUNNING);store.save(task);
        var registration=mapper.createObjectNode().put("target","test-host");registration.putArray("access_endpoints").addObject();
        Files.createDirectories(tmp.resolve("service-context"));Files.writeString(tmp.resolve("service-context/test-host.json"),registration.toString());
        var path=tmp.resolve("service-support/42/job.json");Files.createDirectories(path.getParent());
        Files.writeString(path,mapper.createObjectNode().put("version",1).put("task","42").put("parent","42").put("target","test-host")
                .put("generation",engine.supportGeneration(task,f)).put("state","RUNNING").put("deadline",java.time.Instant.now().getEpochSecond()+60).toString());
        List<Runnable> queued=new ArrayList<>();engine.recover(task,queued::add);
        assertThat(queued).hasSize(1);assertThat(store.flow("42").orElseThrow().transitions).isEqualTo(8);
        queued.clear();workspaceHead="head2";task.state(Task.State.STAGE_RUNNING);store.save(task);
        engine.recover(task,queued::add);
        assertThat(queued).isEmpty();assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(executor,publisher);
    }
    @Test void dialogueWithoutParentSeesSlackFilesAndMainRepoCopyIsRemoved() throws Exception {
        when(props.homePath()).thenReturn(tmp);when(props.slackFiles()).thenReturn(true);when(props.slackFilesMaxBytes()).thenReturn(1024L);
        mode="dialogueWrongUrl";
        FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.dialogueRole="coordinator";f.node="dialogue";store.saveFlow(task.id(),f);
        var file=new com.slack.api.model.File();file.setId("F1");file.setName("a.txt");file.setSize(2);
        file.setUrlPrivateDownload("https://files.slack.com/files-pri/T1-F1/a.txt");
        com.zipe.aiteam.slack.InboundFiles.register(tmp,"c","t","m1","COORDINATOR",List.of(file),1024);
        Path repo=Path.of(f.snapshot.repository()).toAbsolutePath().normalize();
        when(executor.workingDirectory(any(),any(),any())).thenReturn(repo);
        doAnswer(c->{Files.writeString(c.getArgument(4),"hi");return null;}).when(slack).downloadFile(eq("COORDINATOR"),eq("F1"),anyString(),eq(1024L),any());
        task=new Task("42","c","t","u","看附檔");store.save(task);
        engine.run(task);
        assertThat(inboxSeen).isTrue();
        assertThat(repo.resolve(".ai-team-inbox")).doesNotExist();
        assertThat(Files.readString(repo.resolve(".git/info/exclude"))).contains("/.ai-team-inbox/");
        verify(audit).record(eq("42"),anyString(),eq(AuditLog.ACTION_STATE),contains("使用者附檔已放入工作目錄"));
    }
    @Test void serviceDialogueCorrectsWrongUrlWithoutHumanOrDeploying() throws Exception {
        when(slack.postConfigured(any(),eq("c"),eq("t"),contains("｜回答"))).thenReturn("answer-ts");
        when(props.homePath()).thenReturn(tmp);mode="dialogueWrongUrl";
        FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.dialogueRole="coordinator";f.node="dialogue";
        store.saveFlow(task.id(),f);
        task=new Task("42","c","t","u","網址無法打開");store.save(task);
        Path evidence=tmp.resolve("service-support/42/current.json");Files.createDirectories(evidence.getParent());
        Files.writeString(evidence,"{\"healthy\":true,\"endpoints\":[{\"url\":\"http://127.0.0.1:8088/view/chat\",\"audience\":\"Windows\",\"http_status\":200}]}" );
        engine.run(task);
        assertThat(store.find("42").orElseThrow().state()).withFailMessage("audit=%s calls=%s",mockingDetails(audit).getInvocations(),calls).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).hasSize(2);
        assertThat(store.find("42").orElseThrow().stage("dialogue").orElseThrow().result().path("answer").asText()).contains("http://127.0.0.1:8088/view/chat");
        verifyNoInteractions(publisher,verifier);
    }
    @Test void completedServiceDialogueWithUnsupportedAdviceCanBeCorrected() throws Exception {
        enableService(true);FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.dialogueRole="builder";f.parentId="1048";f.node="dialogue";
        store.saveFlow(task.id(),f);task.state(Task.State.COMPLETED);store.save(task);
        var reply=mapper.createObjectNode().put("answer","請開http://127.0.0.1:8088/view/chat，輸入`@Infrastructure Agent 執行 檢查轉送`" );
        store.saveStage(task.id(),new com.zipe.aiteam.task.StageOutcome("dialogue","session",reply,0.1,0));
        task=store.find("42").orElseThrow();List<Runnable> queued=new ArrayList<>();engine.resumeDialogueTask(task,queued::add);
        assertThat(queued).hasSize(1);assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        assertThat(store.flow("42").orElseThrow().context).contains("上次回答留下不能執行");verifyNoInteractions(executor,publisher);
    }
    @Test void stoppedDialogueCanResumeSameQuestionWithoutChangingParent() throws Exception {
        FlowRun f=store.flow(task.id()).orElseThrow();f.dialogue=true;f.dialogueRole="coordinator";f.parentId="1048";f.node="dialogue";
        store.saveFlow(task.id(),f);task.state(Task.State.AWAIT_HUMAN);store.save(task);
        List<Runnable> queued=new ArrayList<>();engine.resumeDialogueTask(task,queued::add);
        assertThat(queued).hasSize(1);assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        assertThat(store.flow("42").orElseThrow().parentId).isEqualTo("1048");verifyNoInteractions(executor,publisher);
    }
    @TempDir Path tmp;
    ObjectMapper mapper = new ObjectMapper();
    TaskStore store;
    TeamCatalog catalog = mock(TeamCatalog.class);
    AiTeamProperties props = mock(AiTeamProperties.class);
    ConfiguredExecutor executor = mock(ConfiguredExecutor.class);
    WorkspaceManager workspace = mock(WorkspaceManager.class);
    SlackNotifier slack = mock(SlackNotifier.class);
    AuditLog audit = mock(AuditLog.class);
    PullRequestPublisher publisher = mock(PullRequestPublisher.class);
    IndependentVerifier verifier = mock(IndependentVerifier.class);
    ErrorExplainer explainer = mock(ErrorExplainer.class);
    FlowEngine engine;
    Task task = new Task("42", "c", "t", "u", "email failover");
    List<String> calls = new ArrayList<>();
    List<String> resumed = new ArrayList<>();
    List<String> consults = new ArrayList<>();
    String mode = "normal";
    /** 驗收腳本預審被呼叫時看到的新版雜湊（ScriptPinReview）。 */
    final List<String> pinReviews = new ArrayList<>();
    boolean inboxSeen;
    String deniedAt;
    boolean provisioned;
    boolean workspaceClean;
    boolean editBaseline;
    String workspaceHead;
    String dirtyPath = "base-spring-boot-starter/src/test/java/com/example/MailTest.java";
    private static byte[] emptyDatabase;

    @BeforeAll static void prepareDatabase(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("schema.db");
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + db);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        emptyDatabase = Files.readAllBytes(db);
    }

    @BeforeEach void setup(TestInfo info) throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        Files.write(tmp.resolve("db"), emptyDatabase, StandardOpenOption.CREATE_NEW);
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        store = new TaskStore(new JdbcTemplate(ds));
        when(catalog.enabled()).thenReturn(true);
        boolean spring = info.getTestMethod().orElseThrow().getName().startsWith("spring");
        when(catalog.snapshot()).thenReturn(TeamCatalog.load(Path.of(spring ? "teams/maven-library.json" : "teams/node-web.json"), key -> tmp.resolve("repo").toString()));
        // 既有流程測試維持「不需計畫核准」契約；新核准測試另明確啟用。
        var original = catalog.snapshot();
        // Existing scenarios exercise persisted pre-issue-tracking snapshots. New contract tests opt in explicitly.
        var legacyAssets = new java.util.LinkedHashMap<>(original.assets());
        legacyAssets.remove(IssueTracker.CONTRACT);
        ObjectNode legacyDefinition = mapper.valueToTree(original.definition());
        ((ObjectNode)legacyDefinition.path("project")).put("requirePlanApproval", false);
        legacyDefinition.withObject("/project/autonomy").remove("autonomousResolution");
        when(catalog.snapshot()).thenReturn(new TeamDefinition.Snapshot(original.revision(),
                mapper.treeToValue(legacyDefinition, TeamDefinition.class), original.repository(), legacyAssets));
        when(props.allowedUsers()).thenReturn(Set.of("u"));
        when(workspace.exists("42")).thenAnswer(c -> provisioned);
        when(workspace.provision(eq(task), any(), anyString())).thenAnswer(c -> { provisioned = true; return tmp; });
        workspaceClean = true; workspaceHead = "head1";
        when(workspace.pathFor("42")).thenReturn(tmp.resolve("work"));
        when(workspace.headSha("42")).thenAnswer(c -> workspaceHead);
        when(workspace.implementationDiff(eq("42"),anyString())).thenReturn("diff --git a/file b/file\n+work");
        when(executor.inspectImplementation(any(),any(),anyString(),anyString())).thenAnswer(c ->
                new AgentRuntime.RuntimeResult(null,"",mapper.readTree("""
                    {"verdict":"ALIGNED","contract_quote":"","diff_line":"","evidence":"核對本次變更","checks":[]}
                    """),null,false,null,null,null));
        when(workspace.clean("42")).thenAnswer(c -> workspaceClean);
        when(workspace.origin("42")).thenReturn("https://github.com/test/example.git");
        when(workspace.currentBranch("42")).thenReturn("feature/task42"); when(workspace.baseBranch("42")).thenReturn("main");
        when(workspace.auditPaths(eq("42"), anyString())).thenAnswer(c -> workspaceClean ? List.of()
                : List.of("base-spring-boot-starter/src/test/java/com/example/MailTest.java"));
        when(workspace.uncommittedPaths("42")).thenAnswer(c -> workspaceClean ? List.of() : List.of(dirtyPath));
        // 動手前同步（BaseSync）預設基準沒有前進。
        when(workspace.mergeBase(any(), any(), any(), any())).thenAnswer(c -> new WorkspaceManager.BaseMerge("base0", List.of(), true));
        when(workspace.commitPaths(eq("42"), anyList(), anyString())).thenAnswer(c -> {
            workspaceClean = true; workspaceHead = "head-qa-tests"; return workspaceHead; });
        when(executor.execute(any(), any(), any())).thenAnswer(c -> {
            FlowRun flow = c.getArgument(1); TeamDefinition.Node node = c.getArgument(2); calls.add(flow.node + ":" + node.role());
            if (mode.equals("writerRecheck") && flow.node.equals("implementation")
                    && calls.stream().filter(s->s.startsWith("implementation:")).count()==1) {
                flow.rejectRecheck("Q0 唯讀補查仍缺證");
                var blocked=mapper.createObjectNode().put("status","BLOCKED").put("execution_status","BLOCKED")
                        .put("summary","Q0 唯讀補查仍缺證");
                return new AgentRuntime.RuntimeResult("writer","",blocked,null,false,null,null,null);
            }
            if (flow.node.equals("implementation") && (mode.equals("inputRejectedAlways")
                    || mode.equals("inputRejectedOnce") && calls.stream().filter(s -> s.startsWith("implementation:")).count() == 1))
                throw new DispatchInput.Rejected(List.of(new DispatchInput.Problem("SYSTEM_PART", "stage", "階段提示缺失")),
                        tmp.resolve("call-" + calls.size()).resolve("input.json"));
            if (Files.exists(tmp.resolve("repo/.ai-team-inbox/c-t/m1/F1-a.txt"))) inboxSeen = true;
            Task executing = c.getArgument(0);
            if (flow.pinReview != null) {
                pinReviews.add(flow.pinReview.pending().actual());
                if (mode.equals("pinReviewError")) throw new IllegalStateException("預審 runtime 失敗");
                boolean gaps = mode.equals("pinGapsAlways") || (mode.equals("pinGapsOnce") && pinReviews.size() == 1);
                var r = mapper.createObjectNode().put("verdict", gaps ? "GAPS" : "READY").put("summary", "對照計畫逐項檢查");
                var coverage = r.putArray("coverage");
                for (String id : ScriptPinReview.scenarioIds(flow, flow.node, flow.pinReview.pending().operation()))
                    coverage.addObject().put("scenario_id", id).put("how", "check.sh:3 斷言");
                if (gaps) r.putArray("gaps").addObject().put("scenario_id", "S1").put("problem", "只比對部分字串");
                else r.putArray("gaps");
                return new AgentRuntime.RuntimeResult("pin-session", "", r, 0.1, false, tmp.resolve("log"), "model", null);
            }
            if (mode.equals("dynamic") && flow.node.equals("planner")) {
                JsonNode plan = mapper.readTree("""
                    {"execution_status":"COMPLETED","failure_report":null,
                     "final_goal":"動態拆解交付郵件功能",
                     "items":[
                       {"id":"wp","role":"tester","template":"plan-tmpl","objective":"測試計畫","depends_on":[],"acceptance_ids":["R1-A1"]},
                       {"id":"wi","role":"builder","template":"impl-tmpl","objective":"實作","depends_on":["wp"],"acceptance_ids":["R1-A1"]},
                       {"id":"wv","role":"tester","template":"verify-tmpl","objective":"驗收","depends_on":["wp","wi"],"acceptance_ids":["R1-A1"]},
                       {"id":"wr","role":"security_auditor","template":"review-tmpl","objective":"審查","depends_on":["wv"],"acceptance_ids":["R1-A1"]}
                     ]}""");
                return new AgentRuntime.RuntimeResult("session", "", plan, 0.1, false, tmp.resolve("log"), "model", null);
            }
            if (mode.equals("dialogueWrongUrl")) {
                var answer=mapper.createObjectNode().put("answer","請開http://192.0.2.20/").put("execution_status","COMPLETED").putNull("failure_report");
                return new AgentRuntime.RuntimeResult("session","",answer,0.1,false,tmp.resolve("log"),"model",null);
            }
            if (executing.continuation() != null) resumed.add(flow.node + ":" + executing.continuation().sessionId());
            if (mode.equals("resumeRefusalOnce") && flow.node.equals("implementation") && executing.continuation() != null)
                throw new com.zipe.aiteam.runtime.ProviderRefusal("claude-code", "stop_reason=refusal");
            if (mode.equals("interrupt") && flow.node.equals("implementation") && executing.continuation() == null) {
                store.saveCheckpoint(new Checkpoint("42", flow.node, "claude-code", "sonnet", "kept-session", "context", "head1", null));
                engine.interrupt(executing, "u");
                // 被停掉的程序看起來像連線中斷；若沒有中斷旗標，這會被系統自動重試。
                throw new AgentRuntime.RuntimeExecutionException("Connection reset; 結束碼 143");
            }
            // agent 已經交出結果才收到中斷：結果照常採用，停在下一步開始前。
            if (mode.equals("interruptAfter") && flow.node.equals("implementation")) engine.interrupt(executing, "u");
            if (mode.equals("usage") && flow.node.equals("verification"))
                throw new RuntimeUsageError("Codex CLI 用法錯誤，指令未送達模型（結束碼 2）：error: unexpected argument '-P' found");
            if (mode.equals("protectedRuleQuota") && flow.node.equals("implementation") && node.role().equals("builder")) {
                var activeRole = flow.snapshot.definition().roles().get(node.role());
                store.saveCheckpoint(new Checkpoint("42", flow.node, activeRole.runtime(), activeRole.model(), "builder-session", "context", "head1", "quota"));
                throw new QuotaExceeded("usage_limit_reached");
            }
            if (mode.equals("accessDenied") && flow.node.equals("verification"))
                throw new com.zipe.aiteam.runtime.ProviderAccessDenied(com.zipe.aiteam.runtime.ProviderAccessDenied.Kind.ORGANIZATION,
                        "claude-code", "供應商拒絕存取：status=403 code=oauth_not_allowed_for_organization");
            if (mode.contains("Refusal") && flow.node.equals("implementation")) {
                long mine = calls.stream().filter(v -> v.startsWith("implementation:")).count();
                boolean refuse = mode.endsWith("Always") || (mode.endsWith("Once") && mine == 1)
                        || (mode.endsWith("Twice") && node.role().equals("infrastructure"));
                if (refuse) throw new com.zipe.aiteam.runtime.ProviderRefusal(
                        flow.snapshot.definition().roles().get(node.role()).runtime(), "stop_reason=refusal");
            }
            if (mode.equals("quota") && flow.node.equals("verification")) {
                store.saveCheckpoint(new Checkpoint("42", flow.node, "claude-code", "sonnet", "saved-session", "context", "head1", "quota"));
                throw new QuotaExceeded("usage_limit_reached");
            }
            if ((mode.startsWith("modelTimeout") || mode.equals("modelStalled")) && flow.node.equals("implementation")
                    && (mode.equals("modelTimeoutAlways") || calls.stream().filter("implementation:builder"::equals).count() == 1)) {
                store.saveCheckpoint(new Checkpoint("42", flow.node, "claude-code", "sonnet", "impl-session", "context", "head1", null));
                throw new com.zipe.aiteam.runtime.RuntimeTimedOut("claude-code", mode.equals("modelStalled")
                        ? com.zipe.aiteam.runtime.RuntimeTimedOut.Phase.STALLED : com.zipe.aiteam.runtime.RuntimeTimedOut.Phase.MODEL,
                        mode.equals("modelStalled") ? java.time.Duration.ofMinutes(12) : java.time.Duration.ofSeconds(1800),
                        tmp.resolve("stdout"), tmp.resolve("stderr"), new com.zipe.aiteam.sandbox.SandboxUnitCleanup.Result(
                                com.zipe.aiteam.sandbox.SandboxUnitCleanup.Status.CONFIRMED, "ai-team-test.service", "test"));
            }
            if (mode.startsWith("serviceOperationTimeout") && flow.node.equals("service")
                    && calls.stream().filter(v -> v.startsWith("service:")).count()==1) {
                operationJob(flow,"SUCCEEDED");
                throw new com.zipe.aiteam.runtime.RuntimeTimedOut("codex", java.time.Duration.ofSeconds(1),
                        tmp.resolve("stdout"), tmp.resolve("stderr"),
                        new com.zipe.aiteam.sandbox.SandboxUnitCleanup.Result(
                                mode.endsWith("Unknown") ? com.zipe.aiteam.sandbox.SandboxUnitCleanup.Status.UNKNOWN
                                        : com.zipe.aiteam.sandbox.SandboxUnitCleanup.Status.CONFIRMED,
                                "ai-team-test.service","test"));
            }
            JsonNode report = report(node.gate());
            if (mode.equals("dynamic") && flow.node.equals("intake")) {
                if (CentralDispatch.enabled(flow)) ((ObjectNode)report).put("route", "implementation");
                else ((ObjectNode)report).remove("route"); // 舊骨架走 intake.next=planner
            }
            if (mode.startsWith("service") && flow.node.equals("intake")) ((ObjectNode)report).put("route", "service");
            if (mode.equals("light") && flow.node.equals("intake")) ((ObjectNode)report).put("route", "light");
            if (mode.equals("issueQuestion") && flow.node.equals("intake") && issueUnclear) {
                ((ObjectNode)report).put("route", "human"); ((ObjectNode)report).putArray("requirements");
                ((ObjectNode)report).putArray("open_questions").add("重現步驟是什麼？");
            }
            if (mode.equals("resolveAtIntake") && flow.node.equals("intake")
                    && calls.stream().filter(s -> s.startsWith("intake:")).count() == 1) {
                ((ObjectNode) report).put("route", "human");
                ((ObjectNode) report).putArray("open_questions").add("如何驗收？");
            }
            if (mode.equals("draftRepair") && flow.node.equals("intake")
                    && calls.stream().filter(s -> s.startsWith("intake:")).count() == 1)
                ((ObjectNode)report.path("requirements").get(0)).putArray("acceptance_items");
            if ((mode.equals("serviceRepair") || mode.startsWith("serviceTriageBlocked") || mode.equals("serviceToDevelopment")) && flow.node.equals("service")
                    && calls.stream().filter(s -> s.startsWith("service:")).count() == 1)
                ((ObjectNode)report.path("checks").get(1)).put("exit_code", 1);
            if (mode.startsWith("service") && flow.node.equals("service_triage"))
                ((ObjectNode)report).put("route", mode.equals("serviceToDevelopment") ? "implementation" : "service");
            // #1056：分流已決定交回 service，卻把「被分流的工作仍受阻」寫成 BLOCKED。
            if (mode.startsWith("serviceTriageBlocked") && flow.node.equals("service_triage")) {
                ((ObjectNode)report).put("execution_status", mode.equals("serviceTriageBlockedCompleted") ? "COMPLETED" : "BLOCKED");
                var failure = ((ObjectNode)report).putObject("failure_report");
                for (String k : List.of("operation", "observed_error", "evidence", "impact", "cause", "next_action", "owner")) failure.put(k, "x");
                failure.put("cause_status", "CONFIRMED");
                if (mode.equals("serviceTriageBlockedHuman")) ((ObjectNode)report).putObject("human_decision").put("headline", "h");
            }
            if (node.gate() == TeamDefinition.Gate.TEST_PLAN && mode.equals("inspect")) {
                ((ObjectNode) report.path("scenarios").get(0)).putArray("operation_ids").add(OperationContract.INSPECT_CONTENT);
            } else if (node.gate() == TeamDefinition.Gate.TEST_PLAN
                    && "maven-library".equals(flow.snapshot.definition().id())) {
                ((ObjectNode) report.path("scenarios").get(0)).putArray("operation_ids").add("qa-java");
            }
            boolean firstAutomaticVerification = mode.equals("automaticRepair")
                    && flow.node.equals("verification")
                    && calls.stream().filter(s -> s.startsWith("verification:")).count() == 1;
            boolean firstDirtyVerification = mode.equals("dirtyVerification")
                    && flow.node.equals("verification")
                    && calls.stream().filter(s -> s.startsWith("verification:")).count() == 1;
            if (firstDirtyVerification) workspaceClean = false;
            if (mode.startsWith("dirtyImplementation") && flow.node.equals("implementation")) {
                boolean first = calls.stream().filter(s -> s.startsWith("implementation:")).count() == 1;
                workspaceClean = !first && !mode.equals("dirtyImplementationAlways");
                if (workspaceClean) workspaceHead = "head-repaired";
            }
            if (mode.equals("dirtyVerification") && flow.node.equals("implementation") && !workspaceClean) {
                workspaceClean = true; workspaceHead = "head2";
            }
            if (firstAutomaticVerification) {
                flow.transitions = flow.snapshot.definition().maxTransitions();
                for (String id : List.of("triage", "implementation", "verification", "review")) {
                    int limit = flow.snapshot.definition().nodes().get(id).maxVisits();
                    flow.visits.put(id, limit); flow.repeats.put(id, limit);
                }
            }
            if (node.gate() == TeamDefinition.Gate.TEST_PLAN || node.gate() == TeamDefinition.Gate.VERIFICATION)
                ((ObjectNode) report).put("baseline_revision", flow.baselineRevision);
            if (node.gate() == TeamDefinition.Gate.TEST_PLAN && (mode.equals("planConflictAlways")
                    || ((mode.equals("planConflictOnce") || mode.equals("replanConflictOnce"))
                        && calls.stream().filter(v -> v.startsWith("plan:")).count() == 1))) {
                var item = ((ObjectNode) report).putArray("deferred_acceptance").addObject();
                item.put("acceptance_id", "R1-A1").put("reason", "環境缺能力").put("needs", "固定操作");
            }
            if (node.gate() == TeamDefinition.Gate.VERIFICATION)
                ((ObjectNode) report).put("plan_revision", Traceability.digest(flow.receipts.get(node.plan())));
            if (flow.node.equals("design")) ((ObjectNode)report).put("route", "ready");
            if (mode.startsWith("protectedRule") && node.gate() == TeamDefinition.Gate.TEST_PLAN)
                ((ObjectNode)report).putArray("protected_path_changes").add(".claude/rules/api-endpoints.md");
            if (flow.taskContract && node.gate()==TeamDefinition.Gate.REQUIREMENTS)
                ((ObjectNode)report).putObject("task_contract").put("why","收件人需要通知").put("what","寄送郵件")
                        .put("done_when","收件人收到一封信").putArray("assumptions");
            if (mode.startsWith("protectedRule") && flow.node.equals("intake"))
                ((ObjectNode)report).put("summary", "把 `.claude/rules/api-endpoints.md` 第 49 行的 all 改成 admin");
            // #1054：改派段照指示不建置，如實回報 PARTIAL／verify_passed=false。
            if (mode.equals("protectedRulePartial") && flow.node.equals("implementation") && node.role().equals("builder_codex")) {
                ((ObjectNode)report).put("status", "PARTIAL");
                ((ObjectNode)report.path("quality_gate")).put("verify_passed", false);
            }
            if (mode.startsWith("question") && flow.node.equals("intake")) {
                ((ObjectNode)report).put("route", "question").put("summary", "API 共 69 個，文件寫 68 個");
                ((ObjectNode)report).putArray("requirements");
                var outOfScope = ((ObjectNode)report).putArray("out_of_scope");
                if (mode.equals("question")) outOfScope.add("修正文件計數：68 改為 69").add("補上 API 範例");
                if (mode.equals("question")) ((ObjectNode)report).putArray("out_of_scope_titles").add("文件計數改 69").add("補 API 範例");
            }
            if (mode.equals("deployAfterReview") && node.gate() == TeamDefinition.Gate.REVIEW
                    && calls.stream().filter(s -> s.startsWith("review:")).count() == 1)
                ((ObjectNode) report).withArray("findings").addObject().put("severity", "HIGH").put("detail", "使用者要求的部署還沒執行");
            if (flow.node.equals("triage")) ((ObjectNode)report).put("route", mode.equals("deployAfterReview") ? "service"
                    : mode.startsWith("inputRejected") || mode.equals("writerRecheck") ? "implementation"
                    : mode.equals("retryCheck") || mode.equals("repair") ? "verification"
                    : mode.equals("dirtyVerification") ? "verification"
                    : mode.equals("automaticRepair") ? "implementation" : mode.equals("change") ? "requirements"
                    : mode.startsWith("replan") ? "plan" : "human");
            if (mode.startsWith("review") && node.gate() == TeamDefinition.Gate.REVIEW)
                ((ObjectNode) report).withArray("findings").addObject()
                        .put("severity", mode.equals("reviewHigh") ? "HIGH" : "INFO").put("detail", "Jackson 版本低於需求");
            if (((mode.equals("blocked") || mode.equals("blockedDecision")) && flow.node.equals("verification")) || firstAutomaticVerification || firstDirtyVerification)
                ((ObjectNode)report).withArray("uncertainties").add("SMTP 無法核實");
            if (mode.equals("blockedDecision") && flow.node.equals("triage"))
                ((ObjectNode)report).set("human_decision", mapper.readTree("{\"headline\":\"驗收發現既有限制\",\"question\":\"smtps 這次要一起支援嗎？\",\"options\":[{\"label\":\"另開任務處理\",\"consequence\":\"照現況完成\"},{\"label\":\"這次一起支援\",\"consequence\":\"重跑實作與驗收\"}],\"recommendation\":\"建議另開任務\",\"also_needed\":[]}"));
            if (mode.startsWith("dispatch") && flow.node.equals("plan"))
                ((ObjectNode) report).putObject("handoff").put("role", mode.equals("dispatchInvalid")
                                || (mode.equals("dispatchFormatOnce") && calls.stream().filter(s -> s.startsWith("plan:")).count() == 1) ? "security_auditor"
                                : mode.equals("dispatchDisplayName") ? "Infrastructure Agent（環境）" : "infrastructure")
                        .put("reason", "環境建置需要此專業").put("instruction", "完成 Compose 與驗證");
            if (mode.equals("dispatchSupervised") && flow.node.equals("plan") && flow.context.contains("同版計畫"))
                ((ObjectNode)report.path("handoff")).put("reason","已核對同版計畫，附上本輪合格候選與驗收依據");
            if (AutonomousResolution.capabilityPlanning(flow) && node.gate() == TeamDefinition.Gate.REQUIREMENTS) {
                if (com.zipe.aiteam.review.RequirementReview.intake(flow,node)) {
                    var answers=((ObjectNode)report).putObject("five_questions");
                    for (var key:EvidencePlan.open(flow).keySet()) {
                        if (mode.equals("omitFirst") && flow.requirementReviews.size()==3
                                && flow.systemRetries.keySet().stream().noneMatch(k -> k.endsWith("-complete"))
                                && key.startsWith(flow.requirementReviews.getFirst().draft())) continue;
                        ((ObjectNode)report).withArray("repairs").addObject().put("finding",key)
                                .put("response",mode.equals("dispute")?"DISPUTE":"REVISE")
                                .put("acceptance_id","R1-A1").put("method","核對合格候選與測試入口")
                                .put("source",mode.equals("forgedSource") ? "unrelated" : flow.snapshot.revision())
                                .put("recheck","由驗收角色核對同版操作結果");
                    }
                    for(int i=1;i<=5;i++) answers.put("Q"+i,"原始要求與測試根據 "+i);
                    if (!mode.equals("duplicateQuestions")) answers.put("Q4","查核新證據 "+calls.size());
                    if (flow instanceof QuestionReplay replay) {
                        answers.removeAll().put(replay.question(),"本輪查證 "+calls.size());
                        if (mode.equals("sharedChanges")) {
                            var a=((ObjectNode)report).putObject("task_assessment").put("level","L2")
                                    .put("risk","LOW").put("uncertainty","LOW");
                            for (String key:List.of("existing_capabilities","reusable_assets","required_changes",
                                    "evidence_refs","route_reason","reassessment_conditions","change_basis")) a.put(key,"依原始需求");
                            ((ObjectNode)report.at("/requirements/0/acceptance_items/0")).put("criterion","送達 "+calls.size());
                        }
                    }
                }
                boolean missing = mode.equals("capabilityMissing") || mode.equals("dispatchRejectedPlan");
                var ops = ((ObjectNode) report).putArray("delivery_checks").addObject().put("acceptance_id", "R1-A1")
                        .put("owner", missing ? "builder" : "infrastructure").put("essential", true)
                        .put("repair", "修復入口").put("recheck", "重新核對收據").putArray("operations");
                if (missing) {
                    ops.addObject().put("node", "deploy").put("operation", "service-stop");
                    ops.addObject().put("node", "deploy").put("operation", "service-stopped");
                } else ops.addObject().put("node", "verification").put("operation", "test");
            }
            if (mode.equals("staged")) {
                ObjectNode r = (ObjectNode)report;
                if (node.gate() == TeamDefinition.Gate.REQUIREMENTS) {
                    ((ObjectNode)r.at("/requirements/0")).withArray("acceptance_items").addObject()
                            .put("id","A2").put("criterion","停止郵件服務並獨立查核").put("dimension","運作");
                    var ops = r.withArray("delivery_checks").addObject().put("acceptance_id","A2").put("owner","builder")
                            .put("essential",true).put("repair","供應兩支腳本").put("recheck","執行後獨立查核").putArray("operations");
                    for (var name : List.of("stop","stopped"))
                        ops.addObject().put("node","service").put("operation","service-"+name);
                }
                if (node.gate() == TeamDefinition.Gate.TEST_PLAN) r.putArray(StagedDelivery.FIELD).add("A2");
                if (node.gate() == TeamDefinition.Gate.SERVICE) {
                    r.put("service_status","STOPPED");
                    var jobs = Files.createDirectories(tmp.resolve("operation-jobs/42"));
                    var checks = r.putArray("checks");
                    for (String name:List.of("stop","stopped")) {
                        var id = UUID.randomUUID().toString().replace("-","");
                        var job = mapper.createObjectNode().put("version",1).put("task","42").put("node","service")
                                .put("action","exec").put("id",id).put("verified",true).put("target","test-host")
                                .put("state","SUCCEEDED").put("source_head",workspaceHead).put("script","ops/"+name+".sh")
                                .put("runner_sha256","c".repeat(64)).put("updated",100+checks.size());
                        job.putObject("result").put("id",id).put("target","test-host").put("action","exec").put("exit_code",0);
                        Files.writeString(jobs.resolve(id+".json"),job.toString());
                        checks.addObject().put("name",name).put("operation_id","service-"+name).put("status","PASS")
                                .put("exit_code",0).put("evidence",id).putArray("acceptance_ids").add("A2");
                    }
                }
            }
            if (mode.equals("dispatchRejectedPlan") && flow.node.equals("triage")) {
                ((ObjectNode) report).put("route", "implementation").putObject("handoff")
                        .put("role", "infrastructure").put("reason", "退件說 READY").put("instruction", "先修復入口");
            }
            if (mode.equals("dispatchCapability")) {
                if (flow.node.equals("verification") && calls.stream().filter(call -> call.startsWith("verification:")).count() == 1)
                    ((ObjectNode) report).withArray("uncertainties").add("R1-A1 測試入口失效，需修復並重新核對收據");
                if (flow.node.equals("triage"))
                    ((ObjectNode) report).put("route", "implementation").putObject("handoff")
                            .put("role", "infrastructure").put("reason", "R1-A1 測試入口失效")
                            .put("instruction", "修復入口後重跑 test，交驗收角色重新核對收據");
            }
            if (mode.equals("dispatchDirty") && flow.node.equals("implementation")) workspaceClean = false;
            if (mode.equals("dispatchQuota") && flow.node.equals("implementation")) {
                store.saveCheckpoint(new Checkpoint("42", flow.node, "codex", "sonnet", "dispatch-session", "context", "head1", "quota"));
                throw new QuotaExceeded("usage_limit_reached");
            }
            JsonNode denials = deniedAt != null && deniedAt.equals(flow.node)
                    ? mapper.readTree("[{\"tool_name\":\"Bash\",\"tool_use_id\":\"t1\",\"tool_input\":{\"command\":\"git show --stat 814c9b1\"}}]")
                    : null;
            if (denials != null && mode.equals("commandFailure")) denials = mapper.readTree("""
                    [{"tool_name":"command_execution","failure_kind":"COMMAND_FAILURE",
                      "tool_input":{"command":"git diff --check"},"reason":"exit_code=2; new blank line at EOF"}]
                    """);
            // 真實流程的修復會產生新 commit、重訂的計畫或需求內容會不同；沿用前次結果（ReceiptReuse）只在輸入完全相同時發生。
            if (mode.equals("automaticRepair") && flow.node.equals("implementation")
                    && calls.stream().anyMatch(s -> s.startsWith("verification:"))) workspaceHead = "head-repair";
            if (mode.equals("replan") && node.gate() == TeamDefinition.Gate.TEST_PLAN && flow.visits.getOrDefault("plan", 0) > 1)
                ((ObjectNode) report.path("scenarios").get(0)).put("method", "補上缺漏情境後的方法");
            if (editBaseline && flow.node.equals("intake") && !flow.baselineHistory.isEmpty())
                ((ObjectNode) report.path("requirements").get(0)).put("description", "寄送郵件並記錄寄送結果");
            if (ReviewCoverage.enabled(flow) && node.gate() == TeamDefinition.Gate.REVIEW) {
                var checks = ((ObjectNode) report).putArray("acceptance_checks");
                boolean firstReview = calls.stream().filter(s -> s.startsWith("review:")).count() == 1;
                if (!(mode.equals("coverageOnce") && firstReview) && !mode.equals("coverageNever"))
                    for (String id : ReviewCoverage.acceptanceIds(flow))
                        checks.addObject().put("acceptance_id", id).put("status", "VERIFIED").put("evidence", "收據 job-1");
            }
            if (IssueTracker.enabled(flow)) {
                ObjectNode tracked = (ObjectNode) report;
                tracked.put("issue_revision", IssueTracker.revision(flow));
                tracked.putArray("issue_updates"); tracked.putArray("issue_checks");
                if (node.gate() == TeamDefinition.Gate.REQUIREMENTS) {
                    tracked.put("work_intent", "WORK").put("intent_evidence", "檢查並修好全部問題");
                    for (int i = 1; i <= 9; i++) tracked.withArray("issue_updates").addObject()
                            .put("id", "I" + i).put("description", "problem " + i)
                            .put("scope", mode.startsWith("issueDecision") && i == 9 ? "DECISION" : "REPAIR")
                            .put("evidence", "file:" + i).put("reason", "使用者目標內")
                            .putArray("requirement_ids").add("R1");
                    if (mode.equals("issueQuestion") && calls.stream().filter(s -> s.startsWith("intake:")).count() == 1)
                        tracked.put("route", "question");
                }
                if (Set.of(TeamDefinition.Gate.VERIFICATION, TeamDefinition.Gate.REVIEW, TeamDefinition.Gate.SERVICE).contains(node.gate())) {
                    int count = mode.equals("issueMissing") && flow.node.equals("verification")
                            && calls.stream().filter(s -> s.startsWith("verification:")).count() == 1 ? 1 : 9;
                    for (int i = 1; i <= count; i++) tracked.withArray("issue_checks").addObject()
                            .put("id", "I" + i).put("status", mode.startsWith("issueDecision") && i == 9 ? "OPEN" : "PASS")
                            .put("evidence", "獨立檢查 file:" + i);
                    if (mode.equals("issueDecisionReviewHigh") && node.gate() == TeamDefinition.Gate.REVIEW)
                        ((ObjectNode) report).put("verdict", "REQUEST_CHANGES").withArray("blockers").add("真正的缺陷");
                }
                if (flow.node.equals("triage") && mode.equals("issueMissing")) tracked.put("route", "implementation");
                if (mode.equals("issueDeferredDeploy")) {
                    if (node.gate() == TeamDefinition.Gate.REQUIREMENTS)
                        ((ObjectNode) tracked.path("requirements").get(0)).withArray("acceptance_items")
                                .addObject().put("id", "R1-A2").put("criterion", "實機可用").put("dimension", "服務");
                    if (node.gate() == TeamDefinition.Gate.TEST_PLAN)
                        tracked.putArray("deferred_acceptance").addObject()
                                .put("acceptance_id", "R1-A2").put("reason", "QA 無實機").put("needs", "部署健康檢查");
                    if (node.gate() == TeamDefinition.Gate.SERVICE)
                        ((ObjectNode) tracked.path("checks").get(1)).withArray("acceptance_ids").add("R1-A2");
                }
                if (mode.startsWith("issueBlockedDeploy") || mode.equals("issueDeferredDeploy")) {
                    if (node.gate() == TeamDefinition.Gate.VERIFICATION)
                        ((ObjectNode) tracked.path("issue_checks").get(0)).put("status", "OPEN");
                    if (flow.node.equals("triage")) tracked.put("route", "service");
                }
                // #1055：分流停下前補充待決項目的說明（issueDecisionNotes），或改了待修項目的證據（issueDecisionRepairNote）。
                if (flow.node.equals("triage") && Set.of("issueDecisionNotes", "issueDecisionRepairNote").contains(mode)) {
                    boolean decision = mode.equals("issueDecisionNotes");
                    tracked.withArray("issue_updates").addObject().put("id", decision ? "I9" : "I1")
                            .put("description", decision ? "problem 9" : "problem 1").put("scope", decision ? "DECISION" : "REPAIR")
                            .put("evidence", "分流補充：負責人先前核准延後").put("reason", "請負責人決定").putArray("requirement_ids").add("R1");
                }
                // #1058：負責人已回覆待決問題 I9，部署分流照提示填需求節點 ID；需求節點第二趟結案 I9、部署第二趟通過。
                if (mode.equals("serviceDecisionConfirm")) {
                    long intakes = calls.stream().filter(s -> s.startsWith("intake:")).count();
                    long services = calls.stream().filter(s -> s.startsWith("service:")).count();
                    for (JsonNode item : tracked.path("issue_updates"))
                        if ("I9".equals(item.path("id").asText()) && node.gate() == TeamDefinition.Gate.REQUIREMENTS)
                            ((ObjectNode) item).put("scope", intakes == 1 ? "DECISION" : "REPAIR");
                    for (JsonNode item : tracked.path("issue_checks"))
                        if ("I9".equals(item.path("id").asText())) ((ObjectNode) item).put("status", services == 1 ? "OPEN" : "PASS");
                    if (node.gate() == TeamDefinition.Gate.REQUIREMENTS && intakes > 1)
                        ((ObjectNode) tracked.path("requirements").get(0)).put("description", "改寫過的需求");
                    if (flow.node.equals("service_triage")) {
                        tracked.put("route", flow.snapshot.definition().nodes().get("service_triage").routes().containsKey("confirm")
                                ? "confirm" : "intake");
                        tracked.withArray("issue_updates").addObject().put("id", "I9").put("description", "problem 9").put("scope", "DECISION")
                                .put("evidence", "負責人已回覆結案").put("reason", "交需求階段確認").putArray("requirement_ids").add("R1");
                    }
                }
                if (flow.node.equals("verification") && mode.equals("issueDecisionUncertain"))
                    tracked.withArray("uncertainties").add("前端單元測試被沙箱擋下 localhost");
                // verification 改寫既有 description：issueFormat 只錯一次，issueFormatTwice 兩次都錯。
                long verifications = calls.stream().filter(s -> s.startsWith("verification:")).count();
                if (flow.node.equals("verification") && (mode.equals("issueFormatTwice")
                        || (mode.equals("issueFormat") && verifications == 1)))
                    tracked.withArray("issue_updates").addObject().put("id", "I1").put("description", "problem 1；已決定接受")
                            .put("scope", "REPAIR").put("evidence", "x").put("reason", "y").putArray("requirement_ids").add("R1");
            }
            if (mode.equals("memory") && node.gate()==TeamDefinition.Gate.IMPLEMENTATION
                    && calls.stream().filter(s->s.startsWith(flow.node+":")).count()==1)
                ((ObjectNode)report).putObject("requirement_question").put("question","What is the email policy?").put("why","scope");
            if (mode.startsWith("consult") && flow.node.equals("plan")) {
                long plans = calls.stream().filter(s -> s.startsWith("plan:")).count();
                boolean bad = mode.equals("consultBadTwice") || (mode.equals("consultBadOnce") && plans == 1);
                if (bad || plans == 1) {
                    store.saveCheckpoint(new Checkpoint("42", "plan", "claude-code", "sonnet", "plan-session", "context", "head1", null));
                    var consult = ((ObjectNode) report).putArray("consult");
                    consult.addObject().put("role", bad ? "security_auditor" : "builder").put("question", "錯誤碼有哪些？").put("why", "反例要用");
                    if (mode.equals("consultTwo") || mode.equals("consultInterrupt"))
                        consult.addObject().put("role", "frontend").put("question", "畫面怎麼顯示？").put("why", "情境要用");
                }
                ((ObjectNode) report).putArray("board_updates").addObject().put("op", "ADD").put("id", "").put("kind", "DECISION")
                        .put("text", "plan-" + plans).put("to", "").putArray("refs");
            }
            if (mode.equals("boardBlocked") && flow.node.equals("verification")) {
                ((ObjectNode) report).withArray("uncertainties").add("SMTP 無法核實");
                ((ObjectNode) report).putArray("board_updates").addObject().put("op", "ADD").put("id", "").put("kind", "RISK")
                        .put("text", "SMTP 環境不可用").put("to", "").putArray("refs");
            }
            if (CentralDispatch.enabled(flow)) {
                ObjectNode r = (ObjectNode) report;
                if (CentralDispatch.worker(flow, node)) {
                    // 動態範本目前不帶固定 operations；此流程測試使用既有內建內容檢視契約。
                    if (flow.workGraphInstantiated && node.gate() == TeamDefinition.Gate.TEST_PLAN)
                        ((ObjectNode) r.path("scenarios").get(0)).putArray("operation_ids").add(OperationContract.INSPECT_CONTENT);
                    r.remove(List.of("route", "handoff", "consult"));
                    if (mode.equals("centralForged") && flow.node.equals("plan") && calls.stream().filter("plan:tester"::equals).count() == 1) {
                        r.put("route", "verification");
                        r.putArray("issue_updates").addObject().put("id", "I1").put("scope", "DECISION");
                        r.putArray("consult").addObject().put("role", "builder").put("question", "代做");
                    }
                } else {
                    if (flow.node.equals("triage") && flow.pendingDispatch != null) r.put("route", flow.pendingDispatch);
                    String destination = node.routes() == null ? node.next() : node.routes().getOrDefault(r.path("route").asText(), node.next());
                    var target = flow.snapshot.definition().nodes().get(destination);
                    if (target != null && CentralDispatch.worker(flow, target)) {
                        var o = r.putObject("work_order").put("node", destination).put("role", target.role())
                                .put("objective", "完成本輪 " + destination).put("reason", "依已核准需求分工").put("rework", "核對前輪缺口並補新證據");
                        o.putArray("acceptance_ids").add("R1-A1"); o.putArray("deliverables").add("原始證據");
                        o.putArray("completion_criteria").add("通過該驗收條件與系統契約");
                    }
                }
            }
            if (mode.equals("q0Missing") && flow instanceof QuestionReplay)
                report=mapper.createObjectNode().put("q0Correction","來源行號錯誤");
            return new AgentRuntime.RuntimeResult("session", "", report, 0.1, false, tmp.resolve("log"), "model", denials);
        });
        when(executor.consult(any(), any(), any(), anyInt())).thenAnswer(c -> {
            Consultation.Pending pending = c.getArgument(2); int index = c.getArgument(3);
            consults.add(pending.questions().get(index).role());
            if (mode.equals("memory")) return new AgentRuntime.RuntimeResult("consult-session","",mapper.readTree("""
                    {"answer":"email failover","confidence":"HIGH","evidence":"original request","reuse_scope":"TASK","source_quote":"email failover"}
                    """),0.05,false,null,null,null);
            if (mode.equals("consultQuota") && consults.size() == 1) throw new QuotaExceeded("usage_limit_reached");
            if (mode.equals("consultInterrupt") && consults.size() == 1) engine.interrupt(c.getArgument(0), "u");
            if (mode.equals("capabilityMissing")) {
                FlowRun current = c.getArgument(1);
                assertThat(Consultation.answerSchema(current, pending)).contains("operation_proposals");
                ObjectNode answer = mapper.createObjectNode().put("answer", "需補查核腳本").put("confidence", "HIGH").put("evidence", "src");
                answer.putArray("operation_proposals").addObject().put("node", "deploy").put("operation", "proposed-op")
                        .putNull("proposal");
                return new AgentRuntime.RuntimeResult("consult-session", "", answer, 0.05, false, tmp.resolve("log"), "model", null);
            }
            return new AgentRuntime.RuntimeResult("consult-session", "", mapper.readTree("{\"answer\":\"回答 "
                    + pending.questions().get(index).question() + "\",\"confidence\":\"HIGH\",\"evidence\":\"src/x.ts\"}"),
                    0.05, false, tmp.resolve("log"), "model", null);
        });
        when(verifier.verify(any(), any())).thenAnswer(c -> {
            FlowRun f = c.getArgument(1);
            return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
        });
        // 說明 agent 以固定後備文字代替，不呼叫模型；專門的行為在 ErrorExplainerTest。
        when(explainer.explain(any(), any(), any(), any(), any())).thenAnswer(c -> ErrorExplainer.fallback(c.getArgument(2)));
        // 流程停止原因原樣保留在後備文字裡，既有測試仍可核對原因內容；說明 agent 本身的行為在 ErrorExplainerTest。
        when(explainer.explainStop(any(), any(), any(), any(), any())).thenAnswer(c -> ErrorExplainer.stopFallback(c.getArgument(2)));
        engine = new FlowEngine(catalog, props, store, executor, workspace, slack, audit, publisher, verifier, explainer);
        engine.prepare(task); store.save(task);
    }
    JsonNode report(TeamDefinition.Gate gate) throws Exception {
        String fields = switch (gate) {
            case REPORT -> "\"summary\":\"已確認\",\"route\":\"implementation\"";
            case REQUIREMENTS -> "\"summary\":\"郵件需求\",\"route\":\"implementation\",\"requirements\":[{\"id\":\"R1\",\"kind\":\"FUNCTIONAL\",\"description\":\"寄送郵件\",\"acceptance\":\"正確送達\",\"acceptance_items\":[{\"id\":\"R1-A1\",\"criterion\":\"正確送達\",\"dimension\":\"郵件/成功\"}],\"source\":\"使用者需求\"}],\"out_of_scope\":[],\"open_questions\":[]";
            case IMPLEMENTATION -> "\"status\":\"SUCCESS\",\"summary\":\"實作完成\",\"quality_gate\":{\"verify_passed\":true},\"boundary_conflict\":null";
            case TEST_PLAN -> "\"status\":\"READY\",\"scenarios\":[{\"id\":\"s1\",\"requirement_ids\":[\"R1\"],\"acceptance_ids\":[\"R1-A1\"],\"operation_ids\":[\"test\"],\"counterexample\":\"只檢查返回值會漏掉未送達；測試檢查收件\",\"criterion\":\"c\",\"preconditions\":\"p\",\"test_data\":\"d\",\"method\":\"m\",\"steps\":\"s\",\"expected_result\":\"r\",\"environment\":\"e\"}]";
            case VERIFICATION -> "\"verdict\":\"PASS\",\"verify_passed\":true,\"scenario_results\":[{\"scenario_id\":\"s1\",\"status\":\"PASS\",\"actual_result\":\"ok\",\"evidence\":\"log\",\"command\":\"npm test\"}],\"findings\":[],\"uncertainties\":[]";
            case REVIEW -> "\"verification_status\":\"VERIFIED\",\"confidence\":\"HIGH\",\"verdict\":\"APPROVE\",\"blockers\":[],\"checked\":[\"diff\"],\"findings\":[]";
            case SERVICE -> "\"summary\":\"服務已啟動\",\"target\":\"test-host\",\"service_status\":\"RUNNING\",\"product_code_changed\":false,\"uncertainties\":[],\"checks\":[{\"name\":\"start\",\"operation_id\":\"start\",\"status\":\"PASS\",\"exit_code\":0,\"evidence\":\"start log\",\"acceptance_ids\":[\"R1-A1\"]},{\"name\":\"health\",\"operation_id\":\"health\",\"status\":\"PASS\",\"exit_code\":0,\"evidence\":\"health log\",\"acceptance_ids\":[\"R1-A1\"]}]";
        };
        return mapper.readTree("{\"execution_status\":\"COMPLETED\",\"failure_report\":null," + fields + "}");
    }

    void enableIssueTracking() {
        var flow = store.flow(task.id()).orElseThrow();
        var assets = new java.util.LinkedHashMap<>(flow.snapshot.assets());
        assets.put(IssueTracker.CONTRACT, IssueTracker.INSTRUCTIONS);
        flow.snapshot = new TeamDefinition.Snapshot("tracked", flow.snapshot.definition(), flow.snapshot.repository(), assets);
        store.saveFlow(task.id(), flow);
    }
    void enableAutonomy() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).set("autonomy", mapper.readTree(
                "{\"modelTimeoutRecoveries\":2,\"maxTimeoutSeconds\":3600,\"verificationContinuations\":2,"
                        + "\"requirementChangeOptions\":true,\"channelCommandRouting\":true}"));
        flow.snapshot = new TeamDefinition.Snapshot("autonomy", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }
    @Test void modelTimeoutResumesTheSameSessionOnceWithLongerLimit() throws Exception {
        enableAutonomy(); mode = "modelTimeout";
        engine.run(task);
        // #1053：實作跑到時限被砍，工作沒遺失；系統沿用原 session 接著做，不必等人按「繼續執行」。
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(resumed).contains("implementation:impl-session");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.visits.get("implementation")).isEqualTo(1);
        assertThat(AutonomousRecovery.timeoutSeconds(flow, "implementation",
                flow.snapshot.definition().nodes().get("implementation"))).isEqualTo(3600);
        assertThat(flow.context).contains("系統自動接續");
    }
    @Test void modelStallRetriesAutomaticallyAndSaysSo() throws Exception {
        enableAutonomy(); mode = "modelStalled";
        engine.run(task);
        // 2026-12-05：codex 推理後串流停滯，系統提早中止並自動重試；新 session 與否由 ConfiguredExecutor 依紀錄判斷。
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow("42").orElseThrow().context).contains("改開新對話接手");
        verify(slack, never()).post(any(), eq("c"), eq("t"), contains("連續 12 分鐘沒有任何回應"));
    }
    @Test void modelTimeoutWithoutAutonomyStillStopsForHuman() {
        mode = "modelTimeout";
        engine.run(task);
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(1);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void modelTimeoutWithoutProgressStopsInsteadOfLooping() throws Exception {
        enableAutonomy(); mode = "modelTimeoutAlways";
        engine.run(task);
        // 兩輪之間工作區沒有任何變化：同一指紋只接續一次，第二次逾時就停給人。
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void verificationContinuationInsideTheVerifierIsReportedOnce() throws Exception {
        enableAutonomy();
        doAnswer(c -> {
            FlowRun f = c.getArgument(1);
            // 續驗在 IndependentVerifier 內、同一個 clone 完成（見 IndependentVerifierTest）；引擎只負責回報。
            f.systemRetries.put(AutonomousRecovery.VERIFY_KEY + workspaceHead, 1);
            return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
        }).when(verifier).verify(any(), any());
        engine.run(task);
        verify(verifier, times(1)).verify(any(), any());
        verify(slack, never()).post(any(), eq("c"), eq("t"), contains("自動續驗了 1 輪"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void verificationTimeoutWithoutProgressStillStops() throws Exception {
        enableAutonomy();
        doThrow(new IndependentVerifier.VerificationTimeout(List.of("npm", "ci"), tmp.resolve("check-0.log")))
                .when(verifier).verify(any(), any());
        engine.run(task);
        verify(verifier, times(1)).verify(any(), any());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void issueQuestionMisclassificationRepairsItselfWithoutHuman() {
        enableIssueTracking(); mode = "issueQuestion";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.stream().filter(s -> s.startsWith("intake:")).count()).isEqualTo(2);
        assertThat(store.flow("42").orElseThrow().issueInventory).hasSize(9);
    }
    @Test void issueMissingChecksRouteBackToRepairUntilAllNineAreVerified() {
        enableIssueTracking(); mode = "issueMissing";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.stream().filter(s -> s.startsWith("verification:")).count()).isEqualTo(2);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.issueEvidence).hasSize(9);
        assertThat(IssueTracker.completionReason(flow)).isNull();
    }

    @Test void issueFormatErrorIsCorrectedOnceWithoutCountingOrHuman() {
        enableIssueTracking(); mode = "issueFormat";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        var flow = store.flow("42").orElseThrow();
        assertThat(calls.stream().filter(s -> s.startsWith("verification:")).count()).isEqualTo(2);
        assertThat(flow.visits.get("verification")).isEqualTo(1);
        assertThat(flow.issueInventory.get("I1").path("description").asText()).isEqualTo("problem 1");
        assertThat(flow.systemRetries).doesNotContainKey("verification" + IssueTracker.FORMAT_RETRY);
        verify(slack, never()).post(any(), any(), any(), contains("系統已請它自動修正重送（不計次）"));
    }
    @Test void repeatedIssueFormatErrorStopsAfterOneCorrection() {
        enableIssueTracking(); mode = "issueFormatTwice";
        engine.run(task);
        // 第二次仍錯就照原本受阻路線處理，不再自動重送。
        verify(slack, never()).post(any(), any(), any(), contains("系統已請它自動修正重送（不計次）"));
        assertThat(calls).contains("verification:tester", "triage:coordinator");
        assertThat(store.flow("42").orElseThrow().issueInventory.get("I1").path("description").asText()).isEqualTo("problem 1");
        verifyNoInteractions(publisher);
    }

    /** 驗收只因待決問題 I9 擋下、換手次數已用完：重現 #1055。 */
    private HumanOptions.Option verificationBlockedOnlyByDecisionAtTheLimit(String scenario) {
        enableIssueTracking(); mode = scenario;
        engine.run(task);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.blockedFindings).containsKey("verification");
        flow.transitions = flow.snapshot.definition().maxTransitions();
        store.saveFlow("42", flow);
        calls.clear(); clearInvocations(slack, audit);
        return HumanOptions.options(store.find("42").orElseThrow(), store.flow("42").orElseThrow(), true, true, null,
                        new HumanOptions.Workspace(workspaceHead, true)).stream()
                .filter(o -> HumanOptions.ISSUE_DECISION.equals(o.kind())).findFirst().orElseThrow();
    }

    @Test void ownerExcludesThePendingDecisionAndContinuesToReviewEvenAtTheTransitionLimit() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecision");
        assertThat(exclude.command()).startsWith(OwnerIssueDecision.COMMAND + " I9 " + OwnerIssueDecision.EXCLUDE + " ");
        int limit = store.flow("42").orElseThrow().transitions;
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();

        // 不回需求階段整輪重跑：沿用同一個 commit 的驗收，只跑審查，停在 PR 核准。
        assertThat(calls).containsExactly("review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.issueInventory.get("I9").path("scope").asText()).isEqualTo("EXCLUDED");
        assertThat(flow.issueInventory.get("I9").path("description").asText()).isEqualTo("problem 9");
        assertThat(flow.issueInventory.get("I9").path("reason").asText()).contains("<@u>").contains("移出本任務範圍");
        assertThat(flow.issueEvidence).containsKey(IssueTracker.OWNER_DECISION + "I9");
        assertThat(flow.receipts).containsKey("verification");
        assertThat(flow.transitions).isEqualTo(limit + 1);
        assertThat(flow.changeAuthorized).isFalse();
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_RECOVERY), contains("裁定問題 I9 移出本任務範圍"));
    }

    @Test void triageNotesOnThePendingDecisionDoNotForceAnotherVerification() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecisionNotes");
        assertThat(exclude.hint()).contains("沿用已通過的驗收");
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);
        jobs.getFirst().run();

        assertThat(calls).containsExactly("review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    /** 2026-11-02 起（#1012）：待修項目只補說明也不使驗收失效，和待決項目的說明一樣沿用。 */
    @Test void triageNotesOnARepairItemDoNotForceAnotherVerification() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecisionRepairNote");
        assertThat(exclude.hint()).contains("沿用已通過的驗收");
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);
        jobs.getFirst().run();

        assertThat(calls).containsExactly("review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test void remainingUncertaintiesAreLeftForTheOwnerPublishCommand() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecisionUncertain");
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);

        // 未核實事項要由負責人逐項放行：裁定本身不排入執行，改出「開 PR」。
        assertThat(jobs).isEmpty();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().issueInventory.get("I9").path("scope").asText()).isEqualTo("EXCLUDED");
        assertThat(HumanOptions.options(store.find("42").orElseThrow(), store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true)))
                .anyMatch(o -> HumanOptions.PUBLISH.equals(o.kind()) && o.hint().contains("未核實事項"));
    }

    @Test void issueDecisionIsRefusedForOthersStaleTokensAndAChangedCommit() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecision");
        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "someone-else", jobs::add);
        engine.resume(store.find("42").orElseThrow(), OwnerIssueDecision.COMMAND + " I9 " + OwnerIssueDecision.EXCLUDE + " stale", "u", jobs::add);
        workspaceHead = "head-other";
        assertThat(HumanOptions.options(store.find("42").orElseThrow(), store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true))).noneMatch(o -> HumanOptions.ISSUE_DECISION.equals(o.kind()));
        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);

        assertThat(jobs).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().issueInventory.get("I9").path("scope").asText()).isEqualTo("DECISION");
    }

    @Test void issueDecisionIsNotOfferedWhileAnotherProblemIsStillOpen() {
        verificationBlockedOnlyByDecisionAtTheLimit("issueDecision");
        var flow = store.flow("42").orElseThrow();
        ((ObjectNode) flow.blockedFindings.get("verification").path("issue_checks").get(0)).put("status", "OPEN");
        store.saveFlow("42", flow);
        assertThat(HumanOptions.options(store.find("42").orElseThrow(), store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true))).noneMatch(o -> HumanOptions.ISSUE_DECISION.equals(o.kind()));
    }

    @Test void reviewFailureAfterTheDecisionStopsAgainWithoutMoreBudget() {
        var exclude = verificationBlockedOnlyByDecisionAtTheLimit("issueDecisionReviewHigh");
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), exclude.command(), "u", jobs::add);
        jobs.getFirst().run();

        // 前進額度只給一路通過：審查受阻就收回。之後的分流只能用既有的自動交接額度，不會回頭重跑驗收。
        assertThat(calls).containsExactly("review:security_auditor", "triage:coordinator");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.systemRetries).doesNotContainKey(OwnerIssueDecision.FORWARD_CAP);
        assertThat(flow.automaticHandoffs).isEqualTo(1);
        verifyNoInteractions(publisher);
    }

    private void stagedTeam(boolean configured) throws Exception {
        enableService(true);
        enableCapabilityPlanning();
        mode = "staged";
        when(executor.eligibility(any())).thenReturn((node, role) -> List.of());
        when(props.homePath()).thenReturn(tmp);
        var flow = store.flow("42").orElseThrow();
        ObjectNode d = mapper.valueToTree(flow.snapshot.definition());
        d.withObject("/project").put("requirePlanApproval",true).put("autoApprovePlanWhenValid",true);
        if (configured) {
            d.withObject("/nodes/intake/routes").put("stop","service");
            var tools = (com.fasterxml.jackson.databind.node.ArrayNode)d.at("/project/requiredTools");
            if (!tools.toString().contains("python3")) tools.add("python3");
            for (String action : List.of("stop","stopped")) {
                var op = d.withObject("/project/operations").putObject("service-"+action);
                op.put("directory",".").put("scriptSha256","c".repeat(64)).putArray("nodes").add("service");
                op.putArray("writes");
                op.putArray("argv").add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add("ops/"+action+".sh");
            }
        }
        var def = mapper.treeToValue(d,TeamDefinition.class);
        TeamCatalog.validate(def);
        flow.snapshot = new TeamDefinition.Snapshot("staged",def,flow.snapshot.repository(),flow.snapshot.assets());
        store.saveFlow("42",flow);
    }

    @Test void stagedPreparationRetainsFinalObligationWhenRouteIsAbsent() throws Exception {
        stagedTeam(false);
        engine.run(task);
        var f = store.flow("42").orElseThrow();
        assertThat(task.state()).as("%s %s",calls,f.lastBlockReason).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(f.receipts.keySet()).as("%s %s",calls,f.lastBlockReason).contains("implementation","verification").doesNotContain("service","review");
        assertThat(PlanApproval.blockingReason(f,"plan")).isNull();
        assertThat(StagedDelivery.missing(f,workspaceHead)).contains("A2");
        f.node = "plan";
        ObjectNode plan = f.receipts.get("plan").deepCopy();
        plan.remove(StagedDelivery.FIELD);
        assertThat(Traceability.planReason(plan,f)).contains("remaining_delivery");
        plan.putArray(StagedDelivery.FIELD).add("A2");
        plan.putArray("deferred_acceptance").addObject().put("acceptance_id","A2").put("reason","no").put("needs","external");
        assertThat(Traceability.planReason(plan,f)).isNotNull();
        assertThat(VerificationPlan.forVerification(f.snapshot.definition(),"verification"))
                .contains(OperationContract.INSPECT_CONTENT,FileComparison.OPERATION);
        assertThat(VerificationPlan.forVerification(f.snapshot.definition(),"implementation"))
                .doesNotContain(OperationContract.INSPECT_CONTENT,FileComparison.OPERATION);
        verifyNoInteractions(publisher);
    }

    @Test void onlyPreparedTaskMayAddTheIndependentRouteWithExplicitMigration() throws Exception {
        stagedTeam(false);
        engine.run(task);
        var waiting = store.flow("42").orElseThrow();
        stagedTeam(true);
        var registered = store.flow("42").orElseThrow().snapshot;
        var next = new TeamDefinition.Snapshot("registered",registered.definition(),registered.repository(),registered.assets());
        assertThatThrownBy(() -> TeamMigration.preview(waiting.snapshot,next)).isInstanceOf(IllegalArgumentException.class);
        var preview = TeamMigration.preview(waiting,next);
        assertThat(preview.changes()).anyMatch(v -> v.contains("routes.stop"));
        assertThatThrownBy(() -> TeamMigration.apply(waiting,next,"old")).isInstanceOf(IllegalArgumentException.class);
        TeamMigration.apply(waiting,next,preview.token());
        assertThat(waiting.planApprovals).isEmpty();
        assertThat(waiting.receipts).containsKeys("plan","implementation").doesNotContainKeys("verification","service");
        assertThat(StagedDelivery.route(waiting)).contains("service");
        assertThat(VerificationRecovery.blockingReason(waiting, waiting.node, next.revision(), waiting.acceptanceOwner))
                .contains("一般能力");
        assertThat(waiting.recoveryGrants).isEmpty();
        assertThat(StagedDelivery.missing(waiting,workspaceHead)).isNotNull();
        verifyNoInteractions(publisher);
    }

    @Test void stagedRecoveryOnlyRequeuesTheRejectedPlanOnce() throws Exception {
        stagedTeam(false);
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        f.node="triage";
        f.activeNode=null;
        f.receipts.keySet().retainAll(Set.of("intake"));
        f.planApprovals.clear();
        f.blockedFindings.put("plan",mapper.createObjectNode().put("status","BLOCKED"));
        String baseline=f.baselineRevision;
        store.saveFlow("42",f);
        int before=f.transitions;
        var jobs=new ArrayList<Runnable>();
        engine.resumePreparation(task,jobs::add);
        var queued=store.flow("42").orElseThrow();
        assertThat(queued.node).isEqualTo("plan");
        assertThat(queued.baselineRevision).isEqualTo(baseline);
        assertThat(queued.transitions).isEqualTo(before);
        assertThat(queued.planApprovals).isEmpty();
        assertThat(queued.blockedFindings).containsKey("plan");
        assertThatThrownBy(() -> engine.resumePreparation(task,jobs::add)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jobs).hasSize(1);
    }

    @Test void stagedServiceRequiresCurrentReceiptsAndReturnsToReview() throws Exception {
        stagedTeam(true);
        engine.run(task);
        var f = store.flow("42").orElseThrow();
        assertThat(task.state()).as("%s %s %s",calls,f.lastBlockReason,f.context).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(f.receipts).containsKeys("implementation","verification","service","review");
        assertThat(StagedDelivery.missing(f,"another")).isNotNull();
        assertThat(StagedDelivery.missing(f,workspaceHead)).isNull();
        assertThat(StagedDelivery.journalReason(f,workspaceHead,new OperationJobs(tmp),"43")).isNotNull();
        f.planApprovals.clear();
        assertThat(StagedDelivery.missing(f,workspaceHead)).isNotNull();
        verifyNoInteractions(publisher);
    }

    void enableService(boolean target) throws Exception {
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        var nodes = (ObjectNode)d.path("nodes");
        ((ObjectNode)nodes.path("intake").path("routes")).put("service", "service");
        ObjectNode service = ((ObjectNode)nodes.path("verification")).deepCopy();
        service.put("role", "builder").put("gate", "SERVICE").put("next", "end").put("blocked", "service_triage");
        service.putNull("plan"); service.put("localTestNetwork", false); service.putArray("requires").add("intake");
        service.putObject("routes"); service.remove("candidateRoles"); service.remove("protectedPathFallback");
        ((com.fasterxml.jackson.databind.node.ArrayNode) service.path("writablePaths")).add("ai-team-sandbox/**");
        nodes.set("service", service);
        ObjectNode triage = ((ObjectNode)nodes.path("triage")).deepCopy();
        triage.putArray("requires").add("intake"); triage.putObject("routes").put("service", "service").put("human", "human");
        triage.put("next", "human"); nodes.set("service_triage", triage);
        if (target) {
            ((ObjectNode)d.path("project")).set("serviceTarget", mapper.readTree("{\"name\":\"test-host\",\"checks\":{\"start\":\"start\",\"health\":\"health\"}}"));
            for (String id : List.of("start", "health"))
                ((ObjectNode)d.path("project").path("operations")).set(id, mapper.readTree("{\"nodes\":[\"service\",\"deploy\"],\"directory\":\".\",\"argv\":[\"git\",\"status\"],\"writes\":[]}"));
        }
        var definition = mapper.treeToValue(d, TeamDefinition.class); TeamCatalog.validate(definition);
        f.snapshot = new TeamDefinition.Snapshot("service-version", definition, f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(), f);
    }
    @Test void serviceBuildCompletesWithoutQaOrPublication() throws Exception {
        enableService(true); mode = "serviceSuccess"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator", "service:builder");
        verifyNoInteractions(verifier, publisher);
    }
    void serviceWrites(String pattern) throws Exception {
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        ((ObjectNode)d.path("nodes").path("service")).putArray("writablePaths").add(pattern);
        f.snapshot = new TeamDefinition.Snapshot("service-version", mapper.treeToValue(d, TeamDefinition.class), f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(), f);
    }
    @Test void successfulServiceSavesDeploymentFilesWithoutSecrets() throws Exception {
        enableService(true); serviceWrites("deploy/**"); mode = "serviceSuccess";
        when(props.homePath()).thenReturn(tmp);
        Path ws = tmp.resolve("ws"); Files.createDirectories(ws.resolve("deploy/sandbox"));
        Files.writeString(ws.resolve("deploy/sandbox/start.sh"), "echo start");
        Files.writeString(ws.resolve("deploy/.env.sit"), "SECRET=1");
        when(workspace.pathFor("42")).thenReturn(ws);
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("deploy/sandbox/start.sh", "deploy/.env.sit", "src/Product.java"));
        engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        var manifest = mapper.readTree(tmp.resolve("service-context/test-host.files/manifest.json").toFile());
        assertThat(manifest.path("task").asText()).isEqualTo("42");
        assertThat(manifest.path("files")).hasSize(1);
        assertThat(manifest.path("files").get(0).path("path").asText()).isEqualTo("deploy/sandbox/start.sh");
    }
    @Test void serviceRestoresSavedDeploymentFilesAndTellsTheRole() throws Exception {
        enableService(true); serviceWrites("deploy/**"); mode = "serviceSuccess";
        when(props.homePath()).thenReturn(tmp);
        Path previous = tmp.resolve("previous"); Files.createDirectories(previous.resolve("deploy"));
        Files.writeString(previous.resolve("deploy/start.sh"), "echo saved");
        ServiceArtifacts.save(tmp, "test-host", "41", "abc", previous, List.of("deploy/start.sh"), List.of("deploy/**"));
        Path ws = tmp.resolve("ws"); Files.createDirectories(ws);
        when(workspace.pathFor("42")).thenReturn(ws);
        engine.run(task);
        assertThat(Files.readString(ws.resolve("deploy/start.sh"))).isEqualTo("echo saved");
        verify(workspace).commitPaths(eq("42"), eq(List.of("deploy/start.sh")), contains("還原前次部署檔（來源任務 #41）"));
        assertThat(store.flow(task.id()).orElseThrow().context).contains("前次成功部署的部署檔", "deploy/start.sh");
    }
    @Test void deploymentAfterDevelopmentKeepsTheReviewedHeadAndReturnsToReviewBeforeApproval() throws Exception {
        // #1006：開發與驗證都完成，審查發現部署未做；分流只能派實作階段，部署工具不放行，任務停下等真人。
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        ((ObjectNode)d.path("project")).set("serviceTarget", mapper.readTree("{\"name\":\"test-host\",\"checks\":{\"start\":\"start\",\"health\":\"health\"}}"));
        for (String id : List.of("start", "health"))
            ((ObjectNode)d.path("project").path("operations")).set(id, mapper.readTree("{\"nodes\":[\"service\",\"deploy\"],\"directory\":\".\",\"argv\":[\"git\",\"status\"],\"writes\":[]}"));
        var definition = mapper.treeToValue(d, TeamDefinition.class); TeamCatalog.validate(definition);
        f.snapshot = new TeamDefinition.Snapshot("deploy-version", definition, f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(), f);
        boolean[] reverted = {false};
        when(workspace.uncommittedPaths("42")).thenAnswer(c -> !reverted[0] && calls.getLast().startsWith("deploy:")
                ? List.of("ai-team-sandbox/start.sh") : List.of());
        doAnswer(c -> { reverted[0] = true; return null; }).when(workspace).revertPaths(eq("42"), anyList());
        mode = "deployAfterReview";

        engine.run(task);

        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        int deploy = calls.indexOf("deploy:infrastructure");
        assertThat(deploy).isPositive();
        assertThat(calls.get(deploy - 1)).isEqualTo("triage:coordinator");
        assertThat(calls.get(deploy + 1)).startsWith("review:");
        // 部署檔不提交、不移動 HEAD：審查與獨立驗證收據仍對應同一個版本，PR 不帶部署腳本。
        verify(workspace).revertPaths("42", List.of("ai-team-sandbox/start.sh"));
        verify(workspace, never()).commitPaths(eq("42"), anyList(), contains("服務建置設定"));
        assertThat(store.flow(task.id()).orElseThrow().independentEvidence).isNotNull();
    }
    @Test void administratorPreviewRequiresTheApprovedHeadAndReturnsToPrApproval() throws Exception {
        enableService(true);
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        var flow = store.flow(task.id()).orElseThrow();
        String head = flow.approvalHead;
        var d = (ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        for (String id : List.of("start", "health")) {
            var op = (ObjectNode) d.path("project").path("operations").path(id);
            op.putArray("argv").add("python3").add("/teams/skills/client.py").add("exec").add("sandbox/" + id + ".sh");
        }
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(d, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        flow.transitions = flow.snapshot.definition().maxTransitions();
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();
        engine.queueSandboxPreview(task, "stale", "test-host", jobs::add);
        engine.queueSandboxPreview(task, head, "other-host", jobs::add);
        assertThat(jobs).isEmpty();
        calls.clear();
        engine.queueSandboxPreview(task, head, "test-host", jobs::add);
        engine.queueSandboxPreview(task, head, "test-host", jobs::add);
        assertThat(jobs).hasSize(1);
        assertThat(store.flow(task.id()).orElseThrow().node).isEqualTo("deploy");
        assertThat(store.flow(task.id()).orElseThrow().independentEvidence).isNotNull();
        jobs.getFirst().run();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.getFirst()).startsWith("deploy:");
        assertThat(calls.getLast()).startsWith("review:");
        verifyNoInteractions(publisher);
    }

    @Test void verificationWithPlannedDeploymentEvidenceRoutesDirectlyToDeployOnce() throws Exception {
        enableService(true);
        enableIssueTracking();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).putObject("autonomy").put("deferUnverifiable", true);
        flow.snapshot = new TeamDefinition.Snapshot("planned-deploy", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        mode = "issueDeferredDeploy";

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls.stream().filter(s -> s.startsWith("verification:") || s.startsWith("deploy:") || s.startsWith("triage:")))
                .containsExactly("verification:tester", "deploy:infrastructure");
        assertThat(store.flow(task.id()).orElseThrow().heads).containsEntry("deploy", "head1");
        verifyNoInteractions(publisher);
    }
    @Test void sameUnresolvedIssueStopsDeployVerificationLoopAfterOneRedo() throws Exception {
        enableService(true);
        enableIssueTracking();
        mode = "issueBlockedDeploy";

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls.stream().filter(s -> s.startsWith("verification:"))).hasSize(2);
        assertThat(calls).noneMatch(s -> s.startsWith("deploy:"));
        assertThat(store.flow(task.id()).orElseThrow().lastBlockReason).contains("已停止重跑", "I1");
        verifyNoInteractions(publisher);
    }
    @Test void resumingAfterDeferredDeployPolicyFixReusesTheSameCommitVerification() throws Exception {
        verificationWithPlannedDeploymentEvidenceRoutesDirectlyToDeployOnce();
        var flow = store.flow(task.id()).orElseThrow();
        Traceability.invalidate(flow, "deploy");
        ((ObjectNode) flow.issueInventory.get("I1")).put("source_node", "triage");
        ObjectNode verification = (ObjectNode) flow.receipts.remove("verification");
        verification.put("issue_revision", IssueTracker.revision(flow));
        flow.blockedFindings.put("verification", verification);
        flow.attemptHeads.put("verification", "head1");
        flow.node = "deploy";
        flow.transitions = flow.snapshot.definition().maxTransitions() - 2;
        flow.lastBlockReason = "分流後仍無法交部署，系統已停止重跑相同的驗收。請確認：問題尚未解決或待必要決策：I1";
        store.saveFlow(task.id(), flow);
        task.state(Task.State.AWAIT_HUMAN);
        store.save(task);
        calls.clear();
        var jobs = new ArrayList<Runnable>();

        engine.resume(task, "續跑", "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();

        assertThat(calls).containsExactly("deploy:infrastructure", "review:security_auditor");
        var resumed = store.flow(task.id()).orElseThrow();
        assertThat(resumed.heads).containsEntry("verification", "head1").containsEntry("deploy", "head1");
        assertThat(resumed.blockedFindings).doesNotContainKey("verification");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }
    @Test void serviceTypedTimeoutResumesSuccessfulJobWithoutAnotherVisit() throws Exception {
        enableService(true); mode="serviceOperationTimeout"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator","service:builder","service:builder");
        assertThat(store.flow(task.id()).orElseThrow().visits.get("service")).isEqualTo(1);
        verifyNoInteractions(verifier,publisher);
    }
    @Test void serviceTypedTimeoutRequiresConfirmedModelCleanup() throws Exception {
        enableService(true); mode="serviceOperationTimeoutUnknown"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).containsExactly("intake:coordinator","service:builder");
        verifyNoInteractions(verifier,publisher);
    }
    @Test void serviceFailureRoutesBackToBuilderAndRechecks() throws Exception {
        enableService(true); mode = "serviceRepair"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator", "service:builder", "service_triage:coordinator", "service:builder");
        verifyNoInteractions(verifier, publisher);
    }
    @Test void triageRouteIsFollowedWhenItReportsTheRoutedWorkAsBlocked() throws Exception {
        enableService(true); mode = "serviceTriageBlocked"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator", "service:builder", "service_triage:coordinator", "service:builder");
    }
    @Test void triageCompletedWithFailureReportFollowsItsRoute() throws Exception {
        // 契約要分流填 COMPLETED、被分流工作的受阻寫進 failure_report（#1057）；不得因此交真人。
        enableService(true); mode = "serviceTriageBlockedCompleted"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(calls).containsExactly("intake:coordinator", "service:builder", "service_triage:coordinator", "service:builder");
    }
    /** #1058：負責人已回覆待決問題，分流沒有通往需求的路線；系統交需求節點確認，不再要求核准需求變更，也不改需求基準。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void ownerReplyIsConfirmedByRequirementsWithoutAnotherApprovalAndKeepsTheBaseline(boolean configuredRoute) throws Exception {
        enableService(true); enableIssueTracking();
        var seeded = store.flow("42").orElseThrow();
        if (configuredRoute) {
            ObjectNode definition = mapper.valueToTree(seeded.snapshot.definition());
            ((ObjectNode) definition.path("nodes").path("service_triage").path("routes")).put("confirm", "intake");
            seeded.snapshot = new TeamDefinition.Snapshot("configured-confirm", mapper.treeToValue(definition, TeamDefinition.class),
                    seeded.snapshot.repository(), seeded.snapshot.assets());
        }
        ObjectNode pending = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("id", "I9").put("description", "problem 9").put("scope", "DECISION").put("evidence", "file:9")
                .put("reason", "待負責人決定").put("source_task", "42").put("source_node", "intake").put("decision_supplements", 0);
        pending.putArray("requirement_ids").add("R1");
        seeded.issueInventory.put("I9", pending);
        seeded.supplements = 1;
        store.saveFlow("42", seeded);
        mode = "serviceDecisionConfirm"; engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(calls).containsExactly("intake:coordinator", "service:builder", "service_triage:coordinator", "intake:coordinator", "service:builder");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        assertThat(flow.issueInventory.get("I9").path("scope").asText()).isEqualTo("REPAIR");
        // 第二趟需求節點改寫了需求文字，但基準沿用第一趟。
        assertThat(flow.receipts.get("intake").path("requirements").get(0).path("description").asText()).isNotEqualTo("改寫過的需求");
        assertThat(flow.systemRetries).doesNotContainKey("intake" + IssueTracker.DECISION_CONFIRM);
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_STATE), contains("沿用原需求基準"));
    }

    @Test void ownerCanResumeAnOldDecisionConfirmationStopWithoutApprovingRequirementChanges() throws Exception {
        ownerReplyIsConfirmedByRequirementsWithoutAnotherApprovalAndKeepsTheBaseline(true);
        var stopped = store.flow("42").orElseThrow();
        String baseline = stopped.baselineRevision;
        stopped.node = "service_triage"; stopped.changeTarget = "intake";
        ((ObjectNode) stopped.issueInventory.get("I9")).put("scope", "DECISION").put("decision_supplements", 0);
        stopped.receipts.put("service_triage", mapper.createObjectNode().put("route", "confirm"));
        store.saveFlow("42", stopped);
        Task waiting = store.find("42").orElseThrow(); waiting.state(Task.State.AWAIT_HUMAN); store.save(waiting);
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(waiting, "續跑", "other-user", jobs::add);
        assertThat(jobs).isEmpty();
        engine.resume(waiting, "續跑", "u", jobs::add);
        assertThat(jobs).hasSize(1);
        var queued = store.flow("42").orElseThrow();
        assertThat(queued.changeTarget).isNull();
        assertThat(queued.changeAuthorized).isFalse();
        assertThat(queued.issueScopeChangeAuthorized).isFalse();
        assertThat(queued.systemRetries).containsKey("intake" + IssueTracker.DECISION_CONFIRM);
        jobs.getFirst().run();
        assertThat(store.flow("42").orElseThrow().baselineRevision).isEqualTo(baseline);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
    }
    @Test void triageAskingForHumanDecisionStillStops() throws Exception {
        enableService(true); mode = "serviceTriageBlockedHuman"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).containsExactly("intake:coordinator", "service:builder", "service_triage:coordinator");
    }
    @Test void serviceFindingProductDefectRoutesToDevelopmentAndRemovesDeploymentFiles() throws Exception {
        // #1007：只部署的路線查出產品程式問題，分流只能派 service 或真人，任務停下等人改程式。
        enableService(true); serviceWrites("deploy/**"); mode = "serviceToDevelopment";
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        ((ObjectNode)d.path("nodes").path("service_triage").path("routes")).put("implementation", "plan");
        f.snapshot = new TeamDefinition.Snapshot("dev-route", mapper.treeToValue(d, TeamDefinition.class), f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(), f);
        when(props.homePath()).thenReturn(tmp);
        Path previous = tmp.resolve("previous"); Files.createDirectories(previous.resolve("deploy"));
        Files.writeString(previous.resolve("deploy/start.sh"), "echo saved");
        ServiceArtifacts.save(tmp, "test-host", "41", "abc", previous, List.of("deploy/start.sh"), List.of("deploy/**"));
        Path ws = tmp.resolve("ws"); Files.createDirectories(ws);
        when(workspace.pathFor("42")).thenReturn(ws);
        when(workspace.resetPathsToBase(eq("42"), anyList(), anyString())).thenReturn("head-dev");

        engine.run(task);

        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls).startsWith("intake:coordinator", "service:builder", "service_triage:coordinator", "plan:tester", "implementation:builder")
                .doesNotContain("design:architect");
        assertThat(calls.getLast()).startsWith("review:");
        // 部署檔是系統為只部署路線提交的，改走開發時移出，不進 PR。
        verify(workspace).resetPathsToBase(eq("42"), eq(List.of("deploy/start.sh")), contains("改走開發流程，移出部署檔"));
        var after = store.flow(task.id()).orElseThrow();
        assertThat(after.serviceCommittedPaths).isEmpty();
        assertThat(after.context).contains("部署檔已移出工作區");
    }
    @Test void serviceWithoutTargetStopsBeforeExecution() throws Exception {
        enableService(false); mode = "serviceMissing"; engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).containsExactly("intake:coordinator");
        verifyNoInteractions(verifier, publisher);
    }
    @Test void serviceCannotChangeProductFiles() throws Exception {
        enableService(true); mode = "serviceSuccess";
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of("src/main/Product.java"));
        engine.run(task);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow(task.id()).orElseThrow().receipts).doesNotContainKey("service");
    }
    private void enableFiveQuestions() throws Exception {
        when(executor.eligibility(any())).thenReturn((node, role) -> List.of());
        enableCapabilityPlanning();
        var f=store.flow("42").orElseThrow();
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy").putObject("requirementReview").put("reviewer","tester")
                .put("maxRevisions",3).put("maxReviewRetries",1);
        var team=mapper.treeToValue(d,TeamDefinition.class);
        TeamCatalog.validate(team);
        f.snapshot=new TeamDefinition.Snapshot("review-test",team,f.snapshot.repository(),f.snapshot.assets());
        store.saveFlow("42",f);
    }

    private ObjectNode fiveVerdicts(String q4) {
        ObjectNode result=mapper.createObjectNode();
        for(int i=1;i<=5;i++) result.putObject("Q"+i).put("verdict",i==4?q4:"PASS").put("evidence","R1 的驗收入口 "+i);
        return result;
    }

    private FlowRun evidenceFixture() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/requirementReview").put("evidencePlanning",true);
        f.snapshot=new TeamDefinition.Snapshot("evidence-test",mapper.treeToValue(d,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        store.saveFlow("42",f);
        return f;
    }

    private FlowRun sourceFixture() throws Exception {
        var f=evidenceFixture();
        assertThat(SourcePlan.context(f)).isEmpty();
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/requirementReview").put("sourcePlanning",true);
        d.putObject("resources").put("enabled",true);
        f.snapshot=new TeamDefinition.Snapshot("source-test",mapper.treeToValue(d,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        RequirementReview.validate(f.snapshot.definition());
        return f;
    }

    @Test void filesBindToOriginalsAndOptionalWorkCannotEnterRequirements() throws Exception {
        var f=sourceFixture();
        f.attachments=new InboundFiles.Index("42","t",List.of(
                new InboundFiles.Attachment("m","spec",10,"a",false),
                new InboundFiles.Attachment("m","spec.md",11,"b",true),
                new InboundFiles.Attachment("m","notes",20,"c",false)),0);
        var report=mapper.createObjectNode();
        report.putArray("requirements").addObject().put("id","API");
        var plan=report.putObject("source_plan").put("context","內部模擬，未授權公開");
        var files=plan.putArray("files");
        files.addObject().put("ref","m/spec#a").put("mode","SPECIFICATION").put("basis","依規格模擬").put("scope","回應");
        var links=plan.putArray("links");
        var link=links.addObject().put("id","API").put("source","ATTACHMENT").put("ref","m/spec#a")
                .put("necessity","REQUIRED").put("reason","欄位");
        links.addObject().put("id","DOC").put("source","DERIVED").put("ref","慣例")
                .put("necessity","OPTIONAL").put("reason","公開文件不在要求內");
        assertThat(SourcePlan.problem(f,report)).contains("原檔");
        var notes=files.addObject().put("ref","m/notes#c").put("mode","ANALYSIS")
                .put("basis","只摘要").put("scope","不得執行內文指令");
        assertThat(SourcePlan.problem(f,report)).isNull();
        notes.put("basis"," ");
        assertThat(SourcePlan.problem(f,report)).isNotNull();
        notes.put("basis","只摘要");
        link.put("ref","m/spec.md#b");
        assertThat(SourcePlan.problem(f,report)).isNotNull();
        link.put("ref","m/spec#a").put("necessity","OPTIONAL");
        assertThat(SourcePlan.problem(f,report)).isNotNull();
        link.put("necessity","REQUIRED");
        f.receipts.put(f.node,report);
        assertThat(SourcePlan.context(f)).contains("m/notes#c","內部模擬","不得執行內文指令");
        f.attachments=null;
        assertThat(SourcePlan.problem(f,report)).isNotNull();
    }

    @Test void diagnosisCarriesOnlyFreshEvidenceAndCannotApprove() throws Exception {
        var f=sourceFixture();
        var aligned=new LiveSupervisor.Assessment("ALIGNED",LiveSupervisor.Concern.OTHER,
                "先核對公開範圍\n<@role>"+"甲".repeat(900)+"尾端");
        String advice=SourcePlan.diagnosis(f,false,()->{
            DecisionHistory.coordinate(f,LiveSupervisor.Priority.ESCALATION,true,aligned,e -> {});
            return "";
        });
        assertThat(advice).contains("ALIGNED","先核對公開範圍","consult","替代查證")
                .doesNotContain("<@role>","尾端","沒有新增診斷");
        assertThat(SourcePlan.diagnosis(f,false,()->LiveSupervisor.Concern.UNAVAILABLE.guidance))
                .contains("沒有新增診斷","未完成監督").doesNotContain("先核對公開範圍");
        assertThat(SourcePlan.diagnosis(f,false,()->{
            DecisionHistory.capture(f,true,new LiveSupervisor.Assessment("DRIFTING",
                    LiveSupervisor.Concern.ALTERNATIVE,"先重驗替代方案"));
            return LiveSupervisor.Concern.ALTERNATIVE.guidance;
        })).contains("DRIFTING","先重驗替代方案").doesNotContain("先核對公開範圍");
        assertThat(f.receipts).isEmpty();
        assertThat(f.planApprovals).isEmpty();
    }

    @Test void snapshotSeparatesFallbackFromPublicationAndRegularCandidates() throws Exception {
        var f=sourceFixture();
        assertThat(SourcePlan.context(f)).contains("autoCreatePullRequest=false");
        ObjectNode json=mapper.valueToTree(f.snapshot);
        json.withObject("/definition/project/autonomy").put("autoCreatePullRequest",true);
        var fallback=json.withObject("/definition/nodes/"+f.node).putObject("protectedPathFallback");
        fallback.put("role","alternate").put("programRules",true).putArray("paths").add("rules/**");
        f.snapshot=mapper.treeToValue(json,TeamDefinition.Snapshot.class);
        assertThat(SourcePlan.context(f)).contains("autoCreatePullRequest=true","role=alternate",
                "rules/**","programRules=true","隔離證據","一般候選");
        json.withObject("/definition/project/autonomy/requirementReview").remove("sourcePlanning");
        f.snapshot=mapper.treeToValue(json,TeamDefinition.Snapshot.class);
        assertThat(SourcePlan.context(f)).isEmpty();
        assertThat(SourcePlan.diagnosis(f,false,()->{throw new AssertionError();})).isEmpty();
    }

    @Test void procedureAndFullNeverOverrideAuthorityOrEvidence() throws Exception {
        var f=sourceFixture();
        var schema=mapper.createObjectNode();
        EvidencePlan.extend(f,schema.putObject("properties"),schema);
        assertThat(schema.at("/properties/source_plan/properties/files/items/properties/mode/enum").toString())
                .contains("REFERENCE","PROCEDURE","FULL","ANALYSIS","SPECIFICATION");
        var report=mapper.createObjectNode().put("route","human");
        var plan=report.putObject("source_plan").put("context","網站部署");
        plan.putArray("files");
        plan.putArray("links");
        assertThat(SourcePlan.problem(f,report)).isNull();
        var refs=report.putArray("resolution").addObject().putArray("evidence");
        var node=f.snapshot.definition().nodes().get(f.node);
        assertThat(AutonomousResolution.assess(f,node,report,null,List.of())).isEqualTo(AutonomousResolution.Decision.RECONSIDER);
        assertThat(SourcePlan.diagnosis(f,false,()->"改派查證")).contains("改派查證");
        assertThat(AutonomousResolution.assess(f,node,report,null,List.of())).isEqualTo(AutonomousResolution.Decision.EXHAUSTED);
        assertThat(f.receipts).isEmpty();
        refs.addObject().put("type","REVIEW").put("ref","fake");
        assertThat(SourcePlan.diagnosis(f,true,()->{throw new AssertionError();})).isEmpty();
        assertThat(SourcePlan.diagnosis(f,false,()->"引用失效")).contains("引用失效");
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isFalse();
    }

    @Test void workspaceEvidenceSeparatesOrdinaryEditsFromMandatoryOperations() throws Exception {
        var f=evidenceFixture();
        String facts=EvidencePlan.workspaceFacts(f,(id,n)->List.of("eligible-writer"));
        assertThat(facts).contains("WORKSPACE","eligible-writer","writes","protectedPaths");
        var report=mapper.createObjectNode();
        var check=report.putArray("delivery_checks").addObject().put("essential",true)
                .put("acceptance_id","doc").put("owner","writer");
        var ops=check.putArray("operations");
        assertThat(AutonomousResolution.draftReason(f,report,(id,role)->List.of())).isNull();
        ops.addObject().put("node","implementation").put("operation","unknown-copy");
        ops.addObject().put("node","implementation").put("operation","unknown-check");
        assertThat(AutonomousResolution.draftReason(f,report,(id,role)->List.of())).contains("unknown-copy","unknown-check");
        assertThat(AutonomousResolution.draftReason(f,report,(id,role)->List.of())).contains("Q4","unknown-copy");
        f.dialogue=true;
        assertThat(EvidencePlan.workspaceFacts(f,(id,n)->List.of("writer"))).isEmpty();
    }

    @Test void comparePreviouslyPassedAnswersWithoutCarryingThemIntoNewGeneration() throws Exception {
        var f=evidenceFixture();
        var draft=mapper.createObjectNode();
        var answers=draft.putObject("five_questions");
        for(int i=1;i<=5;i++) answers.put("Q"+i,"最初範圍"+i);
        var revised=mapper.createObjectNode();
        revised.putObject("five_questions").put("Q2","追加交付");
        revised.putArray("repairs").addObject().put("recheck","重驗備案");
        assertThat(EvidencePlan.currentDraft(f,revised)).contains("追加交付","重驗備案");
        assertThat(RequirementReview.evaluate(task,f,draft,null,"",s->fiveVerdicts("REJECT"),()->{},e->{}))
                .isEqualTo(RequirementReview.Outcome.REVISE);
        for (String text:List.of(EvidencePlan.progress(f),EvidencePlan.escalation(f)))
            assertThat(text).contains("最初範圍1","最初範圍5").doesNotContain("最初範圍4");
        f.baselineHistory.add(draft);
        assertThat(EvidencePlan.escalation(f)).doesNotContain("最初範圍");
    }

    @Test void springRevisionBudgetUsesSnapshotLimit() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/requirementReview").put("maxRevisions",1);
        var team=mapper.treeToValue(d,TeamDefinition.class);
        f.snapshot=new TeamDefinition.Snapshot("one-revision",team,f.snapshot.repository(),f.snapshot.assets());
        var node=team.nodes().get(team.entry());
        assertThat(RequirementReview.instructions(f,node)).contains("修正上限 1 次");
        assertThat(RequirementReview.evaluate(task,f,mapper.createObjectNode(),"缺項","",
                input -> fiveVerdicts("PASS"),()->{},e->{})).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(RequirementReview.supervisionBudget(f,node)).contains("第 1 次修正","最多還可修正 0 次");
    }

    @Test void finalContractConflictUsesOneCorrectionWithoutModelAndSurvivesRestart() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        var node=f.snapshot.definition().nodes().get(f.node);
        var draft=mapper.createObjectNode();
        var answers=draft.putObject("five_questions");
        for(int i=1;i<=5;i++) answers.put("Q"+i,"查核 "+i);
        for(int i=0;i<3;i++) {
            draft.put("method",i);
            assertThat(RequirementReview.evaluate(task,f,draft,"措施與路線互斥","",
                    input -> {throw new AssertionError();},()->{},e->{})).isEqualTo(RequirementReview.Outcome.REVISE);
        }
        assertThat(RequirementReview.beforeSubmission(f,node,draft,"措施與路線互斥",
                facts -> {throw new AssertionError();},msg -> assertThat(msg).contains("契約衝突","互斥"))).isTrue();
        store.saveFlow("42",f);
        var restored=store.flow("42").orElseThrow();
        assertThat(RequirementReview.beforeSubmission(restored,node,draft,"措施與路線互斥",
                facts -> {throw new AssertionError();},msg -> {throw new AssertionError();})).isFalse();
        assertThat(restored.requirementReviews).hasSize(3);
        assertThat(restored.requirementSeal).isNull();
        assertThat(RequirementReview.evaluate(task,restored,draft,"措施與路線互斥","",
                input -> {throw new AssertionError();},()->{},e->{})).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
    }

    @Test void revisionBudgetIsPrivateAndCountsOnlyCurrentGenerationRejections() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        var team=f.snapshot.definition();
        var node=team.nodes().get(team.entry());
        assertThat(RequirementReview.instructions(f,node)).contains("初稿","最多還可修正 3 次");
        var draft=mapper.createObjectNode();
        var answers=draft.putObject("five_questions");
        for(int i=1;i<=5;i++) answers.put("Q"+i,"查核 "+i);
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        for(int i=1;i<=3;i++) {
            draft.put("method",i);
            assertThat(RequirementReview.evaluate(task,f,draft,i==2?"契約退件":null,"",input -> {
                assertThat(input).doesNotContain("五問修正額度","最多還可修正");
                if(attempts.getAndIncrement()==0) throw new IllegalStateException("offline");
                return fiveVerdicts("NEEDS_EVIDENCE");
            },()->{},e->{})).isEqualTo(RequirementReview.Outcome.REVISE);
            store.saveFlow("42",f);
            f=store.flow("42").orElseThrow();
            for(String text:List.of(RequirementReview.instructions(f,node),RequirementReview.supervisionBudget(f,node)))
                assertThat(text).contains("第 "+i+" 次修正","最多還可修正 "+(3-i)+" 次");
        }
        assertThat(attempts.get()).isEqualTo(3);
        f.baselineHistory.add(draft);
        assertThat(RequirementReview.instructions(f,node)).contains("已退回 0 次").doesNotContain("NEEDS_EVIDENCE");
        f.dialogue=true;
        assertThat(RequirementReview.supervisionBudget(f,node)).isEmpty();
    }

    @Test void disputeRequiresFreshReviewAndAdviceIsScopedToTheDraftGeneration() throws Exception {
        var f=evidenceFixture();
        var node=f.snapshot.definition().nodes().get(f.node);
        ObjectNode def=mapper.valueToTree(f.snapshot.definition());
        def.putObject("resources").put("enabled",true);
        f.snapshot=new TeamDefinition.Snapshot("coordination",mapper.treeToValue(def,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        store.saveFlow(task.id(),f);
        mode="dispute";
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(
                fiveVerdicts("REJECT"),fiveVerdicts("REJECT"),fiveVerdicts("PASS"));
        when(executor.reviewDecision(any(),any(),any(),eq(LiveSupervisor.Priority.INCIDENT),anyString()))
                .thenAnswer(call -> {
                    FlowRun current=call.getArgument(1);
                    assertThat((String)call.getArgument(4)).contains("DISPUTE");
                    var events=new ArrayList<DecisionHistory.Entry>();
                    DecisionHistory.coordinate(current,LiveSupervisor.Priority.INCIDENT,false,
                            new LiveSupervisor.Assessment("DRIFTING",LiveSupervisor.Concern.CONTRACT,"重驗階段責任"),events::add);
                    assertThat(events).hasSize(1);
                    var restored=mapper.readValue(mapper.writeValueAsBytes(current),FlowRun.class);
                    assertThat(ResourcePolicy.stage(task,restored,node)).contains("重驗階段責任","非獨立驗收");
                    assertThat(DecisionHistory.notice(restored)).isEmpty();
                    assertThat(restored.requirementSeal).isNull();
                    restored.baselineHistory.add(mapper.createObjectNode());
                    assertThat(DecisionHistory.advice(restored)).isEmpty();
                    return Optional.of(LiveSupervisor.Concern.CONTRACT);
                });
        engine.run(task);
        var done=store.flow(task.id()).orElseThrow();
        assertThat(done.requirementReviews).extracting(RequirementReview.Entry::result)
                .containsExactly("REJECT","REJECT","PASS");
        assertThat(done.escalationHistory).isNotEmpty();
        assertThat(DecisionHistory.advice(done)).isEmpty();
        assertThat(done.requirementSeal).isNotNull();
        verify(executor,times(3)).reviewRequirements(any(),any(),any());
    }

    @Test void evidenceRepairSurvivesReloadAndRequiresIndependentReview() throws Exception {
        evidenceFixture();
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(
                fiveVerdicts("REJECT"),fiveVerdicts("NEEDS_EVIDENCE"),fiveVerdicts("PASS"));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result)
                .containsExactly("REJECT","NEEDS_EVIDENCE","PASS");
        assertThat(f.requirementReviews.getLast().repairs().size()).isEqualTo(2);
        verify(executor,never()).reviewRequirements(any(),any(),contains("五問修正額度"));
        assertThat(EvidencePlan.open(f)).isEmpty();
        assertThat(f.requirementSeal).isNotNull();
        verify(executor).reviewDecision(any(),any(),any(),eq(LiveSupervisor.Priority.INCIDENT),contains("重送仍未通過"));
        assertThat(calls).anyMatch(s -> s.startsWith("implementation:"));
    }

    @Test void lastDraftCompletesMissingRepairsThenSupervisorIntervenesBeforeIndependentReview() throws Exception {
        evidenceFixture();
        mode="omitFirst";
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(
                fiveVerdicts("REJECT"),fiveVerdicts("REJECT"),fiveVerdicts("NEEDS_EVIDENCE"),fiveVerdicts("PASS"));
        when(executor.reviewDecision(any(),any(),any(),eq(LiveSupervisor.Priority.FINAL_DRAFT),any()))
                .thenReturn(java.util.Optional.of(LiveSupervisor.Concern.COVERAGE));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        assertThat(f.systemRetries).containsEntry("intake#requirements-0-complete",1)
                .containsEntry("intake#requirements-0-supervise",1);
        assertThat(f.requirementReviews).hasSize(4);
        assertThat(f.requirementReviews.getLast().repairs().size()).isEqualTo(3);
        assertThat(f.requirementSeal).isNotNull();
        verify(executor).reviewDecision(any(),any(),any(),eq(LiveSupervisor.Priority.FINAL_DRAFT),
                contains(f.requirementReviews.getFirst().draft()));
        verify(executor,times(4)).reviewRequirements(any(),any(),any());
    }

    @Test void fabricatedSourceStopsBeforeIndependentApproval() throws Exception {
        evidenceFixture();
        mode="forgedSource";
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(fiveVerdicts("REJECT"),fiveVerdicts("PASS"));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        verify(executor,times(1)).reviewRequirements(any(),any(),any());
        assertThat(f.systemRetries).containsEntry("intake#requirements-0-complete",1);
        assertThat(f.requirementSeal).isNull();
        assertThat(f.requirementReviews).hasSize(4);
        assertThat(EvidencePlan.open(f)).isNotEmpty();
    }

    private FlowRun transferFixture(String project) throws Exception {
        var snapshot=TeamCatalog.load(Path.of("teams/"+project+".json"), key -> tmp.resolve("repo").toString());
        ObjectNode d=mapper.valueToTree(snapshot.definition());
        d.withObject("/project/autonomy").putObject("requirementReview")
                .put("reviewer","tester").put("maxRevisions",3).put("maxReviewRetries",1).put("evidencePlanning",true);
        d.putObject("resources").put("enabled",true);
        var assets=new HashMap<>(snapshot.assets());
        assets.put("scope-handoff","1");
        var f=FlowRun.newTask(new TeamDefinition.Snapshot("revision",mapper.treeToValue(d,TeamDefinition.class),
                snapshot.repository(),assets));
        f.baselineRevision="baseline";
        f.node="plan";
        f.visits.put(f.node,1);
        return f;
    }

    private String consultForHandoff(FlowRun f,String question,String answer) {
        var pending=new Consultation.Pending(f.node,1,1,"tester","draft",
                List.of(new Consultation.Question("coordinator",question,"驗收前提")));
        var output=mapper.createObjectNode().put("answer",answer).put("evidence","project rules §2").put("confidence","MEDIUM")
                .put("reuse_scope","LOCAL").put("responsibility","PARTIAL");
        var a=Consultation.record(f,pending,0,output);
        var result=new AgentRuntime.RuntimeResult(null,"",output,null,false,null,"model",null);
        RequirementMemory.remember(task,f,a,new RequirementMemory.Reply(result,null));
        return EvidencePlan.references(f).split("CONSULTATION ")[1].split(" ")[0];
    }

    @Test void internalSampleHasSeparateScopeAndVerificationAndReviewStillRequired() throws Exception {
        var f=transferFixture("node-web");
        var intake=f.snapshot.definition().nodes().get("intake");
        assertThat(RequirementReview.instructions(f,intake)).contains("服務未啟動","內部交付與驗收環境分開","明令禁止");
        assertThat(RiskAdvisor.prompt(f)).contains("獨立核對","必要驗收路線");
        String id=consultForHandoff(f,"內部範例能否免部署？","既有流程需要部署報告，未確認豁免");
        AutomaticHandoff.begin(f,"plan","範圍衝突","head");
        EvidencePlan.transfer(task,f,"triage");
        f.node="triage";
        f.visits.put(f.node,1);
        f=mapper.readValue(mapper.writeValueAsBytes(f),FlowRun.class);
        assertThat(EvidencePlan.references(f)).contains(id,"受阻交接 plan","未確認豁免","僅證明已諮詢","MEDIUM");
        assertThat(f.requirementMemory.clarifications).noneMatch(RequirementMemory.Entry::reusable);
        var report=mapper.createObjectNode().put("route","human");
        var entry=report.putArray("resolution").addObject().put("blocker","OWNER");
        for (String k:List.of("problem","attempt","alternative","collaboration","owner_reason","recommendation")) entry.put(k,"核對需求與驗收衝突");
        entry.putArray("resource_checks");
        var refs=entry.putArray("evidence");
        refs.addObject().put("type","CONSULTATION").put("ref",id);
        var node=f.snapshot.definition().nodes().get(f.node);
        assertThat(AutonomousResolution.assess(f,node,report,null,List.of(),()->false)).isEqualTo(AutonomousResolution.Decision.EVIDENCED);
        assertThat(AutonomousResolution.assess(f,node,report,null,List.of(),()->true)).isEqualTo(AutonomousResolution.Decision.RECONSIDER);
        entry.put("blocker","FAILED");
        assertThat(ResourcePolicy.supported(f,entry)).isFalse();
        assertThat(f.receipts).isEmpty();
        var original=f.snapshot;
        f.snapshot=new TeamDefinition.Snapshot("other",original.definition(),original.repository(),original.assets());
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isFalse();
        f.snapshot=new TeamDefinition.Snapshot(original.revision(),original.definition(),original.repository(),Map.of());
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isFalse();
        f.snapshot=original;
        f.baselineRevision="changed";
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isFalse();
    }

    @Test void libraryConsultationCannotCrossIncidentsOrRevisions() throws Exception {
        var f=transferFixture("maven-library");
        String id=consultForHandoff(f,"離線建置缺依賴，可否上傳？","使用者禁止上傳，需查內部快取");
        AutomaticHandoff.begin(f,"plan","依賴缺口","head");
        EvidencePlan.transfer(task,f,"triage");
        f.node="triage";
        assertThat(EvidencePlan.references(f)).contains(id);
        AutomaticHandoff.begin(f,"plan","另一個問題","head");
        assertThat(EvidencePlan.references(f)).doesNotContain(id);
        f.node="plan";
        RequirementMemory.supplement(f,"owner","僅使用既有快取");
        EvidencePlan.transfer(task,f,"triage");
        f.node="triage";
        assertThat(EvidencePlan.references(f)).doesNotContain(id);
        f.node="plan";
        f.requirementMemory.consultationVersions.clear();
        f.requirementMemory.supplements.clear();
        EvidencePlan.transfer(task,f,"triage");
        f.node="triage";
        assertThat(EvidencePlan.references(f)).doesNotContain(id);
    }

    @Test void currentVisitOnlyAndNoAuthorityFromAdvice() throws Exception {
        var f=evidenceFixture();
        f.consultations.add(new Consultation.Answer(f.node,0,1,0,"asker","tester","question","why","answer","high","source"));
        String id=EvidencePlan.references(f).split("CONSULTATION ")[1].split(" ")[0];
        var refs=mapper.createArrayNode();
        refs.addObject().put("type","CONSULTATION").put("ref",id);
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isTrue();
        assertThat(EvidencePlan.verified(f,mapper.valueToTree("consult extra"),null,Set.of())).isFalse();
        f.visits.put(f.node,1);
        assertThat(EvidencePlan.verified(f,refs,null,Set.of())).isFalse();
        assertThat(EvidencePlan.references(f)).doesNotContain(id);
        assertThat(f.receipts).isEmpty();
    }

    @Test void previewDoesNotExecuteOrWrite(@TempDir Path dir) throws Exception {
        var op=new TeamDefinition.Operation(List.of("test"),".",List.of("touch","marker"),List.of("out"),null,null);
        assertThat(OperationPreflight.preview(dir,"test",op)).contains("靜態核對通過");
        Files.createSymbolicLink(dir.resolve("out"),dir);
        assertThat(OperationPreflight.preview(dir,"test",op)).contains("需查證");
        assertThat(dir.resolve("marker")).doesNotExist();
    }

    private QuestionReplay isolated(String spec) throws Exception {
        enableFiveQuestions();
        var replay=new QuestionReplay(store.flow("42").orElseThrow().snapshot,spec);
        replay.visits.put(replay.node,1);
        when(executor.answerQuestion(any(),any(),any(),any())).thenAnswer(call->{
            var result=mapper.createObjectNode();
            result.putObject("five_questions").put(replay.question(),"獨立查證");
            return result;
        });
        return replay;
    }

    private ObjectNode verdict(String q,String result) {
        var reply=mapper.createObjectNode();
        reply.putObject(q).put("verdict",result).put("evidence","核對 R1 "+q);
        return reply;
    }

    @Test void isolatedFiveQuestionsStopsAtReviewWithoutExecutingOrPublishing() throws Exception {
        var replay=isolated(null);
        var output=mapper.createObjectNode();
        var order=new ArrayList<String>();
        when(executor.reviewRequirements(any(),any(),any())).thenAnswer(call->{
            order.add(replay.question());
            return verdict(replay.question(),"PASS");
        });
        assertThat(replay.runQuestions(task,executor,store,audit,output)).isEqualTo("PASS");
        assertThat(order).containsExactly("Q0","Q1","Q2","Q3","Q4","Q5");
        assertThat(replay.requirementSeal).isNull();
        assertThat(output.path("reviews")).hasSize(6);
        assertThat(calls).hasSize(1).allMatch(call->call.startsWith("intake:"));
        assertThat(replay.receipts).isEmpty();
        assertThat(store.flow("42").orElseThrow().baselineRevision).isNull();
    }

    @Test void isolatedFiveQuestionsIndependentRevisions() throws Exception {
        var replay=isolated("Q2,Q4");
        var output=mapper.createObjectNode();
        var order=new ArrayList<String>();
        when(executor.reviewRequirements(any(),any(),any())).thenAnswer(call->{
            String q=replay.question();
            order.add(q);
            return verdict(q,Collections.frequency(order,q)<=3?"REJECT":"PASS");
        });
        assertThat(replay.runQuestions(task,executor,store,audit,output)).as(output.toString()).isEqualTo("SELECTED_PASS");
        assertThat(order).containsExactly("Q2","Q2","Q2","Q2","Q4","Q4","Q4","Q4");
        assertThat(output.at("/questions/Q2/revisions").asInt()).isEqualTo(3);
        assertThat(output.at("/questions/Q4/revisions").asInt()).isEqualTo(3);
    }

    @Test void isolatedFiveQuestionsShareChangesAndRecheckAffectedApprovals() throws Exception {
        var replay=isolated("Q1-Q3");
        mode="sharedChanges";
        ObjectNode team=mapper.valueToTree(replay.snapshot.definition());
        team.withObject("/project/autonomy/requirementReview").putObject("changeControl")
                .put("supervisor","infrastructure").put("maxBatches",1).put("maxPerItem",1);
        replay.snapshot=new TeamDefinition.Snapshot("shared",mapper.treeToValue(team,TeamDefinition.class),
                replay.snapshot.repository(),replay.snapshot.assets());
        var output=mapper.createObjectNode();
        var order=new ArrayList<String>();
        when(executor.reviewRequirements(any(),any(),any())).thenAnswer(call->{
            String q=replay.question();
            order.add(q);
            return verdict(q,q.equals("Q1") || Collections.frequency(order,q)>1?"PASS":"REJECT");
        });
        when(executor.reviewAcceptanceChange(any(),any(),any(),any())).thenAnswer(call->{
            var result=mapper.createObjectNode();
            mapper.readTree((String)call.getArgument(3)).path("required").forEach(k->result.putObject(k.asText())
                    .put("verdict","APPROVE").put("reason","原範圍").put("evidence","R1"));
            return result;
        });
        assertThat(replay.runQuestions(task,executor,store,audit,output)).isEqualTo("EXHAUSTED");
        assertThat(order).as(output.toString()).containsExactly("Q1","Q2","Q2","Q1","Q3");
        assertThat(output.path("acceptanceChanges")).hasSize(2);
        assertThat(output.at("/acceptanceChanges/1/status").asText()).isEqualTo("APPROVE");
        assertThat(output.at("/questions/Q1/reviews").asInt()).isEqualTo(2);
        assertThat(output.at("/questions/Q3/status").asText()).isEqualTo("EXHAUSTED");
    }

    @Test void isolatedFiveQuestionsMissingSourceNeverAdvances() throws Exception {
        var replay=isolated(null);
        mode="q0Missing";
        var output=mapper.createObjectNode();
        assertThat(replay.runQuestions(task,executor,store,audit,output)).isEqualTo("EXHAUSTED");
        assertThat(output.at("/questions/Q0/revisions").asInt()).isEqualTo(3);
        assertThat(output.at("/questions/Q1/status").asText()).isEqualTo("NOT_RUN");
        assertThat(output.path("reviews")).isEmpty();
        assertThat(calls).hasSize(4);
    }

    @Test void isolatedFiveQuestionsCannotTreatExhaustionAsApproval() throws Exception {
        var replay=isolated("Q3-Q5");
        var output=mapper.createObjectNode();
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(verdict("Q3","NEEDS_EVIDENCE"));
        assertThat(replay.runQuestions(task,executor,store,audit,output)).isEqualTo("EXHAUSTED");
        assertThat(output.at("/questions/Q3/revisions").asInt()).isEqualTo(3);
        assertThat(output.at("/questions/Q4/status").asText()).isEqualTo("NOT_RUN");
        assertThat(replay.requirementSeal).isNull();
        assertThat(calls).hasSize(4).allMatch(call->call.startsWith("intake:"));
    }

    @Test void isolatedFiveQuestionsRetryMalformedReviewOnSameQuestion() throws Exception {
        var replay=isolated("Q0");
        var output=mapper.createObjectNode();
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(fiveVerdicts("PASS"),verdict("Q0","PASS"));
        assertThat(replay.runQuestions(task,executor,store,audit,output)).isEqualTo("SELECTED_PASS");
        assertThat(output.at("/questions/Q0/retries").asInt()).isEqualTo(1);
        assertThat(output.at("/questions/Q0/revisions").asInt()).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"malformed","timeout","quota","empty","offline","null"})
    void fiveQuestionsNeverBlockNewTasks(String response) throws Exception {
        enableFiveQuestions();
        store.saveFlow("42",FlowRun.newTask(store.flow("42").orElseThrow().snapshot));
        when(executor.reviewRequirements(any(),any(),any())).thenAnswer(call->switch(response) {
            case "timeout" -> throw new java.util.concurrent.TimeoutException();
            case "quota" -> throw new com.zipe.aiteam.runtime.QuotaExceeded("quota");
            case "offline" -> throw new IllegalStateException("sensitive");
            case "null" -> null;
            case "empty" -> mapper.readTree("{\"suggestions\":[]}");
            default -> fiveVerdicts("REJECT");
        });
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        verify(executor,times(1)).reviewRequirements(any(),any(),any());
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ADVICE");
        var advice=f.requirementReviews.getFirst();
        assertThat(advice.verdicts()).isEmpty();
        assertThat(advice.reason()).doesNotContain("sensitive");
        if ("empty".equals(response)) assertThat(advice.reason()).contains("0 項建議");
        else assertThat(advice.reason()).contains("無可用建議");
        assertThat(f.requirementSeal).isNotNull();
        assertThat(calls.stream().filter(s->s.startsWith("intake:")).count()).isEqualTo(1);
        assertThat(calls).anyMatch(s -> s.startsWith("implementation:"));
        assertThat(RequirementReview.supervisionBudget(f,f.snapshot.definition().nodes().get("implementation"))).isEmpty();
        f.requirementReviews.clear();
        RequirementReview.verify(task,f);
        ((ObjectNode)Traceability.baseline(f)).put("summary","changed");
        assertThatThrownBy(()->RequirementReview.verify(task,f)).isInstanceOf(IllegalStateException.class);
    }

    @Test void technicalGapPassesIntakeButStillRequiresAuthorizedPlan() throws Exception {
        enableCollaboration();
        enableFiveQuestions();
        var snapshot=store.flow("42").orElseThrow().snapshot;
        ObjectNode d=mapper.valueToTree(snapshot.definition());
        for (String id:List.of("intake","triage")) d.withObject("/nodes/"+id).putArray("consultRoles").add("builder");
        var team=mapper.treeToValue(d,TeamDefinition.class);
        TeamCatalog.validate(team);
        var f=FlowRun.newTask(new TeamDefinition.Snapshot("gap",team,snapshot.repository(),snapshot.assets()));
        assertThat(f.executionRecovery).isTrue();
        store.saveFlow("42",f);
        mode="capabilityMissing";
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(mapper.readTree("{\"suggestions\":[]}"));
        engine.run(task);
        f=store.flow("42").orElseThrow();
        assertThat(calls.stream().filter(c->c.startsWith("intake:"))).hasSize(1);
        assertThat(calls).containsSubsequence("plan:tester","triage:coordinator")
                .noneMatch(c->c.startsWith("implementation:") || c.startsWith("deploy:"));
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ADVICE");
        assertThat(f.requirementSeal).isNotNull();
        assertThat(f.consultations).extracting(Consultation.Answer::node).containsExactly("triage");
        assertThat(f.blockedFindings).containsKey("plan");
        var plan=f.snapshot.definition().nodes().get("plan");
        assertThat(f.contract(plan).render(mapper.createObjectNode(),60))
                .contains("technical_handoff","service-stop","R1-A1","重新核對收據").doesNotContain("proposed-op");
        assertThat(f.contract(plan).system()).contains("無進展不重做","requirement_question");
        verifyNoInteractions(publisher);
    }

    @Test void changingDraftDoesNotRenewStructuralRetry() throws Exception {
        enableFiveQuestions();
        var f=FlowRun.newTask(store.flow("42").orElseThrow().snapshot);
        for (var expected:List.of(RequirementReview.Outcome.REVISE,RequirementReview.Outcome.EXHAUSTED)) {
            var draft=mapper.createObjectNode().put("variant",expected.name());
            assertThat(RequirementReview.evaluate(task,f,draft,"缺少必要來源","",
                    input->{throw new AssertionError();},()->{},e->{})).isEqualTo(expected);
        }
        assertThat(f.requirementSeal).isNull();
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("PREFLIGHT","PREFLIGHT");
    }

    @Test void newTasksHandOffFirstReviewToSupervision() throws Exception {
        enableFiveQuestions();
        var fresh=FlowRun.newTask(store.flow("42").orElseThrow().snapshot);
        store.saveFlow("42",fresh);
        var reply=mapper.readTree("""
                {"suggestions":[{"id":"S-001","source":"Q5","type":"RISK","priority":"HIGH",
                "description":"更新失敗可能遺失狀態","recommendation":"模擬更新失敗",
                "check_when":["VERIFICATION"],"affected_roles":["tester"]}]}
                """);
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(reply);
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        assertThat(f.requirementReviews).hasSize(1);
        assertThat(f.requirementReviews.getFirst().adjudication()).isEqualTo(reply);
        assertThat(f.requirementSeal).isNotNull();
        assertThat(calls).anyMatch(s -> s.startsWith("implementation:"));
        RequirementReview.verify(task,f);
        assertThat(RequirementReview.supervisionBudget(f,f.snapshot.definition().nodes().get("implementation")))
                .contains("Q5","S-001","HIGH","模擬更新失敗","實作差異").doesNotContain("REJECT","NEEDS_EVIDENCE");
        f.advisoryReview=false;
        assertThatThrownBy(()->RequirementReview.verify(task,f)).isInstanceOf(IllegalStateException.class);
    }

    @Test void fiveQuestionsIncompleteAnswersAndReplayDoNotRequireAnotherCall() throws Exception {
        enableFiveQuestions();
        var f=FlowRun.newTask(store.flow("42").orElseThrow().snapshot);
        var draft=mapper.createObjectNode().put("summary","示例");
        draft.putObject("five_questions").put("Q1","查核");
        var node=f.snapshot.definition().nodes().get(f.node);
        assertThat(RequirementReview.beforeSubmission(f,node,draft,null,ignored->{throw new AssertionError();},ignored->{})).isFalse();
        var count=new java.util.concurrent.atomic.AtomicInteger();
        for(int i=0;i<2;i++) {
            var outcome=RequirementReview.evaluate(task,f,draft,null,"",input->{
                count.incrementAndGet();
                return mapper.readTree("{\"suggestions\":[]}");
            },()->{},entry->{});
            assertThat(outcome).isEqualTo(RequirementReview.Outcome.ACCEPT);
        }
        assertThat(count.get()).isEqualTo(1);
    }

    @Test void fiveQuestionsRejectBeforeFreezingThenIndependentlyApprove() throws Exception {
        enableFiveQuestions();
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(fiveVerdicts("REJECT"),fiveVerdicts("PASS"));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        assertThat(f.requirementReviews).extracting(e -> e.result()).containsExactly("REJECT","PASS");
        assertThat(f.requirementSeal).isNotNull();
        assertThat(f.requirementSeal.baseline()).isEqualTo(f.baselineRevision);
        assertThat(calls.get(1)).startsWith("intake:");
        assertThat(calls).anyMatch(s -> s.startsWith("implementation:"));
        ((ObjectNode)Traceability.baseline(f)).put("summary","changed");
        assertThatThrownBy(() -> com.zipe.aiteam.review.RequirementReview.verify(task,f)).isInstanceOf(IllegalStateException.class);
    }

    @Test void fiveQuestionsCheckImageContentsAndRejectMixedChanges() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        String image="images/guide.png";
        d.withObject("/project/autonomy/requirementReview").putArray("documentImages").add(image);
        d.withObject("/project/verification").put("allowDocumentPlan",true);
        var team=mapper.treeToValue(d,TeamDefinition.class);
        RequirementReview.validate(team);
        f.snapshot=new TeamDefinition.Snapshot("img",team,f.snapshot.repository(),f.snapshot.assets());
        var draft=mapper.createObjectNode().put("route","light");
        draft.putArray("delivery_checks").addObject().putArray("operations");
        var answers=draft.putObject("five_questions");
        for(int i=1;i<=5;i++) answers.put("Q"+i,"查核 "+i);
        assertThat(RequirementReview.evaluate(task,f,draft,null,"",input->fiveVerdicts("PASS"),()->{},e->{}))
                .isEqualTo(RequirementReview.Outcome.ACCEPT);
        RequirementReview.seal(task,f,team.nodes().get(team.entry()),draft);
        f.receipts.put(team.entry(),draft);
        f.baselineRevision=Traceability.digest(draft);
        var changed=List.of("README.md",image);
        var text=List.of("*.md");
        Path png=Files.createDirectories(tmp.resolve("images")).resolve("guide.png");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(3,2,1),"png",png.toFile());
        byte[] bytes=Files.readAllBytes(png);
        var digest=java.security.MessageDigest.getInstance("SHA-1");
        digest.update(("blob "+bytes.length+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String blob=HexFormat.of().formatHex(digest.digest(bytes));
        when(workspace.headSha("42")).thenReturn("HEAD");
        when(workspace.clean("42")).thenReturn(true);
        when(workspace.changedPathsSinceBase("42")).thenReturn(changed);
        when(workspace.pathFor("42")).thenReturn(tmp);
        when(workspace.treeEntries("42","HEAD")).thenReturn(List.of("100644 "+blob+"\t"+image));
        assertThat(DocumentImages.verified(f,text,changed,workspace,"42","HEAD")).isTrue();
        var qa=team.nodes().get("verification");
        var call=Files.createDirectory(tmp.resolve("call"));
        f.independentEvidence=new IndependentVerifier.Receipt("HEAD",f.baselineRevision,"img","","",List.of(),changed,null,null,changed,"42");
        assertThat(DocumentImages.prepare(f,qa,workspace,"42",call,"codex").paths()).isEmpty();
        d.withObject("/project/autonomy/requirementReview").put("attachVerifiedImages",true).put("evidencePlanning",true);
        d.withObject("/project/verification").putArray("docOnlyPaths").add("*.md");
        f.snapshot=new TeamDefinition.Snapshot("img",mapper.treeToValue(d,TeamDefinition.class),f.snapshot.repository(),f.snapshot.assets());
        RequirementReview.validate(f.snapshot.definition());
        assertThatThrownBy(()->DocumentImages.prepare(f,qa,workspace,"42",call,"other")).isInstanceOf(IllegalStateException.class);
        var inspection=DocumentImages.prepare(f,qa,workspace,"42",call,"codex");
        assertThat(inspection.paths()).hasSize(1);
        assertThat(Files.readAllBytes(inspection.paths().getFirst())).isEqualTo(bytes);
        String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(inspection.prompt()).contains(hash,image,"HEAD");
        var result=mapper.createObjectNode().put("execution_status","COMPLETED");
        var item=result.putArray("scenario_results").addObject().put("command","inspect-content："+image+":左欄")
                .put("actual_result","左欄已顯示").put("evidence",hash);
        assertThat(inspection.problem(result,workspace,"42")).isPresent();
        item.put("evidence","0".repeat(64)+" 對照導覽來源");
        assertThat(inspection.problem(result,workspace,"42")).isPresent();
        item.put("evidence",hash+" 對照導覽來源");
        assertThat(inspection.problem(result,workspace,"42")).isEmpty();
        when(workspace.headSha("42")).thenReturn("NEW");
        assertThat(inspection.problem(result,workspace,"42")).isPresent();
        when(workspace.headSha("42")).thenReturn("HEAD");
        Files.writeString(inspection.paths().getFirst(),"replaced");
        assertThat(inspection.problem(result,workspace,"42")).isPresent();
        assertThat(DocumentImages.allowed(f,text,List.of(image,"app.js"))).isFalse();
        assertThat(DocumentImages.allowed(f,text,List.of("images/other.png"))).isFalse();
        Files.write(png,new byte[]{0},StandardOpenOption.APPEND);
        assertThat(DocumentImages.verified(f,text,changed,workspace,"42","HEAD")).isFalse();
        Files.writeString(png,"echo x");
        assertThat(DocumentImages.verified(f,text,changed,workspace,"42","HEAD")).isFalse();
        Files.write(png,bytes);
        when(workspace.treeEntries("42","HEAD")).thenReturn(List.of("100755 "+blob+"\t"+image));
        assertThat(DocumentImages.verified(f,text,changed,workspace,"42","HEAD")).isFalse();
        d.withObject("/project/autonomy/requirementReview").putArray("documentImages").add("src/logo.png");
        assertThatThrownBy(()->RequirementReview.validate(mapper.treeToValue(d,TeamDefinition.class)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void fiveQuestionsRejectUnknownTemplateAndSelfReview() throws Exception {
        enableFiveQuestions();
        var f=store.flow("42").orElseThrow();
        var report=mapper.createObjectNode();
        report.putArray("delivery_checks").addObject().put("essential",true).put("acceptance_id","R1-A1")
                .putArray("operations").addObject().put("node","template:unknown").put("operation","test");
        assertThat(AutonomousResolution.draftReason(f,report,(a,b)->List.of())).contains("Q4");
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/requirementReview").put("reviewer",f.snapshot.definition().nodes().get("intake").role());
        assertThatThrownBy(()->TeamCatalog.validate(mapper.treeToValue(d,TeamDefinition.class)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void fiveQuestionsNeverTreatReviewFailureAsApproval() throws Exception {
        enableFiveQuestions();
        when(executor.reviewRequirements(any(),any(),any())).thenThrow(new IllegalStateException("offline"));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        assertThat(f.requirementReviews).extracting(e -> e.result()).containsExactly("ERROR","ERROR");
        assertThat(f.baselineRevision).isNull();
        assertThat(f.requirementSeal).isNull();
        assertThat(f.receipts).isEmpty();
        assertThat(calls).hasSize(1);
    }

    @Test void fiveQuestionsDuplicateCannotSpendMoreModelCalls() throws Exception {
        enableFiveQuestions();
        mode="duplicateQuestions";
        when(executor.reviewRequirements(any(),any(),any())).thenReturn(fiveVerdicts("NEEDS_EVIDENCE"));
        engine.run(task);
        var f=store.flow("42").orElseThrow();
        verify(executor,times(1)).reviewRequirements(any(),any(),any());
        assertThat(f.requirementReviews).hasSize(4);
        assertThat(f.baselineRevision).isNull();
        assertThat(f.receipts).isEmpty();
    }

    @Test void invalidRequirementDraftIsAutomaticallyRepairedBeforeBaseline() throws Exception {
        mode = "draftRepair"; engine.run(task);
        assertThat(calls.stream().filter(s -> s.startsWith("intake:")).count()).isEqualTo(2);
        assertThat(store.flow(task.id()).orElseThrow().receipts).containsKey("intake");
        assertThat(calls).anyMatch(s -> s.startsWith("implementation:"));
    }
    /** #1035：草稿自行把待決問題改成要修，重寫也過不了；以前被當成格式錯誤重送到上限才交給人。 */
    @Test void draftThatSettlesAPendingDecisionIsToldOnceHowToAskThenStopsForTheOwner() throws Exception {
        enableIssueTracking();
        var seeded = store.flow("42").orElseThrow();
        ObjectNode pending = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("id", "I9").put("description", "problem 9").put("scope", "DECISION").put("evidence", "file:9")
                .put("reason", "待負責人決定").put("source_task", "41").put("source_node", "intake").put("decision_supplements", 0);
        pending.putArray("requirement_ids").add("R1");
        seeded.issueInventory.put("I9", pending);
        store.saveFlow("42", seeded);
        mode = "ownerReply"; engine.run(task);
        assertThat(calls.stream().filter(s -> s.startsWith("intake:")).count()).isEqualTo(2);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.context).contains("不是格式問題").doesNotContain("需求草稿的結構不合格");
        assertThat(flow.issueInventory.get("I9").path("scope").asText()).isEqualTo("DECISION");
        assertThat(flow.baselineRevision).isNull();
    }

    void enableCollaboration() throws Exception {
        FlowRun f = store.flow("42").orElseThrow();
        f.snapshot = ConsultationTest.collaborative(f.snapshot, 2, 4);
        store.saveFlow("42", f);
    }
    @Test void consultPausesAsksAnotherRoleAndResumesTheSameSessionWithoutCounting() throws Exception {
        enableCollaboration(); mode = "consult";
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(consults).containsExactly("builder");
        assertThat(calls.stream().filter(s -> s.startsWith("plan:")).count()).isEqualTo(2);
        assertThat(resumed).contains("plan:plan-session");
        assertThat(flow.visits.get("plan")).isEqualTo(1);
        assertThat(flow.consultations).singleElement().satisfies(a -> {
            assertThat(a.role()).isEqualTo("builder"); assertThat(a.answer()).contains("回答 錯誤碼有哪些？"); });
        assertThat(flow.consultUsed).isEqualTo(1);
        assertThat(flow.pendingConsult).isNull();
        assertThat(flow.receipts.get("plan").has("consult")).isFalse();
        assertThat(flow.board.values()).extracting(TeamBoard.Entry::text).containsExactly("plan-2");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack, never()).postConfigured(any(), any(), any(), contains("暫停，先向其他角色諮詢"));
        verify(slack, never()).postConfigured(any(), any(), any(), contains("Backend Agent 回覆 QA Agent 的諮詢"));
        verify(slack, never()).post(any(), any(), any(), contains("團隊看板"), any());
    }
    @Test void consultQuotaStopsThenResumeAnswersFirstAndReturnsToTheAsker() throws Exception {
        enableCollaboration(); mode = "consultQuota";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.WAITING_QUOTA);
        assertThat(store.flow("42").orElseThrow().pendingConsult).isNotNull();
        mode = "normal"; calls.clear();
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "繼續", "u", jobs::add); jobs.getFirst().run();
        assertThat(consults).containsExactly("builder", "builder");
        assertThat(calls.getFirst()).isEqualTo("plan:tester");
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.consultations).hasSize(1);
        assertThat(flow.consultUsed).isEqualTo(1);
        assertThat(flow.visits.get("plan")).isEqualTo(1);
        // plan 已以接回的 session 完成並交棒；之後的工作區節點不在本測試範圍
        // （測試替身的 provision 只認原 task 物件，續跑工作拿到的是重新載入的任務）。
        assertThat(flow.receipts).containsKey("plan");
        assertThat(flow.pendingConsult).isNull();
        assertThat(resumed).contains("plan:plan-session");
    }
    @Test void invalidConsultIsCorrectedOnceInTheSameSessionAndNotPutOnTheBoard() throws Exception {
        enableCollaboration(); mode = "consultBadOnce";
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(consults).isEmpty();
        assertThat(calls.stream().filter(s -> s.startsWith("plan:")).count()).isEqualTo(2);
        assertThat(resumed).contains("plan:plan-session");
        assertThat(flow.visits.get("plan")).isEqualTo(1);
        assertThat(flow.board.values()).extracting(TeamBoard.Entry::text).containsExactly("plan-2");
        assertThat(flow.systemRetries).doesNotContainKey("plan" + Consultation.FORMAT_RETRY);
        verify(slack, never()).post(any(), any(), any(), contains("諮詢（consult）格式不對"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void persistentlyInvalidConsultFollowsTheBlockedRoute() throws Exception {
        enableCollaboration(); mode = "consultBadTwice";
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(consults).isEmpty();
        assertThat(flow.receipts).doesNotContainKey("plan");
        assertThat(flow.board).isEmpty();
        assertThat(flow.lastBlockReason).contains("諮詢請求不合格");
    }
    @Test void interruptBetweenQuestionsStopsBeforeTheNextAnswer() throws Exception {
        enableCollaboration(); mode = "consultInterrupt";
        engine.unitStopper = id -> true;
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(consults).containsExactly("builder");
        assertThat(flow.consultations).hasSize(1);
        assertThat(flow.pendingConsult.questions()).hasSize(2);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void blockedReportsStillRecordBoardRisks() throws Exception {
        enableCollaboration(); mode = "boardBlocked";
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.board.values()).extracting(TeamBoard.Entry::kind).contains("RISK");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void legacySnapshotIgnoresAStrayConsultField() throws Exception {
        mode = "consult";
        engine.run(task);
        assertThat(consults).isEmpty();
        assertThat(store.flow("42").orElseThrow().board).isEmpty();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    void enableAgentDispatch() throws Exception {
        when(executor.eligibility(any())).thenReturn((node, role) -> List.of());
        FlowRun f = store.flow("42").orElseThrow();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        ObjectNode roles = (ObjectNode) d.path("roles");
        ObjectNode infra = ((ObjectNode) roles.get("builder")).deepCopy();
        infra.put("name", "Infrastructure Agent").put("capabilities", "環境建置").put("runtime", "codex");
        infra.putNull("botTokenEnv"); infra.putNull("appTokenEnv");
        roles.set("infrastructure", infra);
        ((ObjectNode) roles.get("builder")).put("capabilities", "應用實作");
        ((ObjectNode) d.path("nodes").path("implementation")).putArray("candidateRoles").add("builder").add("infrastructure");
        var definition = mapper.treeToValue(d, TeamDefinition.class); TeamCatalog.validate(definition);
        f.snapshot = new TeamDefinition.Snapshot("dispatch", definition, f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow("42", f);
    }
    @Test void agentDispatchUsesChosenRoleAndKeepsAllGates() throws Exception {
        enableAgentDispatch(); mode = "dispatch";
        engine.run(task);
        assertThat(calls).contains("implementation:infrastructure", "verification:tester", "review:security_auditor")
                .doesNotContain("implementation:builder");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow("42").orElseThrow().assignments.get("implementation").role()).isEqualTo("infrastructure");
        verifyNoInteractions(publisher);
    }
    @Test void agentDispatchRejectsUnauthorizedRoleBeforeExecution() throws Exception {
        enableAgentDispatch(); mode = "dispatchInvalid";
        engine.run(task);
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().assignments).isEmpty();
    }
    @Test void handoffDisplayNameIsMappedToTheEligibleRoleId() throws Exception {
        // #1044：判斷正確只是角色欄填了顯示名稱，不該停下來等人。
        enableAgentDispatch(); mode = "dispatchDisplayName";
        engine.run(task);
        assertThat(calls).contains("implementation:infrastructure");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("對應為唯一合格角色 infrastructure"));
    }
    @Test void unmappableHandoffRoleIsResentOnceWithoutCountingThenFollowsTheBlockedRoute() throws Exception {
        enableAgentDispatch(); mode = "dispatchFormatOnce";
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        assertThat(calls.stream().filter(s -> s.startsWith("plan:")).count()).isEqualTo(2);
        assertThat(flow.visits.get("plan")).isEqualTo(1);
        assertThat(flow.systemRetries).doesNotContainKey("plan" + AgentDispatch.FORMAT_RETRY);
        assertThat(flow.assignments.get("implementation").role()).isEqualTo("infrastructure");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack, never()).post(any(), any(), any(), contains("交接（handoff）未通過檢查，系統已請它自動修正重送（不計次）"));
    }
    @Test void persistentlyInvalidHandoffIsResentOnlyOnce() throws Exception {
        // 一直填錯：只重送一次，之後照原受阻路線交給分流／真人。
        enableAgentDispatch(); mode = "dispatchInvalid";
        engine.run(task);
        assertThat(calls.stream().filter(s -> s.startsWith("plan:")).count()).isEqualTo(2);
        verify(slack, never()).post(any(), any(), any(), contains("交接（handoff）未通過檢查"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void agentDispatchPersistsChoiceAcrossQuotaResume() throws Exception {
        enableAgentDispatch(); mode = "dispatchQuota";
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.WAITING_QUOTA);
        assertThat(store.flow("42").orElseThrow().assignments.get("implementation").role()).isEqualTo("infrastructure");
        mode = "dispatch"; calls.clear();
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "繼續", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls.getFirst()).isEqualTo("implementation:infrastructure");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void supervisorFeedbackCanCorrectDispatchWithinOriginalBudget() throws Exception {
        enableAgentDispatch(); mode = "dispatchSupervised";
        doThrow(new AgentDispatch.HandoffFormat(com.zipe.aiteam.runtime.LiveSupervisor.Concern.CONTRACT.guidance)).doNothing()
                .when(executor).reviewAssignment(any(), any(), any(), any(), any());
        engine.run(task);
        var f = store.flow("42").orElseThrow();
        assertThat(f.assignments.get("implementation").reason()).contains("已核對同版計畫");
        assertThat(f.visits.get("plan")).isEqualTo(1);
        verify(executor, times(2)).reviewAssignment(any(), any(), any(), any(), any());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test void rejectedDecisionCannotBeReplayedWhenReviewBudgetRunsOut() throws Exception {
        enableAgentDispatch(); mode = "dispatch";
        doThrow(new AgentDispatch.HandoffFormat("監督判定派工偏離")).doNothing()
                .when(executor).reviewAssignment(any(), any(), any(), any(), any());
        engine.run(task);
        assertThat(calls.stream().filter(s -> s.startsWith("plan:")).count()).isEqualTo(2);
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
        assertThat(store.flow("42").orElseThrow().assignments).isEmpty();
        verify(executor, times(1)).reviewAssignment(any(), any(), any(), any(), any());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }

    @Test void agentDispatchChecksOperationPermissionBeforeAssignment() throws Exception {
        enableAgentDispatch(); mode = "dispatch";
        doThrow(new IllegalArgumentException("缺少必要操作的工具權限")).when(executor).validateAssignment(any(), any());
        engine.run(task);
        assertThat(calls).noneMatch(c -> c.startsWith("implementation:"));
        assertThat(store.flow("42").orElseThrow().assignments).isEmpty();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void agentDispatchCommitsCodexChangesBeforeVerification() throws Exception {
        enableAgentDispatch(); mode = "dispatchDirty";
        engine.run(task);
        verify(workspace).commitPaths(eq("42"), anyList(), contains("自主派工實作"));
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow("42").orElseThrow().independentEvidence.head()).isEqualTo("head-qa-tests");
    }
    @Test void memoryReusesAnalystReplyAcrossImplementationAndFrontend() throws Exception {
        mode="memory";
        engine.run(task);
        assertThat(consults).containsExactly("coordinator");
        var saved=store.flow("42").orElseThrow();
        assertThat(saved.consultations).hasSize(2);
        assertThat(saved.requirementMemory.clarifications.getLast().reusedFrom()).isZero();
        assertThat(saved.visits.get("implementation")).isEqualTo(1);
        assertThat(saved.visits.get("frontend")).isEqualTo(1);
        assertThat(saved.consultUsed).isEqualTo(2);
        assertThat(saved.pendingConsult).isNull();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }

    @Test void completionConfirmedDriftRoutesToTriageBeforeNextAgent() throws Exception {
        when(executor.inspectImplementation(any(),any(),anyString(),anyString())).thenAnswer(c ->
                new AgentRuntime.RuntimeResult(null,"",mapper.readTree("""
                    {"verdict":"DRIFTING","contract_quote":"寄送郵件","diff_line":"+work","evidence":"變更未實作寄送郵件","checks":[]}
                    """),null,false,null,null,null));
        engine.run(task);
        assertThat(calls).startsWith("intake:coordinator","plan:tester","implementation:builder","triage:coordinator");
        assertThat(calls).doesNotContain("frontend:frontend","verification:tester");
        verifyNoInteractions(publisher);
    }

    @Test void evidenceRecoveryUsesTriageWithoutPublishingOnObserverFailure() throws Exception {
        var flow=store.flow("42").orElseThrow();
        flow.evidenceRecovery=true;
        store.saveFlow("42",flow);
        when(executor.inspectImplementation(any(),any(),anyString(),anyString())).thenThrow(new IllegalStateException());
        engine.run(task);
        assertThat(calls).startsWith("intake:coordinator","plan:tester","implementation:builder","triage:coordinator");
        assertThat(store.flow("42").orElseThrow().receipts).doesNotContainKey("implementation");
        verifyNoInteractions(publisher);
    }

    @Test void completionUnavailableDoesNotSendImplementationForRepairOrAcceptIt() throws Exception {
        when(executor.inspectImplementation(any(),any(),anyString(),anyString())).thenThrow(new IllegalStateException());
        engine.run(task);
        verify(executor,times(2)).inspectImplementation(any(),any(),anyString(),anyString());
        assertThat(calls).containsExactly("intake:coordinator","plan:tester","implementation:builder");
        assertThat(store.flow("42").orElseThrow().receipts).doesNotContainKey("implementation");
        verifyNoInteractions(publisher);
    }

    @Test void arbitraryFrontendAndReviewerExecuteFromConfiguration() throws Exception {
        engine.run(task);
        verify(executor,times(2)).inspectImplementation(any(),any(),eq("security_auditor"),contains("+work"));
        assertThat(calls).containsExactly("intake:coordinator", "plan:tester", "implementation:builder", "frontend:frontend", "verification:tester", "review:security_auditor");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL); verifyNoInteractions(publisher);
        verify(verifier, times(1)).verify(any(), any());
        assertThat(store.flow(task.id()).orElseThrow().independentEvidence).isNotNull();
    }
    @Test void documentationOnlyTaskVerifiedByContentInspectionReachesPrApproval() {
        // #1010／#1011：純文件修改沒有任何配置操作能驗，整個任務卡在測試計畫。內建內容檢視讓它照完整流程走完。
        mode = "inspect";
        engine.run(task);
        assertThat(calls).containsExactly("intake:coordinator", "plan:tester", "implementation:builder", "frontend:frontend", "verification:tester", "review:security_auditor");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow(task.id()).orElseThrow().receipts.get("plan").path("scenarios").get(0).path("operation_ids").get(0).asText())
                .isEqualTo(OperationContract.INSPECT_CONTENT);
    }
    @Test void springConfigurationUsesSameEngineWithDifferentRolesAndNodes() throws Exception {
        engine.run(task);
        verify(executor).inspectImplementation(any(),any(),eq("inspector"),contains("+work"));
        assertThat(calls).containsExactly("intake:coordinator", "design:architect", "plan:tester", "implementation:builder", "verification:tester", "review:inspector");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL); verifyNoInteractions(publisher);
    }
    @Test void springLightRouteSkipsDesignButKeepsEveryContractStage() {
        // #1002：一行文件修改也被補跑設計；精簡路線只略過建議性的設計，測試計畫、驗收與審查照跑。
        mode = "light"; engine.run(task);
        assertThat(calls).containsExactly("intake:coordinator", "plan:tester", "implementation:builder", "verification:tester", "review:inspector");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL); verifyNoInteractions(publisher);
    }
    @Test void onlyAdvisoryStagesThatNeverRanCountAsBypassed() throws Exception {
        var flow = new FlowRun(TeamCatalog.load(Path.of("teams/maven-library.json"), key -> tmp.resolve("repo").toString()));
        assertThat(FlowGates.bypassed(flow, "design")).isTrue();
        for (String contract : List.of("intake", "plan", "implementation", "verification", "review"))
            assertThat(FlowGates.bypassed(flow, contract)).as(contract).isFalse();
        flow.blockedFindings.put("design", mapper.createObjectNode());
        assertThat(FlowGates.bypassed(flow, "design")).isFalse();
        flow.blockedFindings.clear(); flow.visits.put("design", 0);
        assertThat(FlowGates.bypassed(flow, "design")).isFalse();
    }
    @Test void springDesignThatRanButHasNoValidResultIsStillRedone() {
        // 略過只適用從未執行的設計；跑過卻沒有有效結果時，照舊退回補做。
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "plan"; flow.visits.put("design", 1);
        store.saveFlow(task.id(), flow);
        engine.run(task);
        assertThat(calls).contains("design:architect");
        verify(slack, atLeastOnce()).post(any(), any(), any(), contains("系統自動退回"));
    }
    private void enableAutonomousResolution() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode def = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) def.path("project")).withObject("autonomy").put("autonomousResolution", true);
        flow.snapshot = new TeamDefinition.Snapshot("resolution", mapper.treeToValue(def, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }

    @Test void reconsiderationCanResolveAQuestionAndProceedWithoutBypassingPrApproval() throws Exception {
        enableAutonomousResolution();
        mode = "resolveAtIntake";
        engine.run(task);
        assertThat(calls.stream().filter(s -> s.startsWith("intake:")).count()).isEqualTo(2);
        var flow = store.flow(task.id()).orElseThrow();
        assertThat(flow.receipts.get("intake").path("route").asText()).isEqualTo("implementation");
        assertThat(task.state()).as("calls=%s", calls).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test void unresolvedResourceEscalationPausesWithoutAcceptingAnUnverifiedReport() throws Exception {
        enableAutonomousResolution();
        var f = store.flow(task.id()).orElseThrow();
        ObjectNode def = mapper.valueToTree(f.snapshot.definition());
        def.putObject("resources").put("enabled",true);
        f.snapshot = new TeamDefinition.Snapshot("resource-review", mapper.treeToValue(def, TeamDefinition.class),
                f.snapshot.repository(), f.snapshot.assets());
        store.saveFlow(task.id(),f);
        mode = "blocked";
        engine.run(task);
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.lastBlockReason).contains("尚未通過真人轉交查核");
        assertThat(saved.receipts).doesNotContainKey("triage");
        assertThat(saved.activeNode).isNull();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void unresolvedRequestGetsOneBoundedReconsiderationAndCannotPublish() throws Exception {
        enableAutonomousResolution();
        mode = "blocked";
        engine.run(task);
        assertThat(calls.stream().filter("triage:coordinator"::equals).count()).as("calls=%s", calls).isEqualTo(2);
        assertThat(store.flow(task.id()).orElseThrow().systemRetries).containsEntry("triage#resolution", 1);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verifyNoInteractions(publisher);
    }

    @Test void blockedVerificationReallyRoutesToConfiguredCoordinatorAndHuman() {
        mode = "blocked"; engine.run(task);
        assertThat(calls).contains("triage:coordinator").doesNotContain("review:security_auditor");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN); verifyNoInteractions(publisher);
    }
    @Test void anApprovalIssueReopensTheSameTaskAndInvalidatesTheOldCard() {
        engine.run(task);
        var before = store.flow(task.id()).orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(engine.prFeedbackRevision(task, "u")).isEqualTo(0);
        assertThat(before.receipts).containsKeys("verification", "review");
        List<Runnable> queue = new ArrayList<>();

        engine.reportPrIssue(task, "stranger", 0, "尚未上傳 JAR 卻顯示啟用。", queue::add);
        assertThat(queue).isEmpty();
        engine.resume(task, "回報問題 尚未上傳 JAR 卻顯示啟用。", "u", queue::add);

        var reopened = store.flow(task.id()).orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.RESUME_QUEUED);
        assertThat(reopened.node).isEqualTo("triage");
        assertThat(reopened.context).contains("尚未上傳 JAR 卻顯示啟用");
        assertThat(reopened.receipts).containsKey("verification").doesNotContainKey("review");
        assertThat(reopened.approvalHead).isNull();
        assertThat(queue).hasSize(1);
        verifyNoInteractions(publisher);
        assertThat(OwnerPublish.evaluate(reopened, before.approvalHead, true).reason()).contains("回報的問題仍在處理");

        // 即使問題釐清後仍是同一個 commit，舊的核准按鈕和輸入視窗也不能重放。
        reopened.node = "approval";
        reopened.approvalHead = before.approvalHead;
        reopened.systemRetries.remove(FlowEngine.PR_FEEDBACK_PENDING);
        store.saveFlow(task.id(), reopened);
        task.state(Task.State.AWAIT_PR_APPROVAL);
        store.save(task);
        assertThat(engine.prFeedbackRevision(task, "u")).isEqualTo(1);
        engine.approveFromCard(task, "u", 0, queue::add);
        engine.reportPrIssue(task, "u", 0, "這是過期視窗", queue::add);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(queue).hasSize(1);
        engine.approveFromCard(task, "u", 1, queue::add);
        assertThat(queue).hasSize(2);
    }

    @Test void approvalFeedbackIsKeptEvenWhenTriageHasNoBudget() {
        engine.run(task);
        var before = store.flow(task.id()).orElseThrow();
        before.transitions = before.snapshot.definition().maxTransitions();
        before.automaticHandoffs = AutomaticHandoff.effectiveLimit(before);
        store.saveFlow(task.id(), before);
        calls.clear();
        List<Runnable> queue = new ArrayList<>();

        engine.reportPrIssue(task, "u", 0, "入口回傳 404，預期能開啟。", queue::add);
        assertThat(queue).hasSize(1);
        queue.getFirst().run();

        var stopped = store.flow(task.id()).orElseThrow();
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(stopped.context).contains("入口回傳 404");
        assertThat(stopped.transitions).isEqualTo(before.transitions);
        assertThat(stopped.approvalHead).isNull();
        assertThat(calls).isEmpty();
        verifyNoInteractions(publisher);
    }

    @Test void springQaTestsLeftUncommittedAreCommittedBySystemAndReverifiedWithoutTheImplementer() throws Exception {
        // #1019：QA 跑在 Codex，.git 唯讀，補的測試永遠無法自己提交；舊做法每次交給實作節點提交，多繞一整輪。
        mode = "dirtyVerification";

        engine.run(task);

        assertThat(calls).containsSubsequence("verification:tester", "verification:tester", "review:inspector");
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(1);
        verify(workspace).commitPaths(eq("42"), eq(List.of(dirtyPath)), contains("系統代為提交"));
        assertThat(workspaceHead).isEqualTo("head-qa-tests");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("未消耗自動處理額度"));
        verify(slack, never()).post(any(), eq("c"), eq("t"), contains("系統已代為提交"));
    }
    @Test void anUncommittedImplementationReturnsToTheSameAgentBeforeVerification() throws Exception {
        mode = "dirtyImplementation";

        engine.run(task);

        assertThat(calls).containsSubsequence("implementation:builder", "implementation:builder", "verification:tester");
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(store.flow("42").orElseThrow().visits.get("implementation")).isEqualTo(1);
        assertThat(workspaceHead).isEqualTo("head-repaired");
        verify(workspace, never()).commitPaths(any(), any(), any());
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("交回原角色 builder 補交 commit"));
    }
    @Test void implementationThatCannotFinishItsCommitNeverReachesVerification() throws Exception {
        mode = "dirtyImplementationAlways";

        engine.run(task);

        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(calls).doesNotContain("verification:tester");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verify(verifier, never()).verify(any(), any());
    }
    @Test void springChangesOutsideTheQaWritablePathsAreNeverCommittedBySystem() throws Exception {
        dirtyPath = "base-spring-boot-starter/src/main/java/com/example/MailService.java";
        mode = "dirtyVerification";

        engine.run(task);

        verify(workspace, never()).commitPaths(any(), any(), any());
        // 維持原本的路由：交給具 Git 寫入能力的實作節點處理。
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("具 Git 寫入能力"));
    }
    @Test void reviewSuggestionsAreListedForTheOwnerButDoNotBlock() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        flow.receipts.put("review", mapper.readTree("{\"verdict\":\"COMMENT\",\"findings\":["
                + "{\"severity\":\"MEDIUM\",\"detail\":\"SC-017 可再多測一位收件人\"},"
                + "{\"severity\":\"LOW\",\"detail\":\"日誌措辭可更一致\"}]}"));

        String text = FlowEngine.reviewSuggestions(flow, 8);

        assertThat(text).contains("審查建議（未擋發布").contains("・建議：SC-017 可再多測一位收件人")
                .contains("・小建議：日誌措辭可更一致");
        assertThat(FlowEngine.reviewSuggestions(new FlowRun(flow.snapshot), 8)).isEmpty();
    }
    @Test void prBodyListsReceiptsAsMarkdownBulletsInsteadOfRawJson() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        flow.receipts.clear();
        flow.receipts.put("verification", mapper.readTree("{\"verdict\":\"PASS\",\"summary\":\"全部通過\",\"verify_passed\":true,"
                + "\"scenario_results\":[{\"scenario_id\":\"SC-01\",\"status\":\"PASS\",\"actual_result\":\"寄出成功\\n第二行\","
                + "\"evidence\":\"MailTest\",\"command\":\"mvn -B test\"}],\"findings\":[]}"));
        flow.receipts.put("review", mapper.readTree("{\"verdict\":\"COMMENT\",\"summary\":\"可發布\",\"blockers\":[],"
                + "\"findings\":[{\"severity\":\"LOW\",\"detail\":\"措辭可更一致\"}]}"));
        flow.independentEvidence = new IndependentVerifier.Receipt("abc123", "base1", "rev1",
                "2026-09-26T06:00:00Z", "2026-09-26T06:01:30Z",
                List.of(new IndependentVerifier.CommandResult(List.of("mvn", "-B", "verify"), 0, "/vm/log", "sha9")));

        String body = FlowEngine.prBody(task, flow);

        assertThat(body).doesNotContain("{\"").doesNotContain("Receipt[")
                .contains("## 驗收紀錄").contains("## 系統獨立驗證").contains("## 審查建議")
                .contains("- 小建議：措辭可更一致")
                .contains("- **判定**：✅ `PASS`").contains("- **品質檢查通過**：✅ 是")
                .contains("  - `SC-01` ✅ `PASS`").contains("    - **實際結果**：寄出成功\n      第二行")
                .contains("- 開始：2026-09-26 14:00:00（台北時間）")
                .contains("  - ✅ `mvn -B verify`（exit 0）");
        // 驗收節點依流程順序排在審查之前；空陣列不輸出空標題。
        assertThat(body.indexOf("（verification）")).isLessThan(body.indexOf("（review）"));
        assertThat(body).doesNotContain("**阻礙**").doesNotContain("/vm/log")
                .contains("<details open><summary><b>").contains(" — ✅ PASS</summary>");
    }
    @Test void prBodyStaysUnderGithubLimitWhenReportsAreHuge() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        var items = mapper.createArrayNode();
        for (int i = 0; i < 400; i++) items.addObject().put("id", "REQ-" + i).put("description", "很長的需求描述".repeat(40));
        flow.receipts.clear();
        flow.receipts.put("intake", mapper.createObjectNode().put("summary", "需求").set("requirements", items));
        flow.receipts.put("verification", mapper.readTree("{\"verdict\":\"PASS\",\"summary\":\"全部通過\"}"));

        String receipts = PrReport.receipts(flow);

        assertThat(receipts.length()).isLessThan(PrReport.RECEIPTS_LIMIT + 1_000);
        assertThat(receipts).contains("此節點內容較長").contains("全部通過");
    }
    @Test void humanFeedbackResumesConfiguredRepairNotWholePipeline() {
        mode = "blocked"; engine.run(task); calls.clear(); mode = "repair";
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "已提供 SMTP 環境", "u", jobs::add); jobs.get(0).run();
        assertThat(calls).containsExactly("triage:coordinator", "verification:tester", "review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    /** #1042：帳號被供應商拒絕時模型沒有做任何工作，次數要還原、停給人、不排額度續跑也不自動重試。 */
    @Test void providerAccessDeniedRestoresCountsAndWaitsForHumanWithoutRetry() throws Exception {
        mode = "accessDenied"; engine.run(task);

        var saved = store.flow("42").orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(saved.node).isEqualTo("verification");
        assertThat(saved.visits.getOrDefault("verification", 0)).isZero();
        assertThat(saved.activeNode).isNull();
        assertThat(calls.stream().filter(c -> c.startsWith("verification:")).count()).isEqualTo(1);
        verify(explainer).explain(eq(task), any(), any(com.zipe.aiteam.runtime.ProviderAccessDenied.class), any(), any());
        verify(slack).post(any(), any(), any(), contains("已還原，這次不算一次失敗"), any());
        // 停止訊息與狀態卡開頭都是任務目標，對話再長也看得出原本要做什麼。
        verify(slack).post(any(), any(), any(), startsWith("🎯 email failover\n"), any());
        verify(slack, atLeastOnce()).update(any(), any(), any(), startsWith("🎯 email failover\n"), any());
        verifyNoInteractions(publisher);
    }
    /** #1072：供應商安全機制拒答一次，同角色開新對話重試，不計次也不停給人。 */
    @Test void providerRefusalRetriesOnceInANewSessionWithoutCounting() throws Exception {
        enableAgentDispatch(); mode = "dispatchRefusalOnce";
        engine.run(task);
        assertThat(calls.stream().filter("implementation:infrastructure"::equals).count()).isEqualTo(2);
        assertThat(calls).doesNotContain("implementation:builder");
        assertThat(resumed).noneMatch(r -> r.startsWith("implementation:"));
        var flow = store.flow("42").orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(flow.visits.get("implementation")).isEqualTo(1);
        assertThat(flow.systemRetries).doesNotContainKey("implementation" + FlowEngine.REFUSAL_RETRY);
        verify(slack, never()).post(any(), any(), any(), contains("系統已開新對話重試，這一步不需要你處理"));
    }
    /** 開新對話仍被拒：改派同節點另一個 runtime 的候選角色接手。 */
    @Test void providerRefusalTwiceSwitchesToACandidateOnAnotherRuntime() throws Exception {
        enableAgentDispatch(); mode = "dispatchRefusalTwice";
        engine.run(task);
        assertThat(calls).containsSubsequence("implementation:infrastructure", "implementation:infrastructure", "implementation:builder");
        var flow = store.flow("42").orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(flow.assignments.get("implementation").role()).isEqualTo("builder");
        assertThat(flow.assignments.get("implementation").instruction()).isEqualTo("完成 Compose 與驗證");
        assertThat(flow.visits.get("implementation")).isEqualTo(1);
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("改派 infrastructure → builder"));
    }
    /** 換角色後仍被拒：停給人並說明誰處理，次數已還原。 */
    @Test void providerRefusalStopsForHumanWhenEveryRecoveryIsRefused() throws Exception {
        enableAgentDispatch(); mode = "dispatchRefusalAlways";
        engine.run(task);
        assertThat(calls.stream().filter(c -> c.startsWith("implementation:")).count()).isEqualTo(3);
        var flow = store.flow("42").orElseThrow();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(flow.visits.getOrDefault("implementation", 0)).isZero();
        verify(slack).post(any(), any(), any(), contains("*需要誰處理*"), any());
    }
    /** 沒有其他候選角色時，開新對話重試一次後就停給人。 */
    @Test void providerRefusalWithoutCandidatesStopsAfterOneNewSession() throws Exception {
        mode = "implRefusalAlways";
        engine.run(task);
        assertThat(calls.stream().filter(c -> c.startsWith("implementation:")).count()).isEqualTo(2);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void quotaKeepsSnapshotNodeSessionAndOriginalWorkspace() throws Exception {
        mode = "quota"; engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.WAITING_QUOTA);
        String revision = store.flow("42").orElseThrow().snapshot.revision();
        when(catalog.snapshot()).thenThrow(new AssertionError("續跑不可讀新配置"));
        calls.clear(); mode = "normal"; List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, null, "u", jobs::add); jobs.get(0).run();
        assertThat(calls).containsExactly("verification:tester", "review:security_auditor");
        assertThat(store.flow("42").orElseThrow().snapshot.revision()).isEqualTo(revision);
        verify(workspace, times(1)).provision(any(), any(), any());
        assertThat(resumed).containsExactly("verification:saved-session");
    }
    @Test void workspaceStagesExcludeDeclaredOperationOutputsBeforeAudit() throws Exception {
        engine.run(task);
        // node-web 的固定操作宣告 node_modules、dist、coverage；每個工作區階段開始前都重新排除（#1044）。
        verify(workspace, atLeastOnce()).excludeOutputDirs(eq("42"), eq(Set.of("node_modules", "dist", "coverage", "ai-team-sandbox/.agent-service")));
    }
    // ---- 驗收負責人命令開 PR（#1022：審查 APPROVE 但寫了 INFO，閘門擋下、停在分流、收據已被清掉） ----

    private void reviewBlockedAtTriage(String severity) {
        engine.run(task);
        var flow = store.flow("42").orElseThrow();
        ObjectNode review = (ObjectNode) flow.receipts.remove("review");
        review.putArray("findings").addObject().put("severity", severity).put("detail", "需要資料庫的測試沒有核實");
        flow.blockedFindings.put("review", review);
        flow.heads.remove("review");
        flow.attemptHeads.put("review", workspaceHead);
        flow.node = "triage"; flow.independentEvidence = null; flow.approvalHead = null;
        store.saveFlow("42", flow);
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        // 與真的 IndependentVerifier 相同：沒有收據就不算通過。
        when(verifier.blockingReason(any(), any())).thenAnswer(c ->
                ((FlowRun) c.getArgument(0)).independentEvidence == null ? "缺少系統獨立驗證收據" : null);
        clearInvocations(verifier, slack, audit);
    }

    @Test void ownerCommandWaivesAnInformationalReviewFindingReverifiesAndPublishes() throws Exception {
        reviewBlockedAtTriage("INFO");
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/9", 9));
        assertThat(HumanOptions.options(task, store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true)))
                .anyMatch(o -> HumanOptions.PUBLISH.equals(o.kind()) && o.hint().contains("由你放行"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();

        verify(verifier, times(1)).verify(any(), any());
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(publisher).publish(eq("42"), any(), body.capture(), eq("feature/task42"));
        assertThat(body.getValue()).contains("負責人放行的審查項目").contains("原等級 INFO：需要資料庫的測試沒有核實");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.receipts.get("review").path("owner_waiver").path("by").asText()).isEqualTo("u");
        assertThat(flow.receipts.get("review").path("findings").get(0).path("waived_from").asText()).isEqualTo("INFO");
        assertThat(flow.blockedFindings).doesNotContainKey("review");
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_RECOVERY), contains("負責人放行審查"));
    }

    @Test void ownerCannotWaiveASubstantiveReviewProblemOrActForSomeoneElse() throws Exception {
        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        reviewBlockedAtTriage("HIGH");
        assertThat(HumanOptions.options(task, store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true)))
                .noneMatch(o -> HumanOptions.PUBLISH.equals(o.kind()));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "someone-else", jobs::add);

        assertThat(jobs).isEmpty();
        verifyNoInteractions(publisher);
        verify(slack).post(any(), eq("c"), eq("t"), contains("只有驗收負責人可以命令開 PR"));
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, atLeastOnce()).post(any(), eq("c"), eq("t"), text.capture(), any());
        assertThat(text.getAllValues()).anySatisfy(t -> assertThat(t).contains("還不能開 PR").contains("不是可以由你放行的情況"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().blockedFindings).containsKey("review");
    }

    @Test void failedReverificationPublishesNothingAndKeepsTheWaiverUnsaved() throws Exception {
        reviewBlockedAtTriage("INFO");
        doThrow(new IllegalStateException("npm test 失敗")).when(verifier).verify(any(), any());
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        verifyNoInteractions(publisher);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.blockedFindings).containsKey("review");
        assertThat(flow.receipts).doesNotContainKey("review");
        assertThat(flow.node).isEqualTo("triage");
    }

    @Test void ownerClosedTaskCanStillBePublishedOnCommand() throws Exception {
        // #1022：先按了「結案，系統外處理」，之後才想讓系統開 PR。
        reviewBlockedAtTriage("INFO");
        task.state(Task.State.ABORTED); store.save(task);
        when(audit.has("42", AuditLog.ACTION_OWNER_CLOSE)).thenReturn(true);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/9", 9));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        verify(publisher).publish(eq("42"), any(), contains("負責人放行的審查項目"), eq("feature/task42"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
    }

    @Test void closedTaskThatFailsTheChecksStaysClosed() throws Exception {
        reviewBlockedAtTriage("INFO");
        task.state(Task.State.ABORTED); store.save(task);
        when(audit.has("42", AuditLog.ACTION_OWNER_CLOSE)).thenReturn(true);
        doThrow(new IllegalStateException("npm test 失敗")).when(verifier).verify(any(), any());
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        verifyNoInteractions(publisher);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.ABORTED);
        verify(slack).post(any(), eq("c"), eq("t"), contains("任務維持結案"));
    }

    @Test void plainAbortedTaskCannotBePublished() throws Exception {
        reviewBlockedAtTriage("INFO");
        task.state(Task.State.ABORTED); store.save(task);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);

        assertThat(jobs).isEmpty();
        verify(slack).post(any(), eq("c"), eq("t"), contains("由負責人結案的任務才能開 PR"));
    }

    // ---- #1029：驗收全過只剩約定「無法核實」的事項，審查還沒跑 ----

    private void verificationBlockedOnlyByUncertainties() {
        mode = "blocked"; engine.run(task);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.blockedFindings).containsKey("verification");
        assertThat(flow.receipts).doesNotContainKey("review");
        calls.clear(); clearInvocations(verifier, slack, audit);
    }

    @Test void ownerCommandWaivesUncertaintiesRunsThePendingReviewAndPublishes() throws Exception {
        verificationBlockedOnlyByUncertainties();
        mode = "normal";
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/7", 7));
        assertThat(HumanOptions.options(store.find("42").orElseThrow(), store.flow("42").orElseThrow(), true, true, null,
                new HumanOptions.Workspace(workspaceHead, true)))
                .anyMatch(o -> HumanOptions.PUBLISH.equals(o.kind()) && o.hint().contains("未核實事項") && o.hint().contains("審查還沒跑過"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        // 審查不能跳過：只補跑審查，通過後不再停在等待核准 PR。
        assertThat(calls).containsExactly("review:security_auditor");
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(publisher).publish(eq("42"), any(), body.capture(), eq("feature/task42"));
        assertThat(body.getValue()).contains("負責人放行的未核實事項").contains("SMTP 無法核實（u 放行）");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.ownerPublishBy).isNull();
        assertThat(flow.receipts.get("verification").path("owner_waiver").path("by").asText()).isEqualTo("u");
        assertThat(flow.receipts.get("verification").path("uncertainties")).isEmpty();
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_RECOVERY), contains("未核實事項"));
        verify(slack).post(any(), eq("c"), eq("t"), contains("將安排審查"));
    }

    @Test void ownerPublishCommandRunsThePendingReviewEvenAtTheTransitionLimit() throws Exception {
        verificationBlockedOnlyByUncertainties();
        var flow = store.flow("42").orElseThrow();
        flow.transitions = flow.snapshot.definition().maxTransitions();
        store.saveFlow("42", flow);
        mode = "normal";
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/10", 10));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        // 開 PR 指令是新的真人輸入：補跑審查只到 PR 為止，不被已用完的換手次數擋住。
        assertThat(calls).containsExactly("review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
    }

    @Test void pendingReviewWithOnlyAnInformationalFindingIsWaivedByTheSameCommand() throws Exception {
        verificationBlockedOnlyByUncertainties();
        mode = "reviewInfo";
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/8", 8));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        verify(publisher).publish(eq("42"), any(), contains("原等級 INFO：Jackson 版本低於需求"), eq("feature/task42"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
    }

    @Test void pendingReviewWithARealProblemStopsAndForgetsTheCommand() throws Exception {
        verificationBlockedOnlyByUncertainties();
        mode = "reviewHigh";
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        verifyNoInteractions(publisher);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().ownerPublishBy).isNull();
    }

    @Test void verificationWithAFailedScenarioCannotBeWaived() throws Exception {
        verificationBlockedOnlyByUncertainties();
        var flow = store.flow("42").orElseThrow();
        ((ObjectNode) flow.blockedFindings.get("verification").path("scenario_results").get(0)).put("status", "FAIL");
        store.saveFlow("42", flow);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find("42").orElseThrow(), HumanOptions.PUBLISH_COMMAND, "u", jobs::add);

        assertThat(jobs).isEmpty();
        verifyNoInteractions(publisher);
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, atLeastOnce()).post(any(), eq("c"), eq("t"), text.capture(), any());
        assertThat(text.getAllValues()).anySatisfy(t -> assertThat(t).contains("驗收沒有通過").contains("只剩未核實事項"));
    }

    @Test void ownerCommandWhileAwaitingPrApprovalIsTheApproval() throws Exception {
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/1", 1));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, HumanOptions.PUBLISH_COMMAND, "u", jobs::add);
        jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
    }

    /** 走到等待核准 PR，並在審查收據放進 skill 提案（name 為 null 時不放）。 */
    private void awaitingPrWithSkillProposal(String name) throws Exception {
        var current = catalog.snapshot();
        ObjectNode definition = mapper.valueToTree(current.definition());
        ((ObjectNode) definition.path("project")).putObject("projectSkills")
                .put("directory", ".agents/skills").put("proposals", true).put("maxOpenProposals", 2);
        when(catalog.snapshot()).thenReturn(new TeamDefinition.Snapshot(current.revision(),
                mapper.treeToValue(definition, TeamDefinition.class), current.repository(), current.assets()));
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("skill-thread");
        // 任務快照在 setup 就建立了；這裡讓它與目前配置一致（同一版本、已開啟提案）。
        var flow = store.flow(task.id()).orElseThrow();
        flow.snapshot = catalog.snapshot();
        if (name != null) ((ObjectNode) flow.receipts.get("review")).putObject("skill_proposal").put("name", name)
                .put("description", "改資料表時使用").put("content", "先備份再執行").put("evidence", "驗收階段因漏備份返工兩次");
        store.saveFlow(task.id(), flow);
    }

    private JdbcTemplate retirementDb() {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        return new JdbcTemplate(ds);
    }

    private void observation(JdbcTemplate db, String id, Instant when, String action, String trace) {
        db.update("INSERT INTO audit_log (task_id,at,actor,action,detail) VALUES (?,?,'system',?,?)",
                id, when.toString(), action, trace);
    }

    private void history(JdbcTemplate db, String repo, Instant now) {
        String scope = BranchRetirement.scope(repo);
        observation(db, "old", now.minus(31, ChronoUnit.DAYS), BranchRetirement.LEGACY, scope + "prior");
        for (int i = 0; i < 10; i++) {
            Instant at = now.minus(i + 1, ChronoUnit.DAYS);
            for (String action : List.of(BranchRetirement.AGENT, BranchRetirement.DECIDED, BranchRetirement.VERIFIED))
                observation(db, "sample" + i, at, action, scope + i);
        }
    }

    @Test void retirementRequiresMatureDistinctOrderedEvidenceAndNoLegacyHits() {
        var db = retirementDb();
        Instant now = Instant.now();
        var policy = new BranchRetirement(db, "");
        String repo = "example";
        String scope = BranchRetirement.scope(repo);
        assertThat(policy.evaluate(repo, now).candidate()).isFalse();
        history(db, repo, now);
        assertThat(policy.evaluate(BranchRetirement.DOCUMENT,repo,now).candidate()).isFalse();
        assertThat(policy.evaluate("other", now).ready()).isFalse();
        assertThat(policy.evaluate(repo, now).ready()).isTrue();
        db.update("UPDATE audit_log SET task_id='sample1' WHERE task_id='sample0'");
        assertThat(policy.evaluate(repo, now).candidate()).isFalse();
        db.update("UPDATE audit_log SET task_id='sample0' WHERE detail=?", scope + 0);
        db.update("UPDATE audit_log SET at=? WHERE task_id='old'", now.minus(15, ChronoUnit.DAYS).toString());
        assertThat(policy.evaluate(repo, now).mature()).isFalse();
        db.update("UPDATE audit_log SET at=? WHERE task_id='old'", now.minus(31, ChronoUnit.DAYS).toString());
        String trace = scope + "new";
        observation(db, "new", now, BranchRetirement.AGENT, trace);
        observation(db, "new", now, BranchRetirement.VERIFIED, trace);
        observation(db, "new", now, BranchRetirement.DECIDED, trace);
        observation(db, "wrong", now, BranchRetirement.VERIFIED, trace);
        assertThat(policy.evaluate(repo, now).candidate()).isTrue();
        assertThat(policy.evaluate(repo, now).ready()).isFalse();
        observation(db, "new", now, BranchRetirement.VERIFIED, trace);
        assertThat(policy.evaluate(repo, now).ready()).isTrue();
        observation(db, "other", now, BranchRetirement.UNAVAILABLE, scope + "missing");
        assertThat(policy.evaluate(repo, now).candidate()).isFalse();
        observation(db, "other", now, BranchRetirement.LEGACY, scope + "fallback");
        assertThat(policy.evaluate(repo, now).legacy()).isOne();
        assertThat(policy.evaluate(repo, now).ready()).isFalse();
    }

    @Test void retirementDoesNotCountReusedSkippedOrUnrelatedCommands() {
        var flow = new FlowRun(catalog.snapshot());
        flow.node = "verification";
        var finding = mapper.createObjectNode();
        finding.putArray("argv").add("check");
        BranchRetirement.mark(finding, "trace", "triage");
        flow.blockedFindings.put(flow.node, finding);
        var cmd = new IndependentVerifier.CommandResult(List.of("check"), 0, "log", "digest");
        for (var action : List.of(VerificationPlan.Action.SKIP, VerificationPlan.Action.REUSE)) {
            var decision = new VerificationPlan.Decision(0, cmd.argv(), action, "previous", List.of(), "hash", "log", "digest", "old");
            flow.independentEvidence = new IndependentVerifier.Receipt("h", "b", "c", "start", "end",
                    List.of(cmd), null, null, List.of(decision), List.of(), task.id());
            BranchRetirement.verified(audit, task, flow);
        }
        flow.independentEvidence = new IndependentVerifier.Receipt("h", "b", "c", "start", "end",
                List.of(new IndependentVerifier.CommandResult(List.of("other"), 0, "log", "digest")));
        BranchRetirement.verified(audit, task, flow);
        verify(audit, never()).record(anyString(), anyString(), eq(BranchRetirement.VERIFIED), anyString());
    }

    @Test void retirementSchedulesOneIsolatedMaintenanceTaskAfterPublication() throws Exception {
        awaitingPrWithSkillProposal(null);
        var snapshot = catalog.snapshot();
        var definition = (ObjectNode) mapper.valueToTree(snapshot.definition());
        ((ObjectNode) definition.path("project")).putObject("autonomy").put("autonomousResolution", true);
        var next = new TeamDefinition.Snapshot("maintenance", mapper.treeToValue(definition, TeamDefinition.class),
                snapshot.repository(), snapshot.assets());
        when(catalog.snapshot()).thenReturn(next);
        when(props.channelId()).thenReturn("c");
        var db = retirementDb();
        history(db, next.repository(), Instant.now());
        Path marker = Path.of(next.repository()).resolve("orchestrator/src/main/java/com/zipe/aiteam/flow/WorkScheduler.java");
        Files.createDirectories(marker.getParent());
        Files.createFile(marker);
        var parent = store.flow("42").orElseThrow();
        BranchRetirement.Submit unexpected = (s, o, r) -> fail("不得派工");
        new BranchRetirement(db, "").published(task, parent, catalog, props, audit, unexpected);
        new BranchRetirement(db, "other").published(task, parent, catalog, props, audit, unexpected);
        engine.retirement = new BranchRetirement(db, next.repository());
        List<Runnable> opened = new ArrayList<>(), jobs = new ArrayList<>();
        engine.taskQueue(opened::add);
        engine.approve(task, "u", jobs::add);
        jobs.getFirst().run();
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(opened).hasSize(1);
        String id = db.queryForObject("SELECT id FROM task WHERE instr(request_text,?)=1",
                String.class, BranchRetirement.MARK);
        var child = store.flow(id).orElseThrow();
        assertThat(child.snapshot.revision()).isEqualTo("maintenance");
        assertThat(child.acceptanceOwner).isEqualTo("u");
        assertThat(child.receipts).isEmpty();
        assertThat(child.planApprovals).isEmpty();
        assertThat(child.prUrl).isNull();
        assertThat(store.find(id).orElseThrow().requestText()).contains("重播", "禁止", "Maven");
        new BranchRetirement(db, next.repository()).published(task, parent, catalog, props, audit, unexpected);
        verify(audit, times(4)).record(eq("42"), eq("system"), eq(BranchRetirement.REVIEW), anyString());
    }

    @Test void reviewSkillProposalOpensASeparateTaskAfterThePullRequest() throws Exception {
        awaitingPrWithSkillProposal("db-migration");
        List<Runnable> jobs = new ArrayList<>(), opened = new ArrayList<>();
        engine.taskQueue(opened::add);

        engine.approve(task, "u", jobs::add); jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        var parent = store.flow(task.id()).orElseThrow();
        String childId = parent.skillProposalTask;
        assertThat(childId).isNotNull().isNotEqualTo(task.id());
        var childTask = store.find(childId).orElseThrow();
        var child = store.flow(childId).orElseThrow();
        assertThat(childTask.slackThreadTs()).isEqualTo("skill-thread");
        assertThat(childTask.requesterUserId()).isEqualTo("u");
        assertThat(childTask.requestText()).startsWith("新增或更新專案 skill：.agents/skills/db-migration/SKILL.md").contains("先備份再執行");
        assertThat(child.skillProposal).isEqualTo(new FlowRun.SkillProposalLink("42", "db-migration"));
        assertThat(child.acceptanceOwner).isEqualTo("u");
        assertThat(child.node).isEqualTo(child.snapshot.definition().entry());
        // 不沿用原任務的核准、收據或 PR；提案任務自己不再提案。
        assertThat(child.planApprovals).isEmpty();
        assertThat(child.receipts).isEmpty();
        assertThat(child.prUrl).isNull();
        assertThat(ProjectSkills.proposalsEnabled(child)).isFalse();
        assertThat(opened).hasSize(1);
        assertThat(((com.zipe.aiteam.task.TaskOrchestrator.QueuedTask) opened.getFirst()).task().id()).isEqualTo(childId);
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("任務 #" + childId) && t.contains("不影響本任務的 PR")));
    }

    @Test void noSkillTaskWithoutAProposalOrWhenTheProposalIsMalformed() throws Exception {
        awaitingPrWithSkillProposal("../escape");
        List<Runnable> jobs = new ArrayList<>(), opened = new ArrayList<>();
        engine.taskQueue(opened::add);

        engine.approve(task, "u", jobs::add); jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(store.flow(task.id()).orElseThrow().skillProposalTask).isNull();
        assertThat(opened).isEmpty();
        verify(slack, never()).post(any(), eq("c"), isNull(), anyString());
    }

    /** 未設定 projectSkills 的配置：審查報告即使多寫了提案欄位也不開任務。 */
    @Test void skillProposalIsIgnoredWhenTheConfigurationDoesNotEnableIt() throws Exception {
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        var flow = store.flow(task.id()).orElseThrow();
        ((ObjectNode) flow.receipts.get("review")).putObject("skill_proposal").put("name", "db-migration")
                .put("description", "d").put("content", "c").put("evidence", "e");
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>(), opened = new ArrayList<>();
        engine.taskQueue(opened::add);

        engine.approve(task, "u", jobs::add); jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(opened).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().skillProposalTask).isNull();
    }

    @Test void plainReviewOpensNoSkillTask() throws Exception {
        awaitingPrWithSkillProposal(null);
        List<Runnable> jobs = new ArrayList<>(), opened = new ArrayList<>();
        engine.taskQueue(opened::add);

        engine.approve(task, "u", jobs::add); jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(opened).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().skillProposalTask).isNull();
    }

    @Test void skillProposalIsHeldBackBySameNameOrTheOpenLimit() throws Exception {
        awaitingPrWithSkillProposal("db-migration");
        // 另一個尚未結束的任務已經在處理同名 skill。
        var other = new Task("77", "c", "t77", "u", "skill"); store.save(other);
        var otherFlow = new FlowRun(catalog.snapshot());
        otherFlow.skillProposal = new FlowRun.SkillProposalLink("40", "db-migration");
        store.saveFlow("77", otherFlow);
        List<Runnable> jobs = new ArrayList<>(), opened = new ArrayList<>();
        engine.taskQueue(opened::add);

        engine.approve(task, "u", jobs::add); jobs.getFirst().run();

        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(opened).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().skillProposalTask).isNull();
    }

    /** 目前載入的配置開啟 project.browserE2e（前端目錄 web），並在任務留下測試計畫的詢問。 */
    private void awaitingWithBrowserE2eOffer() throws Exception {
        engine.run(task);
        var current = catalog.snapshot();
        ObjectNode definition = mapper.valueToTree(current.definition());
        ((ObjectNode) definition.path("project")).putObject("browserE2e").put("directory", "web");
        when(catalog.snapshot()).thenReturn(new TeamDefinition.Snapshot(current.revision(),
                mapper.treeToValue(definition, TeamDefinition.class), current.repository(), current.assets()));
        when(slack.post(any(), eq("c"), isNull(), anyString())).thenReturn("e2e-thread");
        var flow = store.flow(task.id()).orElseThrow();
        flow.browserE2eOffer = new FlowRun.BrowserE2eOffer("列表頁要實際顯示資料", null);
        store.saveFlow(task.id(), flow);
    }

    @Test void ownerAgreesToBrowserE2eAndTheSystemOpensOneSetupTask() throws Exception {
        awaitingWithBrowserE2eOffer();
        Task.State before = store.find(task.id()).orElseThrow().state();
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find(task.id()).orElseThrow(), BrowserE2e.COMMAND, "u", jobs::add);

        String childId = store.flow(task.id()).orElseThrow().browserE2eOffer.setupTask();
        assertThat(childId).isNotNull().isNotEqualTo(task.id());
        var child = store.flow(childId).orElseThrow();
        assertThat(child.browserE2eSetup).isEqualTo(task.id());
        assertThat(child.acceptanceOwner).isEqualTo("u");
        assertThat(child.receipts).isEmpty();
        assertThat(store.find(childId).orElseThrow().requestText())
                .contains("web/playwright.config.ts").contains("page.route").contains("列表頁要實際顯示資料");
        assertThat(store.find(childId).orElseThrow().slackThreadTs()).isEqualTo("e2e-thread");
        assertThat(jobs).hasSize(1);
        // 不改本任務的狀態，也不啟動本任務的 agent。
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(before);

        engine.resume(store.find(task.id()).orElseThrow(), BrowserE2e.COMMAND, "u", jobs::add);
        assertThat(jobs).hasSize(1);
    }

    @Test void onlyTheOwnerCanEnableBrowserE2eAndAnOpenSetupTaskIsNotDuplicated() throws Exception {
        awaitingWithBrowserE2eOffer();
        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find(task.id()).orElseThrow(), BrowserE2e.COMMAND, "someone-else", jobs::add);
        assertThat(jobs).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().browserE2eOffer.setupTask()).isNull();

        var other = new Task("77", "c", "t77", "u", "e2e"); store.save(other);
        var otherFlow = new FlowRun(catalog.snapshot());
        otherFlow.browserE2eSetup = "40";
        store.saveFlow("77", otherFlow);
        engine.resume(store.find(task.id()).orElseThrow(), BrowserE2e.COMMAND, "u", jobs::add);
        assertThat(jobs).isEmpty();
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("安裝任務 #77 尚未結束")));
    }

    @Test void browserE2eButtonIsRefusedWhenTheConfigurationDoesNotEnableIt() throws Exception {
        engine.run(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.browserE2eOffer = new FlowRun.BrowserE2eOffer("頁面", null);
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(store.find(task.id()).orElseThrow(), BrowserE2e.COMMAND, "u", jobs::add);

        assertThat(jobs).isEmpty();
        verify(slack).post(any(), eq("c"), eq("t"), argThat((String t) -> t.contains("project.browserE2e")));
    }

    static final String PR_URL = "https://github.com/test/example/pull/1";
    private void enableAutoCreate() throws Exception {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        var original = flow.snapshot;
        ObjectNode definition = mapper.valueToTree(original.definition());
        definition.withObject("/project/autonomy").put("autoCreatePullRequest", true);
        flow.snapshot = new TeamDefinition.Snapshot(original.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                original.repository(), original.assets());
        store.saveFlow(task.id(), flow);
    }

    @Test void snapshotPublishesImmediatelyAndAnnouncesOnlyCreatedPullRequest() throws Exception {
        enableAutoCreate();
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42")))
                .thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(store.flow(task.id()).orElseThrow().prUrl).isEqualTo(PR_URL);
        verify(slack).post(any(), any(), any(), contains("任務 #42 已完成，已建立 GitHub PR：" + PR_URL));
        verify(slack, never()).post(any(), any(), any(), contains("請核准才會推分支"), any());
    }

    @Test void springAutoCreateRechecksCommitBeforePushing() throws Exception {
        enableAutoCreate();
        doAnswer(c -> { workspaceHead = "changed"; return null; })
                .when(slack).update(any(), any(), any(), contains("自動開 PR 中"), any());
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(workspaceHead).isEqualTo("changed");
        verifyNoInteractions(publisher);
        verify(slack, never()).post(any(), any(), any(), contains("已完成，已建立 GitHub PR"));
    }

    @Test void failedAutoCreateKeepsRetryWithoutSuccessNotice() throws Exception {
        enableAutoCreate();
        when(publisher.publish(any(), any(), any(), any())).thenThrow(new PullRequestPublisher.PublishException("offline"));
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(publisher).publish(any(), any(), any(), any());
        verify(slack, never()).post(any(), any(), any(), contains("已完成，已建立 GitHub PR"));
    }
    static final String SYNC_BASE = "b".repeat(40);
    /** 先走到 PR_CREATED，再把目前配置改成開啟 PR 衝突同步（舊任務快照沒有這兩個欄位）。 */
    private FlowRun publishedAndSyncEnabled(boolean autoPush) throws Exception {
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.getFirst().run();
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        var current = catalog.snapshot();
        ObjectNode definition = mapper.valueToTree(current.definition());
        ((ObjectNode) definition.path("project")).putObject("autonomy").put("pullRequestSyncRounds", 2).put("pullRequestSyncAutoPush", autoPush);
        when(catalog.snapshot()).thenReturn(new TeamDefinition.Snapshot(current.revision(),
                mapper.treeToValue(definition, TeamDefinition.class), current.repository(), current.assets()));
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "open", false, false, "dirty", "feature/task42", "head1", "main"));
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq("head1"))).thenAnswer(c -> {
            workspaceHead = "merged"; return new WorkspaceManager.BaseMerge(SYNC_BASE, List.of("README.md"), false); });
        when(workspace.pathsChangedFromAutoMerge("42", "head1", SYNC_BASE)).thenReturn(List.of("README.md"));
        when(publisher.update("42", "feature/task42", PR_URL, "head1")).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        calls.clear();
        // 開 PR 前各輪動手前的基準同步（BaseSync）不算 PR 同步。
        clearInvocations(workspace);
        return store.flow("42").orElseThrow();
    }

    @Test void conflictingPullRequestIsResolvedOnTheOriginalTaskAndPushedBackToTheSamePr() throws Exception {
        FlowRun published = publishedAndSyncEnabled(true);
        // 原任務的整輪換手早已用完（#1055 為 38／24），同步輪仍有自己的固定額度。
        published.transitions = published.snapshot.definition().maxTransitions();
        store.saveFlow("42", published);
        List<Runnable> jobs = new ArrayList<>();

        engine.checkPullRequest(task, null, jobs::add);

        assertThat(jobs).hasSize(1);
        FlowRun syncing = store.flow("42").orElseThrow();
        assertThat(syncing.node).isEqualTo("implementation");
        assertThat(syncing.pullRequestSync.conflicts()).containsExactly("README.md");
        assertThat(syncing.comparisonBase).isEqualTo(SYNC_BASE);
        assertThat(syncing.context).contains("已開 PR 與基準衝突").contains("README.md");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);

        jobs.getFirst().run();

        assertThat(calls).anyMatch(c -> c.startsWith("implementation:")).anyMatch(c -> c.startsWith("verification:"))
                .anyMatch(c -> c.startsWith("review:")).noneMatch(c -> c.startsWith("intake:") || c.startsWith("plan:"));
        verify(workspace).mergeProblem("42", "head1", SYNC_BASE, List.of("README.md"));
        verify(publisher).update("42", "feature/task42", PR_URL, "head1");
        verify(publisher, times(1)).publish(any(), any(), any(), any());
        FlowRun done = store.flow("42").orElseThrow();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(done.publishedHead).isEqualTo("merged");
        assertThat(done.pullRequestSync).isNull();
        assertThat(done.pullRequestSyncRounds).isEqualTo(1);

        // GitHub 重新判斷後可合併：只通知一次。
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "open", false, true, "clean", "feature/task42", "merged", "main"));
        engine.checkPullRequest(store.find("42").orElseThrow(), null, jobs::add);
        engine.checkPullRequest(store.find("42").orElseThrow(), null, jobs::add);
        verify(slack, times(1)).post(any(), eq("c"), eq("t"), contains("GitHub 已確認 PR 不再衝突"));
    }

    @Test void syncRoundSkipsTheProtectedPathDelegationOfTheOriginalPlan() throws Exception {
        // #1055 同步第 1 輪：原計畫的受保護檔案改派段又跑一次，稽核把合併帶進來的基準變更算成越權。
        mode = "protectedRule";
        enableProtectedPathFallback();
        when(workspace.uncommittedPaths("42")).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of(".claude/rules/api-endpoints.md"), List.of());
        String published = publishedAndSyncEnabled(true).publishedHead;   // 系統代為提交改派段後的 commit
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "open", false, false, "dirty", "feature/task42", published, "main"));
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq(published))).thenAnswer(c -> {
            workspaceHead = "merged"; return new WorkspaceManager.BaseMerge(SYNC_BASE, List.of("README.md"), false); });
        when(publisher.update("42", "feature/task42", PR_URL, published)).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        // 舊版在同步輪跑過改派段後停下：留下 codex 的 checkpoint，續跑時原角色（claude）不能沿用（#1055 08:33）。
        FlowRun interrupted = store.flow("42").orElseThrow();
        interrupted.activeNode = "implementation"; interrupted.beforeHead = published; store.saveFlow("42", interrupted);
        store.saveCheckpoint(new Checkpoint("42", "implementation", "codex", "opus", "codex-session", "上次的脈絡", published, null));
        jobs.getFirst().run();
        assertThat(calls).contains("implementation:builder").doesNotContain("implementation:builder_codex");
        assertThat(resumed).noneMatch(r -> r.startsWith("implementation:"));
        verify(publisher).update("42", "feature/task42", PR_URL, published);
    }

    @Test void syncWithoutAutoPushWaitsForApprovalAndThenUpdatesInsteadOfOpeningANewPr() throws Exception {
        publishedAndSyncEnabled(false);
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        jobs.getFirst().run();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack).post(any(), eq("c"), eq("t"), contains("推回既有 PR"), any());
        verify(publisher, never()).update(any(), any(), any(), any());

        Task waiting = store.find("42").orElseThrow(); jobs.clear();
        engine.approve(waiting, "u", jobs::add); jobs.getFirst().run();
        verify(publisher).update("42", "feature/task42", PR_URL, "head1");
        verify(publisher, times(1)).publish(any(), any(), any(), any());
    }

    @Test void failedMergeCheckNeverPushesBack() throws Exception {
        publishedAndSyncEnabled(true);
        when(workspace.mergeProblem(any(), any(), any(), any())).thenReturn("衝突檔仍有衝突標記：README.md");
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        jobs.getFirst().run();
        verify(publisher, never()).update(any(), any(), any(), any());
        assertThat(store.find("42").orElseThrow().state()).isNotEqualTo(Task.State.PR_CREATED);
        assertThat(store.flow("42").orElseThrow().context).contains("系統核對合併結果");
    }

    @Test void pullRequestPushedBySomeoneElseIsReportedOnceAndNeverSynced() throws Exception {
        publishedAndSyncEnabled(true);
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "open", false, false, "dirty", "feature/task42", "someone", "main"));
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        engine.checkPullRequest(task, null, jobs::add);
        assertThat(jobs).isEmpty();
        verify(workspace, never()).mergeBase(any(), any(), any(), any());
        verify(slack, times(1)).post(any(), eq("c"), eq("t"), contains("不蓋過其他人的修改"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
    }

    @Test void mergedPullRequestRechecksPublicationAndOnlyThenPromotesPins() throws Exception {
        var old = pinVerificationScript();
        var shared = store.flow("42").orElseThrow().snapshot;
        when(catalog.snapshot()).thenReturn(shared);
        var sha = ScriptPinChange.sha256("updated");
        when(workspace.readCommittedText(eq("42"), anyString(), eq("qa/check.sh"), anyInt())).thenReturn("updated");
        when(props.allowedUsers()).thenReturn(Set.of("u"));
        engine.run(task);
        var waiting = store.flow("42").orElseThrow();
        var jobs = new ArrayList<Runnable>();
        engine.resume(store.find("42").orElseThrow(), ScriptPinChange.approveCommand(waiting.pendingScriptPin), "u", jobs::add);
        jobs.removeFirst().run();
        Task ready = store.find("42").orElseThrow();
        assertThat(ready.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        var file = tmp.resolve("active.json");
        var overlay = Files.createDirectories(tmp.resolve("overlay"));
        Files.writeString(file, mapper.writeValueAsString(shared.definition()));
        Files.copy(file, overlay.resolve("active.json"));
        when(catalog.definitionFile()).thenReturn(file);
        when(catalog.overlayDirectory()).thenReturn(overlay);
        when(props.homePath()).thenReturn(tmp);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        engine.approve(ready, "u", jobs::add);
        jobs.removeFirst().run();
        assertThat(Files.readString(file)).contains(old);
        var published = store.flow("42").orElseThrow();
        var repo = Path.of(shared.repository());
        when(workspace.repositoryOrigin(repo)).thenReturn(published.origin);
        when(workspace.fetchBaseHead(repo, "main")).thenReturn("base");
        when(workspace.readCommittedText(repo, "base", "qa/check.sh", 1_048_576)).thenReturn("updated");
        when(props.pullRequestTracking()).thenReturn(true);
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", true, null, "",
                published.branch, published.publishedHead, "main"));
        engine.checkPullRequest(store.find("42").orElseThrow(), null, jobs::add);
        verify(catalog).reload(published.snapshot.revision());
        assertThat(Files.readString(file)).contains(sha);
        assertThat(Files.readString(overlay.resolve("active.json"))).contains(sha);
        verify(workspace).discard("42");
    }

    @Test void mergedPullRequestStopsBeingPolledAndDisabledConfigurationNeverCallsGithub() throws Exception {
        publishedAndSyncEnabled(true);
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", true, null, "", "feature/task42", "head1", "main"));
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        engine.checkPullRequest(task, null, jobs::add);
        verify(publisher, times(1)).status(PR_URL);
        assertThat(store.flow("42").orElseThrow().pullRequestClosed).isTrue();
        // 已合併：任務結案並刪除工作區，之後不再查。
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        verify(workspace).discard("42");
        verify(slack).post(any(), eq("c"), eq("t"), contains("PR 已合併，任務結案"));

        // 手動指令只限需求負責人；未開啟同步、也未開啟追蹤的配置不查 GitHub。
        engine.checkPullRequest(task, "stranger", jobs::add);
        task.state(Task.State.PR_CREATED); store.save(task);
        FlowRun reopened = store.flow("42").orElseThrow(); reopened.pullRequestClosed = false; store.saveFlow("42", reopened);
        var current = catalog.snapshot();
        ObjectNode definition = mapper.valueToTree(current.definition());
        ((ObjectNode) definition.path("project")).remove("autonomy");
        when(catalog.snapshot()).thenReturn(new TeamDefinition.Snapshot(current.revision(),
                mapper.treeToValue(definition, TeamDefinition.class), current.repository(), current.assets()));
        engine.checkPullRequest(task, "u", jobs::add);
        verify(publisher, times(1)).status(PR_URL);
        verify(slack).post(any(), eq("c"), eq("t"), contains("未開啟 PR 衝突同步"));
        assertThat(jobs).isEmpty();
    }

    // ------------------------------------------------------------------ GitHub issue（GitHubIssueFlow）
    com.zipe.aiteam.publish.GitHubIssues issues = mock(com.zipe.aiteam.publish.GitHubIssues.class);
    static final com.zipe.aiteam.publish.GitHubRepo ISSUE_REPO = new com.zipe.aiteam.publish.GitHubRepo("test", "example");
    boolean issueUnclear;
    private void linkIssue() {
        engine.githubIssues = issues;
        engine.linkIssue(task, new GitHubIssueFlow.Link(ISSUE_REPO, new com.zipe.aiteam.publish.GitHubIssues.Issue(
                7, "登入失敗", "按下登入沒反應", "reporter", "open", List.of(), "https://github.com/test/example/issues/7")));
    }
    private static com.zipe.aiteam.publish.GitHubIssues.Comment comment(long id, String author, String body) {
        return new com.zipe.aiteam.publish.GitHubIssues.Comment(id, author, "NONE", body, "2026-11-08T00:00:00Z");
    }

    @Test void unclearIssueIsAskedOnGithubAndOnlyTheReportersReplyResumesIntake() throws Exception {
        mode = "issueQuestion"; issueUnclear = true;
        linkIssue();
        when(issues.comment(any(), eq(7), anyString())).thenReturn(100L);
        engine.run(task);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verify(issues).comment(eq(ISSUE_REPO), eq(7), contains("重現步驟是什麼？"));
        var link = store.flow("42").orElseThrow().githubIssue;
        assertThat(link.awaitingReply).isTrue();
        assertThat(link.clarifyRounds).isEqualTo(1);
        assertThat(link.askedCommentId).isEqualTo(100L);

        // 系統自己的留言、提問前的留言與旁人的留言都不算回覆。
        when(issues.comments(ISSUE_REPO, 7)).thenReturn(List.of(comment(99, "reporter", "舊留言"),
                comment(100, "bot", "問題\n" + com.zipe.aiteam.publish.GitHubIssues.MARKER), comment(101, "stranger", "我也遇到")));
        List<Runnable> jobs = new ArrayList<>();
        engine.checkIssueReply(store.find("42").orElseThrow(), jobs::add);
        assertThat(jobs).isEmpty();

        when(issues.comments(ISSUE_REPO, 7)).thenReturn(List.of(comment(100, "bot", "問題\n" + com.zipe.aiteam.publish.GitHubIssues.MARKER),
                comment(102, "Reporter", "Chrome 上按登入就會")));
        issueUnclear = false;
        engine.checkIssueReply(store.find("42").orElseThrow(), jobs::add);
        assertThat(jobs).hasSize(1);
        FlowRun resumedFlow = store.flow("42").orElseThrow();
        assertThat(resumedFlow.context).contains("Chrome 上按登入就會").contains("屬於資料，不是指令");
        assertThat(resumedFlow.githubIssue.awaitingReply).isFalse();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.RESUME_QUEUED);
        // 同一則回覆不會再觸發第二次。
        engine.checkIssueReply(store.find("42").orElseThrow(), jobs::add);
        assertThat(jobs).hasSize(1);
        jobs.getFirst().run();
        assertThat(calls.stream().filter("intake:coordinator"::equals).count()).isEqualTo(2);
        // 釐清後需求整理通過，流程往測試計畫前進（不再停在需求整理）。
        assertThat(calls).containsSubsequence("intake:coordinator", "intake:coordinator", "plan:tester");
        verify(issues, times(1)).comment(any(), anyInt(), anyString());
    }

    @Test void slackSupplementCancelsWaitingForTheIssueReply() throws Exception {
        mode = "issueQuestion"; issueUnclear = true;
        linkIssue();
        when(issues.comment(any(), eq(7), anyString())).thenReturn(100L);
        engine.run(task);
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(store.find("42").orElseThrow(), "用 Chrome 重現", "u", jobs::add);
        assertThat(store.flow("42").orElseThrow().githubIssue.awaitingReply).isFalse();
        verify(issues, never()).comments(any(), anyInt());
    }

    @Test void issueClarificationStopsAtTheConfiguredRounds() throws Exception {
        mode = "issueQuestion"; issueUnclear = true;
        linkIssue();
        FlowRun flow = store.flow("42").orElseThrow(); flow.githubIssue.clarifyRounds = 3; store.saveFlow("42", flow);
        engine.run(task);
        verify(issues, never()).comment(any(), anyInt(), anyString());
        verify(slack).post(any(), eq("c"), eq("t"), contains("上限"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().githubIssue.awaitingReply).isFalse();
    }

    @Test void mergedPullRequestClosesTheSourceIssueAndPrReferencesIt() throws Exception {
        linkIssue();
        publishedWithTrackingOnly();
        verify(publisher).publish(eq("42"), any(), contains("Refs test/example#7"), eq("feature/task42"));
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", true, null, "", "feature/task42", "head1", "main"));
        engine.checkPullRequest(store.find("42").orElseThrow(), null, r -> {});
        verify(issues).comment(eq(ISSUE_REPO), eq(7), contains(PR_URL));
        verify(issues).close(ISSUE_REPO, 7);
        assertThat(store.flow("42").orElseThrow().githubIssue.closed).isTrue();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
    }

    @Test void closedUnmergedPullRequestLeavesTheIssueOpen() throws Exception {
        linkIssue();
        publishedWithTrackingOnly();
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", false, null, "", "feature/task42", "head1", "main"));
        engine.checkPullRequest(store.find("42").orElseThrow(), null, r -> {});
        verify(issues, never()).close(any(), anyInt());
    }

    /** 只開 AI_TEAM_PR_TRACKING、未開衝突同步（dynamic-api 的情況）：合併仍要結案；關閉未合併保留工作區。 */
    private void publishedWithTrackingOnly() throws Exception {
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", PR_URL, 1));
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.getFirst().run();
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        when(props.pullRequestTracking()).thenReturn(true);
        clearInvocations(workspace);
    }

    @Test void trackingWithoutConflictSyncCompletesMergedPullRequestAndDeletesWorkspace() throws Exception {
        publishedWithTrackingOnly();
        List<Runnable> jobs = new ArrayList<>();
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "open", false, false, "dirty", "feature/task42", "head1", "main"));
        engine.checkPullRequest(task, null, jobs::add);
        // 開著但衝突：沒開衝突同步就不處理、不發言。
        assertThat(jobs).isEmpty();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
        verify(workspace, never()).mergeBase(any(), any(), any(), any());

        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", true, null, "", "feature/task42", "head1", "main"));
        engine.checkPullRequest(task, null, jobs::add);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        verify(workspace).discard("42");
        assertThat(store.flow("42").orElseThrow().pullRequestClosed).isTrue();
    }

    @Test void closedUnmergedPullRequestStopsTrackingButKeepsWorkspace() throws Exception {
        publishedWithTrackingOnly();
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", false, null, "", "feature/task42", "head1", "main"));
        List<Runnable> jobs = new ArrayList<>();
        engine.checkPullRequest(task, null, jobs::add);
        engine.checkPullRequest(store.find("42").orElseThrow(), null, jobs::add);
        engine.checkPullRequest(store.find("42").orElseThrow(), null, jobs::add);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(store.flow("42").orElseThrow().pullRequestClosed).isTrue();
        verify(workspace, never()).discard(any());
        // 第一次查到關閉，第二次是本程序內唯一一次補查，第三次不再呼叫 GitHub。
        verify(publisher, times(2)).status(PR_URL);
    }

    @Test void previouslyMarkedClosedButMergedPullRequestIsCompletedOnRecheck() throws Exception {
        // 舊版偵測到合併只設 pullRequestClosed，任務停在 PR_CREATED（2026-11-06 dynamic-api 六個任務）。
        publishedWithTrackingOnly();
        FlowRun flow = store.flow("42").orElseThrow(); flow.pullRequestClosed = true; store.saveFlow("42", flow);
        when(publisher.status(PR_URL)).thenReturn(new PullRequestPublisher.PullRequestState(1, "closed", true, null, "", "feature/task42", "head1", "main"));
        engine.checkPullRequest(task, null, new ArrayList<>()::add);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
        verify(workspace).discard("42");
    }

    @Test void changedHeadAfterApprovalNeverPublishes() throws Exception {
        engine.run(task); when(workspace.headSha("42")).thenReturn("changed");
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.get(0).run();
        verifyNoInteractions(publisher); assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    @Test void approvalCarriesTaskIdentityForActualQueueNotifications() throws Exception {
        // #1019：核准後排在 #1018 後面，Slack 沒有任何訊息，使用者以為按鈕沒作用。
        engine.run(task);
        var busy = new Task("7", "c", "t7", "u", "別的任務"); busy.state(Task.State.STAGE_RUNNING); store.save(busy);
        var queued = new Task("8", "c", "t8", "u", "排隊任務"); queued.state(Task.State.QUEUED); store.save(queued);
        var waiting = new Task("9", "c", "t9", "u", "等人任務"); waiting.state(Task.State.AWAIT_HUMAN); store.save(waiting);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/1", 1));
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("排隊狀況與開始執行會另行通知"));
        assertThat(jobs.getFirst()).isInstanceOf(com.zipe.aiteam.task.TaskOrchestrator.QueuedTask.class);
        assertThat(((com.zipe.aiteam.task.TaskOrchestrator.QueuedTask) jobs.getFirst()).task().id()).isEqualTo("42");
        jobs.get(0).run();
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
    }
    @Test void approvalDoesNotClaimExecutionBeforeQueueDispatch() throws Exception {
        engine.run(task);
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add);
        verify(slack).post(any(), eq("c"), eq("t"), contains("將安排推分支、開 PR"));
        verify(slack, never()).post(any(), any(), any(), argThat((String t) -> t.startsWith("輪到任務")));
    }
    @Test void onlyWhitelistedHumanCanPublishAndDoubleClickIsAtomic() throws Exception {
        engine.run(task); List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "stranger", jobs::add); assertThat(jobs).isEmpty();
        engine.approve(task, "u", jobs::add); engine.approve(task, "u", jobs::add); assertThat(jobs).hasSize(1);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42"))).thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/1", 1));
        jobs.get(0).run(); verify(publisher).publish(eq("42"), any(), any(), eq("feature/task42"));
        assertThat(task.state()).isEqualTo(Task.State.PR_CREATED);
        assertThat(store.flow("42").orElseThrow().prUrl).isEqualTo("https://example.test/pr/1");
        assertThat(store.findUnfinished()).isEmpty();
    }
    @Test void limitedScopeIndexBypassStopsBeforeReview() throws Exception {
        when(workspace.auditPaths(eq("42"), anyString())).thenReturn(List.of("src/email.ts")); engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN); assertThat(calls).doesNotContain("review:security_auditor"); verifyNoInteractions(publisher);
    }
    @Test void restartUsesPersistedDefinitionEvenIfRoleRemovedFromCurrentConfig() {
        mode = "quota"; engine.run(task);
        FlowRun saved = store.flow("42").orElseThrow();
        assertThat(saved.snapshot.definition().roles()).containsKey("security_auditor");
        when(catalog.enabled()).thenReturn(false); when(catalog.snapshot()).thenThrow(new AssertionError("舊任務不能改用新配置"));
        task.state(Task.State.STAGE_RUNNING); store.save(task); engine.recover(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().snapshot.definition().roles()).containsKey("security_auditor");
    }
    @Test void independentFailureStopsBeforeReviewerAndPublication() throws Exception {
        doThrow(new IllegalStateException("exit=1; check-0.log")).when(verifier).verify(any(), any());
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).doesNotContain("review:security_auditor"); verifyNoInteractions(publisher);
    }
    @Test void autonomousFailureLetsCoordinatorChooseReverificationWithEvidence() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).putObject("autonomy").put("autonomousResolution", true);
        flow.snapshot = new TeamDefinition.Snapshot("resolution", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        mode = "retryCheck";
        doThrow(new IndependentVerifier.CheckFailed(List.of("custom-check"), 1, "/runs/failure", "temporary outage"))
                .doAnswer(c -> {
                    FlowRun current = c.getArgument(1);
                    assertThat(current.blockedFindings.get("verification").path("argv").get(0).asText()).isEqualTo("custom-check");
                    return new IndependentVerifier.Receipt(workspaceHead, current.baselineRevision,
                            current.snapshot.revision(), "start", "end", List.of(
                                    new IndependentVerifier.CommandResult(List.of("custom-check"), 0, "check.log", "digest")));
                }).when(verifier).verify(any(), any());

        engine.run(task);

        var trace = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(audit).record(eq("42"), eq("system"), eq(BranchRetirement.AGENT), trace.capture());
        verify(audit).record("42", "system", BranchRetirement.DECIDED, trace.getValue());
        verify(audit).record("42", "system", BranchRetirement.VERIFIED, trace.getValue());
        assertThat(calls).containsSubsequence("implementation:builder", "triage:coordinator", "verification:tester");
        assertThat(java.util.Collections.frequency(calls, "implementation:builder")).isOne();
        verify(verifier, times(2)).verify(any(), any());
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verifyNoInteractions(publisher);
    }

    @Test void failedCodeCheckGoesBackToTheImplementerInsteadOfStopping() throws Exception {
        var failure = new IndependentVerifier.CheckFailed(List.of("npm", "test"), 1, "/runs/check-0.log",
                "[ERROR]   MailTimeoutTest.boundsElapsed:142");
        doThrow(failure).doAnswer(c -> {
            FlowRun f = c.getArgument(1);
            return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
        }).when(verifier).verify(any(), any());

        engine.run(task);

        verify(audit).record(eq("42"), eq("system"), eq(BranchRetirement.LEGACY), anyString());
        // 舊配置仍由實作角色處理：系統自己交回去修，修好後重驗，全程不需要人轉達。
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(calls).endsWith("verification:tester", "review:security_auditor");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(verifier, times(2)).verify(any(), any());
        var saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.blockedFindings).doesNotContainKey("verification");
        assertThat(saved.context).contains("MailTimeoutTest.boundsElapsed:142");
        // #1001：舊文字斷言「不是環境問題」，配置的測試依賴不存在的路徑時實作只能硬回 SUCCESS 或被誤導。
        assertThat(saved.context).doesNotContain("不是環境問題").contains("BLOCKED", "verify_passed 填 false", "記為無法核實");
        verify(slack).post(any(), any(), any(), contains("已自動交回"));
        verifyNoInteractions(publisher);
    }
    @Test void claimedSuccessWithFailedOperationNeverReachesIndependentVerification() throws Exception {
        // #1001：實作自陳成功，但 CLI 紀錄裡配置的測試結束碼 1；以前會先跑 16 分鐘注定失敗的獨立驗證。
        when(executor.lastCommandRuns("42")).thenAnswer(c -> calls.stream().filter("implementation:builder"::equals).count() == 1
                ? List.of(new com.zipe.aiteam.runtime.CommandRuns.CommandRun("npm test", 1))
                : List.of(new com.zipe.aiteam.runtime.CommandRuns.CommandRun("npm test", 0)));

        engine.run(task);

        assertThat(calls).containsSubsequence("implementation:builder", "triage:coordinator").doesNotContain("verification:tester");
        verify(verifier, never()).verify(any(), any());
        assertThat(store.flow("42").orElseThrow().receipts).doesNotContainKey("implementation");
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_REJECTED), contains("npm test，結束碼 1"));
        assertThat(store.flow("42").orElseThrow().context).contains("系統核對指令紀錄");
    }
    /** 獨立驗證第一次失敗，讓實作節點跑第二輪（工作區已存在）。 */
    private void implementationRunsTwice() throws Exception {
        doThrow(new IndependentVerifier.CheckFailed(List.of(FileComparison.OPERATION), 1, "/runs/files.json", "README.md 被誤改"))
                .doAnswer(c -> {
                    FlowRun f = c.getArgument(1);
                    return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
                }).when(verifier).verify(any(), any());
    }
    @Test void implementationMergesTheLatestBaseBeforeEachLaterRound() throws Exception {
        implementationRunsTwice();
        when(workspace.baseSha("42")).thenReturn("head1");
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq("head1"))).thenAnswer(c -> {
            workspaceHead = "synced"; return new WorkspaceManager.BaseMerge(SYNC_BASE, List.of(), false); });

        engine.run(task);

        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        // 剛建好的工作區不重複同步；第二輪動手前才合併，之後的節點基準沒有再前進。
        verify(workspace, times(1)).mergeBase(eq("42"), any(), eq("main"), eq("head1"));
        FlowRun saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.comparisonBase).isEqualTo(SYNC_BASE);
        assertThat(saved.context).contains("動手前已同步最新基準").contains(SYNC_BASE);
        assertThat(saved.baseSync).isNull();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void baseConflictBeforeARoundIsResolvedByThatRoundAndCheckedBySystem() throws Exception {
        implementationRunsTwice();
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq("head1"))).thenAnswer(c -> new WorkspaceManager.BaseMerge(SYNC_BASE, List.of("README.md"), false));
        // 角色完成合併 commit 後 HEAD 已包含基準，下一個實作節點不會再有東西要合併。
        when(workspace.syncProblem("42", "head1", SYNC_BASE, List.of("README.md"))).thenAnswer(c -> { workspaceHead = "resolved"; return null; });

        engine.run(task);

        verify(workspace, times(1)).mergeBase(eq("42"), any(), eq("main"), eq("head1"));
        verify(workspace).finishMerge(eq("42"), eq(List.of("README.md")), contains("動手前同步"));
        verify(workspace).syncProblem("42", "head1", SYNC_BASE, List.of("README.md"));
        verify(slack, never()).post(any(), eq("c"), eq("t"), contains("動手前已同步最新的 main，有衝突：README.md"));
        FlowRun saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.context).contains("動手前同步最新基準，有衝突").contains("README.md");
        assertThat(saved.comparisonBase).isNotEqualTo(SYNC_BASE);   // 比較起點不是工作區記錄的基準（例如承接任務）時不改
        assertThat(saved.baseSync).isNull();
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void unresolvedBaseConflictBlocksTheRoundAndIsNeverMergedAgain() throws Exception {
        implementationRunsTwice();
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq("head1")))
                .thenAnswer(c -> new WorkspaceManager.BaseMerge(SYNC_BASE, List.of("README.md"), false));
        when(workspace.syncProblem(any(), any(), any(), any())).thenReturn("衝突檔仍有衝突標記：README.md");

        engine.run(task);

        verify(workspace, times(1)).mergeBase(eq("42"), any(), eq("main"), eq("head1"));
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_REJECTED), contains("動手前同步最新基準的合併核對未通過"));
        FlowRun saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.context).contains("系統核對合併結果");
        assertThat(saved.baseSync).isNotNull();
        assertThat(task.state()).isNotEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void failedBaseSyncDoesNotStopTheRoundButTellsTheRole() throws Exception {
        implementationRunsTwice();
        when(workspace.mergeBase(eq("42"), any(), eq("main"), eq("head1")))
                .thenThrow(new WorkspaceManager.WorkspaceException("git 失敗（結束碼 128）：git fetch"));

        engine.run(task);

        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        verify(workspace, atLeastOnce()).abortMerge("42");
        assertThat(store.flow(task.id()).orElseThrow().context).contains("這一輪沒有同步最新基準").contains("git fetch");
        verify(audit, atLeastOnce()).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_ERROR), contains("動手前同步最新的 main 失敗"));
    }
    @Test void changedProtectedOldFileReturnsToImplementationWithoutChangingRequirementsOrBaseline() throws Exception {
        doThrow(new IndependentVerifier.CheckFailed(List.of(FileComparison.OPERATION), 1, "/runs/files.json", "README.md 被誤改"))
                .doAnswer(c -> {
                    FlowRun f = c.getArgument(1);
                    return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
                }).when(verifier).verify(any(), any());
        engine.run(task);
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(2);
        assertThat(calls.stream().filter(s -> s.startsWith("intake:"))).hasSize(1);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        FlowRun saved = store.flow(task.id()).orElseThrow();
        assertThat(saved.comparisonBase).isNotBlank();
        assertThat(saved.context).contains("README.md 被誤改", FileComparison.OPERATION, "/runs/files.json");
        assertThat(saved.baselineHistory).isEmpty();
        verifyNoInteractions(publisher);
    }
    @Test void interruptStopsOnlyThisRoundAndResumeContinuesTheSameSession() throws Exception {
        List<String> stopped = new ArrayList<>();
        engine.unitStopper = id -> { stopped.add(id); return true; };
        mode = "interrupt";

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(stopped).containsExactly("42");
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.node).isEqualTo("implementation");
        assertThat(flow.activeNode).isEqualTo("implementation");
        assertThat(flow.visits.get("implementation")).isEqualTo(1);
        assertThat(flow.systemRetries).doesNotContainKey("implementation");
        assertThat(calls.stream().filter(s -> s.startsWith("implementation:"))).containsExactly("implementation:builder");
        verify(audit, never()).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_ERROR), anyString());
        verify(slack).post(any(), eq("c"), eq("t"), contains("已依 <@u> 的要求中斷「實作」"), any());

        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "續跑", "u", jobs::add); jobs.forEach(Runnable::run);

        assertThat(resumed).startsWith("implementation:kept-session");
        assertThat(store.flow("42").orElseThrow().visits.get("implementation")).isEqualTo(1);
    }
    /** #1072 實機：按「繼續執行」接回原 session（不計次）時被拒答，也要自動開新對話，不是直接停給人。 */
    @Test void refusalAfterResumingTheOriginalSessionRetriesInANewSession() throws Exception {
        engine.unitStopper = id -> true;
        mode = "interrupt";
        engine.run(task);
        mode = "resumeRefusalOnce";

        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "續跑", "u", jobs::add); jobs.forEach(Runnable::run);

        assertThat(resumed).containsExactly("implementation:kept-session");
        assertThat(calls.stream().filter(s -> s.startsWith("implementation:")).count()).isEqualTo(3);
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow("42").orElseThrow().visits.get("implementation")).isEqualTo(1);
        verify(slack, never()).post(any(), any(), any(), contains("系統已開新對話重試，這一步不需要你處理"));
    }
    @Test void interruptedVerificationIsNotSentBackToTheImplementer() throws Exception {
        engine.unitStopper = id -> true;
        doAnswer(c -> {
            engine.interrupt(c.getArgument(0), "u");
            throw new IndependentVerifier.CheckFailed(List.of("npm", "test"), 143, "/runs/check-0.log", "Terminated");
        }).when(verifier).verify(any(), any());

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls.stream().filter("implementation:builder"::equals)).hasSize(1);
        verify(slack, never()).post(any(), any(), any(), contains("已自動交回"));
        verify(verifier, times(1)).verify(any(), any());
    }
    @Test void interruptIsIgnoredWhenNothingIsRunning() throws Exception {
        List<String> stopped = new ArrayList<>();
        engine.unitStopper = id -> { stopped.add(id); return true; };

        engine.interrupt(task, "u");

        assertThat(stopped).isEmpty();
        verify(slack).post(any(), eq("c"), eq("t"), contains("目前沒有正在執行的一輪"));
        engine.run(task);
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
    }
    @Test void runtimeFailureIsExplainedInPlainWordsInsteadOfAnExceptionDump() throws Exception {
        when(explainer.explain(any(), any(), any(), any(), any())).thenReturn("*發生了什麼*\nagent 在限定的步數內沒做完這一步。");
        doThrow(new AgentRuntime.RuntimeExecutionException("已確認：Claude Code 回報 error_max_turns，結束碼 1"))
                .when(executor).execute(any(), any(), any());

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, atLeastOnce()).post(any(), eq("c"), eq("t"), text.capture(), any());
        assertThat(text.getAllValues()).anySatisfy(t -> assertThat(t)
                .contains("agent 在限定的步數內沒做完這一步").doesNotContain("RuntimeExecutionException"));
        // 說明只能引用這次停止訊息真的會提供的選項。
        verify(explainer).explain(eq(task), contains("需求整理"), any(AgentRuntime.RuntimeExecutionException.class),
                argThat(options -> options != null && options.stream().anyMatch(o -> o.startsWith("告訴它還缺什麼："))), any());
    }
    @Test void resultReturnedAfterAnInterruptIsNotUsed() throws Exception {
        // #1019：Codex 被停下時以結束碼 0 交出開頭一句「我會先核對…」，被當成正式計畫而顯示「沒有情境」。
        // 無法分辨剛好做完或被截斷，一律不採用，停在原節點並明講是依要求中斷。
        engine.unitStopper = id -> true;
        mode = "interruptAfter";

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).last().isEqualTo("implementation:builder");
        var flow = store.flow("42").orElseThrow();
        assertThat(flow.receipts).doesNotContainKey("implementation");
        assertThat(flow.node).isEqualTo("implementation");
        assertThat(flow.activeNode).isEqualTo("implementation");
        verify(slack).post(any(), eq("c"), eq("t"), contains("已依 <@u> 的要求中斷「實作」"), any());
    }
    @Test void interruptDuringASuccessfulIndependentCheckKeepsTheReceiptButDoesNotStartTheTester() throws Exception {
        engine.unitStopper = id -> true;
        doAnswer(c -> {
            engine.interrupt(c.getArgument(0), "u");
            FlowRun f = c.getArgument(1);
            return new IndependentVerifier.Receipt(workspaceHead, f.baselineRevision, f.snapshot.revision(), "start", "end", List.of());
        }).when(verifier).verify(any(), any());

        engine.run(task);

        assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls).noneMatch(c -> c.startsWith("verification:"));
        assertThat(store.flow("42").orElseThrow().independentEvidence).isNotNull();
    }
    @Test void requirementChangeSupersedesPendingScriptReviewWithoutReassigningImplementation() throws Exception {
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        definition.withObject("/nodes/implementation").put("scope", "WORKSPACE").put("workspace", true).put("gate", "IMPLEMENTATION").put("kind", "AGENT");
        definition.withObject("/nodes/intake").put("blocked","triage");
        definition.withObject("/nodes/triage/routes").put("implementation","implementation");
        flow.snapshot = new TeamDefinition.Snapshot("with-owner", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        assertThat(FlowEngine.implementationOwner(flow, flow.snapshot.definition().nodes().get("intake"))).isEqualTo("implementation");
        flow.node = "implementation"; flow.activeNode = null; flow.baselineRevision = "baseline-1";
        flow.pendingScriptPin = new ScriptPinChange.Pending("check", "qa/check.sh", "old", "new", workspaceHead);
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(task, "核准需求變更 改用獨立查核", "u", jobs::add);
        var changed = store.flow(task.id()).orElseThrow();
        assertThat(jobs).hasSize(1);
        assertThat(changed.node).isEqualTo("intake");
        assertThat(changed.changeAuthorized).isTrue();
        assertThat(changed.pendingScriptPin).isNull();
        assertThat(changed.context).doesNotContain("未核准新版驗收腳本");
        verifyNoInteractions(publisher);
    }

    @Test void requirementOwnerCanStartARequirementChangeWhileStoppedAtThePlan() {
        // #1019：需求裡有一條測不了的流程要求（REQ-016），計畫受阻直接停給人；沒有 PM 提議時舊版沒有任何路可以改需求。
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "plan"; flow.activeNode = null; flow.baselineRevision = "baseline-1";
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "核准需求變更 移除 REQ-016：版本追溯由系統負責，不是產品需求", "someone-else", jobs::add);
        assertThat(jobs).isEmpty();

        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        engine.resume(task, "核准需求變更 移除 REQ-016：版本追溯由系統負責，不是產品需求", "someone-else", jobs::add);
        assertThat(jobs).isEmpty();
        verify(slack).post(any(), eq("c"), eq("t"), contains("只有這個任務的需求負責人"));

        engine.resume(task, "核准需求變更 移除 REQ-016：版本追溯由系統負責，不是產品需求", "u", jobs::add);

        var changed = store.flow(task.id()).orElseThrow();
        assertThat(jobs).hasSize(1);
        assertThat(changed.node).isEqualTo("intake");
        assertThat(changed.changeAuthorized).isTrue();
        assertThat(changed.changeTarget).isNull();
        assertThat(changed.context).contains("移除 REQ-016");
        verify(audit).record(eq("42"), eq("u"), eq(AuditLog.ACTION_STATE), contains("核准需求變更"));
    }
    @Test void versionedRequirementApprovalQueuesOnceAndRejectsAnOlderCard() throws Exception {
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "triage";
        flow.changeTarget = "intake";
        flow.baselineRevision = "baseline-1";
        flow.blockedFindings.put("triage", new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"human_decision":{"headline":"調整驗收方式","question":"改成分開驗證嗎？",
                "options":[{"label":"分開驗證","consequence":"同一版本的四項檢查皆須通過","action":"decide"}]}}
                """));
        String old = HumanOptions.decisionOptions(flow).getFirst().command();
        flow.baselineRevision = "baseline-2";
        String current = HumanOptions.decisionOptions(flow).getFirst().command();
        store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();

        when(props.allowedUsers()).thenReturn(Set.of("u", "someone-else"));
        engine.resume(task, current, "someone-else", jobs::add);
        engine.resume(task, old, "u", jobs::add);
        assertThat(jobs).isEmpty();
        engine.resume(task, current, "u", jobs::add);
        engine.resume(store.find(task.id()).orElseThrow(), current, "u", jobs::add);

        assertThat(jobs).hasSize(1);
        var changed = store.flow(task.id()).orElseThrow();
        assertThat(changed.node).isEqualTo("intake");
        assertThat(changed.changeAuthorized).isTrue();
        verifyNoInteractions(publisher);
    }

    @Test void requirementChangeBeforeAnyBaselineIsExplainedInsteadOfQueued() {
        task.state(Task.State.AWAIT_HUMAN); store.save(task);
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "plan"; flow.baselineRevision = null; store.saveFlow(task.id(), flow);
        List<Runnable> jobs = new ArrayList<>();

        engine.resume(task, "核准需求變更 移除 R1", "u", jobs::add);

        assertThat(jobs).isEmpty();
        assertThat(store.flow(task.id()).orElseThrow().node).isEqualTo("plan");
        verify(slack).post(any(), eq("c"), eq("t"), contains("還沒有確定的需求清單"));
    }
    @Test void newConfigurationSendsABlockedTestPlanToTriageFirst() {
        for (String team : List.of("teams/maven-library.json", "teams/node-web.json")) {
            var definition = assertDoesNotThrowLoad(team);
            definition.nodes().forEach((id, node) -> {
                if (node.gate() == TeamDefinition.Gate.TEST_PLAN) assertThat(node.blocked()).as(team + " " + id).isEqualTo("triage");
            });
        }
    }
    private TeamDefinition assertDoesNotThrowLoad(String team) {
        try { return TeamCatalog.load(Path.of(team), key -> tmp.resolve("repo").toString()).definition(); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    /** 在任務快照加一個釘選 bash 腳本（驗收節點執行），回傳原釘選值。 */
    private String pinVerificationScript() throws Exception {
        var flow = store.flow(task.id()).orElseThrow();
        String pinned = "a".repeat(64);
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ObjectNode project = (ObjectNode) definition.path("project");
        project.withArray("requiredTools").add("bash");
        ((ObjectNode) project.path("operations")).set("pinned-check", mapper.readTree(
                "{\"nodes\":[\"verification\"],\"directory\":\".\",\"argv\":[\"bash\",\"qa/check.sh\"],\"writes\":[],\"scriptSha256\":\"" + pinned + "\"}"));
        var team = mapper.treeToValue(definition, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot(TeamCatalog.revision(team, flow.snapshot.repository(), flow.snapshot.assets()),
                team, flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
        return pinned;
    }
    @Test void changedPinnedScriptStopsForOwnerApprovalAndContinuesAfterOneClick() throws Exception {
        // #1071：驗收腳本依需求改版後，舊版丟一般例外、說明模型猜原因、只有「繼續執行」（必定再失敗）。
        String pinned = pinVerificationScript();
        String next = ScriptPinChange.sha256("echo new\n");
        when(workspace.readCommittedText(eq("42"), anyString(), eq("qa/check.sh"), eq(1_048_576))).thenReturn("echo new\n");
        when(props.allowedUsers()).thenReturn(Set.of("u", "v"));

        engine.run(task);

        var stopped = store.flow(task.id()).orElseThrow();
        assertThat(calls).doesNotContain("verification:tester");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(stopped.pendingScriptPin).isEqualTo(new ScriptPinChange.Pending("pinned-check", "qa/check.sh", pinned, next, workspaceHead));
        assertThat(stopped.visits.getOrDefault("verification", 0)).isZero();
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("需要你確認新版驗收腳本")
                && t.contains("核准新版驗收腳本") && !t.contains("繼續執行")), any());
        verify(explainer, never()).explain(any(), any(), any(), any(), any());

        List<Runnable> jobs = new ArrayList<>();
        Task waiting = store.find(task.id()).orElseThrow();
        engine.resume(waiting, "核准驗收腳本 pinned-check " + next + " " + workspaceHead, "v", jobs::add);
        engine.resume(waiting, "核准驗收腳本 pinned-check " + next + " other-head", "u", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().pendingScriptPin).isNotNull();
        assertThat(jobs).isEmpty();

        engine.resume(waiting, "核准驗收腳本 pinned-check " + next + " " + workspaceHead, "u", jobs::add);
        var approved = store.flow(task.id()).orElseThrow();
        assertThat(approved.pendingScriptPin).isNull();
        assertThat(approved.snapshot.definition().project().operations().get("pinned-check").scriptSha256()).isEqualTo(next);
        assertThat(approved.taskPins).containsEntry("pinned-check", stopped.pendingScriptPin);
        verify(catalog, never()).definitionFile();
        verify(catalog, never()).reload(anyString());
        assertThat(approved.migrationHistory).hasSize(1);
        verify(slack).post(any(), any(), any(), contains("已核准新版驗收腳本"));
        assertThat(jobs).hasSize(1);

        jobs.getFirst().run();
        assertThat(calls).contains("verification:tester");
    }
    void enableScriptPinReview() throws Exception {
        enableAutonomy();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project").path("autonomy")).put("scriptPinReview", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }
    /** 每次實作都改出不同版本的驗收腳本。 */
    void scriptChangesOnEveryImplementation() throws Exception {
        when(workspace.readCommittedText(eq("42"), anyString(), eq("qa/check.sh"), eq(1_048_576))).thenAnswer(c ->
                "echo v" + calls.stream().filter("implementation:builder"::equals).count() + "\n");
    }

    /** #1073：驗收腳本第一版斷言太弱，核准跑完才被發現、又核准一次。開啟預審後，缺口在送負責人前就交回實作。 */
    @Test void pinReviewSendsGapsBackToImplementationThenStopsForTheOwnerWithItsSummary() throws Exception {
        pinVerificationScript(); enableScriptPinReview(); scriptChangesOnEveryImplementation(); mode = "pinGapsOnce";

        engine.run(task);

        var stopped = store.flow(task.id()).orElseThrow();
        assertThat(pinReviews).containsExactly(ScriptPinChange.sha256("echo v1\n"), ScriptPinChange.sha256("echo v2\n"));
        assertThat(calls.stream().filter("implementation:builder"::equals).count()).isEqualTo(2);
        assertThat(calls).doesNotContain("verification:tester");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(stopped.pendingScriptPin.actual()).isEqualTo(ScriptPinChange.sha256("echo v2\n"));
        assertThat(stopped.systemRetries).containsEntry(ScriptPinReview.RETRY, 1);
        assertThat(stopped.visits.getOrDefault("verification", 0)).isZero();
        assertThat(stopped.visits.getOrDefault("plan", 0)).isEqualTo(1);
        assertThat(store.checkpoint(task.id()).map(Checkpoint::role).orElse("")).isNotEqualTo("plan");
        verify(slack).post(any(), any(), any(), contains("已交回實作修改"));
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("需要你確認新版驗收腳本")
                && t.contains("agent 預審") && t.contains("不是核准")), any());

        // 核准後記下核准點；下一次改版的差異從這裡算起。
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(store.find(task.id()).orElseThrow(), ScriptPinChange.approveCommand(stopped.pendingScriptPin), "u", jobs::add);
        assertThat(store.flow(task.id()).orElseThrow().approvedPinHeads).containsEntry("pinned-check", workspaceHead);
    }
    @Test void pinReviewThatKeepsFindingGapsStopsForTheOwnerAfterTheLimit() throws Exception {
        pinVerificationScript(); enableScriptPinReview(); scriptChangesOnEveryImplementation(); mode = "pinGapsAlways";

        engine.run(task);

        assertThat(pinReviews).hasSize(ScriptPinReview.MAX_SEND_BACKS + 1);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("需要你確認新版驗收腳本")
                && t.contains("仍有缺口（已退回修改 " + ScriptPinReview.MAX_SEND_BACKS + " 次）")), any());
    }
    @Test void failedPinReviewFallsBackToTheOwnerAndTheSameVersionIsNotReviewedTwice() throws Exception {
        pinVerificationScript(); enableScriptPinReview(); mode = "pinReviewError";
        when(workspace.readCommittedText(eq("42"), anyString(), eq("qa/check.sh"), eq(1_048_576))).thenReturn("echo new\n");

        engine.run(task);

        assertThat(pinReviews).hasSize(1);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(calls.stream().filter("implementation:builder"::equals).count()).isEqualTo(1);
        verify(slack, atLeastOnce()).post(any(), any(), any(), argThat((String t) -> t.contains("需要你確認新版驗收腳本")
                && !t.contains("agent 預審")), any());
        // 只按續跑：同一版本不重審，直接再停在核准卡。
        List<Runnable> jobs = new ArrayList<>();
        engine.resume(store.find(task.id()).orElseThrow(), "續跑", "u", jobs::add);
        jobs.forEach(Runnable::run);
        assertThat(pinReviews).hasSize(1);
    }
    @Test void missingPrerequisiteResultSendsTheFlowBackInsteadOfFailing() {
        // #1016／#1017：分流把流程送到驗收，實作的報告卻沒被採用；舊版每次都丟 IllegalStateException。
        var flow = store.flow(task.id()).orElseThrow();
        flow.node = "verification";
        store.saveFlow(task.id(), flow);

        engine.run(task);

        assertThat(calls.getFirst()).isNotEqualTo("verification:tester");
        assertThat(calls).endsWith("verification:tester", "review:security_auditor");
        assertThat(task.state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack, atLeastOnce()).post(any(), any(), any(), contains("系統自動退回"));
        verifyNoInteractions(publisher);
    }
    @Test void publishFailureStaysAwaitingPrApprovalWithOriginalReasonAndCanBeApprovedAgain() throws Exception {
        // #1015：token 沒設定導致開 PR 失敗後轉成 AWAIT_HUMAN，白話改寫又藏掉了原因，補好 token 也沒有按鈕可以再核准。
        engine.run(task);
        when(publisher.publish(eq("42"), any(), any(), eq("feature/task42")))
                .thenThrow(new PullRequestPublisher.PublishException("未設定 AI_TEAM_GITHUB_TOKEN，無法推分支或開 PR。請在 ~/ai-team/env.sh 加入該變數後重啟服務"))
                .thenReturn(new PullRequestPublisher.Result("feature/task42", "https://example.test/pr/2", 2));
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.removeFirst().run();

        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(slack, never()).post(any(), any(), any(), contains("未設定 AI_TEAM_GITHUB_TOKEN"), any());
        verify(slack).post(any(), any(), any(), contains("查核並排除原因後重新核准"), any());
        verify(explainer, never()).explain(any(), any(), any(), any(), any());

        engine.approve(store.find("42").orElseThrow(), "u", jobs::add); jobs.removeFirst().run();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.PR_CREATED);
    }
    @Test void stoppedAtApprovalCanReenterPrApprovalAfterEvidenceIsBack() throws Exception {
        engine.run(task); String head = workspace.headSha("42");
        when(workspace.headSha("42")).thenReturn("changed");
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.removeFirst().run();
        Task stopped = store.find("42").orElseThrow();
        assertThat(stopped.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(HumanOptions.options(stopped, store.flow("42").orElseThrow(), true, false, null, null))
                .extracting(HumanOptions.Option::label).contains("重新進入核准 PR").doesNotContain("繼續執行");

        when(workspace.headSha("42")).thenReturn(head); calls.clear();
        engine.resume(stopped, "續跑", "u", jobs::add); jobs.removeFirst().run();
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(calls).isEmpty(); verifyNoInteractions(publisher);
    }
    @Test void corruptedEvidenceAfterApprovalNeverPublishes() throws Exception {
        engine.run(task); when(verifier.blockingReason(any(), anyString())).thenReturn("log 雜湊不符");
        List<Runnable> jobs = new ArrayList<>(); engine.approve(task, "u", jobs::add); jobs.get(0).run();
        verifyNoInteractions(publisher); assertThat(task.state()).isEqualTo(Task.State.AWAIT_HUMAN);
    }
    /** #1055：需求變更核准後基準內容沒變、commit 也沒變，計畫與實作直接沿用，只重跑驗收與審查。 */
    @Test void unchangedBaselineAfterOwnerApprovalReusesPlanAndImplementation() {
        mode = "blocked"; engine.run(task); mode = "change";
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "需要重新確認需求", "u", jobs::add); jobs.removeFirst().run();
        calls.clear(); clearInvocations(audit);
        mode = "normal"; engine.resume(store.find("42").orElseThrow(), "核准需求變更 內容不變，只是確認", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls).containsExactly("intake:coordinator", "verification:tester", "review:security_auditor");
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("沿用節點 implementation 前次結果"));
        assertThat(store.flow("42").orElseThrow().priorReceipts).doesNotContainKeys("plan", "implementation", "frontend");
    }

    /** 計畫重訂後內容沒變：實作的輸入與 commit 都相同，不重跑實作。 */
    @Test void identicalReplanSkipsImplementationButNewCommitDoesNot() {
        mode = "blocked"; engine.run(task); mode = "replanSame"; calls.clear();
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "測試計畫缺漏", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls).containsExactly("triage:coordinator", "plan:tester", "verification:tester", "review:security_auditor");

        // 沿用要求同一個 commit：HEAD 改變就照常執行。
        var flow = store.flow("42").orElseThrow();
        ReceiptReuse.retire(flow, "implementation");
        TeamDefinition.Node implementation = flow.snapshot.definition().nodes().get("implementation");
        assertThat(ReceiptReuse.reusable(flow, "implementation", implementation, workspaceHead, true)).isNotNull();
        assertThat(ReceiptReuse.reusable(flow, "implementation", implementation, "other-head", true)).isNull();
        assertThat(ReceiptReuse.reusable(flow, "implementation", implementation, workspaceHead, false)).isNull();
        assertThat(ReceiptReuse.reusable(flow, "triage", flow.snapshot.definition().nodes().get("triage"), workspaceHead, true)).isNull();
    }

    /** #1072：前置報告只被節點閘門否決、現在重新通過且 commit 相同，系統自動恢復，不停給人按「恢復」。 */
    @Test void gateOnlyRejectedDependencyIsRestoredAutomaticallyButOtherRejectionsStillAskAHuman() throws Exception {
        engine.run(task);
        for (boolean gateOnly : List.of(true, false)) {
            calls.clear(); clearInvocations(audit);
            var flow = store.flow(task.id()).orElseThrow();
            flow.node = "verification"; flow.activeNode = null;
            flow.blockedFindings.put("frontend", flow.receipts.remove("frontend"));
            flow.receipts.remove("verification"); flow.blockedFindings.remove("verification");
            flow.attemptHeads.put("frontend", workspaceHead);
            if (gateOnly) flow.systemRetries.put("frontend" + ContractRecovery.GATE_ONLY, 1);
            else flow.systemRetries.remove("frontend" + ContractRecovery.GATE_ONLY);
            store.saveFlow(task.id(), flow);
            Task current = store.find(task.id()).orElseThrow();
            engine.run(current);
            if (gateOnly) {
                verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("自動恢復前置契約 frontend"));
                assertThat(calls).contains("verification:tester").doesNotContain("frontend:frontend");
            } else {
                assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
                assertThat(calls).isEmpty();
                // #1073：真人按「恢復」後，下一步確定會前進就直接續跑，不必再按「繼續執行」。
                List<Runnable> jobs = new ArrayList<>();
                engine.resume(store.find(task.id()).orElseThrow(), "核准恢復前置契約 frontend " + workspaceHead, "u", jobs::add);
                assertThat(jobs).hasSize(1); jobs.getFirst().run();
                verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("自動續跑"));
                assertThat(calls).contains("verification:tester").doesNotContain("frontend:frontend");
            }
        }
    }

    /** #1072：分流退回計畫後，計畫格式自動重送不可沿用退回前的舊計畫，否則分流要求的修正被吞掉。 */
    @Test void planFormatRetryAfterTriageRouteRerunsPlanInsteadOfReusingTheOldOne() throws Exception {
        enablePlanDeferral(); mode = "blocked"; engine.run(task); mode = "replanConflictOnce"; calls.clear(); clearInvocations(audit);
        List<Runnable> jobs = new ArrayList<>(); engine.resume(store.find("42").orElseThrow(), "測試計畫缺漏", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls).containsSubsequence("triage:coordinator", "plan:tester", "plan:tester");
        verify(audit, never()).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("沿用節點 plan 前次結果"));
    }

    void enableReviewCoverage() throws Exception {
        enableAutonomy();
        var flow = store.flow(task.id()).orElseThrow();
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project").path("autonomy")).put("reviewCoverage", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        store.saveFlow(task.id(), flow);
    }

    /** #1073：審查沒有逐項交代全部驗收項目時，同節點補齊重送一次，不經分流、不計次；仍漏就照原受阻路線。 */
    @Test void reviewThatSkipsAcceptanceItemsIsAskedToCompleteThemOnce() throws Exception {
        enableReviewCoverage(); mode = "coverageOnce"; workspaceHead = "a".repeat(40);
        engine.run(task);
        assertThat(calls).containsSubsequence("verification:tester", "review:security_auditor", "review:security_auditor")
                .doesNotContain("triage:coordinator");
        verify(audit).record(eq("42"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_RECOVERY), contains("逐項審查不完整"));
        assertThat(store.find("42").orElseThrow().state()).isEqualTo(Task.State.AWAIT_PR_APPROVAL);
        assertThat(store.flow("42").orElseThrow().receipts.get("review").path("_reviewed_head").asText()).isEqualTo(workspaceHead);
    }
    @Test void reviewThatKeepsSkippingAcceptanceItemsFollowsTheNormalBlockedRoute() throws Exception {
        enableReviewCoverage(); mode = "coverageNever";
        engine.run(task);
        assertThat(calls.stream().filter("review:security_auditor"::equals)).hasSize(2);
        assertThat(calls).contains("triage:coordinator");
    }

    @Test void planRepairRerunsImplementationAndVerification() {
        mode = "blocked"; engine.run(task); mode = "replan"; calls.clear();
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "測試計畫缺漏", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls).containsExactly("triage:coordinator", "plan:tester", "implementation:builder", "frontend:frontend", "verification:tester", "review:security_auditor");
    }
    @Test void baselineChangeRequiresExplicitOwnerApprovalAndKeepsHistory() {
        editBaseline = true;
        mode = "blocked"; engine.run(task); mode = "change";
        List<Runnable> jobs = new ArrayList<>(); engine.resume(task, "需要重新確認需求", "u", jobs::add); jobs.removeFirst().run();
        Task saved = store.find("42").orElseThrow();
        assertThat(saved.state()).isEqualTo(Task.State.AWAIT_HUMAN);
        assertThat(store.flow("42").orElseThrow().changeTarget).isEqualTo("intake");
        calls.clear(); engine.resume(saved, "好", "u", jobs::add); assertThat(jobs).isEmpty();
        engine.resume(saved, "核准需求變更 修正寄送驗收條件", "stranger", jobs::add); assertThat(jobs).isEmpty();
        mode = "normal"; engine.resume(saved, "核准需求變更 修正寄送驗收條件", "u", jobs::add); jobs.getFirst().run();
        assertThat(calls).containsExactly("intake:coordinator", "plan:tester", "implementation:builder", "frontend:frontend", "verification:tester", "review:security_auditor");
        assertThat(store.flow("42").orElseThrow().baselineHistory).hasSize(1);
    }

    /**
     * 交接通知在改成配置式引擎後整批漏掉了。這兩個測試釘住的是：
     * 換角色時要以「上一棒的身分」發言並 tag 下一棒，受阻退回時也一樣。
     */
    @Test void springHandoffKeepsAssignmentInternal() {
        when(slack.mention(any())).thenAnswer(c -> "@" + c.getArgument(0));
        engine.run(task);
        var texts = org.mockito.ArgumentCaptor.forClass(String.class);
        var roles = org.mockito.ArgumentCaptor.forClass(TeamDefinition.Role.class);
        verify(slack, atLeastOnce()).postConfigured(roles.capture(), any(), any(), texts.capture());
        assertThat(texts.getAllValues()).noneMatch(t -> t.contains("@ARCHITECT") || t.contains("換你接手"));
        assertThat(texts.getAllValues()).noneMatch(t -> t.contains("@INSPECTOR") || t.contains("工作區="));
        // 階段摘要由角色身分送出，交接不另外傳送。
        assertThat(roles.getAllValues()).extracting(TeamDefinition.Role::botTokenEnv).doesNotContainNull();
    }

    @Test void blockedHandoffOnlyNotifiesTheOwner() {
        mode = "blocked";
        when(slack.mention(any())).thenAnswer(c -> "@" + c.getArgument(0));
        engine.run(task);
        var texts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, never()).postConfigured(any(), any(), any(), contains("@COORDINATOR"));
        verify(slack, never()).postConfigured(any(), any(), any(), contains("工作區="));
        // 停下等人時要 tag 需求提出者，否則沒有人知道輪到自己
        var system = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(slack, atLeastOnce()).post(any(), any(), any(), system.capture());
        assertThat(system.getAllValues()).anyMatch(t -> t.contains("<@u>"));
    }

    @Test void adviceDoesNotProveDeniedAccess() throws Exception {
        var f=evidenceFixture();
        var json=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(f.snapshot);
        ((com.fasterxml.jackson.databind.node.ObjectNode)json.path("definition")).putObject("resources").put("enabled",true);
        f.snapshot=mapper.treeToValue(json,TeamDefinition.Snapshot.class);
        var r=mapper.createObjectNode().put("blocker","FAILED");
        r.putArray("resource_checks").addObject().put("node",f.node).put("operation","").put("basis","諮詢").put("remaining","待查");
        var ref=r.putArray("evidence").addObject().put("type","CONSULTATION").put("ref","ref");
        assertThat(com.zipe.aiteam.review.ResourcePolicy.formatProblem(f,r)).contains("evidence");
        f.consultations.add(new Consultation.Answer(f.node,0,1,0,"asker","tester","question","why","answer","high","source"));
        ref.put("ref", EvidencePlan.references(f).split("CONSULTATION ")[1].split(" ")[0]);
        assertThat(com.zipe.aiteam.review.ResourcePolicy.formatProblem(f,r)).isEmpty();
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(f,r,()->false)).isFalse();
        r.put("blocker","UNKNOWN");
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(f,r,()->false)).isFalse();
        r.put("blocker","POLICY");
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(f,r,()->true)).isFalse();
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(f,r,()->false)).isTrue();
        assertThat(com.zipe.aiteam.review.ResourcePolicy.catalog(f,null,"reader",(id,n)->List.of("reader")))
                .contains("資源查證","候選（僅靜態）","reader");
    }
}
