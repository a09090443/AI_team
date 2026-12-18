package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.DocumentImages;
import com.zipe.aiteam.review.RequirementReview;
import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.publish.PullRequestPublisher;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 配置式流程引擎。由既有中央 worker 呼叫，不另起可繞過排程的執行緒。 */
@Component
public class FlowEngine {
    static final Duration OWNER_CLOSE_UNDO_WINDOW = Duration.ofHours(5);
    private final TeamCatalog catalog;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;

    private final IndependentVerifier verifier;

    private final FlowNotices flowNotices;
    private final FlowCommands flowCommands;
    private final FlowPublication flowPublication;
    private final FlowWorkspace flowWorkspace;
    private final FlowSuccessors flowSuccessors;
    private final FlowReports flowReports;
    private final FlowVerification flowVerification;
    private final FlowRecovery flowRecovery;
    private final FlowDialogue flowDialogue;
    private final FlowServiceArtifacts flowServiceArtifacts;

    public FlowEngine(TeamCatalog catalog, AiTeamProperties props, TaskStore store, ConfiguredExecutor executor,
                      WorkspaceManager workspaces, SlackNotifier slack, AuditLog audit, PullRequestPublisher publisher,
                      IndependentVerifier verifier, ErrorExplainer explainer) {
        this.catalog = catalog; this.props = props; this.store = store; this.executor = executor;
        this.workspaces = workspaces; this.slack = slack; this.audit = audit;
        this.verifier = verifier;
        flowNotices = new FlowNotices(catalog, props, store, executor, workspaces, slack, audit, verifier, explainer);
        flowServiceArtifacts = new FlowServiceArtifacts(this, props, store, workspaces, slack, audit, flowNotices);
        flowDialogue = new FlowDialogue(this, catalog, props, store, executor, slack, audit, flowNotices, flowServiceArtifacts);
        flowWorkspace = new FlowWorkspace(this, props, store, executor, workspaces, slack, audit, flowNotices, flowDialogue);
        flowSuccessors = new FlowSuccessors(this, catalog, props, store, workspaces, slack, audit, flowNotices);
        flowPublication = new FlowPublication(this, catalog, props, store, workspaces, slack, audit, publisher, verifier, explainer, flowNotices);
        flowVerification = new FlowVerification(this, props, store, executor, workspaces, slack, audit, verifier, flowNotices, flowWorkspace);
        flowRecovery = new FlowRecovery(this, props, store, executor, workspaces, slack, audit, verifier, explainer, flowNotices, flowVerification, flowServiceArtifacts);
        flowReports = new FlowReports(this, catalog, props, store, executor, workspaces, slack, audit, flowNotices, flowPublication, flowWorkspace, flowRecovery, flowDialogue, flowServiceArtifacts);
        flowCommands = new FlowCommands(this, catalog, props, store, workspaces, slack, audit, flowNotices, flowPublication, flowSuccessors, flowReports);
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.zipe.aiteam.workspace.WorkspaceReclaimer reclaimer;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.zipe.aiteam.publish.GitHubIssues githubIssues;
    public boolean enabled() { return catalog.enabled(); }
    /** 目前載入的配置是否開啟 GitHub issue 接單（githubIssues）。 */
    public boolean githubIssuesEnabled() {
        try { return catalog.enabled() && catalog.snapshot().definition().githubIssues() != null; }
        catch (Exception e) { return false; }
    }
    /** 目前配置的本機主 repo（GitHub issue 指令用來找 owner/repo）。 */
    public String repository() { return catalog.snapshot().repository(); }
    /** 建任務當下記錄來源 issue；之後提問、續跑與關單都依這個連結。 */
    public void linkIssue(Task task, GitHubIssueFlow.Link link) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        flow.githubIssue = link;
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "任務來源為 GitHub issue " + link.label());
    }
    public boolean owns(String id) { return store.flow(id).isPresent(); }
    /** 目前載入的配置是否開放「頻道頂層 #編號 指令」導回原任務（project.autonomy.channelCommandRouting）。 */
    public boolean channelCommandRouting() {
        try { return catalog.enabled() && AutonomousRecovery.channelCommandRouting(catalog.snapshot().definition()); }
        catch (Exception e) { return false; }
    }
    public void prepare(Task task) {
        FlowRun flow = new FlowRun(catalog.snapshot()); flow.acceptanceOwner = task.requesterUserId();
        com.zipe.aiteam.publish.InternalDelivery.protectThread(flow,props.homePath(),task);
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), task.requesterUserId(), AuditLog.ACTION_STATE, "固定配置版本 " + catalog.snapshot().revision());
    }
    /**
     * 使用者在 Slack 要求中斷的任務 → 要求者。只放在記憶體：服務重啟時執行中的那一輪本來就會中斷。
     * 與「中止任務」不同，中斷只停這一輪，任務回到 AWAIT_HUMAN，工作區、次數與 session 都保留。
     */
    final Map<String, String> interruptRequests = new java.util.concurrent.ConcurrentHashMap<>();
    /** 測試替換用；正式環境停掉該任務的 systemd unit。 */
    java.util.function.Predicate<String> unitStopper = this::stopUnits;
    private boolean stopUnits(String taskId) { return com.zipe.aiteam.sandbox.TaskUnits.stop(props.unitPrefix(), taskId); }

    /** 只接受正在執行的一般流程任務；排隊、等人或角色對話都沒有「這一輪」可停。 */
    public void interrupt(Task task, String user) {
        Task current = store.find(task.id()).orElse(task);
        FlowRun flow = store.flow(task.id()).orElse(null);
        if (flow == null || flow.dialogue || !current.state().isRunning()) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "任務 #" + task.id() + " 目前沒有正在執行的一輪（狀態 " + current.state() + "），不需要中斷。");
            return;
        }
        if (interruptRequests.putIfAbsent(task.id(), user) != null) return;
        if (flow.workspaceReady) {
            try { new OperationJobs(props.homePath()).requestCancellation(task.id(),flow.node,workspaces.headSha(task.id())); }
            catch (Exception e) { audit.record(task.id(),user,AuditLog.ACTION_ERROR,"背景作業取消要求未保存："+Diagnostics.describe(e)); }
        }
        audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "要求中斷節點 " + flow.node + " 這一輪");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "⏸ <@" + user + "> 要求中斷任務 #" + task.id() + " 的「" + flow.node + "」這一輪，正在停止執行中的程序；"
                        + "停下後會貼出可用選項。任務不會被中止，工作區與未提交的修改都保留。");
        if (!unitStopper.test(task.id()))
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "⚠️ 停止執行單元的指令沒有成功結束；這一輪可能要等 agent 自己結束才會停下。若持續沒有停，請把任務 #" + task.id() + " 交給維護這套系統的人（例如 Claude Code）查核。");
    }
    /** 中斷已生效：交給人決定，不自動重試、不算系統失敗。回傳 true 表示已停下。 */
    boolean stopForInterrupt(Task task, FlowRun flow) {
        String user = interruptRequests.remove(task.id());
        if (user == null) return false;
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "依要求中斷，停在節點 " + flow.node);
        flowNotices.waitHuman(task, flow, "已依 <@" + user + "> 的要求中斷「" + FlowNotices.stepName(flow) + "」這一輪。"
                + "\n這一輪已計入的次數不會再重扣；工作區裡沒有提交的修改都還在，請先確認再繼續。");
        return true;
    }
    public void run(Task task) {
        // 中斷要求只對當下這一輪有效；任務若以其他方式先停下，不能留到下一次續跑才生效。
        try { runFlow(task); } finally { interruptRequests.remove(task.id()); }
    }
    String observeDraft(Task task, FlowRun flow, JsonNode report) {
        var receiptRoute = DynamicPlan.draftReceiptRoute(flow, report);
        if (receiptRoute == null) return null;
        String role = flow.snapshot.definition().project().dynamicPlan().observerRole();
        try {
            var result = executor.observeDraft(task, flow, report, receiptRoute);
            var verdict = result.structuredOutput();
            String decision = verdict == null ? "" : verdict.path("verdict").asText();
            String evidence = verdict == null ? "" : Diagnostics.safe(Diagnostics.clip(verdict.path("evidence").asText(), 2000));
            audit.record(task.id(), role, AuditLog.ACTION_STATE, "核准前工作圖審閱 "
                    + Traceability.digest(report) + "：" + decision + "；" + evidence);
            if ("DRIFTING".equals(decision) && !evidence.isBlank())
                return "核准前工作圖的收據分工偏離需求：" + evidence
                        + "。請總控選 plan，退回原 planner 依上述證據修正工作圖；沿用需求基準與既有權限。";
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                    "核准前工作圖語意審閱未完成；已執行結構檢查：" + Diagnostics.clip(e.getMessage(), 200));
        }
        return null;
    }

    /**
     * 對剛完成的動態工作項喚唯讀 AI 觀察者（{@link WorkObserver}）判是否偏離目標；回偏離原因或 null。
     * 用掉一次 budget；觀察者執行失敗視為無偏離（輔助性質，不擋工作）。偏離時由呼叫端把它當 block 走既有 blocked 路由。
     */
    String observeDrift(Task task, FlowRun flow, JsonNode report) {
        if (flow.workPlan == null) return null;
        try {
            WorkItem item = DynamicPlan.toWorkGraph(flow.workPlan).item(flow.node);
            if (item == null) return null; // 非計畫工作項（如 triage）不觀察
            var result = executor.observe(task, flow, item, report, flow.workPlan.path("final_goal").asText(""));
            flow.observerChecksUsed++;
            String drift = WorkObserver.driftReason(result.structuredOutput(), item);
            audit.record(task.id(), flow.observerRole, AuditLog.ACTION_STATE, "工作圖觀察者判定 " + flow.node + "："
                    + (drift == null ? "ALIGNED" : "DRIFTING") + "（已用 " + flow.observerChecksUsed + "／" + flow.observeDriftBudget + "）");
            if (drift != null) flow.context = FlowContext.append(flow.context, "工作圖觀察者：" + drift);
            return drift;
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "工作圖觀察者略過（執行失敗）：" + Diagnostics.clip(e.getMessage(), 200));
            return null;
        }
    }

    /** 系統派工檢查失敗沒有模型報告；循配置受阻路由，保留原次數上限。 */
    private StepResult<NodeExecution> routeRejectedInput(Task task, FlowRun flow, Node node, NodeAttempt attempt,
                                                         DispatchInput.Rejected rejected) throws Exception {
        flowWorkspace.auditScope(task, flow, node);
        attempt.countedNode = null; // 已計入拒絕，避免恢復其他節點的次數。
        String reason = rejected.getMessage();
        flow.lastBlockReason = reason;
        flow.blockedFindings.put(flow.node, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("source", "dispatch-input").put("status", "BLOCKED").put("summary", reason)
                .put("decisionFacts", FlowGates.decisionFacts(flow)));
        flow.context = FlowContext.append(flow.context, "系統派工輸入檢查失敗，未呼叫工作模型：" + reason
                + "。請依已有證據與既有權限處理，不得修改配置、補造核准或放寬權限。");
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED,
                reason + (rejected.evidence == null ? "" : "；輸入紀錄=" + rejected.evidence));
        flow.activeNode = null;
        task.continuation(null);
        String target = node.blocked();
        if (target == null || "human".equals(target) || target.equals(flow.node)) {
            store.saveFlow(task.id(), flow);
            flowNotices.waitHuman(task, flow, "派工前發現輸入不完整，未啟動工作模型：" + Diagnostics.clip(reason, 1200));
            return StepResult.stop();
        }
        transition(task, flow, node, target, true);
        return StepResult.recheck();
    }

    /** 一次記錄交接來源與目的地，讓分流者取得本次受阻證據。 */
    void transition(Task task, FlowRun flow, Node node, String next, boolean blocked) throws Exception {
        if (blocked && CentralDispatch.worker(flow, node)) flow.pendingDispatch = flow.node;
        flowNotices.handoff(task, flow, node, AgentDispatch.effective(flow, next), blocked);
        HandoffContext.recordTransition(flow, next);
        flow.node = next;
        store.saveFlow(task.id(), flow);
        if (flow.workGraphInstantiated) flowNotices.postWorkGraphProgress(task, flow);
    }

    private static void requireRuntimeResult(AgentRuntime.RuntimeResult result,String label) {
        if (result.isError()) throw new IllegalStateException(label + "runtime 回報 isError；診斷：" + result.diagnosticsLog());
    }

    /** 把本輪 runtime 的工具權限拒絕與指令失敗紀錄寫入稽核；指令失敗另附入 context（是否解除須後續查核）。 */
    private void auditToolActivity(Task task, FlowRun flow, Node node, AgentRuntime.RuntimeResult result) {
        if (result.permissionDenials() == null || !result.permissionDenials().isArray()) return;
        var failures = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        var denials = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        for (JsonNode event : result.permissionDenials()) {
            (ToolTrust.isCommandFailure(event) ? failures : denials).add(event);
        }
        if (!denials.isEmpty()) audit.record(task.id(), node.role(), AuditLog.ACTION_DENIED, Diagnostics.toolFailures(denials));
        if (!failures.isEmpty()) {
            String evidence = "節點 " + flow.node + " 的指令失敗紀錄（不代表權限拒絕；是否解除須查核）：\n"
                    + Diagnostics.toolFailures(failures);
            audit.record(task.id(), node.role(), AuditLog.ACTION_RUNTIME, evidence);
            flow.context = FlowContext.append(flow.context, evidence);
        }
    }

    /** 核准後重生快照並指向第一個工作項（路線 1）。重生的純計算在 {@link DynamicPlan#regenerate}；這裡只更新流程狀態與回報。 */
    private void instantiateWorkGraph(Task task, FlowRun flow, String plannerNode, JsonNode plan) throws Exception {
        String intakeId = requirementsNode(flow);
        // 重生後 dynamicPlan 會清空：先把觀察者需要的 budget、角色與計畫存進 flow（取自目前骨架的政策）。
        var policy = flow.snapshot.definition().project().dynamicPlan();
        flow.observeDriftBudget = policy.observeDriftBudget();
        flow.observerRole = policy.observerRole() == null
                ? flow.snapshot.definition().nodes().get(policy.planner()).role() : policy.observerRole();
        flow.workPlan = plan;
        var newSnapshot = DynamicPlan.regenerate(flow.snapshot.definition(), plan, Traceability.baseline(flow),
                flow.snapshot.repository(), flow.snapshot.assets(), intakeId);
        // 重生不是 TeamMigration（節點整組換成工作項）：不寫入 migrationHistory，否則受控遷移恢復會以為是配置漂移而比對失敗。
        RequirementReview.bindGraph(flow,newSnapshot.revision());
        flow.snapshot = newSnapshot;
        flow.workGraphInstantiated = true;
        String first = newSnapshot.definition().nodes().get(intakeId).next();
        flow.node = first; flow.activeNode = null;
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                "工作圖已核准並實例化：重生配置 revision=" + newSnapshot.revision() + "；工作項=" + newSnapshot.definition().nodes().keySet()
                        + "；接著執行 " + first);
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "任務 #" + task.id() + "：工作圖已核准，系統依計畫重生流程，接著執行「" + first + "」。");
    }
    /** RECHECK 從已更新的流程狀態重新選節點，包含正常轉移與同節點重送。 */
    enum StepAction { PROCEED, RECHECK, STOP }

    record StepResult<T>(StepAction action, T value) {
        static <T> StepResult<T> ready(T value) { return new StepResult<>(StepAction.PROCEED, value); }
        static <T> StepResult<T> recheck() { return new StepResult<>(StepAction.RECHECK, null); }
        static <T> StepResult<T> stop() { return new StepResult<>(StepAction.STOP, null); }
    }

    record NodeExecution(Node runner, AgentRuntime.RuntimeResult result, JsonNode report) {}

    record ReportDecision(JsonNode report, String block, String consultBlock, String issueBlock,
                                  String gateReason, boolean blockAudited, String coverage,
                                  JsonNode previousFinding, AgentDispatch.Assignment assignment,
                                  String handoffCorrection, WorkScheduler.Route route) {}

    record BlockedRoute(String next, boolean resend) {}

    /**
     * 本輪真正計入的節點與消耗的額度。續跑原 session 不另計次。
     * 保留到原本清除計次的位置，讓例外處理能在相同時機恢復額度。
     */
    static final class NodeAttempt {
        String countedNode;
        boolean usedRecovery;
        String usedRemediationHead;
        AutomaticHandoff.Claim usedAutomaticHandoff;

        void restore(FlowRun flow, boolean restoreRepeat) {
            if (countedNode == null) return;
            flow.visits.merge(countedNode, -1, Integer::sum);
            flow.transitions = Math.max(0, flow.transitions - 1);
            if (restoreRepeat) flow.repeats.merge(countedNode, -1, Integer::sum);
            if (usedRecovery) {
                flow.recoveryGrants.put(countedNode, flow.snapshot.revision());
                if (usedRemediationHead == null) flow.recoveryRevisions.remove(flow.snapshot.revision());
                else {
                    flow.remediationRecoveryGrants.put(countedNode, usedRemediationHead);
                    flow.remediationRecoveryKeys.remove(VerificationRecovery.remediationKey(flow, countedNode, usedRemediationHead));
                }
            }
            AutomaticHandoff.restore(flow, usedAutomaticHandoff);
        }
    }

    private void runFlow(Task task) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        normalizeHandoffHistory(task, flow);
        NodeAttempt attempt = new NodeAttempt();
        try {
            if (flowNotices.aborted(task)) return;
            if (task.statusMessageTs() == null) {
                task.statusMessageTs(slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                        TaskGoal.line(task, flow) + "\n配置流程 #" + task.id() + " 開始處理"));
                store.save(task);
            }
            while (!flowNotices.aborted(task)) {
                if (runFlowStep(task, flow, attempt) == StepAction.STOP) return;
            }
        } catch (Exception e) {
            flowRecovery.handleFlowFailure(task, flow, attempt, e);
        }
    }

    private void normalizeHandoffHistory(Task task, FlowRun flow) {
        AutomaticHandoff.Normalization normalization = AutomaticHandoff.normalizeLegacyKeys(flow);
        if (normalization.changed()) {
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "自動交接舊制逐跳紀錄已合併為獨立事件：" + normalization.before() + "→" + normalization.after()
                            + "；未清除歷史證據、未新增額度或核准");
        }
    }

    private StepAction runFlowStep(Task task, FlowRun flow, NodeAttempt attempt) throws Exception {
        // 中斷時 agent 剛好已經交出結果：照常處理結果，停在下一步開始前。
        if (stopForInterrupt(task, flow)) return StepAction.STOP;
        if (flow.dialogue) {
            flowDialogue.runDialogue(task, flow);
            return StepAction.STOP;
        }
        RequirementReview.verify(task,flow);
        // 任務導向動態拆解：planner 產出工作計畫後，核准才實例化並重生快照驅動（路線 1）。
        // 重生時 dynamicPlan 已清空，enabled 轉 false，此後不再進入本分支，走一般靜態驅動。
        if (DynamicPlan.enabled(flow.snapshot.definition()) && !flow.workGraphInstantiated) {
            String plannerNode = flow.snapshot.definition().project().dynamicPlan().planner();
            JsonNode workPlan = flow.receipts.get(plannerNode);
            if (workPlan != null) {
                String approvalBlock = GraphApproval.blockingReason(flow, plannerNode);
                if (approvalBlock != null) {
                    flowNotices.waitHuman(task, flow, approvalBlock);
                    flowNotices.presentGraph(task, flow, plannerNode, workPlan);
                    return StepAction.STOP;
                }
                instantiateWorkGraph(task, flow, plannerNode, workPlan);
                return StepAction.RECHECK;
            }
        }
        if (flow.node.equals("end")) {
            flowSuccessors.finish(task, flow);
            return StepAction.STOP;
        }
        Node node = AgentDispatch.effective(flow, flow.node);
        if (node == null) throw new IllegalStateException("快照缺少節點，禁止猜測恢復路徑");
        if (flow.activeNode == null && node.kind() == Kind.AGENT) {
            StepAction dependencies = checkNodeDependencies(task, flow, node);
            if (dependencies != StepAction.PROCEED) return dependencies;
        }
        StepAction entry = enterNode(task, flow, node);
        if (entry != StepAction.PROCEED) return entry;

        StepAction preparation = prepareNode(task, flow, node, attempt);
        if (preparation != StepAction.PROCEED) return preparation;

        StepResult<NodeExecution> execution = executeNode(task, flow, node, attempt);
        if (execution.action() != StepAction.PROCEED) return execution.action();

        StepResult<ReportDecision> decision = flowReports.validateNodeReport(task, flow, node, execution.value(), attempt);
        if (decision.action() != StepAction.PROCEED) return decision.action();

        return flowReports.completeNode(task, flow, node, decision.value(), attempt);
    }

    private StepAction enterNode(Task task, FlowRun flow, Node node) throws Exception {
        if (CentralDispatch.worker(flow, node) && !Objects.equals(flow.node, flow.activeNode)) {
            String dispatchHead = flow.workspaceReady ? workspaces.headSha(task.id()) : null;
            if (CentralDispatch.planned(flow, dispatchHead)) {
                store.saveFlow(task.id(), flow);
                flowNotices.auditDispatch(task, flow, flow.node);
            }
            if (!CentralDispatch.valid(flow, node, dispatchHead)) {
                flow.pendingDispatch = flow.node;
                flow.node = CentralDispatch.dispatcher(flow);
                store.saveFlow(task.id(), flow);
                return StepAction.RECHECK;
            }
        }
        if (AgentDispatch.enabled(node) && !flow.assignments.containsKey(flow.node))
            throw new IllegalStateException("此階段尚未由上游 agent 指派負責角色，拒絕使用預設角色：" + flow.node);
        String readiness = node.gate() == Gate.SERVICE ? ServiceDelivery.readiness(flow) : null;
        if (readiness != null) {
            flowNotices.waitHumanExplained(task, flow, readiness);
            return StepAction.STOP;
        }
        String approvalPlan = StagedDelivery.approvalPlan(flow,node);
        if (approvalPlan != null) {
            String invalid = flowNotices.autoApprovePlan(task, flow, approvalPlan);
            if (invalid != null && flow.activeNode == null) {
                Node planner = flow.snapshot.definition().nodes().get(approvalPlan);
                TeamCatalog.require(planner != null && planner.kind() == Kind.AGENT && planner.gate() == Gate.TEST_PLAN,
                        "無有效測試計畫節點，不能自動重訂");
                Traceability.invalidate(flow, approvalPlan);
                flow.priorReceipts.remove(approvalPlan);
                return scheduleRepair(task, flow, node, approvalPlan, planner, invalid);
            }
            String approvalBlock = PlanApproval.blockingReason(flow, approvalPlan);
            if (approvalBlock != null) {
                flowNotices.waitHuman(task, flow, approvalBlock);
                flowNotices.presentPlan(task, flow, approvalPlan);
                return StepAction.STOP;
            }
        }
        var deliveryPlan = StagedDelivery.plan(flow);
        if (deliveryPlan.isPresent() && (node.gate() == Gate.REVIEW
                || node.gate() == Gate.SERVICE && !ServiceDelivery.postDevelopment(node)))
            return finalDelivery(task, flow, node, deliveryPlan.get());
        if (node.kind() == Kind.END) {
            flowSuccessors.finish(task, flow);
            return StepAction.STOP;
        }
        if (node.kind() != Kind.APPROVAL) return StepAction.PROCEED;
        flowPublication.enterPublicationGate(task, flow);
        return StepAction.STOP;
    }

    private StepAction finalDelivery(Task task, FlowRun flow, Node node, String plan) throws Exception {
        String head = workspaces.headSha(task.id());
        var qa = StagedDelivery.unique(flow,Gate.VERIFICATION).orElseThrow();
        var check = flow.snapshot.definition().nodes().get(qa);
        TeamCatalog.require(workspaces.clean(task.id()) && head.equals(flow.heads.get(qa))
                        && Objects.equals(check.plan(),plan) && PlanApproval.blockingReason(flow,plan) == null
                        && FlowGates.blockingReason(check,flow.receipts.get(qa),flow) == null
                        && (!IndependentVerifier.required(flow) || verifier.blockingReason(flow,head) == null),
                "獨立交付需要同一提交已核准且驗收通過的準備工作。");
        if (node.gate() == Gate.SERVICE) {
            TeamCatalog.require(StagedDelivery.active(flow,head) && flow.node.equals(flow.finalDelivery.node())
                    && !flow.receipts.containsKey(flow.node), "獨立驗收未派工、已完成或版本不符，禁止重送");
            return StepAction.PROCEED;
        }
        String reason = StagedDelivery.missing(flow,head);
        if (reason == null) {
            reason = StagedDelivery.journalReason(flow,head,new OperationJobs(props.homePath()),task.id());
            if (reason == null) return StepAction.PROCEED;
        } else if (flow.finalDelivery == null && StagedDelivery.route(flow).isPresent()) {
            String target = StagedDelivery.route(flow).orElseThrow();
            TeamCatalog.require(!flow.receipts.containsKey(target) && !flow.blockedFindings.containsKey(target)
                    && Objects.equals(check.next(),flow.node), "已有獨立作業或驗收順序不符，拒絕重送");
            flow.finalDelivery = new FlowRun.FinalDelivery(target,flow.node,head,Traceability.digest(flow.receipts.get(plan)));
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "準備驗收通過，獨立交付 " + flow.finalDelivery);
            HandoffContext.recordTransition(flow,target);
            flow.node = target;
            store.saveFlow(task.id(),flow);
            return StepAction.RECHECK;
        }
        flowNotices.waitHuman(task,flow,reason + " 準備驗收版本 " + head + "，須由管理者核對腳本、授權和配置。");
        return StepAction.STOP;
    }

    private StepAction prepareNode(Task task, FlowRun flow, Node node, NodeAttempt attempt) throws Exception {
        if (flow.activeNode == null) {

            if (reuseNodeReceipt(task, flow, node)) return StepAction.RECHECK;
            if (!beginNodeAttempt(task, flow, node, attempt)) return StepAction.STOP;
        } else {
            task.continuation(store.checkpoint(task.id()).filter(c -> c.role().equals(flow.node)).orElse(null));
            attempt.countedNode = null;
        }
        return flowVerification.verifyBeforeExecution(task, flow, node);
    }

    private StepAction checkNodeDependencies(Task task, FlowRun flow, Node node) throws Exception {
        if (node.gate() == Gate.REQUIREMENTS && flow.baselineRevision != null && !flow.changeAuthorized
                && !confirmingDecision(flow, node)) {
            flow.changeTarget = flow.node;
            flowNotices.waitHuman(task, flow, "重新建立需求基準需要原需求負責人明確核准。請補充「核准需求變更 具體變更內容」。");
            return StepAction.STOP;
        }
        var inputs = WorkScheduler.inputs(flow, node);
        for (String dependency : inputs.required()) {
            Node needed = flow.snapshot.definition().nodes().get(dependency);
            if (node.gate() == Gate.VERIFICATION && SandboxE2e.documentRoute(flow).filter(dependency::equals).isPresent()) {
                var spec = flow.snapshot.definition().project().verification();
                if (workspaces.clean(task.id()) && DocumentImages.verified(flow,spec.docOnlyPaths(),workspaces.changedPathsSinceBase(task.id()),
                        workspaces,task.id(),workspaces.headSha(task.id()))) {
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                            "純文件計畫與 Git 變更範圍相符，免除 " + dependency + "，保留獨立驗證、QA、審查及發布核准");
                    continue;
                }
                flow.systemRetries.put(SandboxE2e.REPLAN, 1);
                Traceability.invalidate(flow, node.plan());
                return scheduleRepair(task, flow, node, node.plan(), flow.snapshot.definition().nodes().get(node.plan()),
                        "實際變更超出純文件驗收範圍，重訂含沙箱驗收的完整計畫");
            }
            String invalid = FlowGates.blockingReason(needed, flow.receipts.get(dependency), flow);
            String deployment = invalid == null && needed != null && needed.gate() == Gate.SERVICE
                    ? SandboxE2e.deploymentReason(flow, dependency, flow.receipts.get(dependency),
                            props.homePath(), task.id(), workspaces.headSha(task.id())) : null;
            if (deployment == null && (invalid == null || (!inputs.planned() && FlowGates.bypassed(flow, dependency)))) continue;
            // 能恢復就停下來讓人決定（附按鈕），不要丟成一般錯誤 —— 否則每次續跑都在同一處失敗。
            boolean workspaceNode = needed != null && needed.workspace() && workspaces.exists(task.id());
            String head = workspaceNode ? workspaces.headSha(task.id()) : null;
            boolean clean = !workspaceNode || workspaces.clean(task.id());
            if (deployment == null && ContractRecovery.blockingReason(flow, dependency, head, clean) == null) {
                if (ContractRecovery.resumeDeploy(flow, dependency, head)) {
                    if (verifier.blockingReason(flow, head) == null) {
                        restoreDeferredDeploymentVerification(task, flow, dependency, needed, head);
                        continue;
                    }
                    return scheduleRepair(task, flow, node, dependency, needed, invalid);
                }
                // 只被節點閘門否決、現在同一份報告已通過同一道閘門、commit 也沒變：系統沒有比人少的資訊，
                // 自動恢復（#1072 部署報告因待決問題被否決，分流處理完後仍停給人按「恢復」）。
                if (ContractRecovery.automatic(flow, dependency, needed, head)) {
                    ContractRecovery.restore(flow, dependency, head);
                    store.saveFlow(task.id(), flow);
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                            "自動恢復前置契約 " + dependency + "：先前只被節點閘門否決，原始報告現已重新通過閘門"
                                    + (head == null ? "" : "，commit=" + head + " 與當時相同") + "；未重跑、未重設任何計數或核准");
                    slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：「" + dependency
                            + "」先前被否決的原因已經排除，原報告重新檢查通過，系統直接沿用並接著執行「" + flow.node + "」，這一步不需要你處理。");
                    continue;
                }
                flowNotices.waitHumanExplained(task, flow, "「" + flow.node + "」要開始前，需要「" + dependency + "」的有效結果，但系統手上沒有。"
                        + "\n原因是「" + dependency + "」的報告先前被系統規則否決了，而那份報告本身是合格的"
                        + "（重新檢查已通過該階段的閘門）。"
                        + (head == null ? "" : "\n目前工作區乾淨，commit=" + head)
                        + "\n\n如果你確認這份結果可以用，按下方按鈕把它恢復成有效結果；不會重跑、不會重設任何次數。");
                return StepAction.STOP;
            }
            // 前置步驟沒有有效結果，就回去把它做完 —— 那是它的責任，不是真人的。
            // 舊版直接丟例外，而此時也沒有「繼續」可按：#1016 與承接它的 #1017 都卡在這裡，
            // 分流把流程送到驗收，實作的報告卻因回報矛盾沒被採用。
            // 重做仍受節點重跑、整輪換手上限約束，不會無限來回。
            if (needed == null || needed.kind() != Kind.AGENT)
                throw new IllegalStateException("節點 " + flow.node + " 缺少有效前置契約 " + dependency + "：" + invalid);
            return scheduleRepair(task, flow, node, dependency, needed, deployment == null ? invalid : deployment);
        }
        return StepAction.PROCEED;
    }

    private StepAction scheduleRepair(Task task, FlowRun flow, Node node, String redo, Node dependency,
                                      String invalid) throws Exception {
        JsonNode previous = flow.blockedFindings.get(redo);
        if (ServiceDelivery.postDevelopment(node) && dependency.gate() == Gate.VERIFICATION && previous != null) {
            String issueReason = IssueTracker.unresolvedVerification(dependency, previous, flow);
            if (issueReason != null) {
                invalid = issueReason;
                var inputs = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode()
                        .add(flow.node).add(redo).add(workspaces.headSha(task.id())).add(flow.baselineRevision)
                        .add(Objects.toString(flow.receipts.get(dependency.plan()), "")).add(issueReason);
                String key = "deploy-verification:" + Traceability.digest(inputs);
                if (flow.systemRetries.putIfAbsent(key, 1) != null) {
                    flow.lastBlockReason = ContractRecovery.DEPLOY_RETRY_STOP + "受阻原因：" + issueReason;
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, flow.lastBlockReason);
                    flowNotices.waitHumanExplained(task, flow, flow.lastBlockReason);
                    return StepAction.STOP;
                }
            }
        }
        String reason = "「" + flow.node + "」要開始前需要「" + redo + "」的有效結果，但目前沒有："
                + Diagnostics.clip(invalid, 800)
                + "\n系統自動回到「" + redo + "」把它完成；請依上述原因修正回報或成果，不要重複同樣的回報。";
        flow.lastBlockReason = Diagnostics.clip(reason, 4500);
        flow.context = FlowContext.append(flow.context, "系統責任路由：" + reason);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                "節點 " + flow.node + " 缺少有效前置結果 " + redo + "，自動退回重做；未重設任何計數或核准");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "任務 #" + task.id() + "：「" + flow.node + "」需要的「" + redo + "」結果不成立，"
                        + "系統自動退回「" + redo + "」重做，這一步不需要你處理。\n原因：" + Diagnostics.clip(invalid, 400));
        flow.node = redo;
        store.saveFlow(task.id(), flow);
        return StepAction.RECHECK;

    }

    private boolean reuseNodeReceipt(Task task, FlowRun flow, Node node) throws Exception {
        // 前次結果仍然有效（同 commit、需求沒變或只刪減、沒有新問題）：原樣沿用，不呼叫 agent、不計換手。
        String reuseHead = flow.workspaceReady && workspaces.exists(task.id()) ? workspaces.headSha(task.id()) : null;
        JsonNode reused = ReceiptReuse.reusable(flow, flow.node, node, reuseHead,
                reuseHead != null && workspaces.clean(task.id()));
        if (reused != null && SandboxE2e.deploymentReason(flow, flow.node, reused,
                props.homePath(), task.id(), reuseHead) == null) {
            String reusedNode = flow.node;
            String next = ReceiptReuse.restore(flow, reusedNode, node, reused, reuseHead);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "沿用節點 " + reusedNode
                    + " 前次結果（commit=" + reuseHead + "，需求基準未變或只刪減、沒有新問題），未重跑；接著 " + next);
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：「" + reusedNode
                    + "」的前次結果仍然有效（同一個 commit，需求沒有新增或修改），直接沿用，不重跑。");
            HandoffContext.recordTransition(flow, next);
            flow.node = next;
            store.saveFlow(task.id(), flow);
            return true;
        }
        // 新 commit 只改了配置宣告不影響部署的檔案（例如驗收腳本）：沙箱上的服務沒變，沿用前次部署與部署代號。
        SandboxE2e.Carry carry = reuseHead == null || node.gate() != Gate.SERVICE ? null
                : SandboxE2e.carryDeployment(flow, flow.node, node, reuseHead, workspaces.clean(task.id()),
                        workspaces, props.homePath(), task.id());
        if (carry != null) {
            SandboxE2e.requireDeploymentPin(flow, node, workspaces, task.id());
            String carriedNode = flow.node;
            String next = ReceiptReuse.restore(flow, carriedNode, node, carry.report(), reuseHead);
            String files = String.join("、", carry.changed().stream().limit(10).toList())
                    + (carry.changed().size() > 10 ? " 等 " + carry.changed().size() + " 個檔案" : "");
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "沿用節點 " + carriedNode
                    + " 前次沙箱部署（部署於 commit=" + carry.deployedHead() + "，部署代號不變）：commit=" + reuseHead
                    + " 只改了 serviceTarget.deployUnaffectedPaths 內的檔案：" + files + "；未重新部署；接著 " + next);
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：新的 commit 只改了不影響部署的檔案（"
                    + Diagnostics.clip(files, 400) + "），沙箱上的服務不變，沿用前次部署，直接進入「" + next + "」。這一步不需要你處理。");
            HandoffContext.recordTransition(flow, next);
            flow.node = next;
            store.saveFlow(task.id(), flow);
            return true;
        }
        return false;
    }

    private boolean beginNodeAttempt(Task task, FlowRun flow, Node node, NodeAttempt attempt) throws Exception {
        boolean recoveryPermitted = VerificationRecovery.permitted(flow,flow.node);
        // 先算這次的輸入指紋：只有「輸入完全相同的重跑」才算原地打轉。
        String inputHead = node.workspace() && flow.workspaceReady && workspaces.exists(task.id())
                ? workspaces.headSha(task.id()) : null;
        String fingerprint = NodeInput.fingerprint(flow, node, inputHead);
        boolean repeatedInput = NodeInput.repeated(flow, fingerprint);
        boolean overLimit = FlowLimits.transitionsExhausted(flow)
                || (repeatedInput && flow.repeats.getOrDefault(flow.node, 0) >= node.maxVisits());
        attempt.usedAutomaticHandoff = overLimit && !recoveryPermitted ? AutomaticHandoff.claimForLimitedNode(flow) : null;
        if (overLimit && !recoveryPermitted && attempt.usedAutomaticHandoff == null) {
            flowNotices.waitHuman(task, flow, "系統自己已經試到上限，不會再自動重跑了。"
                    + "這是流程的防循環保護，不是 token 或用量不足。"
                    + "\n本次沒有啟動任何 agent，也沒有增加任何次數。"
                    + "\n\n目前的計數："
                    + "\n・這個階段（" + flow.node + "）跑過 " + flow.visits.getOrDefault(flow.node, 0)
                    + " 次，上限 " + node.maxVisits() + " 次"
                    + "\n・整個任務換手 " + flow.transitions + " 次，上限 "
                    + flow.snapshot.definition().maxTransitions() + " 次（受控交接可以越過，不代表次數被重設）"
                    + "\n・系統自己處理過的問題 " + flow.automaticHandoffs + " 件，上限 "
                    + AutomaticHandoff.effectiveLimit(flow) + " 件"
                    + "\n・同一件問題轉手 " + flow.automaticHandoffHops + " 站，上限 "
                    + AutomaticHandoff.HOP_LIMIT + " 站"
                    + (flow.lastBlockReason == null ? "\n\n上一次卡住的原因請查閱前一份角色報告。"
                        : "\n\n上一次卡住的原因：\n" + Diagnostics.clip(flow.lastBlockReason, 700))
                    + flowNotices.fullReportHint(task, ""), false);
            return false;
        }
        flow.transitions++;
        flow.visits.merge(flow.node, 1, Integer::sum);
        NodeInput.record(flow, fingerprint);
        attempt.countedNode = flow.node;
        attempt.usedRecovery = false;
        attempt.usedRemediationHead = null;
        if (attempt.usedAutomaticHandoff != null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "依受阻證據自動交接給節點 " + flow.node + "；累計 "
                   + flow.automaticHandoffs + "／" + AutomaticHandoff.effectiveLimit(flow)
                  + "；未重設歷史計數、未新增權限或核准");
        }
        if (VerificationRecovery.permitted(flow,flow.node)) {
            flow.recoveryGrants.remove(flow.node);
            attempt.usedRemediationHead = flow.remediationRecoveryGrants.remove(flow.node);
            attempt.usedRecovery = true;
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "使用一次真人受控恢復授權：" + flow.node + "，配置=" + flow.snapshot.revision()
                            + (attempt.usedRemediationHead == null ? "" : "；人工修復 commit=" + attempt.usedRemediationHead)
                            + "；累計次數=" + flow.visits.get(flow.node) + "，歷史計數與總上限未重設");
        }
        if (node.workspace()) {
            // 新節點要寫工作區：先讓閒置／已結束任務讓出可重建的空間（AI_TEAM_WORKSPACE_RECLAIM）。
            if (reclaimer != null) reclaimer.maintain(task.id());
            boolean provisioned = false;
            if (!flow.workspaceReady) {
                if (workspaces.exists(task.id())) throw new IllegalStateException("工作區已存在但快照未完成 provision，保留現場並停止");
                workspaces.provision(task, Path.of(flow.snapshot.repository()), flow.snapshot.definition().project().baseBranch());
                flow.workspaceReady = true; provisioned = true; flow.baseSync = null;
                flow.comparisonBase = workspaces.headSha(task.id());
                flow.workspacePath = workspaces.pathFor(task.id()).toAbsolutePath().normalize().toString();
                flow.origin = workspaces.origin(task.id()); flow.branch = workspaces.currentBranch(task.id());
            }
            requireWorkspace(task,flow);
            flowWorkspace.excludeOperationOutputs(task, flow);
            // 剛建好的工作區已是最新基準，不重做。
            if (!provisioned) flowWorkspace.syncBase(task, flow, node);
            flow.beforeHead = workspaces.headSha(task.id());
            flow.attemptHeads.put(flow.node, flow.beforeHead);
            // 保留候選收據；runDelegatedPart 會重新核對契約、未提交修改與 Git 物件內容。
        } else flow.beforeHead = null;
        flow.activeNode = flow.node;
        // 新的一次執行：上一次沒答完的諮詢不沿用（同一次執行的續跑不會走到這裡）。
        flow.pendingConsult = null;
        boolean confirming = confirmingDecision(flow, node);
        if (node.gate() == Gate.REQUIREMENTS && flow.baselineRevision != null && !confirming) {
            JsonNode previous = Traceability.baseline(flow);
            if (previous != null) flow.baselineHistory.add(previous.deepCopy());
            // 先存下來：需求只刪減或沒變時，設計、計畫、實作可原樣沿用（ReceiptReuse）。
            for (String id : List.copyOf(flow.receipts.keySet())) ReceiptReuse.retire(flow, id);
            flow.baselineRevision = null; flow.requirementSeal = null; flow.changeAuthorized = false;
            flow.receipts.clear(); flow.heads.clear();
        }
        // 只確認待決問題時需求不變：保留基準與下游收據，由回報後的路線決定誰重跑。
        if (!confirming) Traceability.invalidate(flow, flow.node);
        // 這個節點已決定重跑：它自己的前次結果不再能沿用。否則格式重送、拒答換 session、逾時恢復等
        // 以 activeNode=null 重新進入時，會被 ReceiptReuse 判成「輸入沒變」而原樣沿用剛被取代的舊結果
        // （#1072：分流退回計畫補反例操作，計畫格式重送時沿用了舊計畫，多跑一整輪且同因再失敗）。
        flow.priorReceipts.remove(flow.node);
        if (node.scope() == Scope.WORKSPACE) TeamMigration.invalidateVerification(flow);
        task.continuation(null); store.saveFlow(task.id(), flow);
        return true;
    }

    private StepResult<NodeExecution> executeNode(Task task, FlowRun flow, Node node, NodeAttempt attempt) throws Exception {
        // 諮詢途中因額度或錯誤停下：先把這一輪答完，再接回提問者原本的 session。
        if (flow.pendingConsult != null && flow.pendingConsult.node().equals(flow.node)
                && !runConsultations(task, flow)) return StepResult.stop();
        AgentRuntime.RuntimeResult result;
        long started = System.nanoTime();
        Node runner = flowWorkspace.actingNode(task, flow, node);
        // 分段改派：受保護檔案先交給改派角色；改派段沒完成時以它的結果當本節點結果，交一般判定處理。
        try { result = runner == node ? flowWorkspace.runDelegatedPart(task, flow, node) : null; }
        catch (DispatchInput.Rejected rejected) { return routeRejectedInput(task, flow, node, attempt, rejected); }
        if (result == null) {
            if (flowNotices.aborted(task) || stopForInterrupt(task, flow)) return StepResult.stop();
            if (node.gate() == Gate.SERVICE) flowServiceArtifacts.restoreServiceArtifacts(task, flow);
            flowServiceArtifacts.collectServiceSupport(task,flow,runner);
            if(flowNotices.aborted(task) || stopForInterrupt(task,flow))return StepResult.stop();
            try (var inbox = flowDialogue.stageInbox(task, flow, runner);
                 var progress = new StageProgress(slack, store, task,
                    runner.executionRole(flow.snapshot.definition()).executionLabel() + "／" + flow.node, props.progressIntervalSeconds(), true)) {
                var part = flow.delegatedParts.get(flow.node);
                if (runner == node && part != null && Objects.equals(part.startHead(), flow.beforeHead))
                    flow.dispatchSegment = new CentralDispatch.Segment(runner.role(), workspaces.headSha(task.id()), List.of());
                result = executor.execute(task, flow, runner);
            }
            catch (DispatchInput.Rejected rejected) { return routeRejectedInput(task, flow, node, attempt, rejected); }
            catch (Exception e) { flowWorkspace.auditScope(task, flow, node); flowWorkspace.auditFallback(task, flow, node, runner); throw e; }
            finally { flow.dispatchSegment = null; }
            flowWorkspace.auditFallback(task, flow, node, runner);
        }
        if (flowNotices.aborted(task)) return StepResult.stop();
        // 被要求中斷時，runtime 可能以結束碼 0 交回半成品（#1019：Codex 被停下時交出開頭一句「我會先核對…」，
        // 被當成正式測試計畫而顯示「沒有情境」）。無法分辨是剛好做完還是被截斷，一律不採用；
        // 寫入範圍稽核照常執行，越界不因中斷而被掩蓋。
        if (interruptRequests.containsKey(task.id())) {
            flowWorkspace.auditScope(task, flow, node);
            if (stopForInterrupt(task, flow)) return StepResult.stop();
        }
        // 這一步真的跑起來了：系統層重試次數歸零，之後若再遇到環境問題還有完整的自動重試。
        flow.systemRetries.remove(flow.node);
        flow.systemRetries.remove(flow.node + REFUSAL_RETRY);
        flowWorkspace.auditScope(task, flow, node);
        requireRuntimeResult(result,"");
        JsonNode report = result.structuredOutput();
        com.zipe.aiteam.publish.InternalDelivery.restrict(flow, node, report);
        store.saveStage(task.id(), new StageOutcome(flow.node, result.sessionId(), report, result.costEstimate(), (System.nanoTime() - started) / 1_000_000_000));
        audit.record(task.id(), node.role(), AuditLog.ACTION_RUNTIME, "節點=" + flow.node + "；配置=" + flow.snapshot.revision()
                + (executor.lastInputManifest(task.id()) == null ? "" : "；輸入紀錄=" + executor.lastInputManifest(task.id())), result.costEstimate(), result.sessionId());
        var operations = executor.lastSystemOperations(task.id());
        for (var operation : operations)
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RUNTIME, operation.auditLine(flow.node));
        operations.forEach(op -> executor.rememberOperation(task,flow,node.role(),op));
        auditToolActivity(task, flow, node, result);
        return StepResult.ready(new NodeExecution(runner, result, report));
    }

    /** systemRetries 的鍵尾：同一節點被模型拒答後已自動恢復的次數（節點成功跑完即清除）。 */
    static final String REFUSAL_RETRY = "#refusal";
    /** 第 1 次同角色開新對話，第 2 次換另一個 runtime 的候選角色。 */
    static final int REFUSAL_RECOVERIES = 2;
    /**
     * 拒答後下一輪由誰做：第一次沿用原角色（開新對話），第二次換同節點候選清單中 runtime 不同的角色
     * （同一供應商通常同樣拒答）；用完或沒有可換的角色回傳 null。候選資格由管理者的 candidateRoles 決定，不另外放寬。
     */
    static String refusalRecoveryRole(FlowRun flow, String nodeId, String current, String refusedRuntime) {
        int used = flow.systemRetries.getOrDefault(nodeId + REFUSAL_RETRY, 0);
        if (used == 0) return current;
        if (used >= REFUSAL_RECOVERIES) return null;
        Node node = flow.snapshot.definition().nodes().get(nodeId);
        for (String role : AgentDispatch.roles(node)) {
            Role r = flow.snapshot.definition().roles().get(role);
            if (!role.equals(current) && r != null && !java.util.Objects.equals(r.runtime(), refusedRuntime)) return role;
        }
        return null;
    }
    /**
     * 整節點改派的舊任務（2026-10-04 前已記在 flow.roleOverrides）沿用原決定，中途不換規則。
     * 新的改派判定走 {@link #runDelegatedPart} 的分段改派。
     */
    /**
     * 依序回答待答的諮詢；每題完成即保存，中斷或額度停下後續跑只補答剩下的題目。
     * 回傳 false 代表任務被中止或中斷，呼叫端應直接結束本輪。
     */
    boolean runConsultations(Task task, FlowRun flow) throws Exception {
        Consultation.Pending pending = flow.pendingConsult;
        if (pending == null) return true;
        Role asker = flow.snapshot.definition().roles().get(pending.asker());
        for (int index = Consultation.nextIndex(flow, pending); index < pending.questions().size(); index++) {
            if (flowNotices.aborted(task) || stopForInterrupt(task, flow)) return false;
            Consultation.Question question = pending.questions().get(index);
            Role role = flow.snapshot.definition().roles().get(question.role());
            long started = System.nanoTime();
            AgentRuntime.RuntimeResult result;
            try (var progress = new StageProgress(slack, store, task, role.executionLabel() + "／回答 " + asker.name() + " 的諮詢",
                    props.progressIntervalSeconds(), true)) {
                result = executor.consult(task, flow, pending, index);
            }
            if (flowNotices.aborted(task)) return false;
            requireRuntimeResult(result,"諮詢回答 ");
            Consultation.Answer answer = Consultation.record(flow, pending, index, result.structuredOutput());
            executor.rememberHandoff(task,flow,answer);
            store.saveStage(task.id(), new StageOutcome(Consultation.stage(pending, index), result.sessionId(), result.structuredOutput(),
                    result.costEstimate(), (System.nanoTime() - started) / 1_000_000_000));
            audit.record(task.id(), question.role(), AuditLog.ACTION_RUNTIME, "回答節點 " + pending.node() + " 的諮詢；配置="
                    + flow.snapshot.revision(), result.costEstimate(), result.sessionId());
            store.saveFlow(task.id(), flow);
            slack.postConfigured(role, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "｜" + role.name()
                    + com.zipe.aiteam.support.Workshop.summary(flow,asker.name(),answer));
        }
        flow.pendingConsult = null;
        store.saveFlow(task.id(), flow);
        return true;
    }
    /**
     * 負責修改程式的節點：優先採受阻分流節點配置的 implementation 路由，
     * 否則取流程中唯一具工作區寫入權的實作節點；有多個且無法由配置判定時回傳 null。
     */
    static String implementationOwner(FlowRun flow, Node node) {
        var nodes = flow.snapshot.definition().nodes();
        Node coordinator = node.blocked() == null ? null : nodes.get(node.blocked());
        String routed = coordinator == null || coordinator.routes() == null ? null : coordinator.routes().get("implementation");
        if (routed != null && ownsCode(nodes.get(routed))) return routed;
        List<String> owners = nodes.entrySet().stream().filter(e -> ownsCode(e.getValue())).map(Map.Entry::getKey).toList();
        return owners.size() == 1 ? owners.getFirst() : null;
    }
    private static boolean ownsCode(Node node) {
        return node != null && node.kind() == Kind.AGENT && node.gate() == Gate.IMPLEMENTATION
                && node.scope() == Scope.WORKSPACE && node.workspace();
    }
    void requireWorkspace(Task task, FlowRun flow) {
        if (!workspaces.exists(task.id()) || flow.workspacePath == null
                || !flow.workspacePath.equals(workspaces.pathFor(task.id()).toAbsolutePath().normalize().toString()))
            throw new IllegalStateException("原工作區遺失或位置與快照不同，拒絕重新 clone 或使用其他目錄");
    }

    /** 舊版停下的驗收若已能依核准計畫交部署，就重驗保存的證據並恢復原契約。 */
    private void restoreDeferredDeploymentVerification(Task task, FlowRun flow, String dependency, Node node, String head) {
        ContractRecovery.restore(flow, dependency, head);
        IssueTracker.rememberEvidence(flow, node, flow.receipts.get(dependency), head);
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                "驗收證據重新核對通過，恢復 " + dependency + " 並交 " + flow.node + " 實測；commit=" + head);
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "已核對原本的本機驗收，接續交由部署角色實測沙箱。通過後才會進入審查與 PR 核准。");
    }
    /** 配置中唯一的需求節點；沒有或不唯一時回 null。 */
    /** 經系統路線回到需求節點、只為依負責人回覆確認待決問題（IssueTracker.systemRequirementsRoute）；需求基準不變。 */
    static boolean confirmingDecision(FlowRun flow, Node node) {
        return node.gate() == Gate.REQUIREMENTS && flow.baselineRevision != null && Traceability.baseline(flow) != null
                && flow.systemRetries.containsKey(flow.node + IssueTracker.DECISION_CONFIRM);
    }
    static String requirementsNode(FlowRun flow) {
        List<String> ids = flow.snapshot.definition().nodes().entrySet().stream()
                .filter(entry -> entry.getValue().gate() == Gate.REQUIREMENTS).map(Map.Entry::getKey).toList();
        return ids.size() == 1 ? ids.getFirst() : null;
    }
    static final String PR_FEEDBACK_PENDING = "pr-feedback-pending";
    @org.springframework.beans.factory.annotation.Autowired
    BranchRetirement retirement;
    /** 系統自行開立任務時用的佇列入口，由 TaskOrchestrator 啟動時交入；未設定（單元測試）時不開立。 */
    volatile Consumer<Runnable> taskQueue;
    public void taskQueue(Consumer<Runnable> enqueue) { this.taskQueue = enqueue; }

    boolean closedByOwner(Task task) {
        try { return audit.has(task.id(), AuditLog.ACTION_OWNER_CLOSE); }
        catch (Exception e) { return false; }
    }
    /** Queue identity is bound to the actual job, including successor and dialogue tasks. */
    static void queue(Consumer<Runnable> enqueue, Task task, Runnable action) {
        enqueue.accept(new com.zipe.aiteam.task.TaskOrchestrator.QueuedTask(task, action));
    }
    enum OperationDisposition { NONE, RESUME, FAILED, STOP }
    /** Test hook only changes polling latency; production waits without holding a model process. */
    Runnable operationPoll = () -> {
        try { Thread.sleep(1000); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("等待作業被服務中斷；檢查點保留", e); }
    };
    OperationJobs.Batch operationBatch(Task task, FlowRun flow) {
        try {
            String head = flow.workspaceReady ? workspaces.headSha(task.id()) : null;
            return new OperationJobs(props.homePath()).read(task.id(), flow.node, head);
        } catch (com.zipe.aiteam.workspace.WorkspaceManager.WorkspaceException e) {
            throw new IllegalStateException("長作業來源版本無法核對，保留現場", e);
        }
    }
    OperationDisposition reconcileOperations(Task task, FlowRun flow, Node node, JsonNode report, boolean timeout) {
        if (flow.dialogue || !flow.node.equals(flow.activeNode)) return OperationDisposition.NONE;
        OperationJobs.Batch batch = operationBatch(task, flow);
        String reportedJob = null;
        if ((node.gate() == Gate.SERVICE || SandboxE2e.isQa(flow.snapshot.definition(), flow.node))
                && report != null && "BLOCKED".equals(report.path("execution_status").asText())) {
            var target = flow.snapshot.definition().project().serviceTarget();
            JsonNode failure = report.path("failure_report");
            String evidence = failure.path("observed_error").asText() + "\n" + failure.path("evidence").asText()
                    + "\n" + report.path("checks");
            if (target != null && evidence.contains("OPERATION_PENDING")) {
                // checks 常同時引用已成功的 prepare 與前一次失敗的 job（#1056 一份報告提到 3 個）；
                // 只取一個時優先採 failure_report 指名的，再取最新仍在執行或最新結束的那一個。
                var reported = OperationJobs.reported(batch.jobs(), target.name(),
                        failure.path("observed_error").asText() + "\n" + failure.path("evidence").asText(), evidence);
                if (reported != null) {
                    reportedJob = reported.id();
                    batch = new OperationJobs.Batch(List.of(reported));
                }
            }
        }
        if (batch.empty() || (!timeout && reportedJob == null && !batch.pending())) return OperationDisposition.NONE;
        if (flowNotices.aborted(task) || stopForInterrupt(task, flow)) return OperationDisposition.STOP;
        String initial = batch.fingerprint();
        if (timeout && (flow.systemRetries.containsKey("operation-timeout:" + initial)
                || flow.systemRetries.getOrDefault("operation-timeout-total:"+flow.node,0)>=SystemFailure.RETRY_LIMIT))
            return OperationDisposition.NONE;
        if (batch.pending()) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "長作業仍在背景執行；釋放模型並等待原job，保留階段與次數。" + initial);
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "任務 #" + task.id() + " 的工具仍在執行，系統會追蹤原作業並自動接續；不需重送或重啟。");
            try (var progress = new StageProgress(slack, store, task, "長作業執行與結果對帳", props.progressIntervalSeconds(), true)) {
                while (batch.pending()) {
                    if (flowNotices.aborted(task) || stopForInterrupt(task, flow)) return OperationDisposition.STOP;
                    long now = java.time.Instant.now().getEpochSecond();
                    if (batch.deadline() <= now) break;
                    operationPoll.run();
                    OperationJobs.Batch next = operationBatch(task, flow);
                    if (reportedJob != null) {
                        String id = reportedJob;
                        next = new OperationJobs.Batch(next.jobs().stream().filter(job -> id.equals(job.id())).toList());
                    }
                    if (next.empty()) throw new IllegalStateException("已受理的長作業紀錄遺失，保留現場，不重送操作");
                    batch = next;
                }
            }
        }
        // One recovery per observed result; unchanged expired work cannot restart the model forever.
        String key = "operation-checkpoint:" + batch.fingerprint();
        if (flow.systemRetries.containsKey(key)) return OperationDisposition.NONE;
        flow.systemRetries.put(key, 1);
        if (timeout) {
            flow.systemRetries.put("operation-timeout:" + initial, 1);
            flow.systemRetries.merge("operation-timeout-total:"+flow.node,1,Integer::sum);
        }
        if (reportedJob != null && "FAILED".equals(batch.jobs().getFirst().state())) {
            var failed = batch.jobs().getFirst();
            flow.lastBlockReason = "固定執行器確認作業失敗：" + failed.action() + " job=" + failed.id()
                    + " exit=" + failed.result().path("exit_code").asInt()
                    + (failed.errorKind() == null ? "" : "；" + failed.errorKind());
            flow.context = FlowContext.append(flow.context, flow.lastBlockReason + batch.notice());
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, flow.lastBlockReason);
            return OperationDisposition.FAILED;
        }
        flow.context = FlowContext.append(flow.context, "系統已核對長作業；模型本輪結束不代表工具失敗。只接續剩餘步驟。" + batch.notice());
        flow.lastBlockReason = "";
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                "長作業結果已保存，續同節點與來源；未重設次數、未採用半成品報告、未新增核准。" + batch.fingerprint());
        return OperationDisposition.RESUME;
    }
    /** 由 IssueCommands 啟動時註冊；未註冊時 agent 的 issue 請求只記稽核。 */
    public volatile GitHubIssueFlow.Executor issueExecutor;

    static String reviewSuggestions(FlowRun flow, int max) {
        return FlowPublication.reviewSuggestions(flow, max);
    }

    static List<String> reviewSuggestionItems(FlowRun flow) {
        return FlowPublication.reviewSuggestionItems(flow);
    }

    static String prBody(Task task, FlowRun flow) {
        return FlowPublication.prBody(task, flow);
    }

    static java.util.function.Function<String, String> routeLabels(FlowRun flow, Node node) {
        return FlowNotices.routeLabels(flow, node);
    }

    static java.util.function.Function<String, String> routeLabels(FlowRun flow, Node node, JsonNode report) {
        return FlowNotices.routeLabels(flow, node, report);
    }

    static List<String> spinoffItems(FlowRun flow) {
        return FlowSuccessors.spinoffItems(flow);
    }

    static List<String> spinoffTitles(FlowRun flow) {
        return FlowSuccessors.spinoffTitles(flow);
    }

    public void spinoff(Task task, int index, String user, Consumer<Runnable> enqueue) {
        flowSuccessors.spinoff(task, index, user, enqueue);
    }

    public Optional<String> remediationTarget(Task task) {
        return flowCommands.remediationTarget(task);
    }

    public void resume(Task task, String feedback, String user, Consumer<Runnable> enqueue) {
        flowCommands.resume(task, feedback, user, enqueue);
    }

    public void resumeApprovedPlan(Task task, Consumer<Runnable> enqueue) {
        flowCommands.resumeApprovedPlan(task, enqueue);
    }

    public void planDecision(Task task, String user, PlanReview.Decision d, boolean approve, String channel, String thread, Consumer<Runnable> enqueue) {
        flowCommands.planDecision(task, user, d, approve, channel, thread, enqueue);
    }

    public void checkPullRequest(Task task, String byUser, Consumer<Runnable> enqueue) {
        flowPublication.checkPullRequest(task, byUser, enqueue);
    }

    public void checkIssueReply(Task task, Consumer<Runnable> enqueue) {
        flowPublication.checkIssueReply(task, enqueue);
    }

    public void queueSandboxPreview(Task task, String head, String target, Consumer<Runnable> enqueue) {
        flowPublication.queueSandboxPreview(task, head, target, enqueue);
    }

    public Integer prFeedbackRevision(Task task, String user) {
        return flowPublication.prFeedbackRevision(task, user);
    }

    public void reportPrIssue(Task task, String user, Integer revision, String feedback, Consumer<Runnable> enqueue) {
        flowPublication.reportPrIssue(task, user, revision, feedback, enqueue);
    }

    public void approveFromCard(Task task, String user, int revision, Consumer<Runnable> enqueue) {
        flowPublication.approveFromCard(task, user, revision, enqueue);
    }

    public void approve(Task task, String user, Consumer<Runnable> enqueue) {
        flowPublication.approve(task, user, enqueue);
    }

    public void recover(Task task) {
        flowRecovery.recover(task);
    }

    public void resumePreparation(Task task, Consumer<Runnable> enqueue) {
        var flow = store.flow(task.id()).orElseThrow();
        var current = flow.snapshot.definition().nodes().get(flow.node);
        var plan = StagedDelivery.unique(flow,Gate.TEST_PLAN).orElseThrow();
        var baseline = Traceability.baseline(flow);
        TeamCatalog.require(task.state() == Task.State.AWAIT_HUMAN && props.allowedUsers().contains(flow.acceptanceOwner)
                && flow.activeNode == null && flow.pendingConsult == null && flow.changeTarget == null && flow.pinReview == null
                && flow.pendingPlanRevision == null && flow.pendingDispatch == null && flow.finalDelivery == null
                && current.gate() == Gate.REPORT && current.routes().containsValue(plan)
                && flow.blockedFindings.containsKey(plan) && !flow.receipts.containsKey(plan)
                && flow.receipts.keySet().stream().map(flow.snapshot.definition().nodes()::get)
                    .allMatch(n -> n != null && (n.gate() == Gate.REQUIREMENTS || n.gate() == Gate.REPORT))
                && flow.pendingScriptPin == null && flow.ownerPublishBy == null && flow.prUrl == null
                && !flow.planApprovals.containsKey(plan) && !FlowLimits.transitionsExhausted(flow)
                && !StagedDelivery.ids(flow).isEmpty() && Traceability.digest(baseline).equals(flow.baselineRevision)
                && Traceability.requirementsReason(baseline,flow) == null
                && AutonomousResolution.dispatchCorrection(flow,current,plan) == null,
                "不是可接續的分階段規劃，未變更任務");
        if (!store.claimState(task.id(),Task.State.AWAIT_HUMAN,Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        var message = "保留原需求與驗收，先規劃可驗證的準備工作；未授權終態仍須獨立查核 " + StagedDelivery.ids(flow);
        flow.context = FlowContext.append(flow.context,message);
        HandoffContext.recordTransition(flow,plan);
        flow.node = plan;
        store.saveFlow(task.id(),flow);
        audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,message);
        queue(enqueue,task,() -> run(store.find(task.id()).orElseThrow()));
    }

    public void resumeConfirmedReview(Task task, Consumer<Runnable> enqueue) {
        flowRecovery.resumeConfirmedReview(task, enqueue);
    }

    public void recover(Task task, Consumer<Runnable> enqueue) {
        flowRecovery.recover(task, enqueue);
    }

    public void resumeOperationTask(Task task, Consumer<Runnable> enqueue) {
        flowRecovery.resumeOperationTask(task, enqueue);
    }

    public void resumeDialogueTask(Task task,Consumer<Runnable> enqueue) {
        flowDialogue.resumeDialogueTask(task, enqueue);
    }

    String supportGeneration(Task task,FlowRun flow) {
        return flowServiceArtifacts.supportGeneration(task, flow);
    }

    String dialogueReplyReason(Task task,FlowRun flow,String answer) {
        return flowDialogue.dialogueReplyReason(task, flow, answer);
    }

    public void requestRole(Identity identity, String channel, String thread, String user, String text, Consumer<Runnable> enqueue) {
        flowDialogue.requestRole(identity, channel, thread, user, text, enqueue);
    }
}
