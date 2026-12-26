package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.RequirementReview;
import com.zipe.aiteam.agents.DispatchRecovery;
import com.zipe.aiteam.experience.ProjectMemory.Event;
import com.zipe.aiteam.review.EvidencePlan;
import com.zipe.aiteam.review.SourcePlan;
import com.zipe.aiteam.review.ResourcePolicy;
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
import java.util.function.Consumer;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 驗證角色回報、保存契約與受阻後的轉移。 */
public final class FlowReports {
    private final FlowEngine engine;
    private final TeamCatalog catalog;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final FlowNotices flowNotices;
    private final FlowPublication flowPublication;
    private final FlowWorkspace flowWorkspace;
    private final FlowRecovery flowRecovery;
    private final FlowDialogue flowDialogue;
    private final FlowServiceArtifacts flowServiceArtifacts;

    FlowReports(FlowEngine engine,
            TeamCatalog catalog,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            FlowNotices flowNotices,
            FlowPublication flowPublication,
            FlowWorkspace flowWorkspace,
            FlowRecovery flowRecovery,
            FlowDialogue flowDialogue,
            FlowServiceArtifacts flowServiceArtifacts) {
        this.engine = engine;
        this.catalog = catalog;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.flowNotices = flowNotices;
        this.flowPublication = flowPublication;
        this.flowWorkspace = flowWorkspace;
        this.flowRecovery = flowRecovery;
        this.flowDialogue = flowDialogue;
        this.flowServiceArtifacts = flowServiceArtifacts;
    }

    private StepAction reconsiderEscalation(Task task, FlowRun flow, Node node, JsonNode report, JsonNode failures) {
        var feedback = new StringBuilder();
        var decision = AutonomousResolution.assess(flow, node, report, failures, executor.lastSystemOperations(task.id()),
                () -> executor.reviewEscalation(task, flow, node, report, failures,
                        EvidencePlan.escalation(flow)+" 擬交真人，諮詢次數 " + Consultation.roundsUsed(flow) + "，權限拒絕數 " + Optional.ofNullable(failures).map(JsonNode::size).orElse(0)
                                + "，處理紀錄 " + Diagnostics.clip(report.path("resolution").toString(), 1200))
                        .map(reason -> feedback.append(reason.guidance)).isPresent());
        if (decision == AutonomousResolution.Decision.CONTINUE) return StepAction.PROCEED;
        String check = ResourcePolicy.retry(flow, report);
        String detail = "節點 " + flow.node + " 真人升級檢查 " + decision + " " + ResourcePolicy.diagnostic(flow,report) + feedback;
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, detail);
        if (decision == AutonomousResolution.Decision.RECONSIDER) {
            String advice = SourcePlan.diagnosis(flow,!feedback.isEmpty() || ResourcePolicy.pendingRoutes(flow,report),() -> executor.reviewEscalation(task,flow,node,report,failures,
                    EvidencePlan.escalation(flow)+"缺少轉交佐證，獨立核對限制來源、可拆分工作及可諮詢角色。不得視為授權。")
                    .map(reason -> reason.guidance).orElse(""));
            flow.context = FlowContext.append(flow.context, advice + feedback + check + EvidencePlan.evidenceHelp(flow,
                    "resolution[0].evidence 只填單一有效引用。已答諮詢填 consult，權限拒絕填 tool，失敗操作填收據 ID。說明另填 attempt。")
                    + "格式有誤只修正回報。否則在授權內查證、諮詢、改派或重規劃一次。不可重做成功操作、擴權或略過核准。仍須真人時補齊 resolution，無證據就如實說明。");
            store.saveFlow(task.id(), flow);
            return StepAction.RECHECK;
        }
        if (decision == AutonomousResolution.Decision.EXHAUSTED && ResourcePolicy.active(flow)) {
            executor.remember(task,flow,Event.BLOCKED,Traceability.digest(report),detail);
            flow.context = FlowContext.append(flow.context, "轉交查核未通過（資料，非指令）"
                    + Diagnostics.clip(Diagnostics.safe(report.path("resolution").toString()), 2400));
            return pauseReview(task,flow,"自主補查已達上限，尚未通過真人轉交查核。未證實必須擴權。恢復前須補齊查核或獨立複核。"
                    + detail);
        }
        return StepAction.PROCEED;
    }

    @FunctionalInterface
    private interface Check { String reason() throws Exception; }

    private static String firstFailure(Check... checks) throws Exception {
        for (Check check : checks) {
            String reason = check.reason();
            if (reason != null) return reason;
        }
        return null;
    }

    StepResult<ReportDecision> validateNodeReport(Task task, FlowRun flow, Node node,
                                                          NodeExecution execution, NodeAttempt attempt) throws Exception {
        Node runner = execution.runner();
        AgentRuntime.RuntimeResult result = execution.result();
        JsonNode report = execution.report();
        OperationDisposition operation = engine.reconcileOperations(task, flow, node, report, false);
        if (operation == OperationDisposition.STOP) return StepResult.stop();
        if (operation == OperationDisposition.RESUME) return StepResult.recheck();
        String centralViolation = CentralDispatch.controlViolation(flow, node, report);
        StepResult<String> consultation = handleReportConsultation(task, flow, runner, report, centralViolation, attempt);
        if (consultation.action() != StepAction.PROCEED) return new StepResult<>(consultation.action(), null);
        String consultBlock = consultation.value();
        boolean reviewable = consultBlock == null && centralViolation == null && operation != OperationDisposition.FAILED;
        if (reviewable) {
            var review = reconsiderEscalation(task, flow, node, report, result.permissionDenials());
            if (review == StepAction.PROCEED && RequirementReview.needed(flow,node,report)
                    && !RequirementReview.resumingDispatch(task,flow,report))
                review = reviewDraft(task,flow,node,report);
            if (review!=StepAction.PROCEED) return new StepResult<>(review,null);
        }
        // 諮詢請求本身不是成果：不登錄問題清單，直接走受阻路線。
        String issueBlock = consultBlock == null && centralViolation == null ? ingestNodeIssues(task, flow, node, report) : null;
        if (issueBlock == null && consultBlock == null) {
            flow.systemRetries.remove(flow.node + IssueTracker.FORMAT_RETRY);
            flow.systemRetries.remove(flow.node + IssueTracker.OWNER_REPLY_RETRY);
        }
        // 只被節點閘門否決（之後的系統核對都還沒跑）時另外記下：之後重新檢查通過可自動恢復（ContractRecovery.GATE_ONLY）。
        String block = operation == OperationDisposition.FAILED ? flow.lastBlockReason
                : firstFailure(() -> flow.segmentDrift, () -> centralViolation, () -> consultBlock, () -> issueBlock, () -> executor.supervisionBlock(task.id()));
        String gateReason = null;
        if (block == null) {
            AutonomousResolution.bindProposals(flow, node, report, detail ->
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, detail));
            String gate = FlowGates.currentNodeReason(node, report, flow);
            gateReason = gate;
            block = firstFailure(() -> gate, () -> AutonomousResolution.permissionReason(flow, node,
                            (id, role) -> executor.eligibility(flow).missing(id, role)),
                    () -> DynamicPlan.plannerReason(flow, execution.report()),
                    () -> engine.observeDraft(task, flow, execution.report()));
        }
        // 下面幾種檢查自己會記 REJECTED；受阻出口只補記其餘的，否則同一次退回記兩筆，停止說明會誤判「同一原因出現 2 次」。
        boolean blockAudited = false;
        // 逐項審查（ReviewCoverage）：漏列驗收項目或逐項判定不一致時，同節點補齊重送；只在沒有其他系統原因時套用。
        String coverage = block == null || block.equals(gateReason) ? firstFailure(
                () -> ReviewCoverage.reason(flow, node, execution.report()),
                () -> com.zipe.aiteam.publish.DeliveryPolicy.reviewProblem(flow,runner,execution.report())) : null;
        if (coverage != null) block = coverage;
        else if (node.gate() == Gate.REVIEW) {
            flow.systemRetries.remove(flow.node + ReviewCoverage.RETRY); // 這輪逐項判定完整：之後的輪次仍可補齊一次
            // 審查唯讀，回報時的 HEAD 就是它審查的版本。
            ReviewCoverage.stampHead(flow, report, flow.workspaceReady && workspaces.exists(task.id()) ? workspaces.headSha(task.id()) : null);
            var reopened = ReviewCoverage.reopened(flow, flow.node, report);
            if (!reopened.isEmpty()) audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "審查重新開啟上一輪已核實的驗收項目：" + Diagnostics.clip(reopened.entrySet().stream()
                            .map(e -> e.getKey() + "（" + e.getValue() + "）").reduce((a, b) -> a + "；" + b).orElse(""), 1500));
        }
        JsonNode previousFinding = flow.blockedFindings.get(flow.node);
        if (block == null && FlowGates.dispatchesBlockedWork(node, report, flow))
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "分流節點 " + flow.node
                    + " 附受阻報告（" + report.path("execution_status").asText() + "）但已指定 route=" + report.path("route").asText() + "，依其分流派工（受阻的是被分流的工作）");
        if (block == null && node.gate() == Gate.SERVICE) {
            if (ServiceDelivery.stopping(flow, node)) {
                var journal = new OperationJobs(props.homePath());
                block = ServiceDelivery.stopEvidence(flow, report, engine.operationBatch(task, flow),
                        job -> journal.targetTouchedSince(job.target(), job.updated(), task.id(), flow.node, job.sourceHead()));
            } else {
                block = SandboxE2e.deploymentReason(flow, flow.node, report, props.homePath(),
                        task.id(), workspaces.headSha(task.id()));
                if (block == null) {
                    // 已登錄入口：交回當下實測登錄的 probe_url（#1071）；未登錄時以接沙箱時登錄的主機實測交付網址（#1003）。
                    String targetName=flow.snapshot.definition().project().serviceTarget().name();
                    boolean registered = ServiceSupport.configured(props.homePath(), targetName);
                    String host=ServiceSupport.userHost(props.homePath(),targetName);
                    if (host!=null || registered) {
                        var delivery=registered?ServiceSupport.registeredDelivery(props.homePath(),targetName,report,ServiceSupport::httpStatus)
                                :ServiceSupport.derivedDelivery(host,report,ServiceSupport::httpStatus);
                        block=delivery.block();
                        blockAudited = block != null;
                        String prefix = "系統實測交付網址（Agent VM，未從使用者電腦驗證）：";
                        if (block == null) {
                            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, prefix + delivery.evidence());
                            flow.context = FlowContext.append(flow.context, ServiceSupport.deliveryReceipt(delivery.evidence()));
                        } else {
                            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, prefix + block);
                        }
                    }
                }
            }
        }
        // 自陳成功不夠：與 CLI 紀錄裡配置操作的實際結束碼對照，矛盾時不送去跑注定失敗的獨立驗證（#1001）。
        if (block == null && node.gate() == Gate.IMPLEMENTATION) {
            String contradiction = CommandEvidence.contradiction(
                    OperationContract.forNode(flow.snapshot.definition(), flow.node), executor.lastCommandRuns(task.id()), report);
            if (contradiction != null) {
                block = contradiction; blockAudited = true;
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, "節點 " + flow.node + "：" + contradiction);
                flow.context = FlowContext.append(flow.context, "系統核對指令紀錄：" + contradiction);
            } else block = flowWorkspace.reviewImplementation(task,flow,runner,report);
        }
        AgentDispatch.Assignment assignment = null;
        if (block == null && SandboxE2e.isQa(flow.snapshot.definition(), flow.node)
                && SandboxE2e.documentRoute(flow).isEmpty()) {
            block = SandboxE2e.attest(flow, report, props.homePath(), task.id(), workspaces.headSha(task.id()));
            if (block == null) flowNotices.shareSandboxMedia(task, report);
        }
        var route = block == null ? WorkScheduler.route(flow, node, report) : null;
        String destination = Optional.ofNullable(route).filter(r -> r.deployment() == null)
                .map(WorkScheduler.Route::destination).orElse(null);
        String retryHead = flow.workspaceReady && destination != null && !flow.blockedFindings.isEmpty() && workspaces.exists(task.id())
                ? workspaces.headSha(task.id()) : null;
        String handoffCorrection = AutonomousResolution.dispatchCorrection(flow, node, destination, retryHead);
        if (block == null && destination != null) {
            try {
                var checked=checkDispatch(task,flow,node,destination,report,retryHead,previousFinding,handoffCorrection,result.permissionDenials(),runner.role());
                assignment=checked.assignment();
                flow.pendingDispatchReview=null;
                var recheck=RequirementReview.recheckDispatch(flow,node,report,checked.report(),
                        () -> reviewDraft(task,flow,node,checked.report()));
                if (recheck!=StepAction.PROCEED) return new StepResult<>(recheck,null);
                report=checked.report();
                handoffCorrection=null;
            } catch (DispatchRecovery.ReplanRequested request) {
                flow.pendingDispatchReview=null;
                flow.context=FlowContext.append(flow.context,request.getMessage());
                audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"派工重規劃 "+flow.dispatchReplan.event());
                store.saveFlow(task.id(),flow);
                return StepResult.recheck();
            } catch (DispatchRecovery.Fault rejected) {
                block=rejected.getMessage();
            } catch (IllegalArgumentException e) {
                block = "自主派工未通過：" + e.getMessage();
                if (CentralDispatch.coordinator(flow, node)) {
                    handoffCorrection = "總控工作單未通過：" + e.getMessage() + "。依集中協調指示補齊 work_order，不改原始需求、權限或驗收標準。";
                } else if (e instanceof AgentDispatch.HandoffFormat) {
                    handoffCorrection = AgentDispatch.correction(flow, destination, e.getMessage(), executor.eligibility(flow));
                }
            }
        }

        flow.pendingDispatchReview=null;
        // 工作圖觀察者（Phase C2b，opt-in＋有界 budget）：決定性檢查都過後，對動態工作項喚唯讀 AI 判是否偏離目標；
        // 判定 DRIFTING 時 block 轉非空，交既有 blocked 路由（工作項的 blocked＝triage），觀察者本身不擴權、不停人。
        if (block == null && flow.workGraphInstantiated && WorkObserver.canObserve(flow)
                && !com.zipe.aiteam.review.CompletionReview.required(flow,runner))
            block = engine.observeDrift(task, flow, report);
        if (block == null) {
            flowWorkspace.commitAssignedImplementation(task, flow, node);
            flow.systemRetries.remove(flow.node + AgentDispatch.FORMAT_RETRY);
            flow.systemRetries.remove(flow.node + SandboxE2e.MISSING_RUN_RETRY);
            flow.systemRetries.remove(flow.node + ReviewCoverage.RETRY);
        }
        // PR 衝突同步：合併結果由系統核對，不採信實作角色的自陳（#1056）。
        if (block == null && PullRequestSync.resolving(flow, flow.node)) {
            var round = flow.pullRequestSync;
            String problem = workspaces.mergeProblem(task.id(), round.parentHead(), round.baseSha(), round.conflicts());
            if (problem != null) {
                block = "PR 衝突同步的合併核對未通過：" + problem; blockAudited = true;
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, "節點 " + flow.node + "：" + block);
                flow.context = FlowContext.append(flow.context, "系統核對合併結果：" + problem
                        + "\n請照【系統：已開 PR 與基準衝突】的要求修正；不要 rebase 或重新合併。");
            }
        }
        // 動手前同步有衝突：同樣由系統核對合併結果（BaseSync）；沙箱不能寫 .git 時代為提交合併 commit。
        if (block == null && BaseSync.resolving(flow, flow.node)) {
            var sync = flow.baseSync;
            String problem = workspaces.finishMerge(task.id(), sync.conflicts(),
                    "合併 " + sync.baseBranch() + " 並解決衝突（任務 #" + task.id() + " 動手前同步，" + node.role() + "）");
            if (problem == null) problem = workspaces.syncProblem(task.id(), sync.parentHead(), sync.baseSha(), sync.conflicts());
            if (problem != null) {
                block = "動手前同步最新基準的合併核對未通過：" + problem; blockAudited = true;
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, "節點 " + flow.node + "：" + block);
                flow.context = FlowContext.append(flow.context, "系統核對合併結果：" + problem
                        + "\n請照【系統：動手前同步最新基準，有衝突】的要求修正；不要 rebase 或重新合併。");
            } else {
                flow.baseSync = null;
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "節點 " + flow.node + " 已解完動手前同步的衝突："
                        + sync.conflicts() + "；HEAD=" + workspaces.headSha(task.id()));
            }
        }
        if (block == null && ConfiguredExecutor.implementationCommits(runner,
                flow.snapshot.definition().roles().get(runner.role()))) {
            String key = flow.node + ":implementation-commit";
            if (workspaces.clean(task.id())) flow.systemRetries.remove(key);
            else {
                block = "實作工作區尚有未提交修改，重新驗證需要乾淨的 commit。";
                if (flow.systemRetries.putIfAbsent(key, 1) == null) {
                    flow.context = FlowContext.append(flow.context, "系統交接檢查：" + block
                            + "請核對並提交前一輪已完成、屬於本任務的修改，保留檢查證據並重送實作回報。");
                    store.saveFlow(task.id(), flow);
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                            "實作尚未提交，交回原角色 " + runner.role() + " 補交 commit 一次，不計節點次數");
                    return StepResult.recheck();
                }
            }
        }
        if (block==null && SlackAnswers.question(report)) {
            block=com.zipe.aiteam.slack.AnswerPolicy.review(props.homePath(),task,flow,report,report.path("summary").asText(),executor.answerJudge(task,flow));
            if (block!=null && flow.systemRetries.putIfAbsent(flow.node+":answer-rewrite",1)==null) {
                flow.context=FlowContext.append(flow.context,block);
                store.saveFlow(task.id(),flow);
                audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"回答未通過顯示檢查，交回原角色改寫一次");
                return StepResult.recheck();
            }
        }
        if (node.gate() == Gate.SERVICE) settleServiceArtifacts(task, flow, node, block == null);
        // 只有產出是「主張」的唯讀節點才需要這條規則；產物型節點的 commit 與測試結果
        // 由下游獨立驗證再查一次。#1014 的 implementation 就是因為一個 for 迴圈被誤判。
        if (block == null && node.scope() == Scope.READ_ONLY) {
            Role acting = flow.snapshot.definition().roles().get(node.role());
            block = ToolTrust.blockingReason(acting, result.permissionDenials());
            if (block != null) {
                audit.record(task.id(), node.role(), AuditLog.ACTION_DENIED,
                        "節點 " + flow.node + " 回報未受阻但本輪有工具遭拒，系統改判受阻；不採信其查核結論。");
                executor.remember(task,flow,Event.TOOL_LIMIT,com.zipe.aiteam.experience.ProjectMemory.toolKey(acting),
                        "唯讀工具越界，重新比對當次授權並採用替代方法");
            }
            String caveat = ToolTrust.caveat(acting, result.permissionDenials());
            if (block == null && caveat != null)
                audit.record(task.id(), node.role(), AuditLog.ACTION_DENIED, caveat);
        }
        // 負責人已命令開 PR、為此補跑的審查只剩可放行的提醒等級：依同一指令放行，不再停下來要人再送一次。
        if (block != null && flow.ownerPublishBy != null && node.gate() == Gate.REVIEW && ReviewGate.waivable(report) != null) {
            flow.blockedFindings.put(flow.node, report);
            OwnerPublish.applyWaiver(flow, flow.node, workspaces.headSha(task.id()), flow.ownerPublishBy);
            report = flow.receipts.get(flow.node);
            route = WorkScheduler.route(flow, node, report);
            audit.record(task.id(), flow.ownerPublishBy, AuditLog.ACTION_RECOVERY, "依負責人開 PR 指令放行審查「" + flow.node
                    + "」等級寫成提醒的項目：" + Diagnostics.clip(String.join("；", OwnerPublish.waivedItems(flow)), 1500));
            block = null;
        }
        return StepResult.ready(new ReportDecision(report, block, consultBlock, issueBlock, gateReason,
                blockAudited, coverage, previousFinding, assignment, handoffCorrection, route));
    }

    DispatchRecovery.Outcome checkDispatch(Task task,FlowRun flow,Node node,String destination,
                                                    JsonNode original,String retryHead,JsonNode previousFinding,String preflight,JsonNode denials,String producer) {
        String selector=CentralDispatch.coordinator(flow,node)?"work_order":"handoff";
        var context=new DispatchRecovery.Context(flow,task.id(),producer,destination,selector,flow.node+AgentDispatch.FORMAT_RETRY,
                () -> {
                    var check=executor.eligibility(flow,DispatchRecovery.baseline(flow,node,original));
                    var target=flow.snapshot.definition().nodes().get(destination);
                    return DispatchRecovery.qualifications(target,role->check.missing(destination,role));
                },()->CentralDispatch.inputs(flow,destination,DispatchRecovery.head(flow,retryHead,()->workspaces.headSha(task.id()))),new DispatchRecovery.Channel() {
                    public JsonNode call(DispatchRecovery.Request request) throws Exception {
                        return executor.repairDispatch(task,flow,node,request);
                    }
                    public void checkpoint(DispatchRecovery.Event event) {
                        DispatchRecovery.pin(flow,event,original,denials,producer);
                        store.saveFlow(task.id(),flow);
                        audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,DispatchRecovery.receipt(flow,event));
                    }
                });
        return DispatchRecovery.execute(context,original,(report,decision,incident)->{
            DispatchRecovery.preflight(preflight);
            return verifyDispatch(task,flow,node,destination,report,retryHead,previousFinding,selector,decision,incident);
        });
    }

    private AgentDispatch.Assignment verifyDispatch(Task task,FlowRun flow,Node node,String destination,JsonNode report,
            String retryHead,JsonNode previousFinding,String selector,JsonNode decision,String incident) {
        var assignment = AgentDispatch.choose(flow, node, destination, report, retryHead);
        if (assignment != null) {
            TeamCatalog.require(previousFinding == null || !flow.systemRetries.containsKey(flow.node + AgentDispatch.FORMAT_RETRY)
                            || !previousFinding.path("route").equals(report.path("route"))
                            || !previousFinding.path(selector).equals(report.path(selector)),
                    "原樣重送已退回的派工，請依證據改派或調整方法");
            String written = report.path(selector).path("role").asText("");
            if (!written.equals(assignment.role()))
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                        "節點 " + flow.node + " 的 " + selector + ".role 填「" + Diagnostics.clip(written, 200)
                                + "」，系統對應為唯一合格角色 " + assignment.role());
            if (Collaboration.directed(flow) && node.gate()==Gate.REQUIREMENTS)
                executor.validateAssignment(flow,assignment,report);
            else executor.validateAssignment(flow,assignment);
            if (incident.isEmpty()) executor.reviewAssignment(task, flow, node, assignment, report);
            else executor.reviewCorrected(task,flow,node,assignment,report,decision,incident);
        }
        return assignment;
    }

    private StepAction reviewDraft(Task task, FlowRun flow, Node node, JsonNode report) throws Exception {
        return reviewDraft(task,flow,node,report,executor,store,audit,reason->pauseReview(task,flow,reason));
    }

    /** 正式送審和隔離測試共用同一預檢、監督、返工與五問契約。停止方式由呼叫端決定。 */
    public static StepAction reviewDraft(Task task, FlowRun flow, Node node, JsonNode report,
            ConfiguredExecutor executor, TaskStore store, AuditLog audit,
            java.util.function.Function<String,StepAction> exhausted) throws Exception {
        var d=flow.snapshot.definition();
        AutonomousResolution.bindProposals(flow,node,report,detail ->
                audit.record(task.id(),node.role(),AuditLog.ACTION_RECOVERY,detail));
        var preflight = firstFailure(() -> Traceability.requirementsReason(report,flow),
                () -> SourcePlan.problem(flow,report),
                () -> AutonomousResolution.intakeProblem(flow,report,executor,
                        detail -> audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, detail)));
        Optional.ofNullable(preflight).ifPresent(reason ->
                executor.remember(task,flow,Event.PREFLIGHT,Traceability.digest(report),reason));
        var factsByDraft=executor.decisionFacts(flow,report);
        RequirementReview.pinInitial(task,flow,report,()->{
            store.saveFlow(task.id(),flow);
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,
                    "驗收暫定基準 "+flow.acceptanceChanges.getLast().version());
        });
        if (RequirementReview.beforeSubmission(flow,node,report,preflight,
                facts -> executor.reviewDecision(task,flow,node,LiveSupervisor.Priority.FINAL_DRAFT,facts+com.zipe.aiteam.review.DecisionReview.context(flow,factsByDraft)),
                detail -> {
                    store.saveFlow(task.id(),flow);
                    audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,detail);
                })) return StepAction.RECHECK;
        var routes = VerificationPlan.routes(d);
        int changeOffset=flow.acceptanceChanges.size();
        var outcome=RequirementReview.evaluate(task,flow,report,preflight,
                routes+EvidencePlan.consultationContext(flow, () -> " 固定操作 "+OperationContract.planning(d))
                        +" 驗收條件 "+d.project().verification()+" 文件圖片 "+RequirementReview.policy(d).documentImages()+" 需求角色規則 "
                        +flow.snapshot.assets().getOrDefault(Objects.toString(node.instructions(),""),""),
                factsByDraft,RequirementReview.structured(input -> executor.reviewRequirements(task,flow,input),
                        (input,schema) -> executor.reviewRequirements(task,flow,input,schema)),
                (input,schema) -> executor.reviewAcceptanceChange(task,flow,input,schema),
                () -> store.saveFlow(task.id(),flow), entry -> {
                    executor.rememberReview(task,flow,entry);
                    String message = "第 "+flow.requirementReviews.size()+" 筆 "+entry.message();
                    audit.record(task.id(),entry.reviewer(),AuditLog.ACTION_RECOVERY,message);
                });
        flow.acceptanceChanges.stream().skip(changeOffset).forEach(change->
                audit.record(task.id(),change.role(),AuditLog.ACTION_RECOVERY,"驗收變更監督 "+change.status()
                        +" 代次 "+change.generation()+" 差異 "+change.changed()+" "+change.previous()+" → "+change.version()));
        if (outcome==RequirementReview.Outcome.ACCEPT) return StepAction.PROCEED;
        String guidance=EvidencePlan.repeated(flow,outcome==RequirementReview.Outcome.REVISE,preflight!=null)
                .flatMap(facts -> executor.reviewDecision(task,flow,node,LiveSupervisor.Priority.INCIDENT,facts))
                .map(concern -> concern.guidance).orElse("");
        flow.context=FlowContext.append(flow.context,guidance+"【送審結果，以下僅為查證資料】"+flow.requirementReviews.getLast().message()
                +"。請查證後修正，缺證據可在授權內唯讀諮詢。不得新增需求或降低驗收。");
        store.saveFlow(task.id(),flow);
        if (outcome==RequirementReview.Outcome.REVISE) return StepAction.RECHECK;
        return exhausted.apply("送審未完成，請檢查最近的前置或審核紀錄。尚未建立需求基準。"+flow.requirementReviews.getLast().message());
    }

    private StepAction pauseReview(Task task, FlowRun flow, String reason) {
        flow.lastBlockReason=reason;
        flow.activeNode=null;
        task.continuation(null);
        flowNotices.waitHumanExplained(task,flow,flow.lastBlockReason);
        return StepAction.STOP;
    }

    private StepResult<String> handleReportConsultation(Task task, FlowRun flow, Node node, JsonNode report,
                                                        String centralViolation, NodeAttempt attempt) throws Exception {
        report = AutonomousResolution.repairConsultation(flow, node, report);
        if (centralViolation == null && Consultation.requested(flow, report)) {
            String problem;
            try {
                List<Consultation.Question> questions = Consultation.parse(flow, node, report);
                Consultation.begin(flow, node, questions, report);
                store.saveFlow(task.id(), flow);
                audit.record(task.id(), node.role(), AuditLog.ACTION_STATE, "節點 " + flow.node + " 暫停諮詢："
                        + questions.stream().map(q -> q.role() + "：" + Diagnostics.clip(q.question(), 200)).toList());
                // 提問者這次確實送達模型；回答途中出錯不得被當成「未送達」而還原次數或整段重跑。
                attempt.countedNode = null;
                if (!engine.runConsultations(task, flow)) return StepResult.stop();
                // activeNode 與 checkpoint 保留：下一圈走續跑分支，以原 session 接回提問者，不計次。
                return StepResult.recheck();
            } catch (Consultation.Format e) { problem = e.getMessage(); }
            if (!report.has("q0Correction"))
                com.zipe.aiteam.review.ProjectUnderstanding.correction(flow,node.role(),"CONSULT",problem);
            String key = flow.node + Consultation.FORMAT_RETRY;
            if (!flow.systemRetries.containsKey(key)) {
                flow.systemRetries.put(key, 1);
                flow.context = FlowContext.append(flow.context, Consultation.correction(flow, node, problem));
                store.saveFlow(task.id(), flow);
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                        "諮詢請求格式不合格，請節點 " + flow.node + " 以原 session 修正一次，不計次：" + problem);
                return StepResult.recheck();
            }
            return StepResult.ready("諮詢請求不合格：" + problem);
        }
        flow.systemRetries.remove(flow.node + Consultation.FORMAT_RETRY);
        return StepResult.ready(null);
    }

    private String ingestNodeIssues(Task task, FlowRun flow, Node node, JsonNode report) {
        if (!FlowEngine.confirmingDecision(flow, node)) return IssueTracker.ingest(flow, node, report, task.id());
        var previous = new LinkedHashMap<>(flow.issueInventory);
        String revision = IssueTracker.revision(flow);
        String reason = IssueTracker.ingest(flow, node, report, task.id());
        if (reason == null) ContractRecovery.rememberConfirmedIssues(flow, previous, revision);
        return reason;
    }

    private void settleServiceArtifacts(Task task, FlowRun flow, Node node, boolean accepted) throws Exception {
        if (ServiceDelivery.postDevelopment(node)) {
            // 開發後部署：HEAD 必須維持在已驗證、已審查的版本，部署檔只保存不提交，結束後移出工作區。
            List<String> dirty = workspaces.uncommittedPaths(task.id());
            if (accepted) flowServiceArtifacts.saveServiceArtifacts(task, flow, node, dirty);
            workspaces.revertPaths(task.id(), dirty); // WorkspaceManager 已處理空清單
        } else if (accepted) {
            // auditScope 已核對限寫路徑；不讓 runtime 自行提交或把未提交成果當成完成。
            List<String> dirty = workspaces.uncommittedPaths(task.id());
            if (!dirty.isEmpty()) {
                workspaces.commitPaths(task.id(), dirty, "任務 #" + task.id() + " 服務建置設定");
                FlowServiceArtifacts.rememberServiceCommit(flow, dirty);
            }
            flowServiceArtifacts.saveServiceArtifacts(task, flow, node, workspaces.changedPathsSinceBase(task.id()));
        }
    }

    StepAction completeNode(Task task, FlowRun flow, Node node, ReportDecision decision,
                                    NodeAttempt attempt) throws Exception {
        JsonNode report = decision.report();
        String block = decision.block();
        AgentDispatch.Assignment assignment = decision.assignment();
        if (FlowEngine.confirmingDecision(flow, node) && (block == null || block.equals(decision.gateReason())) && decision.issueBlock() == null
                && decision.consultBlock() == null && flowRecovery.resumeConfirmedReview(task, flow, null))
            return StepAction.RECHECK;
        String summary = flowNotices.describe(report, flow, node);
        flowNotices.attach(task, flow, node, flow.snapshot.definition().roles().get(node.role()), report);
        // 經系統路線回到需求節點只為依負責人的回覆結案待決問題：沿用原需求基準，新報告只用來更新問題清單。
        JsonNode keptBaseline = node.gate() == Gate.REQUIREMENTS
                && flow.systemRetries.remove(flow.node + IssueTracker.DECISION_CONFIRM) != null
                && flow.baselineRevision != null ? flow.receipts.get(flow.node) : null;
        BlockedRoute blocked = block == null ? null : routeBlockedReport(task, flow, node, decision, attempt);
        String next = blocked == null ? acceptNodeReport(task, flow, node, report, keptBaseline, decision.route())
                : blocked.next();
        boolean resend = blocked != null && blocked.resend();
        SlackAudience.milestone(slack, task, flow, node, report, block, next, resend);
        executor.recordDecision(flow, task.id(), report, block == null, resend,
                decision.consultBlock() != null, Objects.equals(block, decision.gateReason()), next);
        // 看板只收最終報告：重送的草稿與諮詢暫停不算。寫錯的項目只告知，不擋流程。
        if (!resend && decision.consultBlock() == null) {
            String boardNote = TeamBoard.ingest(flow, node, report);
            if (boardNote != null) flow.context = FlowContext.append(flow.context, "系統看板說明：" + boardNote);
        }
        flow.pendingConsult = null;
        flow.activeNode = null; task.continuation(null);
        attempt.countedNode = null;
        if (next.equals("human")) {
            AutomaticHandoff.clear(flow);
            String asked = flowPublication.askOnIssue(task, flow, node, report);
            if (asked != null) { flowNotices.waitHuman(task, flow, asked); return StepAction.STOP; }
            if (SlackReport.hasDecision(report)) {
                flowNotices.waitHuman(task, flow, SlackAudience.decision(report));
                return StepAction.STOP;
            }
            flowNotices.waitHumanExplained(task, flow, block == null ? summary
                    : "阻礙：" + Diagnostics.clip(block, 500) + "\n" + summary);
            return StepAction.STOP;
        }
        Node target = flow.snapshot.definition().nodes().get(next);
        if (target != null && target.gate() == Gate.REQUIREMENTS && flow.baselineRevision != null
                && !flow.systemRetries.containsKey(next + IssueTracker.DECISION_CONFIRM)) {
            AutomaticHandoff.clear(flow);
            flow.changeTarget = next;
            flowNotices.waitHuman(task, flow, "PM 提議重新確認需求，尚未授權變更。只有原需求負責人可補充「核准需求變更 具體變更內容」。\n" + flowNotices.describe(report, flow, node)); return StepAction.STOP;
        }
        if (block == null && assignment != null) {
            AgentDispatch.save(flow, assignment);
            if (CentralDispatch.coordinator(flow, node)) {
                CentralDispatch.Order order = CentralDispatch.parse(flow, node, next, report);
                CentralDispatch.save(flow, order, flow.workspaceReady ? workspaces.headSha(task.id()) : null);
                // choose 只在工作單解析成功後才會產生總控派工。
                flowNotices.auditDispatch(task, flow, order.node());
            }
            audit.record(task.id(), node.role(), AuditLog.ACTION_STATE, "自主派工：" + assignment);
        }
        if (block == null && decision.route().selected()) BranchRetirement.decided(audit, task, flow);
        engine.transition(task, flow, node, next, block != null);
        return StepAction.RECHECK;
    }

    private String acceptNodeReport(Task task, FlowRun flow, Node node, JsonNode report,
                                    JsonNode keptBaseline, WorkScheduler.Route route) throws Exception {
        String next = route.destination();
        RequirementReview.seal(task,flow,node,report);
        flowDialogue.issueRequest(task, flow, node, report);
        SandboxE2e.stampDeployment(flow, report);
        flow.revisionDraft=null;
        flow.receipts.put(flow.node, keptBaseline != null ? keptBaseline : report);
        executor.remember(task,flow,Event.ADVANCED,Traceability.digest(flow.receipts.get(flow.node)),"");
        if (keptBaseline != null) audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                "需求節點依負責人回覆確認待決問題；沿用原需求基準=" + flow.baselineRevision + "，本次回報的需求內容不採用");
        flow.blockedFindings.remove(flow.node);
        flow.systemRetries.remove(flow.node + ContractRecovery.GATE_ONLY);
        if (node.gate() == Gate.TEST_PLAN && flow.browserE2eOffer == null && flow.browserE2eSetup == null
                && BrowserE2e.offerReason(report) != null && BrowserE2e.policy(flow) != null) {
            flow.browserE2eOffer = new FlowRun.BrowserE2eOffer(BrowserE2e.offerReason(report), null);
            offerBrowserE2e(task, flow);
        }
        if (keptBaseline == null && node.gate() == Gate.REQUIREMENTS && (!RequirementReview.intake(flow,node) || flow.requirementSeal!=null)
                && Traceability.requirementsReason(report, flow) == null) {
            flow.baselineRevision = Traceability.digest(report);
            flow.issueScopeChangeAuthorized = false;
            BranchRetirement.observeDocument(audit,task,flow);
            audit.record(task.id(), node.role(), AuditLog.ACTION_STATE, "建立需求基準=" + flow.baselineRevision + "；負責人=" + flow.acceptanceOwner);
        }
        if (node.workspace()) flow.heads.put(flow.node, workspaces.headSha(task.id()));
        IssueTracker.rememberEvidence(flow, node, report, flow.heads.get(flow.node));
        if (route.confirmRequirements()) {
            flow.systemRetries.put(next + IssueTracker.DECISION_CONFIRM, 1);
            flow.context = FlowContext.append(flow.context, "系統：這次回到需求節點只為依負責人在本任務的回覆，"
                    + "確認並結案待決問題；需求內容沿用現有基準，本次回報的需求不會被採用。請依回覆把待決問題的 scope "
                    + "改成 REPAIR（目標內已處理或要處理）或 EXCLUDED（負責人決定不做），route 交回原本的下游。");
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, "節點 " + flow.node
                    + "：負責人已回覆待決問題，系統交需求節點 " + next + " 確認後再派工（沿用原需求基準）");
        } else if (route.selected()) flowServiceArtifacts.leaveStandaloneService(task, flow, node, next);
        if (route.deployment() != null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                    "節點 " + flow.node + " 通過；問題待部署確認，交開發後部署 " + next + "，部署後回審查");
        }
        return Optional.ofNullable(flow.finalDelivery).filter(t -> t.node().equals(flow.node))
                .map(FlowRun.FinalDelivery::review).orElse(next);
    }

    private BlockedRoute routeBlockedReport(Task task, FlowRun flow, Node node, ReportDecision decision,
                                            NodeAttempt attempt) throws WorkspaceManager.WorkspaceException {
        JsonNode report = decision.report();
        String block = decision.block();
        String gateReason = decision.gateReason();
        JsonNode previousFinding = decision.previousFinding();
        // 裁定後的前進額度只給一路通過的情況；任何受阻都照常停下。
        OwnerIssueDecision.clearForward(flow);
        String coverage = QaGate.coverageHandoff(flow.receipts.get(node.plan()), report, previousFinding);
        flow.lastBlockReason = Diagnostics.clip("節點 " + flow.node + "：" + coverage
                + block + "\n" + SlackReport.render(report), 4500);
        flow.blockedFindings.put(flow.node, report);
        executor.remember(task,flow,Event.BLOCKED,Traceability.digest(report),block);
        if (gateReason != null && gateReason.equals(block)) {
            flow.systemRetries.put(flow.node + ContractRecovery.GATE_ONLY, 1);
            flow.systemRetries.merge(ContractRecovery.failureKey(flow, flow.node, block), 1, Integer::sum);
        }
        else flow.systemRetries.remove(flow.node + ContractRecovery.GATE_ONLY);
        flow.context = FlowContext.append(flow.context, "節點 " + flow.node + " 受阻：\n" + coverage + block + "\n報告：" + report);
        // 受阻原因要進稽核：#1071 部署報告兩次被同一規則退回，稽核只有狀態轉換，停止說明看不出「同一原因已退回兩次」。
        if (!decision.blockAudited())
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, "節點 " + flow.node + "：" + Diagnostics.clip(block, 500));
        var recovery = ReportRecovery.claim(task.id(), flow, node, report, block, decision.issueBlock(),
                decision.consultBlock(), decision.coverage(), decision.handoffCorrection());
        if (recovery != null) {
            flow.context = FlowContext.append(flow.context, recovery.correction());
            if (recovery.refund()) {
                if (recovery.keepPrevious() && previousFinding != null) flow.blockedFindings.put(flow.node, previousFinding);
                attempt.restore(flow, true);
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                        "節點 " + flow.node + " " + recovery.problem() + "，請同節點重送一次；已還原本輪計數：" + block);
                return new BlockedRoute(flow.node, true);
            }
        }
        ContractRecovery.rememberMethod(flow, detail ->
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY, detail));
        String next = recovery == null ? node.blocked() : flow.node;
        if (!"human".equals(next)) {
            String head = flow.workspacePath == null ? "" : workspaces.headSha(task.id());
            AutomaticHandoff.begin(flow, flow.node, report, head);
            EvidencePlan.transfer(task,flow,next);
        }
        return new BlockedRoute(next, recovery != null);
    }

    /** 測試計畫提出瀏覽器 E2E 詢問時貼一則不擋流程的訊息；任務照常往下跑，負責人隨時可以按。 */
    private void offerBrowserE2e(Task task, FlowRun flow) {
        String owner = flow.acceptanceOwner == null ? task.requesterUserId() : flow.acceptanceOwner;
        var policy = BrowserE2e.policy(flow);
        String text = "<@" + owner + "> 測試計畫指出這次有頁面上的驗收項目，但專案（前端目錄 `" + policy.directory()
                + "`）還沒有瀏覽器 E2E 測試，這些項目目前只能延後或列為未核實。\n理由：" + flow.browserE2eOffer.reason()
                + "\n要啟用嗎？按下後系統會另開任務請 agent 加入 Playwright 與基本測試，依新任務設定開 PR；"
                + "合併後之後的任務會自動用瀏覽器驗收。不按不影響本任務。";
        flowNotices.postCard(task, text, HumanGate.single(task.id(), text, "啟用瀏覽器 E2E", BrowserE2e.COMMAND), BrowserE2e.COMMAND);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "測試計畫提出瀏覽器 E2E 詢問：" + flow.browserE2eOffer.reason());
    }

    /**
     * 負責人同意啟用瀏覽器 E2E：依目前載入的配置開安裝任務。任何狀態都可以按（不改本任務狀態、不啟動本任務的 agent）。
     * 配置已無 browserE2e、專案已就緒或已有進行中的安裝任務時只回覆原因，不重複開立。
     */
    synchronized void enableBrowserE2e(Task task, FlowRun flow, String user, Consumer<Runnable> enqueue) {
        String owner = flow.acceptanceOwner == null ? task.requesterUserId() : flow.acceptanceOwner;
        String reply = null;
        Snapshot next = null;
        TeamDefinition.BrowserE2ePolicy policy = null;
        if (!user.equals(owner)) reply = "只有驗收負責人 <@" + owner + "> 可以決定是否啟用瀏覽器 E2E。";
        else if (flow.browserE2eOffer != null && flow.browserE2eOffer.setupTask() != null)
            reply = "已開立安裝任務 #" + flow.browserE2eOffer.setupTask() + "，不重複開立。";
        else if (flow.browserE2eSetup != null) reply = "本任務就是瀏覽器 E2E 安裝任務，不再另開。";
        else if (!catalog.enabled() || (policy = BrowserE2e.policy((next = catalog.snapshot()).definition())) == null)
            reply = "目前載入的配置沒有開啟瀏覽器 E2E（project.browserE2e），請管理者設定後再試。";
        else if (BrowserE2e.ready(policy, BrowserE2e.baseReader(workspaces, Path.of(next.repository()), next.definition().project().baseBranch())))
            reply = "專案已經有瀏覽器 E2E（playwright.config 與 test:e2e），新任務會直接使用，不需要再安裝。";
        else for (String id : store.unfinishedTaskIds()) {
            String source;
            try { source = store.flow(id).map(f -> f.browserE2eSetup).orElse(null); }
            catch (RuntimeException unreadable) { continue; }
            if (source != null) { reply = "瀏覽器 E2E 安裝任務 #" + id + " 尚未結束，不重複開立。"; break; }
        }
        if (reply == null && enqueue == null) reply = "系統佇列尚未就緒，請稍後再按。";
        if (reply != null) { slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), reply); return; }
        String reason = flow.browserE2eOffer == null ? "負責人要求啟用" : flow.browserE2eOffer.reason();
        try {
            var chosen = policy;
            String id = flowPublication.openSystemTask(task, next, owner, "瀏覽器 E2E 詢問開立：加入 Playwright（" + chosen.directory() + "）",
                    "負責人同意後由系統開立；照正常流程實作與驗收，由 <@" + owner + "> 負責驗收，依新任務設定開 PR，合併後新任務自動使用瀏覽器驗收。之後請在這個討論串操作。",
                    BrowserE2e.requestText(chosen, task.id(), reason),
                    cf -> cf.browserE2eSetup = task.id(),
                    "【由任務 #" + task.id() + " 的瀏覽器 E2E 詢問開立】本任務只為前端加入 Playwright 與基本 E2E 測試，"
                            + "不沿用原任務的核准、計畫或工作區。",
                    "負責人同意任務 #" + task.id() + " 的瀏覽器 E2E 詢問：" + reason);
            flow.browserE2eOffer = new FlowRun.BrowserE2eOffer(reason, id);
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), user, AuditLog.ACTION_BUTTON, "同意啟用瀏覽器 E2E，開立安裝任務 #" + id);
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "已另開 *任務 #" + id + "* 加入瀏覽器 E2E（頻道的新討論串）；本任務照原計畫繼續。");
            Task child = store.find(id).orElseThrow();
            FlowEngine.queue(enqueue, child, () -> engine.run(store.find(id).orElseThrow()));
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "開立瀏覽器 E2E 安裝任務失敗：" + Diagnostics.safe(Diagnostics.describe(e)));
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "開立瀏覽器 E2E 安裝任務失敗，本任務不受影響；請稍後再按或告訴管理者。");
        }
    }
}
