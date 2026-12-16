package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 驗收腳本、執行前驗證及失敗證據交接。 */
final class FlowVerification {
    private final FlowEngine engine;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final IndependentVerifier verifier;
    private final FlowNotices flowNotices;
    private final FlowWorkspace flowWorkspace;

    FlowVerification(FlowEngine engine,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            IndependentVerifier verifier,
            FlowNotices flowNotices,
            FlowWorkspace flowWorkspace) {
        this.engine = engine;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.verifier = verifier;
        this.flowNotices = flowNotices;
        this.flowWorkspace = flowWorkspace;
    }

    /** 釘選的驗收腳本在 commit 中改版：固定白話說明＋核准按鈕，不交說明模型推測（#1071）。 */
    void waitForScriptPin(Task task, FlowRun flow, ScriptPinChange.Pending pending) {
        flow.pendingScriptPin = pending;
        flow.lastBlockReason = "釘選腳本改版待負責人核准：" + pending.script() + "（" + pending.operation() + "）"
                + pending.expected() + " → " + pending.actual() + "，commit=" + pending.head();
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, flow.lastBlockReason + "；尚未執行部署或驗收");
        String diff = null, from = flow.approvedPinHeads.get(pending.operation());
        try { diff = workspaces.fileDiff(task.id(), from, pending.head(), pending.script()); }
        catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "無法取得驗收腳本差異：" + Diagnostics.describe(e));
        }
        String review = ScriptPinReview.enabled(flow) && flow.pinReviewed.contains(ScriptPinReview.key(pending))
                ? ScriptPinReview.notice(flow.pinReviewOutcome, flow.systemRetries.getOrDefault(ScriptPinReview.RETRY, 0)) : "";
        flowNotices.waitHuman(task, flow, ScriptPinChange.notice(pending, diff, from, review));
    }

    /**
     * 釘選腳本改版、停給負責人前的 agent 預審（{@link ScriptPinReview}）。有缺口且未達上限時交回實作節點並接續，回 true；
     * 其他情況（未開啟、已審過、沒有可用的計畫、預審失敗、沒有缺口、已達上限）回 false，照原本停給負責人。
     * 預審是 agent 自陳，只能退回、不能代替核准；不計入節點次數與自動交接額度。
     */
    boolean reviewScriptPin(Task task, FlowRun flow, ScriptPinChange.Pending pending) throws Exception {
        if (!ScriptPinReview.enabled(flow)) return false;
        String key = ScriptPinReview.key(pending);
        if (flow.pinReviewed.contains(key)) return false;
        flow.pinReviewed.add(key);
        flow.pinReviewOutcome = null;
        String planNode = ScriptPinReview.planNode(flow);
        String current = flow.node;
        if (planNode == null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "驗收腳本預審略過：找不到唯一一份已完成的測試計畫，照原本請負責人核准");
            return false;
        }
        Node reviewer = ScriptPinReview.reviewer(AgentDispatch.effective(flow, planNode));
        String from = flow.approvedPinHeads.get(pending.operation());
        String diff = null;
        List<String> changed = List.of();
        try { diff = workspaces.fileDiff(task.id(), from, pending.head(), pending.script()); } catch (Exception ignored) {}
        try { changed = workspaces.changedPathsBetween(task.id(), from != null ? from : workspaces.baseSha(task.id()).trim(), pending.head()); }
        catch (Exception ignored) {}
        var request = new ScriptPinReview.Request(pending, ScriptPinChange.origin(from), diff, changed, null);
        var prior = store.checkpoint(task.id());
        Checkpoint continuation = task.continuation();
        JsonNode report = null;
        String problem = null;
        flowNotices.state(task, Task.State.STAGE_RUNNING, "任務 #" + task.id() + " 驗收腳本預審中（送負責人核准前）");
        try {
            flow.node = planNode; flow.pinReview = request; task.continuation(null);
            for (int attempt = 0; attempt < 2; attempt++) {
                AgentRuntime.RuntimeResult result = executor.execute(task, flow, reviewer);
                audit.record(task.id(), reviewer.role(), AuditLog.ACTION_RUNTIME, "驗收腳本預審 " + pending.script() + "；節點=" + planNode
                        + "；配置=" + flow.snapshot.revision(), result.costEstimate(), result.sessionId());
                report = result.structuredOutput();
                problem = result.isError() ? "預審執行回報錯誤" : ScriptPinReview.reason(flow, planNode, pending.operation(), report);
                if (problem == null || result.isError()) break;
                flow.pinReview = request.withCorrection(ScriptPinReview.correction(problem));
            }
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            problem = Diagnostics.describe(e);
        } finally {
            flow.node = current; flow.pinReview = null; task.continuation(continuation);
            store.saveCheckpoint(prior.orElse(new Checkpoint(task.id(), ScriptPinReview.CHECKPOINT_ROLE, "", "", null, null, null, null)));
        }
        if (problem != null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "驗收腳本預審沒有完成，照原本請負責人核准：" + problem);
            store.saveFlow(task.id(), flow);
            return false;
        }
        var outcome = ScriptPinReview.outcome(report);
        flow.pinReviewOutcome = outcome;
        int used = flow.systemRetries.getOrDefault(ScriptPinReview.RETRY, 0);
        Node at = AgentDispatch.effective(flow, current);
        String owner = at == null ? null : FlowEngine.implementationOwner(flow, at);
        if (outcome.ready() || used >= ScriptPinReview.MAX_SEND_BACKS || owner == null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "驗收腳本預審" + (outcome.ready() ? "未發現缺口" : "仍有缺口"
                    + (owner == null ? "，找不到唯一的實作節點" : "，已退回 " + used + " 次達上限")) + "，請負責人核准：" + pending.script());
            store.saveFlow(task.id(), flow);
            return false;
        }
        flow.systemRetries.put(ScriptPinReview.RETRY, used + 1);
        flow.node = owner; flow.activeNode = null;
        flow.context = FlowContext.append(flow.context, ScriptPinReview.sendBack(pending, outcome));
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "驗收腳本預審發現 " + outcome.gaps().size() + " 個缺口，交回實作節點 "
                + owner + "（第 " + (used + 1) + "／" + ScriptPinReview.MAX_SEND_BACKS + " 次）；未請負責人核准、未新增權限：" + pending.script());
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + " 修改了驗收腳本 `" + pending.script()
                + "`。送你核准前，系統先請訂計畫的角色對照測試計畫預審，發現 " + outcome.gaps().size() + " 個缺口，已交回實作修改；"
                + "改好後會再預審，沒問題才請你核准。不需要你操作。");
        engine.run(task);
        return true;
    }
    StepAction verifyBeforeExecution(Task task, FlowRun flow, Node node) throws Exception {
        if (node.workspace()) engine.requireWorkspace(task, flow);
        if (node.gate() == Gate.SERVICE)
            SandboxE2e.requireDeploymentPin(flow, node, workspaces, task.id());
        // 驗收要跑的釘選腳本已在 commit 中改版：先請負責人核准，不跑到一半才被執行時檢查擋下。
        if (node.gate() == Gate.VERIFICATION && node.workspace())
            ScriptPinChange.requireCommitted(flow, flow.node, workspaces, task.id());
        String rehearsalNode = node.gate() == Gate.VERIFICATION ? flow.node
                : ServiceDelivery.postDevelopment(node) ? node.next() : null;
        if (rehearsalNode != null && SandboxE2e.documentRoute(flow).isEmpty()) {
            var operations = OperationContract.rehearsal(flow.snapshot.definition(), rehearsalNode);
            if (!operations.isEmpty()) {
                Node qa = AgentDispatch.effective(flow, rehearsalNode);
                executor.validateQaRehearsal(flow, qa, operations);
                Path receipt = verifier.rehearseQa(task, flow, rehearsalNode, qa, operations);
                if (receipt != null) audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                        "QA 配置試跑通過：" + receipt + "；正式驗收仍須取得本任務收據");
            }
        }
        flowNotices.state(task, Task.State.STAGE_RUNNING, "任務 #" + task.id() + " 節點 " + flow.node + "／角色 " + node.role() + " 處理中");
        if ((node.gate() == Gate.VERIFICATION || node.gate() == Gate.REVIEW)
                && IndependentVerifier.required(flow)) {
            if (!workspaces.clean(task.id())) {
                if (routeDirtyVerification(task, flow, node)) return StepAction.RECHECK;
                throw new IllegalStateException("系統驗證前工作區有未提交修改，且無法安全判定具 Git 寫入能力的責任節點");
            }
            boolean fresh = flow.independentEvidence == null;
            if (fresh) {
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id()
                        + " 正由系統在全新 clone 執行獨立驗證；收據會先交驗收角色核對。");
                try (var progress = new StageProgress(slack, store, task, "系統獨立驗證", props.progressIntervalSeconds(), true)) {
                    // 自動續驗在 verify 內、同一個 clone 進行（AutonomousRecovery.claimVerificationContinuation）；這裡只回報用了幾輪。
                    String verifiedHead = workspaces.headSha(task.id());
                    int roundsBefore = AutonomousRecovery.verificationRounds(flow, verifiedHead);
                    try { flow.independentEvidence = verifier.verify(task, flow); }
                    finally {
                        int rounds = AutonomousRecovery.verificationRounds(flow, verifiedHead) - roundsBefore;
                        if (rounds > 0) {
                            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "獨立驗證用完總時限，依 project.autonomy 在同一個 clone 自動續驗 "
                                    + rounds + " 輪（上限 " + AutonomousRecovery.of(flow).verificationContinuations() + "）；已通過的指令不重跑");
                            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id()
                                    + " 系統獨立驗證用完時限後，依管理者授權在同一個環境自動續驗了 " + rounds + " 輪，已通過的指令沒有重跑。");
                        }
                    }
                } catch (IndependentVerifier.CheckFailed failed) {
                    // 被中斷的驗證也會以非零結束，不能當成程式錯誤交回實作。
                    if (engine.interruptRequests.containsKey(task.id())) throw failed;
                    if (routeFailedCheck(task, flow, node, failed)) return StepAction.RECHECK;
                    throw failed;
                }
                store.saveFlow(task.id(), flow);
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "獨立驗證收據：" + flow.independentEvidence);
                flowNotices.shareE2eScreenshots(task, flow);
                if (flow.independentEvidence.docOnly())
                    slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id()
                            + " 只改了文件（系統依 git diff 判定 " + flow.independentEvidence.docOnlyChanges().size()
                            + " 個檔案），依專案設定略過建置與測試；QA 驗收、程式審查與 PR 核准照常。");
                var decisions = flow.independentEvidence.decisions();
                if (decisions != null && decisions.stream().anyMatch(d -> d.action() != VerificationPlan.Action.RUN))
                    slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id()
                            + " 系統獨立驗證依變更檔案判定：" + VerificationPlan.summary(decisions)
                            + "（略過＝變更不在該指令範圍；重用＝相同輸入先前已通過）。QA 驗收、程式審查與 PR 核准照常。");
                // 驗證指令全數正常結束才會走到這裡，收據有效可保留；但不再啟動驗收角色。
                if (engine.stopForInterrupt(task, flow)) return StepAction.STOP;
            }
            String invalid = verifier.blockingReason(flow, workspaces.headSha(task.id()));
            if (invalid != null) { flow.independentEvidence = null; throw new IllegalStateException(invalid + "；續跑時將重新執行系統驗證"); }
            TeamCatalog.require(SandboxE2e.documentRoute(flow).isEmpty() || flow.independentEvidence.docOnly(),
                    "文件驗收前變更範圍已改變，須重新規劃完整驗收");
            if (fresh) BranchRetirement.verified(audit, task, flow);
        }
        return StepAction.PROCEED;
    }

    /**
     * 驗收或審查開始前工作區有未提交修改。
     *
     * LIMITED 驗收可以補測試，但驗收角色跑在 Codex，其沙箱預設 .git 唯讀，永遠無法自己 commit。
     * 舊做法把修改交給實作節點提交，每次多繞「分析 → 實作 → 驗收」一整輪並消耗自動處理額度（#1019 三次）。
     * 修改全都在驗收節點允許寫入的路徑內、且不碰保護路徑時，由系統代為提交，回到驗收節點在新版本上重驗；
     * 否則維持原本的路由。
     */
    private boolean routeDirtyVerification(Task task, FlowRun flow, Node node) throws Exception {
        if (flowWorkspace.commitVerificationChanges(task, flow)) return true;
        if (node.gate() != Gate.VERIFICATION || node.scope() != Scope.LIMITED || flow.beforeHead == null) return false;
        List<String> changed = workspaces.auditPaths(task.id(), flow.beforeHead);
        if (changed.isEmpty() || changed.stream().anyMatch(path -> !PathRules.allows(node.writablePaths(), path)
                || PathRules.allows(flow.snapshot.definition().project().protectedPaths(), path))) return false;
        String targetId = FlowEngine.implementationOwner(flow, node);
        if (targetId == null) return false;
        String reason = "驗收節點產生了限寫範圍內的未提交變更：" + changed
                + "。請只核對並提交這些既有變更，完成配置建置後交回驗收；不得降低標準。";
        return returnForRepair(task, flow, node, targetId, workspaces.headSha(task.id()), reason,
                "工作區未提交變更經路徑稽核後，自動交給具 Git 寫入能力的節點 " + targetId + "；變更=" + changed);
    }

    private boolean returnForRepair(Task task, FlowRun flow, Node node, String targetId, String head,
                                    String reason, String detail) throws Exception {
        flow.lastBlockReason = Diagnostics.clip(reason, 4500);
        flow.context = FlowContext.append(flow.context, "系統責任路由：" + reason);
        flow.independentEvidence = null;
        AutomaticHandoff.begin(flow, flow.node, reason, head);
        flow.activeNode = null;
        task.continuation(null);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, detail);
        engine.transition(task, flow, node, targetId, true);
        return true;
    }

    /** 保留失敗證據，依快照交受阻分流或原實作節點，重驗仍由系統執行。 */
    private boolean routeFailedCheck(Task task, FlowRun flow, Node node, IndependentVerifier.CheckFailed failed) throws Exception {
        var route = WorkScheduler.failureTarget(flow, node);
        String trace = BranchRetirement.observe(audit, task, flow, route);
        String targetId = route.target();
        if (targetId == null) return false;
        Node target = flow.snapshot.definition().nodes().get(targetId);
        String head = workspaces.headSha(task.id());
        String reason = "系統獨立驗證未通過（" + String.join(" ", failed.argv()) + "，exit=" + failed.exitCode()
                + "，commit=" + head + "）。請依原始紀錄判斷根因與責任，依核准範圍分流或修正後重新驗證。"
                + "若專案規則、文件與實際證據矛盾，指出差異並提出修正要求。不得略過測試或放寬驗收。"
                + "無法在授權範圍內解決時，實作回報填 BLOCKED、quality_gate.verify_passed 填 false，記為無法核實不能通過。"
                + "\n失敗摘要：\n" + failed.summary() + "\n完整紀錄：" + failed.log();
        var finding = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("source", IndependentVerifier.FINDING_SOURCE).put("commit", head).put("exit_code", failed.exitCode())
                .put("failure_summary", failed.summary()).put("log", failed.log());
        finding.putArray("argv").addAll(failed.argv().stream().map(com.fasterxml.jackson.databind.node.TextNode::valueOf).toList());
        BranchRetirement.mark(finding, trace, targetId);
        flow.blockedFindings.put(flow.node, finding);
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "任務 #" + task.id() + " 系統驗證沒有通過：已自動交回"
                        + flow.snapshot.definition().roles().get(target.role()).name()
                        + "判讀證據，修正後仍須重驗；這一步不需要你處理。\n失敗摘要：\n"
                        + Diagnostics.clip(failed.summary(), 900));
        return returnForRepair(task, flow, node, targetId, head, reason,
                "獨立驗證指令失敗，自動交回節點 " + targetId + "；commit=" + head + "；紀錄=" + failed.log());
    }
}
