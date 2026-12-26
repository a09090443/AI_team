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
        return java.util.Optional.ofNullable(ServiceSupport.replyReason(props.homePath(),task.id(),task.requestText(),answer))
                .orElseGet(()->SlackAnswers.correction(answer));
    }
    private String checkedReply(Task task,FlowRun flow,AgentRuntime.RuntimeResult result,String answer) {
        return java.util.Optional.ofNullable(dialogueReplyReason(task,flow,answer)).orElseGet(() ->
                com.zipe.aiteam.slack.AnswerPolicy.review(props.homePath(),task,flow,result.structuredOutput(),answer,executor.answerJudge(task,flow)));
    }
    private String dialogueFallback(Task task, FlowRun flow) {
        if(ServiceSupport.current(props.homePath(),task.id()).has("endpoints"))
            return ServiceSupport.verifiedReply(props.homePath(),task.id());
        return "目前沒有足夠的新證據確認這個問題，原任務與部署結果保留。請補充目前看到的完整錯誤訊息，系統才能繼續定位；本次對話沒有重新部署或續跑原任務。";
    }
    static Node dialogueNode(FlowRun flow) {
        java.util.Objects.requireNonNull(flow.dialogueRole,"缺少對話角色");
        return new Node(Kind.AGENT, flow.dialogueRole, null, Scope.READ_ONLY, Gate.REPORT, false, List.of(), null,
                "end", "human", Map.of(), List.of(), 1, 900, 20, null);
    }
    void runDialogue(Task task, FlowRun flow) throws Exception {
        Node node=dialogueNode(flow);
        try (var inbox = stageInbox(task, flow, node)) { runDialogue(task, flow, node); }
    }

    InboundFiles.Lease stageInbox(Task task, FlowRun flow, Node node) throws Exception {
        com.zipe.aiteam.publish.InternalDelivery.protectThread(flow,props.homePath(),task);
        if (!props.slackFiles() || !InboundFiles.pending(props.homePath(), task.slackChannel(), task.slackThreadTs())) return null;
        InboundFiles.Prepared prepared = null;
        try {
            Path dir = executor.workingDirectory(task, flow, node).toAbsolutePath().normalize();
            prepared = InboundFiles.prepare(props.homePath(), task.id(), task.slackChannel(), task.slackThreadTs(), dir,
                    Path.of(flow.snapshot.repository()), flow.attachments,
                    slack::downloadFile, props.slackFilesMaxBytes(), props.slackFilesConvert()
                            ? (source, target, name) -> DocumentMarkdown.convert(source, target, name, props.slackPdf2mdPath())
                            : null);
            var staged = prepared.staged();
            flow.attachments = prepared.index();
            com.zipe.aiteam.publish.InternalDelivery.protectAttachments(flow);
            store.saveFlow(task.id(), flow);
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
            return prepared.lease();
        } catch (Exception e) {
            try (var ignored = Optional.ofNullable(prepared).map(InboundFiles.Prepared::lease).orElse(null)) {
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "使用者附檔準備失敗：" + Diagnostics.describe(e));
                throw e;
            }
        }
    }

    void runDialogue(Task task, FlowRun flow, Node node) throws Exception {
        Role role = flow.snapshot.definition().roles().get(flow.dialogueRole);
        flowNotices.state(task, Task.State.STAGE_RUNNING, "正在處理提問");
        flowServiceArtifacts.collectServiceSupport(task,flow,node);
        if(flowNotices.aborted(task) || engine.stopForInterrupt(task,flow))return;
        task.continuation(store.checkpoint(task.id()).filter(c -> c.role().equals(flow.node)).orElse(null));
        AgentRuntime.RuntimeResult result;
        try (var progress = new StageProgress(slack, store, task, "處理提問", props.progressIntervalSeconds())) {
            result = executor.execute(task, flow, node);
        }
        if (flowNotices.aborted(task)) return;
        String block = FailureReport.blockingReason("generic", result.structuredOutput());
        store.saveStage(task.id(), new StageOutcome(flow.node, result.sessionId(), result.structuredOutput(), result.costEstimate(), 0));
        audit.record(task.id(), flow.dialogueRole, AuditLog.ACTION_RUNTIME, "配置角色唯讀對話", result.costEstimate(), result.sessionId());
        if (result.isError() || block != null || result.structuredOutput().path("answer").asText().isBlank()) throw new IllegalStateException("對話未完成：" + block);
        String answer=result.structuredOutput().path("answer").asText();
        String replyProblem=checkedReply(task,flow,result,answer);
        if(replyProblem!=null) {
            flow.context=FlowContext.append(flow.context,replyProblem);store.saveFlow(task.id(),flow);
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"對話建議或入口不符合目前狀態，沿同一問題自動修正回覆");
            try {
                var corrected=executor.execute(task,flow,node);
                audit.record(task.id(),flow.dialogueRole,AuditLog.ACTION_RUNTIME,"同一對話自動修正入口回覆",corrected.costEstimate(),corrected.sessionId());
                String correctedBlock=FailureReport.blockingReason("generic",corrected.structuredOutput());
                String candidate=corrected.structuredOutput().path("answer").asText();
                if(!corrected.isError()&&correctedBlock==null&&!candidate.isBlank()
                        &&checkedReply(task,flow,corrected,candidate)==null) {
                    result=corrected;answer=candidate;
                } else answer=dialogueFallback(task,flow);
            } catch(Exception failure) {
                if(Thread.currentThread().isInterrupted())throw failure;
                answer=dialogueFallback(task,flow);
            }
            var delivered=((com.fasterxml.jackson.databind.node.ObjectNode)result.structuredOutput()).deepCopy().put("answer",answer);
            store.saveStage(task.id(),new StageOutcome(flow.node,result.sessionId(),delivered,result.costEstimate(),0));
        }
        if (!SlackAnswers.deliver(slack,task,role,answer)) {
            flowNotices.waitHuman(task,flow,"回答缺少可顯示內容或傳送未確認，尚未完成。");
            return;
        }
        flowNotices.attach(task, flow, node, role, result.structuredOutput());
        issueRequest(task, flow, node, result.structuredOutput());
        flowNotices.state(task, Task.State.COMPLETED, "角色對話已完成");
        Objects.requireNonNullElse(executor.memory,com.zipe.aiteam.experience.ProjectMemory.OFF)
                .captureDeliveryFeedback(task,flow,result.structuredOutput(),answer);
    }
    /**
     * agent 在報告的 github_issue_request 請系統列出或接手 issue（見 GitHubIssueFlow.offers）。
     * 以任務提出者的身分交給 IssueCommands；白名單、repo 檢查與防重複接單都在那裡，失敗不影響本階段結果。
     */
    void issueRequest(Task task, FlowRun flow, Node node, JsonNode report) {
        if (com.zipe.aiteam.publish.DeliveryPolicy.suppressExternalQuestion(flow) || !GitHubIssueFlow.offers(flow, node)) return;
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
