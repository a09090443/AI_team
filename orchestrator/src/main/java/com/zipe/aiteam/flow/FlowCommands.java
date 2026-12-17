package com.zipe.aiteam.flow;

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

/** 核准指令、負責人操作與續跑排隊。 */
final class FlowCommands {
    private final FlowEngine engine;
    private final TeamCatalog catalog;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final FlowNotices flowNotices;
    private final FlowPublication flowPublication;
    private final FlowSuccessors flowSuccessors;
    private final FlowReports flowReports;

    FlowCommands(FlowEngine engine,
            TeamCatalog catalog,
            AiTeamProperties props,
            TaskStore store,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            FlowNotices flowNotices,
            FlowPublication flowPublication,
            FlowSuccessors flowSuccessors,
            FlowReports flowReports) {
        this.engine = engine;
        this.catalog = catalog;
        this.props = props;
        this.store = store;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.flowNotices = flowNotices;
        this.flowPublication = flowPublication;
        this.flowSuccessors = flowSuccessors;
        this.flowReports = flowReports;
    }

    /**
     * 「修好了，請它重驗」輸入視窗打開當下要顯示與送出的「驗收節點 commit」。
     * 開窗時才查 HEAD：使用者是在看到停止訊息之後才自己修好並 commit 的。
     */
    Optional<String> remediationTarget(Task task) {
        if (task.state() != Task.State.AWAIT_HUMAN) return Optional.empty();
        FlowRun flow = store.flow(task.id()).orElse(null);
        if (flow == null || !workspaces.exists(task.id())) return Optional.empty();
        String node = HumanOptions.remediationNode(flow);
        if (node == null) return Optional.empty();
        try { return Optional.of(node + " " + workspaces.headSha(task.id())); }
        catch (Exception e) { return Optional.empty(); }
    }

    /** 只讀既有結果，不呼叫模型、不改狀態、不推進流程；任何任務狀態都可以用。 */
    private void readOnlyView(Task task, FlowRun flow, String feedback) {
        if (feedback.startsWith("檢視完整報告")) {
            String wanted = feedback.substring("檢視完整報告".length()).trim();
            var stages = task.stages();
            if (wanted.isEmpty()) {
                // 沒指定就用目前節點；它還沒有結果時退回最後一個有結果的節點。
                wanted = stages.containsKey(flow.node) ? flow.node
                        : stages.keySet().stream().reduce((a, b) -> b).orElse("");
            }
            var outcome = wanted.isEmpty() ? null : stages.get(wanted);
            if (outcome == null || outcome.result() == null) {
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                        "找不到節點「" + Diagnostics.safe(wanted) + "」的報告。"
                      + (stages.isEmpty() ? "這個任務還沒有任何階段結果。"
                                          : "可查詢的節點：" + String.join("、", stages.keySet())));
            } else {
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                        "任務 #" + task.id() + "／節點 " + Diagnostics.safe(wanted) + " 的完整報告：\n"
                      + com.zipe.aiteam.slack.SlackReport.render(outcome.result()));
            }
            return;
        }
        var current = flow.snapshot.definition().nodes().get(flow.node);
        String plan = current == null ? null : current.plan();
        if (plan == null) {
            var plans = flow.snapshot.definition().nodes().entrySet().stream()
                    .filter(e -> e.getValue().gate() == Gate.TEST_PLAN && flow.receipts.containsKey(e.getKey()))
                    .map(Map.Entry::getKey).toList();
            if (plans.size() == 1) plan = plans.getFirst();
        }
        if (plan == null) slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "無法唯一識別待審計畫，請管理者確認節點；未續跑。");
        // 已核准的計畫只是叫出來看：不附核准按鈕，避免看起來像還在等你核准。
        else flowNotices.presentPlan(task, flow, plan, task.state() == Task.State.AWAIT_HUMAN && PlanApproval.blockingReason(flow, plan) != null);
    }

    /**
     * 負責人選了 agent 提出的結案選項：系統直接結束任務，不再交回分流。
     * 狀態沿用 ABORTED（不新增狀態，舊版 JAR 仍讀得懂），以 OWNER_CLOSE 紀錄區分，啟動清理時保留工作區。
     */
    private void closeByOwner(Task task, FlowRun flow, Task.State from, String user, String choice) {
        String reply = from != Task.State.AWAIT_HUMAN ? "任務 #" + task.id() + " 目前為 " + from + "，只有停下等人時才能結案。"
                : !user.equals(flow.acceptanceOwner) ? "只有驗收負責人可以結案任務 #" + task.id() + "。" : null;
        if (reply != null) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), reply); return; }
        if (!store.claimState(task.id(), from, Task.State.ABORTED)) return;
        task.state(Task.State.ABORTED);
        String inventory = closureInventory(task, flow);
        audit.record(task.id(), user, AuditLog.ACTION_OWNER_CLOSE,
                "負責人結案（工作區保留）" + (choice.isBlank() ? "" : "：" + Diagnostics.clip(choice, 600)) + inventory);
        audit.stateChange(task, from, task.state(), user);
        postOwnerClosed(task, flow, inventory);
    }

    private String closureInventory(Task task, FlowRun flow) {
        String note = "本次結案未開 PR、未更新共用配置。任務專屬腳本 " + flow.taskPins.keySet() + "。";
        if (!flow.workspaceReady) return note + "尚未建立工作區。";
        try {
            String id = task.id();
            var changed = new HashSet<>(workspaces.changedPathsSinceBase(id));
            var dirty = workspaces.uncommittedPaths(id);
            changed.addAll(dirty);
            var affected = new TreeSet<String>();
            var operations = flow.snapshot.definition().project().operations();
            if (operations != null) operations.forEach((key, op) -> {
                if (op.scriptSha256() != null && changed.contains(OperationContract.scriptRelative(op))) affected.add(key);
            });
            return note + "相對任務基準有 " + workspaces.commitsSinceBase(id).size() + " 筆提交，未提交檔案 "
                    + dirty.size() + " 個，涉及釘選操作 " + affected + "。尚未核實遠端合併狀態。";
        } catch (Exception e) {
            return note + "工作區差異未查明。" + Diagnostics.safe(Diagnostics.describe(e));
        }
    }

    private void postOwnerClosed(Task task, FlowRun flow, String inventory) {
        String text = "任務 #" + task.id() + " 已由 <@" + flow.acceptanceOwner + "> 結案。工作區保留。" + inventory;
        Instant closedAt = store.updatedAt(task.id()).orElse(null);
        Instant deadline = closedAt == null ? null : closedAt.plus(OWNER_CLOSE_UNDO_WINDOW);
        if (deadline != null && Instant.now().isBefore(deadline)
                && audit.latestOwnerClose(task.id(), flow.acceptanceOwner).filter(at -> !at.isBefore(closedAt)).isPresent()) {
            String timestamp = "<!date^" + deadline.getEpochSecond() + "^{date_num} {time_secs}|" + deadline + ">";
            text += "驗收負責人可在 " + timestamp + " 前撤銷結案。";
            if (slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text,
                    HumanGate.single(task.id(), text, HumanOptions.REOPEN_COMMAND,
                            HumanOptions.REOPEN_COMMAND + " " + closedAt)) != null) return;
            text += " 請送出 `補充 #" + task.id() + " " + HumanOptions.REOPEN_COMMAND + "`。";
        }
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text);
    }

    private void reopenOwnerClosed(Task task, FlowRun flow, String user, String token) {
        Instant closedAt = store.updatedAt(task.id()).orElse(null);
        Instant now = Instant.now();
        String reason = !user.equals(flow.acceptanceOwner) ? "只有驗收負責人可以撤銷結案。"
                : task.state() != Task.State.ABORTED || flow.successor != null || closedAt == null
                        || audit.latestOwnerClose(task.id(), user).filter(at -> !at.isBefore(closedAt)).isEmpty()
                        ? "目前沒有可撤銷的負責人結案。"
                : !token.isEmpty() && !token.equals(closedAt.toString()) ? "這張撤銷結案卡已失效。"
                : !now.isBefore(closedAt.plus(OWNER_CLOSE_UNDO_WINDOW)) ? "已超過 5 小時的撤銷期限。" : null;
        if (reason != null) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), reason);
            return;
        }
        if (!store.reopenOwnerClosed(task.id(), closedAt, now)) return;
        task.state(Task.State.AWAIT_HUMAN);
        audit.record(task.id(), user, AuditLog.ACTION_RECOVERY, "撤銷負責人結案");
        audit.stateChange(task, Task.State.ABORTED, task.state(), user);
        flowNotices.postHumanOptions(task, flow, "已撤銷任務 #" + task.id() + " 的結案，回到人工確認。", true);
    }

    /**
     * 「看差異」與「核准新版驗收腳本」。核准綁定操作、新雜湊與 commit，只有任務負責人能按；
     * 核准後只更新任務快照，並直接排回佇列接續。合併後才核對共用配置。
     */
    private void approveScriptPin(Task task, FlowRun flow, String feedback, String user, Task.State from, Consumer<Runnable> enqueue) {
        ScriptPinChange.Pending pending = flow.pendingScriptPin;
        if (pending == null || from != Task.State.AWAIT_HUMAN) {
            flowNotices.postHumanOptions(task, flow, "目前沒有等待核准的驗收腳本。\n", true); return;
        }
        if (feedback.equals(ScriptPinChange.DIFF)) {
            String diff, approvedFrom = flow.approvedPinHeads.get(pending.operation());
            try { diff = workspaces.fileDiff(task.id(), approvedFrom, pending.head(), pending.script()); }
            catch (Exception e) { diff = null; audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "無法取得驗收腳本差異：" + Diagnostics.describe(e)); }
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), diff == null
                    ? "暫時無法取得 `" + pending.script() + "` 的差異；可以在工作區或 PR 查看 commit " + pending.head() + "。"
                    : ScriptPinChange.diffMessage(pending, diff, approvedFrom));
            return;
        }
        if (!user.equals(flow.acceptanceOwner)) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "只有任務負責人 <@" + flow.acceptanceOwner + "> 可以核准新版驗收腳本；未做任何變更。"); return;
        }
        try {
            if (!feedback.trim().equals(ScriptPinChange.approveCommand(pending)))
                throw new IllegalArgumentException("核准內容與目前等待核准的版本不符；請按最新訊息上的按鈕。");
            String head = workspaces.headSha(task.id());
            if (!head.equals(pending.head()))
                throw new IllegalArgumentException("任務的 commit 已經改變，這個核准已過期；請按「重新整理選項」。");
            String current = ScriptPinChange.sha256(workspaces.readCommittedText(task.id(), head, pending.script(), 1_048_576));
            if (!current.equals(pending.actual()))
                throw new IllegalArgumentException("驗收腳本內容與等待核准的版本不同；請按「重新整理選項」。");
            var op = flow.snapshot.definition().project().operations().get(pending.operation());
            if (op == null || !pending.expected().equals(op.scriptSha256()))
                throw new IllegalArgumentException("任務配置中的驗收腳本版本已改變；請按「重新整理選項」。");
        } catch (IllegalArgumentException e) {
            flowNotices.postHumanOptions(task, flow, e.getMessage() + "\n", true); return;
        } catch (Exception e) {
            flowNotices.tellUser(task, "核准驗收腳本前的核對沒有完成，未做任何變更。", e); return;
        }
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        String before = flow.snapshot.revision();
        try {
            ScriptPinChange.apply(flow, pending);
        } catch (Exception e) {
            restoreWaitingState(task);
            flowNotices.tellUser(task, "套用核准沒有完成，任務維持原狀。", e); return;
        }
        flow.lastBlockReason = null;
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "核准新版釘選腳本 " + pending.script() + "（" + pending.operation() + "）"
                + pending.expected() + " → " + pending.actual() + "，commit=" + pending.head()
                + "；任務配置 " + before + " → " + flow.snapshot.revision() + "；計畫核准沿用、驗收與審查證據失效");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "已核准新版驗收腳本 `" + pending.script() + "`，任務已排入佇列，接著部署與驗收（不必再按續跑）。核准驗收腳本不等於核准 PR。\n"
                        + "僅更新本任務。承接時重查腳本，PR 合併並核對基準後才更新共用配置。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }

    private void restoreWaitingState(Task task) {
        if (store.claimState(task.id(), Task.State.RESUME_QUEUED, Task.State.AWAIT_HUMAN)) task.state(Task.State.AWAIT_HUMAN);
    }

    void resume(Task task, String feedback, String user, Consumer<Runnable> enqueue) {
        if (!props.allowedUsers().contains(user)) return;
        // 唯讀查看在任何狀態都可以：計畫自動核准後任務已在執行，「檢視測試計畫」以前一律被下一行的狀態檢查擋掉。
        String command = feedback == null ? "" : feedback.trim();
        if (command.equals(HumanOptions.PR_FEEDBACK_COMMAND) || command.startsWith(HumanOptions.PR_FEEDBACK_COMMAND + " ")) {
            flowPublication.reportPrIssue(task, user, null, command.substring(HumanOptions.PR_FEEDBACK_COMMAND.length()).strip(), enqueue);
            return;
        }
        FlowRun flow = store.flow(task.id()).orElseThrow();
        if (command.equals(HumanOptions.STATUS_COMMAND) && task.state() == Task.State.AWAIT_PR_APPROVAL) {
            flowPublication.postConfiguredApproval(task, flow, "任務 #" + task.id() + " 等待核准 PR。\ncommit=" + flow.approvalHead);
            return;
        }
        if (command.startsWith("檢視完整報告") || command.equals("檢視測試計畫")) {
            readOnlyView(task, flow, command); return;
        }
        if (command.equals(BrowserE2e.COMMAND) && !flow.dialogue) {
            flowReports.enableBrowserE2e(task, flow, user, enqueue); return;
        }
        if (command.equals(HumanOptions.PUBLISH_COMMAND)) {
            flowPublication.ownerPublish(task, flow, user, enqueue); return;
        }
        if (command.equals(HumanOptions.REOPEN_COMMAND) || command.startsWith(HumanOptions.REOPEN_COMMAND + " ")) {
            reopenOwnerClosed(task, flow, user, command.substring(HumanOptions.REOPEN_COMMAND.length()).trim());
            return;
        }
        if (command.equals(HumanOptions.STATUS_COMMAND) && task.state() == Task.State.ABORTED && engine.closedByOwner(task)) {
            postOwnerClosed(task, flow, closureInventory(task, flow));
            return;
        }
        Task.State from = task.state();
        if (from != Task.State.AWAIT_HUMAN && from != Task.State.WAITING_QUOTA) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + " 目前為 " + from + "，不能新增續跑或平行實作。"); return;
        }
        if (flow.successor != null) {
            flowNotices.postHumanOptions(task, flow, "任務 #" + task.id() + " 剛才送出的內容沒有生效。", false);
            return;
        }
        // 唯讀：重新貼出目前狀態與真的可用的選項，不改任何狀態、不啟動 agent。
        if (command.equals("狀態")) {
            flowNotices.postHumanOptions(task, flow, "任務 #" + task.id() + " 目前停在「" + flow.node + "」，沒有 agent 在跑。", true);
            return;
        }
        if (command.startsWith(HumanOptions.APPROVE_PROPOSAL + " ")) {
            String denied = ownerChangeBlock(task, flow, from, user);
            if (denied != null) {
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), denied);
                return;
            }
            feedback = HumanOptions.currentProposalApproval(flow, command);
            if (feedback == null) {
                flowNotices.postHumanOptions(task, flow, "這張需求變更提案已處理或已更新。請看目前可用的選項。", true);
                return;
            }
        }
        if (command.equals(HumanOptions.SUCCESSOR_COMMAND) || command.startsWith(HumanOptions.SUCCESSOR_SAVE_COMMAND + " ")) {
            if (from != Task.State.AWAIT_HUMAN || !user.equals(flow.acceptanceOwner)) return;
            try {
                if (command.startsWith(HumanOptions.SUCCESSOR_SAVE_COMMAND + " "))
                    flowSuccessors.saveUncommitted(task, flow, user, command.substring(HumanOptions.SUCCESSOR_SAVE_COMMAND.length()).trim());
                else if (flow.workspaceReady && workspaces.exists(task.id()) && !workspaces.clean(task.id())) {
                    // 以前丟例外字串「原任務工作區有未提交的修改，請先處理再承接」，沒說是哪些檔案、也沒有可按的出路。
                    flowNotices.postHumanOptions(task, flow, "任務 #" + task.id() + " 還沒有承接：工作區有檔案改了但還沒 commit，"
                            + "承接只會帶走已 commit 的內容。下面列出是哪些檔案，以及怎麼一起保存後再承接。", false);
                    return;
                }
                flowSuccessors.succeed(task, flow, user, enqueue);
            } catch (Exception e) {
                flowNotices.tellUser(task, "沒有建立承接任務：", e);
            }
            return;
        }
        if (command.equals(HumanOptions.CLOSE_COMMAND) || command.startsWith(HumanOptions.CLOSE_COMMAND + " ")) {
            closeByOwner(task, flow, from, user, command.substring(HumanOptions.CLOSE_COMMAND.length()).trim());
            return;
        }
        if (handleRecovery(task, flow, feedback, user, from, enqueue)) return;
        if (feedback != null && (feedback.equals(ScriptPinChange.DIFF) || feedback.startsWith(ScriptPinChange.APPROVE + " "))) {
            approveScriptPin(task, flow, feedback, user, from, enqueue);
            return;
        }
        if (handleApproval(task, flow, feedback, user, from, enqueue)) return;
        if (handleConfigUpdate(task, flow, feedback, user, from)) return;
        boolean confirmPendingDecision = user.equals(flow.acceptanceOwner) && from == Task.State.AWAIT_HUMAN
                && (feedback == null || !feedback.startsWith("核准需求變更 ")) && IssueTracker.pendingDecisionConfirmation(flow);
        if (flow.changeTarget != null && !confirmPendingDecision && (!user.equals(flow.acceptanceOwner) || feedback == null
                || !feedback.startsWith("核准需求變更 ") || feedback.substring("核准需求變更 ".length()).isBlank())) {
            flowNotices.postHumanOptions(task, flow, HumanOptions.exhausted(flow)
                    ? "任務 #" + task.id() + " 剛才送出的內容沒有生效。"
                    : "任務 #" + task.id() + " 正在等 <@" + flow.acceptanceOwner + "> 核准需求變更，"
                    + "這時一般補充不會被採用（剛才送出的內容沒有生效）。\n請改按下方的「核准：…」按鈕，或輸入「核准需求變更 具體變更內容」。", true);
            return;
        }
        // 需求負責人主動發起需求變更。以前只有 PM 提議（changeTarget）時才接受，
        // 但 QA 發現需求本身驗不了而直接停給人時（#1019 的 REQ-016），沒有任何人會提議，任務就卡死。
        if (flow.changeTarget == null && feedback != null && feedback.startsWith("核准需求變更 ")
                && !feedback.substring("核准需求變更 ".length()).isBlank()) {
            String block = ownerChangeBlock(task, flow, from, user);
            if (block != null) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), block); return; }
            flow.changeTarget = FlowEngine.requirementsNode(flow);
        }
        if (flow.pendingPlanRevision != null && (!user.equals(flow.acceptanceOwner)
                || feedback == null || feedback.isBlank() || feedback.trim().equals("續跑"))) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "請原負責人先補充測試計畫的具體修改意見；目前不執行 QA。"); return;
        }
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        if (flow.pendingPlanRevision != null) {
            flow.node = flow.pendingPlanRevision; flow.pendingPlanRevision = null; flow.activeNode = null;
            audit.record(task.id(), user, AuditLog.ACTION_STATE, "依真人修改意見重訂測試計畫，原計畫及重試次數保留於歷史；需重新核准。");
        }
        if (flow.changeTarget != null) {
            flow.node = flow.changeTarget; flow.changeTarget = null; flow.activeNode = null;
            if (confirmPendingDecision) {
                flow.systemRetries.put(flow.node + IssueTracker.DECISION_CONFIRM, 1);
                flow.context = FlowContext.append(flow.context, "系統：負責人已在本任務回覆待決問題，本次續跑只交需求階段依既有回覆確認問題範圍；"
                        + "沿用原需求基準，不採用改寫的需求。依回覆更新待決項後交回下游，仍不得擴大權限或略過驗收。");
                audit.record(task.id(), user, AuditLog.ACTION_RECOVERY, "恢復已回覆的待決問題確認，沿用原需求基準=" + flow.baselineRevision);
            } else {
                flow.changeAuthorized = true; flow.issueScopeChangeAuthorized = true;
                // 重訂需求會重驗下游，取消過期的待審卡，避免同一命令又被當作腳本退修。
                flow.pendingScriptPin = null;
                audit.record(task.id(), user, AuditLog.ACTION_STATE, "核准需求變更，原基準=" + flow.baselineRevision + "；內容=" + feedback);
            }
        }
        if (flow.pendingScriptPin != null) {
            // 負責人沒有核准新版驗收腳本、而是寫了修改意見：交回實作節點修改；改完部署前會再請負責人核准。
            // 只按續跑則照原節點重跑，仍會停在同一張核准卡。
            ScriptPinChange.Pending rejected = flow.pendingScriptPin;
            flow.pendingScriptPin = null;
            Node at = flow.snapshot.definition().nodes().get(flow.node);
            String owner = at == null ? null : FlowEngine.implementationOwner(flow, at);
            if (owner != null && feedback != null && !feedback.isBlank() && !feedback.trim().equals("續跑")) {
                flow.node = owner; flow.activeNode = null;
                flow.context = FlowContext.append(flow.context, "系統：負責人未核准新版驗收腳本 " + rejected.script()
                        + "（commit " + rejected.head() + "），要求依下方補充修改；修改提交後部署前會再請負責人核准。");
                audit.record(task.id(), user, AuditLog.ACTION_STATE, "未核准新版釘選腳本 " + rejected.script() + "，交回實作節點 " + owner);
            }
        }
        flow.context = FlowContext.append(flow.context, "使用者 " + user + " 補充：" + Objects.toString(feedback, "額度恢復，續跑原階段"));
        // 真人給了新資訊，一定算成新的輸入，否則節點會因為「輸入相同」而拒絕重跑。
        flow.supplements++;
        // Slack 上已補充：之前在 issue 的提問不再等回覆，避免之後的留言再觸發一次續跑。
        if (flow.githubIssue != null) flow.githubIssue.awaitingReply = false;
        store.saveFlow(task.id(), flow);
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + " 已排隊，將使用原配置與節點續跑，不代表已核准 PR。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }

    private boolean handleApproval(Task task, FlowRun flow, String feedback, String user, Task.State from, Consumer<Runnable> enqueue) {
        if (feedback == null) return false;
        boolean graph = feedback.startsWith("核准工作圖");
        if (!graph && !feedback.startsWith("核准測試計畫")) return false;
        String label = graph ? "工作圖" : "測試計畫";
        if (from != Task.State.AWAIT_HUMAN) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "請在任務停止等待人工時核准" + label + "；未改動額度排程或任務狀態。"); return true;
        }
        String[] parts = feedback.trim().split("\\s+");
        if (parts.length != 3 || !("核准" + label).equals(parts[0])) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "格式：核准" + label + " " + (graph ? "<planner 節點>" : "<計畫節點>") + " <plan_revision>；未核准或續跑。"); return true;
        }
        try {
            String notice;
            String approval;
            Runnable apply;
            if (graph) {
                var approved = GraphApproval.approve(flow, parts[1], parts[2], user);
                apply = () -> flow.workGraphApproval = approved;
                approval = approved.toString();
                notice = "已保存工作圖核准，系統會依計畫重生流程並排入中央佇列，無需再輸入續跑。這不代表任何階段已通過或核准 PR。";
            } else {
                PlanApproval approved = PlanApproval.approve(flow, parts[1], parts[2], user);
                requirePlanQueueTarget(flow, parts[1]);
                apply = () -> {
                    flow.planApprovals.put(parts[1], approved);
                    flow.pendingPlanRevision = null;
                };
                approval = approved.toString();
                notice = "已保存測試計畫核准，後續階段已排入中央佇列，無需再輸入續跑。這不代表 QA 已通過或核准 PR。";
            }
            if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return true;
            task.state(Task.State.RESUME_QUEUED);
            apply.run();
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "真人" + label + "核准：" + approval);
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), notice);
            FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
        } catch (IllegalArgumentException e) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), e.getMessage()); }
        return true;
    }

    @FunctionalInterface
    private interface RecoveryAction {
        void apply(Task task, FlowRun flow, String[] parts, String user, Task.State from,
                   Consumer<Runnable> enqueue) throws Exception;
    }

    private record RecoveryCommand(String name, String usage, int arity, boolean ownerOnly, RecoveryAction action) {}

    private final List<RecoveryCommand> recoveryCommands = List.of(
            new RecoveryCommand("核准延長自動交接", "<授權碼>", 2, true, this::handleExtendHandoff),
            new RecoveryCommand("核准恢復前置契約", "<前置節點> <commit>", 3, true, this::handleRestoreContract),
            new RecoveryCommand(OwnerIssueDecision.COMMAND, "<問題 ID> 排除 <授權碼>", 4, false, this::handleOwnerIssueDecision),
            new RecoveryCommand("核准人工修復重驗", "<驗收節點> <commit>", 3, false, this::handleRemediationRecovery),
            new RecoveryCommand("核准恢復驗收", "<驗收節點> <配置版本>", 3, false, this::handleVerificationRecovery));

    /** 指令格式錯誤也要攔下，不能當一般補充續跑。個別授權碼、版本與權限仍由契約驗證。 */
    private boolean handleRecovery(Task task, FlowRun flow, String feedback, String user, Task.State from,
                                   Consumer<Runnable> enqueue) {
        if (feedback == null) return false;
        for (var command : recoveryCommands) {
            if (!feedback.startsWith(command.name())) continue;
            if (from != Task.State.AWAIT_HUMAN || command.ownerOnly() && !user.equals(flow.acceptanceOwner)) return true;
            String[] parts = feedback.trim().split("\\s+");
            try {
                if (!parts[0].equals(command.name()) || parts.length != command.arity())
                    throw new IllegalArgumentException("格式：" + command.name() + " " + command.usage());
                command.action().apply(task, flow, parts, user, from, enqueue);
            } catch (Exception e) {
                flowNotices.tellUser(task, "", e);
            }
            return true;
        }
        return false;
    }

    private void handleExtendHandoff(Task task, FlowRun flow, String[] parts, String user, Task.State from, Consumer<Runnable> enqueue) throws Exception {
        AutomaticHandoff.normalizeLegacyKeys(flow);
        String head = flow.workspaceReady && workspaces.exists(task.id()) ? workspaces.headSha(task.id()) : null;
        AutomaticHandoff.authorizeExtension(flow, parts[1], head);
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), user, AuditLog.ACTION_RECOVERY,
                "核准目前受阻證據延長自動交接；已用 " + flow.automaticHandoffs + "，目前上限="
                        + AutomaticHandoff.effectiveLimit(flow) + "；未重設歷史計數、核准或節點上限");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                "任務 #" + task.id() + " 已取得一次性自動交接延長並排入中央佇列；現在還能再自動處理 "
                        + AutomaticHandoff.remaining(flow) + " 件，沒有重設歷史計數或略過既有核准。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }

    private void handleRestoreContract(Task task, FlowRun flow, String[] parts, String user, Task.State from, Consumer<Runnable> enqueue) throws Exception {
        String dependency = parts[1];
        Node needed = flow.snapshot.definition().nodes().get(dependency);
        String head = null; boolean clean = true;
        if (needed != null && needed.workspace()) {
            engine.requireWorkspace(task, flow);
            head = workspaces.headSha(task.id());
            clean = workspaces.clean(task.id());
            if (!head.equals(parts[2])) throw new IllegalArgumentException("commit 與目前工作區 HEAD 不符，請重新查核");
        }
        String invalid = ContractRecovery.blockingReason(flow, dependency, head, clean);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        ContractRecovery.restore(flow, dependency, head);
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), user, AuditLog.ACTION_RECOVERY,
                "核准恢復被系統規則否決的前置契約 " + dependency + "；commit=" + head
                        + "；原始報告已重新通過節點閘門；未重跑、未重設任何計數或核准");
        // 恢復後與「繼續執行」按鈕同一套判斷：確定會前進就直接排入佇列，不讓人多按一次（#1073）。
        // 卡在上限或還需要另一項授權（例如驗收次數已滿）時照舊停下，明講下一步並附按鈕。
        if (!HumanOptions.stuckAtLimit(flow) && HumanOptions.resumeWillProceed(flow)
                && store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) {
            task.state(Task.State.RESUME_QUEUED);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "恢復 " + dependency + " 後節點 " + flow.node + " 可直接前進，自動續跑；未重設任何計數或核准");
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + "：已把「"
                    + dependency + "」的結果恢復為有效（commit=" + head + "），沒有重跑、沒有重設次數；接著自動執行「"
                    + flow.node + "」，不需要再按「繼續執行」。");
            FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
            return;
        }
        flowNotices.waitHuman(task, flow, "已把「" + dependency + "」的結果恢復為有效（commit=" + head + "）。"
                + "沒有重跑，也沒有重設任何次數。\n任務仍停在「" + flow.node + "」，還需要你再決定下一步。");
    }

    private void handleOwnerIssueDecision(Task task, FlowRun flow, String[] parts, String user, Task.State from, Consumer<Runnable> enqueue) throws Exception {
        if (!parts[2].equals(OwnerIssueDecision.EXCLUDE))
                        throw new IllegalArgumentException("格式：" + OwnerIssueDecision.COMMAND + " <問題 ID> " + OwnerIssueDecision.EXCLUDE + " <授權碼>");
        engine.requireWorkspace(task, flow);
        String head = workspaces.headSha(task.id());
        String description = flow.issueInventory.containsKey(parts[1])
                ? flow.issueInventory.get(parts[1]).path("description").asText() : parts[1];
        var applied = OwnerIssueDecision.apply(flow, parts[1], parts[3], user, head,
                workspaces.clean(task.id()), java.time.Instant.now().toString());
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        store.saveFlow(task.id(), flow);
        var mode = applied.mode();
        audit.record(task.id(), user, AuditLog.ACTION_RECOVERY, "需求負責人裁定問題 " + parts[1] + " 移出本任務範圍；"
                + (!applied.proceed() ? "仍有其他待決問題，任務繼續等待"
                : mode == OwnerIssueDecision.Mode.REUSE ? "沿用節點 " + applied.node() + " 在 commit=" + head + " 已通過的結果，接著執行 " + flow.node
                : mode == OwnerIssueDecision.Mode.WAIVE ? "節點 " + applied.node() + " 只剩未核實事項，待負責人以開 PR 放行"
                : "節點 " + applied.node() + " 的結果引用舊問題清單，在 commit=" + head + " 只重跑該節點")
                + "；未重設任何計數，發布依快照設定");
        String decided = "已依你的裁定把「" + Diagnostics.clip(description, 200) + "」移出本任務範圍（保留在問題清單，供後續任務處理）。";
        if (!applied.proceed() || mode == OwnerIssueDecision.Mode.WAIVE) {
            restoreWaitingState(task);
            flowNotices.postHumanOptions(task, flow, decided + (!applied.proceed() ? "還有其他待決問題要決定，任務繼續停著。"
                    : "\n「" + applied.node() + "」其他都已通過，只剩這個環境無法核實的事項；按「開 PR」由你放行，"
                            + "系統會補跑審查後直接開 PR，不重跑需求到驗收。"), true);
            return;
        }
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + " " + decided
                + (mode == OwnerIssueDecision.Mode.REUSE ? "\n同一個 commit 的驗收結果沿用，不重跑需求到驗收的各階段；接著執行「" + flow.node + "」"
                : "\n驗收之後問題清單又被更新過，舊的驗收結果不能直接沿用；在同一個 commit 只重跑「" + flow.node
                        + "」，不重跑需求到實作")
                + "，通過後依任務設定自動開 PR 或等你核准。沒有重設任何次數。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }

    private void handleRemediationRecovery(Task task, FlowRun flow, String[] parts, String user, Task.State from, Consumer<Runnable> enqueue) throws Exception {
        engine.requireWorkspace(task, flow);
        String head = workspaces.headSha(task.id());
        if (!workspaces.clean(task.id())) throw new IllegalArgumentException("工作區有未提交修改，不能授權重驗");
        if (!head.equals(parts[2])) throw new IllegalArgumentException("commit 與目前工作區 HEAD 不符，請重新查核");
        VerificationRecovery.authorizeRemediation(flow, parts[1], head, user);
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        store.saveFlow(task.id(), flow);
        restoreWaitingState(task);
        audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "核准人工修復後一次重驗 " + parts[1] + "，配置=" + flow.snapshot.revision() + "；commit=" + head + "；未重設計數，待重新核准測試計畫");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "已依人工修復 commit 授權一次重驗，不清空歷史次數；尚未派工。請重新審閱並核准下列測試計畫，核准後才會執行 QA。\ncommit=" + head);
        flowNotices.presentPlan(task, flow, flow.snapshot.definition().nodes().get(parts[1]).plan());
    }

    private void handleVerificationRecovery(Task task, FlowRun flow, String[] parts, String user, Task.State from, Consumer<Runnable> enqueue) throws Exception {
        VerificationRecovery.authorize(flow, parts[1], parts[2], user);
        Node recovered = flow.snapshot.definition().nodes().get(parts[1]);
        if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return;
        store.saveFlow(task.id(), flow);
        if (recovered.gate() == Gate.VERIFICATION) {
            restoreWaitingState(task);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "核准一次受控恢復 " + parts[1] + "，配置=" + parts[2] + "；未重設計數，待重新核准測試計畫");
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "已授權此配置一次受控驗收，不清空歷史次數；尚未派工。請重新審閱並核准下列測試計畫，核准後才會自動執行 QA。");
            flowNotices.presentPlan(task, flow, recovered.plan());
        } else {
            // 其他節點沒有計畫卡要重新核准，直接照新配置重新執行這一步。
            task.state(Task.State.RESUME_QUEUED);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "核准一次受控恢復 " + parts[1] + "，配置=" + parts[2] + "；未重設計數，已排入重新執行");
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "已依新配置重新執行「" + parts[1] + "」一次，不清空歷史次數。");
            FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
        }
    }

    /** 處理「檢視配置更新」／「核准配置更新 &lt;token&gt;」；非此指令回 false（{@link TeamMigration}）。 */
    private boolean handleConfigUpdate(Task task, FlowRun flow, String feedback, String user, Task.State from) {
        if (feedback == null || !(feedback.equals("檢視配置更新") || feedback.startsWith("核准配置更新"))) return false;
        if (from != Task.State.AWAIT_HUMAN || !user.equals(flow.acceptanceOwner) || flow.changeTarget != null) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "只允許原負責人在停止等待人工且無待核准需求變更時處理配置更新。"); return true;
        }
        try {
            var target = catalog.snapshot();
            var preview = TeamMigration.preview(flow, target);
            if (preview.changes().isEmpty()) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "沒有可套用的配置差異。"); return true; }
            if (feedback.equals("檢視配置更新")) {
                String detail = String.join("\n", preview.changes());
                if (detail.length() > 5000) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "配置差異超過 Slack 可安全完整呈現的長度，請管理者縮小變更；未產生核准指令。"); return true; }
                String text = "*配置有更新（尚未套用）*\n" + detail
                        + "\n\n套用後保留歷史與工作區，舊的驗收與核准證據會失效，不會自動續跑。"
                        + "\n確認沒問題就按「核准配置更新」。";
                var approve = new HumanOptions.Option(HumanOptions.CONFIG_APPROVE, "核准配置更新",
                        "套用新配置", "核准配置更新 " + preview.token());
                flowNotices.postCard(task, text, HumanGate.blocks(task.id(), text, List.of(approve)),
                        "核准配置更新 " + preview.token());
                return true;
            }
            if (!feedback.equals("核准配置更新 " + preview.token())) throw new IllegalArgumentException("核准指令或版本不符，請重新檢視配置更新");
            TeamMigration.apply(flow, target, preview.token());
            if (!store.claimState(task.id(), from, Task.State.RESUME_QUEUED)) return true;
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "核准配置更新 " + preview);
            restoreWaitingState(task);
            flowNotices.postHumanOptions(task, flow, "已套用新配置並保存原快照；還沒有重新執行，舊的計畫核准已失效。是否自動開 PR 依新配置決定。", true);
        } catch (IllegalArgumentException e) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), e.getMessage()); }
        return true;
    }

    /** 回傳不能由負責人直接發起需求變更的白話原因；可以時回 null。 */
    private String ownerChangeBlock(Task task, FlowRun flow, Task.State from, String user) {
        if (from != Task.State.AWAIT_HUMAN)
            return "任務 #" + task.id() + " 目前不是停下來等你的狀態，需求變更要等它停下後再送。";
        if (!user.equals(flow.acceptanceOwner))
            return "只有這個任務的需求負責人 <@" + flow.acceptanceOwner + "> 可以核准需求變更，剛才的內容沒有生效。";
        if (flow.baselineRevision == null)
            return "任務 #" + task.id() + " 還沒有確定的需求清單，不需要走需求變更；直接用「補充 #"
                    + task.id() + " <你的說明>」告訴它即可。";
        if (FlowEngine.requirementsNode(flow) == null)
            return "這個團隊配置沒有唯一的需求整理步驟，系統無法重訂需求；這要修改團隊配置，請把任務編號交給維護這套系統的人（例如 Claude Code）。";
        return null;
    }
    private void requirePlanQueueTarget(FlowRun flow, String plan) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (flow.dialogue || flow.changeTarget != null || current == null || !Objects.equals(StagedDelivery.approvalPlan(flow,current),plan) || plan == null)
            throw new IllegalArgumentException("目前不是此計畫的 QA 等待節點，請先確認流程；未核准或派工。");
    }
    /** 管理者明確指定的既有核准任務；不批次恢復、不建立新核准紀錄。 */
    void resumeApprovedPlan(Task task, Consumer<Runnable> enqueue) {
        FlowRun flow = store.flow(task.id()).orElseThrow();
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null) throw new IllegalArgumentException("不存在的 QA 節點");
        requirePlanQueueTarget(flow, current.plan());
        if (!props.allowedUsers().contains(flow.acceptanceOwner) || flow.pendingPlanRevision != null
                || !flow.snapshot.definition().project().requirePlanApproval()
                || !flow.planApprovals.containsKey(current.plan()) || PlanApproval.blockingReason(flow, current.plan()) != null)
            throw new IllegalArgumentException("沒有有效的既有核准，拒絕恢復 QA");
        if (!store.claimState(task.id(), Task.State.AWAIT_HUMAN, Task.State.RESUME_QUEUED)) return;
        task.state(Task.State.RESUME_QUEUED);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "管理者明確指定恢復已核准計畫，沿用既有真人收據，QA 已排入中央佇列");
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "任務 #" + task.id() + " 已依既有測試計畫核准排入 QA，無需重新核准或另送續跑；開 PR 另依任務發布設定辦理。");
        FlowEngine.queue(enqueue, task, () -> engine.run(store.find(task.id()).orElseThrow()));
    }
    /** 按鈕核准即派工；要求修改仍停下，並驗證版本、負責人與原討論串。 */
    void planDecision(Task task, String user, PlanReview.Decision d, boolean approve, String channel, String thread, Consumer<Runnable> enqueue) {
        if (!props.allowedUsers().contains(user) || !task.id().equals(d.task())
                || !task.slackChannel().equals(channel) || !task.slackThreadTs().equals(thread)) return;
        FlowRun flow = store.flow(task.id()).orElseThrow();
        if (task.state() != Task.State.AWAIT_HUMAN || !user.equals(flow.acceptanceOwner)
                || !Objects.equals(d.configuration(), flow.snapshot.revision()) || !Objects.equals(d.baseline(), flow.baselineRevision)
                || !flow.receipts.containsKey(d.plan()) || !Objects.equals(d.digest(), Traceability.digest(flow.receipts.get(d.plan())))) {
            slack.post(Identity.SYSTEM, channel, thread, "按鈕已過期、任務不在等待狀態或你不是原負責人；未核准或派工。請重新檢視測試計畫。"); return;
        }
        try { PlanApproval.approve(flow, d.plan(), d.digest(), user); }
        catch (IllegalArgumentException e) { slack.post(Identity.SYSTEM, channel, thread, e.getMessage()); return; }
        if (approve) {
            resume(task, "核准測試計畫 " + d.plan() + " " + d.digest(), user, enqueue);
        } else {
            if (!store.claimState(task.id(), Task.State.AWAIT_HUMAN, Task.State.RESUME_QUEUED)) return;
            flow.planApprovals.remove(d.plan());
            flow.pendingPlanRevision = d.plan();
            flow.context += "\n真人 " + user + " 要求修改測試計畫 " + d.plan() + "／" + d.digest() + "；等待具體修改意見，不得當成已核准。";
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "要求修改測試計畫 " + d.value());
            restoreWaitingState(task);
            String text = "已記錄要求修改，計畫尚未核准，QA 不會執行。請按「說明要怎麼改」，寫下要修改的情境與預期結果。";
            var explain = new HumanOptions.Option(HumanOptions.SUPPLEMENT, "說明要怎麼改", "", null);
            if (slack.post(Identity.SYSTEM, channel, thread, text, HumanGate.blocks(task.id(), text, List.of(explain))) == null)
                slack.post(Identity.SYSTEM, channel, thread, text + "\n（按鈕無法顯示時可輸入：補充 #" + task.id() + " <要怎麼改>）");
        }
    }
}
