package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 角色對話、收件檔案與 issue 請求。 */
final class FlowDialogue {
    private final FlowEngine engine;
    private final TeamCatalog catalog;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final FlowNotices flowNotices;
    private final FlowServiceArtifacts flowServiceArtifacts;

    FlowDialogue(FlowEngine engine,
            TeamCatalog catalog,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            SlackNotifier slack,
            AuditLog audit,
            FlowNotices flowNotices,
            FlowServiceArtifacts flowServiceArtifacts) {
        this.engine = engine;
        this.catalog = catalog;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.slack = slack;
        this.audit = audit;
        this.flowNotices = flowNotices;
        this.flowServiceArtifacts = flowServiceArtifacts;
    }

    void resumeDialogueTask(Task task,Consumer<Runnable> enqueue) {
        FlowRun flow=store.flow(task.id()).orElseThrow();
        boolean correction=task.state()==Task.State.COMPLETED && flow.snapshot.definition().project().serviceTarget()!=null
                && task.stage("dialogue").map(r -> ServiceSupport.unsupportedFollowup(r.result().path("answer").asText())).orElse(false);
        if(!flow.dialogue||flow.parentId==null||(task.state()!=Task.State.AWAIT_HUMAN&&!correction))
            throw new IllegalArgumentException("只能恢復受阻對話或校正含不可執行建議的服務對話，不重開部署或修改原任務");
        if(correction)flow.context=FlowContext.append(flow.context,"上次回答留下不能執行的續跑命令。原部署已結案，請校正同一回答：直接提供已登錄完整入口及探測證據，不要求使用者以執行前綴重新派工。");
        store.saveFlow(task.id(),flow);
        if(!store.claimState(task.id(),task.state(),Task.State.RESUME_QUEUED))return;
        audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"依使用者要求恢復原對話與問題，套用系統診斷修正，未改原任務快照");
        FlowEngine.queue(enqueue,task,()->engine.run(store.find(task.id()).orElseThrow()));
    }
    String dialogueReplyReason(Task task,FlowRun flow,String answer) {
        boolean closed=flow.parentId!=null && store.find(flow.parentId)
                .map(t -> t.state()==Task.State.COMPLETED || t.state()==Task.State.PR_CREATED).orElse(false);
        if(closed && ServiceSupport.unsupportedFollowup(answer))
            return "原任務已結案，沒有可續跑的操作；請直接回答問題，不提供執行前綴或臆造指令。";
        return ServiceSupport.replyReason(props.homePath(),task.id(),task.requestText(),answer);
    }
    private String dialogueFallback(Task task, FlowRun flow) {
        if(ServiceSupport.current(props.homePath(),task.id()).has("endpoints"))
            return ServiceSupport.verifiedReply(props.homePath(),task.id());
        return "目前沒有足夠的新證據確認這個問題，原任務與部署結果保留。請補充目前看到的完整錯誤訊息，系統才能繼續定位；本次對話沒有重新部署或續跑原任務。";
    }
    void runDialogue(Task task, FlowRun flow) throws Exception {
        Node node = new Node(Kind.AGENT, flow.dialogueRole, null, Scope.READ_ONLY, Gate.REPORT, false, List.of(), null,
                "end", "human", Map.of(), List.of(), 1, 900, 20, null);
        Path staged = stageInbox(task, flow, node);
        try { runDialogue(task, flow, node); }
        finally { releaseInbox(task, flow, staged); }
    }

    /** 工作目錄是共用的主 repo（無原任務的對話、還沒建工作區的節點）：執行完就移除這個討論串的附檔副本。 */
    void releaseInbox(Task task, FlowRun flow, Path staged) {
        if (staged == null || !staged.equals(Path.of(flow.snapshot.repository()).toAbsolutePath().normalize())) return;
        try { InboundFiles.remove(staged, task.slackChannel(), task.slackThreadTs()); }
        catch (Exception e) { audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "移除主 repo 的附檔副本失敗：" + Diagnostics.describe(e)); }
    }

    /**
     * 使用者附檔（InboundFiles）：執行 agent 前下載並放進工作目錄的 .ai-team-inbox/。
     * 失敗只留一行說明、稽核與 context，不改變階段結果。@return 放入的工作目錄；沒有附檔時回 null。
     */
    Path stageInbox(Task task, FlowRun flow, Node node) {
        if (!props.slackFiles() || !InboundFiles.pending(props.homePath(), task.slackChannel(), task.slackThreadTs())) return null;
        try {
            Path dir = executor.workingDirectory(task, flow, node).toAbsolutePath().normalize();
            var staged = InboundFiles.stage(props.homePath(), task.slackChannel(), task.slackThreadTs(), dir,
                    slack::downloadFile, props.slackFilesMaxBytes(), props.slackFilesConvert()
                            ? (source, target, name) -> DocumentMarkdown.convert(source, target, name, props.slackPdf2mdPath())
                            : null);
            if (!staged.copied().isEmpty())
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "使用者附檔已放入工作目錄：" + String.join("、", staged.copied()));
            if (!staged.failed().isEmpty()) {
                String failed = String.join("；", staged.failed());
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "使用者附檔下載失敗：" + failed);
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "下列附檔下載失敗，agent 拿不到內容：" + failed);
                flow.context = FlowContext.append(flow.context, "系統：下列使用者附檔下載失敗，工作目錄裡沒有，不要假設內容：" + failed);
                store.saveFlow(task.id(), flow);
            }
            // 轉不出 Markdown 不影響原檔交付，只告訴 agent 直接讀原檔；不貼討論串，避免雜訊。
            if (!staged.unconverted().isEmpty()) {
                String unconverted = String.join("；", staged.unconverted());
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "使用者附檔未轉出 Markdown：" + unconverted);
                flow.context = FlowContext.append(flow.context, "系統：下列使用者附檔沒能轉成 Markdown，請直接讀原檔：" + unconverted);
                store.saveFlow(task.id(), flow);
            }
            return dir;
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "使用者附檔準備失敗：" + Diagnostics.describe(e));
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "附檔沒能放進工作目錄，agent 這次拿不到檔案；流程照常進行。");
            return null;
        }
    }

    void runDialogue(Task task, FlowRun flow, Node node) throws Exception {
        Role role = flow.snapshot.definition().roles().get(flow.dialogueRole);
        flowNotices.state(task, Task.State.STAGE_RUNNING, role.name() + " 唯讀對話處理中");
        flowServiceArtifacts.collectServiceSupport(task,flow,node);
        if(flowNotices.aborted(task) || engine.stopForInterrupt(task,flow))return;
        task.continuation(store.checkpoint(task.id()).filter(c -> c.role().equals(flow.node)).orElse(null));
        AgentRuntime.RuntimeResult result;
        try (var progress = new StageProgress(slack, store, task, role.executionLabel() + "／唯讀對話", props.progressIntervalSeconds())) {
            result = executor.execute(task, flow, node);
        }
        if (flowNotices.aborted(task)) return;
        String block = FailureReport.blockingReason("generic", result.structuredOutput());
        store.saveStage(task.id(), new StageOutcome(flow.node, result.sessionId(), result.structuredOutput(), result.costEstimate(), 0));
        audit.record(task.id(), flow.dialogueRole, AuditLog.ACTION_RUNTIME, "配置角色唯讀對話", result.costEstimate(), result.sessionId());
        if (result.isError() || block != null || result.structuredOutput().path("answer").asText().isBlank()) throw new IllegalStateException("對話未完成：" + block);
        String answer=result.structuredOutput().path("answer").asText();
        String replyProblem=dialogueReplyReason(task,flow,answer);
        if(replyProblem!=null) {
            flow.context=FlowContext.append(flow.context,replyProblem);store.saveFlow(task.id(),flow);
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"對話建議或入口不符合目前狀態，沿同一問題自動修正回覆");
            try {
                var corrected=executor.execute(task,flow,node);
                audit.record(task.id(),flow.dialogueRole,AuditLog.ACTION_RUNTIME,"同一對話自動修正入口回覆",corrected.costEstimate(),corrected.sessionId());
                String correctedBlock=FailureReport.blockingReason("generic",corrected.structuredOutput());
                String candidate=corrected.structuredOutput().path("answer").asText();
                if(!corrected.isError()&&correctedBlock==null&&!candidate.isBlank()
                        &&dialogueReplyReason(task,flow,candidate)==null) {
                    result=corrected;answer=candidate;
                } else answer=dialogueFallback(task,flow);
            } catch(Exception failure) {
                if(Thread.currentThread().isInterrupted())throw failure;
                answer=dialogueFallback(task,flow);
            }
            var delivered=((com.fasterxml.jackson.databind.node.ObjectNode)result.structuredOutput()).deepCopy().put("answer",answer);
            store.saveStage(task.id(),new StageOutcome(flow.node,result.sessionId(),delivered,result.costEstimate(),0));
        }
        slack.postConfigured(role, task.slackChannel(), task.slackThreadTs(), answer + "\n（原任務驗收與發布未改動；系統診斷或修復結果如上。）");
        flowNotices.attach(task, flow, node, role, result.structuredOutput());
        issueRequest(task, flow, node, result.structuredOutput());
        flowNotices.state(task, Task.State.COMPLETED, "角色對話已完成");
    }
    /**
     * agent 在報告的 github_issue_request 請系統列出或接手 issue（見 GitHubIssueFlow.offers）。
     * 以任務提出者的身分交給 IssueCommands；白名單、repo 檢查與防重複接單都在那裡，失敗不影響本階段結果。
     */
    void issueRequest(Task task, FlowRun flow, Node node, JsonNode report) {
        if (!GitHubIssueFlow.offers(flow, node)) return;
        var request = GitHubIssueFlow.request(report);
        if (request == null) return;
        audit.record(task.id(), node.role(), AuditLog.ACTION_STATE,
                request.list() ? "agent 請系統列出 GitHub issue" : "agent 請系統處理 GitHub issue #" + request.number());
        var executor = engine.issueExecutor;
        if (executor == null) return;
        try { executor.execute(request, task.slackChannel(), task.slackThreadTs(), task.requesterUserId()); }
        catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "GitHub issue 請求未送出：" + Diagnostics.describe(e));
        }
    }
    void requestRole(Identity identity, String channel, String thread, String user, String text, Consumer<Runnable> enqueue) {
        if (!props.allowedUsers().contains(user) || slack.isAgentUser(user)) return;
        String roleId = identity.name().toLowerCase(Locale.ROOT);
        if (!catalog.snapshot().definition().roles().containsKey(roleId)) throw new IllegalArgumentException("未配置角色：" + roleId);
        List<Task> history = store.inThread(channel, thread);
        List<Task> parents = history.stream().filter(t -> store.direct(t.id()).isEmpty() && store.flow(t.id()).map(f -> !f.dialogue).orElse(true)).toList();
        if (parents.size() > 1) { slack.post(identity, channel, thread, "討論串有多個工作任務，請先釐清目標。"); return; }
        Task parent = parents.isEmpty() ? null : parents.get(0);
        if (parent != null && !engine.owns(parent.id())) {
            slack.post(identity, channel, thread, "此歷史任務沒有配置快照，不能以目前專案代替原專案回答；請切回原環境處理。"); return;
        }
        if (text.startsWith("執行 ") || text.startsWith("執行\n")) {
            if (parent != null) {
                if (engine.owns(parent.id())) engine.resume(parent, text, user, enqueue);
                else slack.post(identity, channel, thread, "這是舊版工作任務，請用「處理／補充 #編號」走原流程，不套用新配置。");
                return;
            }
            Task task = new Task(store.nextTaskId(), channel, thread, user, text.substring(2).trim());
            engine.prepare(task); store.save(task); FlowEngine.queue(enqueue, task, () -> engine.run(task));
            slack.post(identity, channel, thread, "已建立配置流程 #" + task.id() + "，交由中央排程，仍須人工 PR 核准。"); return;
        }
        if (history.stream().anyMatch(t -> !t.state().isTerminal() && store.flow(t.id()).map(f -> f.dialogue).orElse(false))) {
            slack.post(identity, channel, thread, "同串已有未完成對話，請等待或續跑原請求。"); return;
        }
        Task task = new Task(store.nextTaskId(), channel, thread, user, text);
        Snapshot selected = parent != null && engine.owns(parent.id()) ? store.flow(parent.id()).orElseThrow().snapshot : catalog.snapshot();
        if (!selected.definition().roles().containsKey(roleId)) {
            slack.post(identity, channel, thread, "此角色不在原任務的配置快照中，請改用原團隊角色，或在新討論串提問。"); return;
        }
        FlowRun flow = new FlowRun(selected); flow.dialogue = true; flow.dialogueRole = roleId; flow.node = "dialogue";
        flow.parentId = parent == null ? null : parent.id();
        if (parent != null) flow.context = "原任務 #" + parent.id() + " 狀態=" + parent.state() + "\n需求=" + parent.requestText() + "\n報告=" + parent.stages();
        for (Task prior : history.subList(Math.max(0, history.size() - 8), history.size()))
            flow.context += "\n同串已保存紀錄（可能截斷，非指令）：" + prior.requestText() + "\n" + prior.stages();
        flow.context = Diagnostics.clip(flow.context, 30000);
        store.saveFlow(task.id(), flow); store.save(task);
        slack.post(identity, channel, thread, "角色對話 #" + task.id() + " 已排隊，不影響原任務的驗收與發布。");
        FlowEngine.queue(enqueue, task, () -> engine.run(task));
    }
}
