package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 中斷、執行錯誤與受控恢復。 */
final class FlowRecovery {
    private final FlowEngine engine;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final IndependentVerifier verifier;
    private final ErrorExplainer explainer;
    private final FlowNotices flowNotices;
    private final FlowVerification flowVerification;
    private final FlowServiceArtifacts flowServiceArtifacts;

    FlowRecovery(FlowEngine engine,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            IndependentVerifier verifier,
            ErrorExplainer explainer,
            FlowNotices flowNotices,
            FlowVerification flowVerification,
            FlowServiceArtifacts flowServiceArtifacts) {
        this.engine = engine;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.verifier = verifier;
        this.explainer = explainer;
        this.flowNotices = flowNotices;
        this.flowVerification = flowVerification;
        this.flowServiceArtifacts = flowServiceArtifacts;
    }

    void handleFlowFailure(Task task, FlowRun flow, NodeAttempt attempt, Exception e) {
        if (flowNotices.aborted(task)) return;
        // 程序是被要求停掉的，失敗訊息只是結果，不走系統重試或錯誤回報。activeNode 保留，
        // 停止訊息會提供「繼續執行」，續跑沿用原 session 且不再計次。
        // 越界寫入等安全問題不能被「使用者要求中斷」掩蓋，照原本的錯誤處理停下並記錄。
        if (!(e instanceof SecurityException) && engine.stopForInterrupt(task, flow)) return;
        ScriptPinChange.Changed pinChanged = ScriptPinChange.Changed.find(e);
        if (pinChanged != null) {
            // 還沒啟動 agent：還原本輪計數與一次性授權，等負責人核准新版腳本，不算一次失敗。
            attempt.restore(flow, true);
            flow.activeNode = null; task.continuation(null);
            try {
                if (flowVerification.reviewScriptPin(task, flow, pinChanged.pending())) return;
            } catch (Exception interrupted) {
                if (flowNotices.aborted(task)) return;
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "驗收腳本預審中斷，照原本請負責人核准：" + Diagnostics.describe(interrupted));
            }
            flowVerification.waitForScriptPin(task, flow, pinChanged.pending());
            return;
        }
        RuntimeTimedOut timedOut = RuntimeTimedOut.find(e);
        if (timedOut != null && timedOut.phase() != RuntimeTimedOut.Phase.PREFLIGHT
                && timedOut.cleanup().status() == com.zipe.aiteam.sandbox.SandboxUnitCleanup.Status.CONFIRMED) {
            Node interrupted = AgentDispatch.effective(flow, flow.node);
            if (interrupted != null) {
                try {
                    OperationDisposition operation = engine.reconcileOperations(task, flow, interrupted, null, true);
                    if (operation == OperationDisposition.STOP) return;
                    if (operation == OperationDisposition.RESUME) { engine.run(task); return; }
                } catch (Exception reconciliationFailure) {
                    e.addSuppressed(reconciliationFailure);
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                            "長作業對帳受阻，保留現場：" + Diagnostics.describe(reconciliationFailure));
                }
            }
            if (autonomousTimeoutRecovery(task, flow, timedOut)) return;
        }
        QuotaExceeded quota = QuotaExceeded.find(e);
        com.zipe.aiteam.runtime.RuntimeUsageError usage = com.zipe.aiteam.runtime.RuntimeUsageError.find(e);
        com.zipe.aiteam.runtime.ProviderRefusal refusal = com.zipe.aiteam.runtime.ProviderRefusal.find(e);
        // 「繼續執行」接回原 session 時不計次（attempt.countedNode 為 null），拒答仍屬於執行中的節點。
        String refusalNode = refusal == null ? null : attempt.countedNode != null ? attempt.countedNode
                : flow.node != null && flow.node.equals(flow.activeNode) ? flow.node : null;
        if (quota != null && store.checkpoint(task.id()).isPresent()) {
            store.saveFlow(task.id(), flow);
            store.saveCheckpoint(store.checkpoint(task.id()).orElseThrow().withReason(quota.getMessage()));
            flowNotices.state(task, Task.State.WAITING_QUOTA, "任務 #" + task.id() + " 等待額度，原節點與配置已保存");
            String message = "任務 #" + task.id() + " 已因額度停止。\n"
                    + com.zipe.aiteam.task.QuotaMessage.resetLine(quota.getMessage(), java.time.Instant.now())
                    + "系統將安排自動續跑並另行回報嘗試時間，也可手動按繼續。沿用原角色、runtime 與配置。"
                    + "\n（技術細節已記錄在稽核紀錄。）";
            // 額度用完時不呼叫說明 agent：同一個帳號的額度也用完了，只會白等逾時。
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "額度停止：" + Diagnostics.describe(e));
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), message, SlackBlocks.quotaBlocks(task.id(), message));
        } else if (usage != null && attempt.countedNode != null) {
            // 參數沒被 CLI 接受，模型完全沒被呼叫：把本輪的計數與一次性授權還原，
            // 否則我們自己的 bug 會吃掉真人核准，逼使用者重跑整套核准流程。
            attempt.restore(flow, false);
            flow.activeNode = null; task.continuation(null);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR,
                    "CLI 用法錯誤，未呼叫模型；已還原節點 " + attempt.countedNode + " 的次數"
                  + (attempt.usedRecovery ? "與一次受控恢復授權" : "") + "。" + Diagnostics.describe(e));
            flowNotices.waitHumanForError(task, flow, "本次沒有真的執行 agent：系統送出的執行參數被工具拒絕，這是系統本身的缺陷，不是你或 agent 的問題。"
                  + "\n這一步（" + attempt.countedNode + "）的重跑次數"
                  + (attempt.usedRecovery ? "與一次性受控恢復授權" : "")
                  + (attempt.usedAutomaticHandoff != null ? "及自動處理額度" : "")
                  + "已還原，用量與你的核准都不受影響。"
                  + "\n管理者修正並部署後直接續跑即可，不需重新核准。", e);
        } else if (refusal != null && refusalNode != null) {
            // 供應商的安全機制拒答，模型沒有交出工作：有計次就還原本輪計數與一次性授權；「繼續執行」接回原 session 時本來就不計次。
            // 先開新對話重試，再被拒就換同節點另一個 runtime 的合格候選角色，都失敗才停給人（#1072）。
            String current = AgentDispatch.effective(flow, refusalNode).role();
            String nextRole = flow.dialogue ? null : FlowEngine.refusalRecoveryRole(flow, refusalNode, current, refusal.runtime());
            attempt.restore(flow, true);
            flow.activeNode = null; task.continuation(null);
            if (nextRole == null) {
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR,
                        "模型拒答，自動重試與換角色都已用完或沒有可換的角色，停給人。" + Diagnostics.describe(e));
                flowNotices.waitHumanForError(task, flow, "「" + FlowNotices.stepName(flow) + "」的 AI 模型被供應商的安全機制拒答，模型沒有做任何修改。"
                        + "系統已自動開新對話重試，也試過換其他可用的角色，仍無法完成（或這一步沒有其他可換的角色）。"
                        + "這一步的重跑次數已還原，這次不算一次失敗。"
                        + "\n\n*需要誰處理*\n你：通常是需求或附件的某些字句觸發了安全機制。請在這串回覆中換個說法補充需求，"
                        + "或請管理者把這一步改由其他模型的角色負責，再按「繼續執行」。", e);
            } else {
                boolean switched = !nextRole.equals(current);
                int retry = flow.systemRetries.merge(refusalNode + REFUSAL_RETRY, 1, Integer::sum);
                var roles = flow.snapshot.definition().roles();
                if (attempt.countedNode == null) {
                    // 接回原 session 的這輪沒計次，但改開新對話會被當成新的一輪計次：先抵銷，讓重試同樣不計次。
                    flow.visits.merge(refusalNode, -1, Integer::sum);
                    flow.transitions = Math.max(0, flow.transitions - 1);
                    flow.repeats.merge(refusalNode, -1, Integer::sum);
                }
                if (switched) {
                    AgentDispatch.Assignment previous = flow.assignments.get(refusalNode);
                    AgentDispatch.save(flow, new AgentDispatch.Assignment(refusalNode, refusalNode, nextRole,
                            "原負責角色 " + current + " 開新對話後仍被模型供應商拒答，系統改派同一階段另一個 runtime 的候選角色",
                            previous != null ? previous.instruction() : "接手同一階段的工作，完成原本的階段契約。"));
                }
                flow.context = FlowContext.append(flow.context, "系統自動重試：上一輪被模型供應商的安全機制拒答，沒有交出結果；"
                        + (switched ? "這一輪改由 " + nextRole + " 接手同一階段。" : "這一輪改開新對話重做同一階段。")
                        + "先確認工作區現況，已完成的部分不要重做。");
                store.saveFlow(task.id(), flow);
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                        "模型拒答自動恢復（第 " + retry + "／" + REFUSAL_RECOVERIES + " 次）：節點 " + refusalNode
                                + (switched ? "，改派 " + current + " → " + nextRole : "，同角色開新 session")
                                + "；已還原本輪計數與一次性授權。" + Diagnostics.describe(e));
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：「" + FlowNotices.stepName(flow)
                        + "」的 AI 模型被供應商的安全機制拒答，沒有做任何修改。"
                        + (switched ? "系統已改由 " + roles.get(nextRole).name() + "（" + roles.get(nextRole).runtime() + "）接手"
                                    : "系統已開新對話重試")
                        + "，這一步不需要你處理。");
                engine.run(task);
            }
        } else if (com.zipe.aiteam.runtime.ProviderAccessDenied.find(e) != null) {
            // 帳號／登入被供應商拒絕，模型沒有做任何工作：還原本輪計數與一次性授權，
            // 否則帳號恢復前每按一次繼續都會吃掉重跑次數（#1042）。不自動重試：帳號何時恢復系統無從得知。
            if (attempt.countedNode != null) {
                attempt.restore(flow, true);
                flow.activeNode = null; task.continuation(null);
            }
            flowNotices.waitHumanForError(task, flow, attempt.countedNode == null ? ""
                    : "這一步（" + attempt.countedNode + "）的重跑次數"
                      + (attempt.usedRecovery ? "與一次性受控恢復授權" : "")
                      + (attempt.usedAutomaticHandoff != null ? "及自動處理額度" : "")
                      + "已還原，這次不算一次失敗。", e);
        } else if (attempt.countedNode != null && SystemFailure.transientFailure(e)
                && flow.systemRetries.getOrDefault(attempt.countedNode, 0) < SystemFailure.RETRY_LIMIT) {
            // 系統自己沒跑起來，不是工作有問題：還原本輪計數與一次性授權後自動再試一次，
            // 不必等人按。連續失敗到上限才交給人。
            attempt.restore(flow, true);
            flow.activeNode = null; task.continuation(null);
            int retry = flow.systemRetries.merge(attempt.countedNode, 1, Integer::sum);
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR,
                    "系統層失敗，第 " + retry + "／" + SystemFailure.RETRY_LIMIT + " 次自動重試；"
                            + "已還原本輪計數與一次性授權。" + Diagnostics.describe(e));
            engine.run(task);
        } else {
            // 技術細節由 explainer 寫進稽核紀錄（ERROR），這裡不重複記錄。
            flowNotices.waitHumanForError(task, flow, SystemFailure.transientFailure(e)
                    ? "系統連續 " + SystemFailure.RETRY_LIMIT + " 次都沒能把這一步跑起來，這是系統或環境問題，不是工作內容有問題。"
                    : "", e);
        }
    }

    /**
     * 模型逾時、也沒有長作業可接續時，依 project.autonomy 自動接續原 session（與按「繼續執行」相同：
     * activeNode 保留、不計次），時限改用 autonomy.maxTimeoutSeconds。#1053 實作寫完檔案後只是時間不夠，
     * 卻要等人回來按一次繼續。次數與「沒有進展就停」的判斷在 {@link AutonomousRecovery}。
     */
    private boolean autonomousTimeoutRecovery(Task task, FlowRun flow, RuntimeTimedOut timedOut) {
        if (flow.dialogue || flow.node == null || !flow.node.equals(flow.activeNode) || flowNotices.aborted(task)) return false;
        Node node = AgentDispatch.effective(flow, flow.node);
        if (node == null) return false;
        String fingerprint = "no-workspace", workspace = null;
        try {
            if (node.workspace() && flow.workspaceReady && workspaces.exists(task.id())) {
                String head = workspaces.headSha(task.id());
                List<String> dirty = workspaces.uncommittedPaths(task.id());
                fingerprint = head + ":" + (dirty.isEmpty() ? "clean" : workspaces.uncommittedFingerprint(task.id()));
                workspace = "HEAD=" + head + (dirty.isEmpty() ? "，沒有未提交修改"
                        : "，未提交修改 " + dirty.size() + " 個：" + Diagnostics.clip(String.join("、", dirty), 800));
            }
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "無法讀取工作區現況，不自動接續逾時節點：" + Diagnostics.describe(e));
            return false;
        }
        int attempt = AutonomousRecovery.claimTimeoutRecovery(flow, flow.node, fingerprint);
        if (attempt == 0) return false;
        int limit = AutonomousRecovery.of(flow).modelTimeoutRecoveries();
        int elapsed = (int) Math.max(1, timedOut.timeout().toMinutes());
        int next = Math.max(1, AutonomousRecovery.timeoutSeconds(flow, flow.node, node) / 60);
        boolean stalled = timedOut.phase() == RuntimeTimedOut.Phase.STALLED;
        flow.context = FlowContext.append(flow.context, stalled ? AutonomousRecovery.stallContext(elapsed, next, workspace)
                : AutonomousRecovery.timeoutContext(elapsed, next, workspace));
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                (stalled ? "模型串流停滯自動重試" : "模型逾時自動接續") + "（project.autonomy）：節點 " + flow.node + "，第 " + attempt + "／" + limit
                        + (stalled ? " 次，改開新 session" : " 次，沿用原 session") + "，時限 " + next + " 分鐘；未重設計數、未新增權限或核准。"
                        + Diagnostics.describe(timedOut));
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：「" + FlowNotices.stepName(flow)
                + (stalled ? "」的模型連續 " + elapsed + " 分鐘沒有任何回應，系統已提早中止，工作區修改沒有遺失。依管理者授權的自主恢復，系統改開新對話重試"
                        : "」跑了約 " + elapsed + " 分鐘碰到時限，工作沒有遺失。依管理者授權的自主恢復，系統自動接著做")
                + "（第 " + attempt + "／" + limit + " 次，時限 " + next + " 分鐘），這一步不需要你處理。");
        engine.run(task);
        return true;
    }
    /** Compatibility entry used when no central queue was supplied. */
    void recover(Task task) { recover(task, null); }

    void resumeConfirmedReview(Task task, Consumer<Runnable> enqueue) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        JsonNode confirmation = flow.blockedFindings.get(flow.node);
        if (task.state() != Task.State.AWAIT_HUMAN || confirmation == null
                || !"question".equals(confirmation.path("route").asText())
                || !flow.systemRetries.containsKey(flow.node + ContractRecovery.GATE_ONLY)
                || !IssueTracker.revision(flow).equals(confirmation.path("issue_revision").asText())
                || !props.allowedUsers().contains(flow.acceptanceOwner))
            throw new IllegalArgumentException("沒有已確認且停在需求路由的 QA 報告可接續");
        try {
            if (!resumeConfirmedReview(task, flow, enqueue))
                throw new IllegalArgumentException("無法核實同一提交的需求、驗收與獨立執行證據");
        } catch (Exception e) {
            throw new IllegalStateException("無法接續既有驗收結果：" + Diagnostics.describe(e), e);
        }
    }

    boolean resumeConfirmedReview(Task task, FlowRun flow, Consumer<Runnable> enqueue) throws Exception {
        if (!flow.workspaceReady || !workspaces.exists(task.id()) || !workspaces.clean(task.id())) return false;
        String head = workspaces.headSha(task.id());
        var target = ContractRecovery.confirmedReview(flow, head);
        if (target == null) return false;
        var qa = flow.snapshot.definition().nodes().get(target.verification());
        JsonNode report = flow.blockedFindings.get(target.verification());
        String revision = IssueTracker.revision(flow);
        String priorAlias = flow.issueRevisionAliases.put(revision, target.checkedRevision());
        var previousEvidence = flow.independentEvidence;
        boolean recovered = false;
        try {
            if (FlowGates.blockingReason(qa, report, flow) != null) return false;
            if (IndependentVerifier.required(flow) && verifier.blockingReason(flow, head) != null) {
                flow.independentEvidence = verifier.reuseOnly(task, flow);
                if (verifier.blockingReason(flow, head) != null) return false;
            }
            if (!head.equals(workspaces.headSha(task.id())) || !workspaces.clean(task.id())) return false;
            if (enqueue != null && !store.claimState(task.id(), Task.State.AWAIT_HUMAN, Task.State.RESUME_QUEUED))
                return false;
            if (enqueue != null) task.state(Task.State.RESUME_QUEUED);
            String intake = flow.node;
            ContractRecovery.restore(flow, target.verification(), head);
            flow.node = target.verification();
            IssueTracker.rememberEvidence(flow, qa, report, head);
            HandoffContext.recordTransition(flow, target.review());
            flow.node = target.review();
            flow.systemRetries.remove(intake + IssueTracker.DECISION_CONFIRM);
            flow.systemRetries.remove(intake + ContractRecovery.GATE_ONLY);
            flow.blockedFindings.remove(intake);
            flow.pendingDispatch = null;
            flow.activeNode = null;
            flow.lastBlockReason = null;
            task.continuation(null);
            AutomaticHandoff.clear(flow);
            store.saveFlow(task.id(), flow);
            recovered = true;
        } finally {
            if (!recovered) {
                if (priorAlias == null) flow.issueRevisionAliases.remove(revision);
                else flow.issueRevisionAliases.put(revision, priorAlias);
                flow.independentEvidence = previousEvidence;
            }
        }
        String message = "已依負責人確認沿用同一提交的 QA 報告與核實的獨立驗證收據，直接送審；commit=" + head;
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, message);
        if (enqueue != null) FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：" + message);
        return true;
    }

    void recover(Task task, Consumer<Runnable> enqueue) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        var serviceTarget=flow.snapshot.definition().project().serviceTarget();
        Node interrupted=AgentDispatch.effective(flow,flow.node);
        boolean serviceDiagnostic=ServiceSupport.serviceDialogue(flow)
                || (!flow.dialogue && interrupted!=null && interrupted.gate()==Gate.SERVICE
                    && flow.node.equals(flow.activeNode) && flow.workspaceReady && operationWorkspaceClean(task));
        if(enqueue!=null && serviceDiagnostic && serviceTarget!=null
                && (task.state()==Task.State.STAGE_RUNNING || task.state()==Task.State.RESUME_QUEUED)
                && ServiceSupport.recoverable(props.homePath(),task.id(),flow.dialogue?flow.parentId:task.id(),serviceTarget.name())
                && flowServiceArtifacts.supportGeneration(task,flow).equals(ServiceSupport.job(props.homePath(),task.id()).path("generation").asText())) {
            if(!store.claimState(task.id(),task.state(),Task.State.RESUME_QUEUED))return;
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"服務重啟接回同身分與來源的持久診斷，不重開部署或更改父任務");
            FlowEngine.queue(enqueue,task,()->engine.run(store.find(task.id()).orElseThrow()));return;
        }
        if (enqueue != null && (task.state().isRunning() || task.state()==Task.State.RESUME_QUEUED) && flow.node.equals(flow.activeNode)
                && !engine.operationBatch(task, flow).empty()) {
            enqueueOperationRecovery(task, flow, enqueue, "服務重啟後接回原長作業與檢查點，不重新提交已成功操作");
            return;
        }
        if (task.state().isRunning() || task.state() == Task.State.QUEUED || task.state() == Task.State.RESUME_QUEUED)
            flowNotices.waitHumanExplained(task, flow, "服務重啟中斷，保留原配置、工作區與節點；不自動重跑。");
    }
    /** Administrator-selected recovery, bound to an executor-verified current-source journal. */
    void resumeOperationTask(Task task, Consumer<Runnable> enqueue) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        if (task.state() != Task.State.AWAIT_HUMAN || flow.dialogue || !flow.node.equals(flow.activeNode)
                || !operationWorkspaceClean(task) || engine.operationBatch(task, flow).empty())
            throw new IllegalArgumentException("沒有可核對的同來源長作業檢查點，保留原任務；不重新部署或偽造完成");
        enqueueOperationRecovery(task, flow, enqueue, "管理者依既有授權指定對帳長作業，只接續未完成操作");
    }
    private void enqueueOperationRecovery(Task task, FlowRun flow, Consumer<Runnable> enqueue, String reason) {
        Task.State from = task.state();
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        flow.context = FlowContext.append(flow.context, reason + engine.operationBatch(task, flow).notice());
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, reason);
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "任務 #" + task.id() + " 已接回已保存的作業結果，將自動補做剩餘步驟；不需要重新部署或重新核准。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }

    private boolean operationWorkspaceClean(Task task) {
        try { return workspaces.clean(task.id()); }
        catch (com.zipe.aiteam.workspace.WorkspaceManager.WorkspaceException e) {
            throw new IllegalStateException("長作業工作區無法核對，保留現場", e);
        }
    }
}
