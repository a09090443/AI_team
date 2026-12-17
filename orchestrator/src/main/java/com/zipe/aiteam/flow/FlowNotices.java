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
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** Slack 狀態、停止說明與計畫卡片。 */
final class FlowNotices {
    private final TeamCatalog catalog;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final IndependentVerifier verifier;
    private final ErrorExplainer explainer;

    FlowNotices(TeamCatalog catalog,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            IndependentVerifier verifier,
            ErrorExplainer explainer) {
        this.catalog = catalog;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.verifier = verifier;
        this.explainer = explainer;
    }

    /**
     * 使用者的操作沒有成功。IllegalArgumentException 是本專案寫給人看的拒絕原因，原樣回覆；
     * 其他例外是程式錯誤，交給 agent 依錯誤紀錄寫白話說明。技術細節都進稽核紀錄。
     */
    void tellUser(Task task, String lead, Exception e) {
        if (e instanceof IllegalArgumentException) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, lead + Diagnostics.describe(e));
            String text = lead + Diagnostics.forUser(e);
            // 操作被擋下時，任務仍停著等你：附「重新整理選項」，不必自己打「補充 #N 狀態」。
            boolean waiting = task.state() == Task.State.AWAIT_HUMAN || task.state() == Task.State.WAITING_QUOTA;
            if (!waiting || slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text,
                    HumanGate.single(task.id(), text, "重新整理選項", HumanOptions.STATUS_COMMAND)) == null)
                slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text);
            return;
        }
        slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                lead + explainer.explain(task, "系統處理你剛才的操作時", e, List.of()));
    }
    /**
     * 例外停給人：前面是系統確定的事實（例如次數已還原），後面是 agent 依錯誤紀錄寫的白話說明。
     * 說明只能引用這次停止訊息真的會提供的選項，所以先算出選項再請它說明。
     */
    void waitHumanForError(Task task, FlowRun flow, String lead, Throwable e) {
        String explained = explainer.explain(task, "任務在「" + stepName(flow) + "」這一步執行時", e,
                optionHints(task, flow), stopContext(task, flow));
        waitHuman(task, flow, (lead == null || lead.isBlank() ? "" : lead + "\n\n") + explained);
    }
    /**
     * 流程規則或角色回報停給人：reason 是系統產生的原始原因（內部代號、規則字串、角色報告），
     * 先交給說明 agent 依近期紀錄翻成白話，並判斷是「需要你決定」還是「系統問題」（#1071）。
     * 已經是寫給人看的訊息（角色決策問題、核准卡、使用者中斷）直接用 waitHuman。
     */
    void waitHumanExplained(Task task, FlowRun flow, String reason) {
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "停給人：" + Diagnostics.clip(reason, 1500));
        waitHuman(task, flow, explainer.explainStop(task, "任務在「" + stepName(flow) + "」這一步停下",
                reason, optionHints(task, flow), stopContext(task, flow)));
    }
    /** 連同系統對每個選項的說明一起給：實測 agent 只拿到名稱時，會自行補充「不用重跑」這類沒有根據的效果。 */
    private List<String> optionHints(Task task, FlowRun flow) {
        try {
            return HumanOptions.options(task, flow, true, props.briefReports(), extensionToken(task, flow),
                    workspaceState(task, flow), configUpdateAvailable(flow)).stream()
                    .map(option -> option.label() + "：" + option.hint()).toList();
        } catch (Exception ignored) { return List.of(); }
    }
    private ErrorExplainer.Context stopContext(Task task, FlowRun flow) {
        return new ErrorExplainer.Context(flow.node, audit.recent(task.id(), 20));
    }
    /** 給人看的步驟名稱：節點 id 是配置裡的英文代號，說明裡用中文。 */
    static String stepName(FlowRun flow) {
        Node node = flow.snapshot == null ? null : flow.snapshot.definition().nodes().get(flow.node);
        if (node == null || node.gate() == null) return flow.node;
        return switch (node.gate()) {
            case REQUIREMENTS -> "需求整理";
            case TEST_PLAN -> "測試計畫";
            case IMPLEMENTATION -> "實作";
            case VERIFICATION -> "驗收";
            case REVIEW -> "審查";
            case REPORT -> "分析";
            case SERVICE -> "建置服務與可用性檢查";
            default -> flow.node;
        };
    }
    boolean aborted(Task task) { return store.find(task.id()).map(t -> t.state() == Task.State.ABORTED).orElse(false); }
    void state(Task task, Task.State state, String text) {
        if (aborted(task)) return;
        Task.State before = task.state(); task.state(state); store.save(task);
        audit.stateChange(task, before, state, AuditLog.ACTOR_SYSTEM);
        slack.update(Identity.SYSTEM, task.slackChannel(), task.statusMessageTs(),
                TaskGoal.line(task, store.flow(task.id()).orElse(null)) + "\n" + text, null);
    }
    /** 每次核發工作單留一筆 DISPATCH；workOrders 只保留最新一張，派工次數靠這筆稽核統計（監控頁「來回次數」）。 */
    void auditDispatch(Task task, FlowRun flow, String node) {
        CentralDispatch.Order order = flow.workOrders.get(node);
        if (order == null) return;
        audit.record(task.id(), order.issuer(), AuditLog.ACTION_DISPATCH, CentralDispatch.auditLine(order));
    }

    void waitHuman(Task task, FlowRun flow, String reason) {
        waitHuman(task, flow, reason, true);
    }
    void waitHuman(Task task, FlowRun flow, String reason, boolean canSupplement) {
        // 開 PR 指令只對那一次補跑有效；停下來之後要負責人再命令一次，不在之後的續跑自動發布。
        flow.ownerPublishBy = null;
        store.saveFlow(task.id(), flow);
        state(task, Task.State.AWAIT_HUMAN, "任務 #" + task.id() + " 等待人工，禁止發布");
        Optional.ofNullable(flow.lastBlockReason)
                .filter(reasonText -> com.zipe.aiteam.review.ResourcePolicy.active(flow) && !reasonText.isBlank())
                .ifPresent(block -> executor.remember(task,flow,com.zipe.aiteam.experience.ProjectMemory.Event.WAITING,
                        block,block.lines().findFirst().orElse("")));
        String waitingFor = HumanOptions.awaitsVerificationMaintenance(task, flow)
                ? "請依上方的驗證指引處理。" : "請看下方說明。";
        String heading = "任務 #" + task.id() + (props.briefReports()
                ? " 已暫停" : " 停下來了，現在沒有任何 agent 在跑，" + waitingFor);
        postHumanOptions(task, flow, (flow.acceptanceOwner == null ? "" : "<@" + flow.acceptanceOwner + "> ")
                + heading + "\n" + Diagnostics.clip(reason, 7000), canSupplement);
    }

    /**
     * 貼出說明與目前真的可用的選項（含按鈕），不改任務狀態。
     * 除了停止時使用，閘門擋下使用者的輸入時也用它 —— 否則使用者按了不適用的舊按鈕，
     * 只會收到一句「不行」，卻不知道現在該按哪一個。
     */
    void postHumanOptions(Task task, FlowRun flow, String lead, boolean canSupplement) {
        String token = extensionToken(task, flow);
        HumanOptions.Workspace workspace = workspaceState(task, flow);
        boolean configUpdate = configUpdateAvailable(flow);
        lead = TaskGoal.line(task, flow) + "\n"
                + HumanOptions.verificationMaintenanceNotice(task, flow, configUpdate) + lead;
        String text = lead
                + HumanOptions.render(task, flow, canSupplement, props.briefReports(), token, workspace, configUpdate, true);
        var options = HumanOptions.options(task, flow, canSupplement, props.briefReports(), token, workspace, configUpdate);
        String sent = null;
        if (options.stream().anyMatch(o -> o.button() || o.input())) {
            // 按鈕版面的文字不教人打字；送不出去時才改送附打字指令的純文字版。
            String withButtons = lead
                    + HumanOptions.render(task, flow, canSupplement, props.briefReports(), token, workspace, configUpdate, false);
            sent = slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), withButtons,
                    HumanGate.blocks(task.id(), withButtons, options));
            // 版面被 Slack 拒收時，至少要讓人收到文字版（裡面有同樣的指令）；
            // 停止訊息是使用者唯一知道要做什麼的地方，不能因為按鈕格式問題整則消失。
            if (sent == null) audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                    "停止訊息的按鈕版面送出失敗，改送純文字版");
        }
        if (sent == null) slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text);
    }

    /** 管理者已部署新配置，且差異屬於可原地套用的能力調整（與「檢視配置更新」同一套判斷）。 */
    private boolean configUpdateAvailable(FlowRun flow) {
        try {
            if (flow.dialogue || flow.changeTarget != null || !catalog.enabled()) return false;
            var target = catalog.snapshot();
            return !target.revision().equals(flow.snapshot.revision())
                    && !TeamMigration.preview(flow, target).changes().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** 停止訊息要判斷恢復選項時用；取不到就當成沒有工作區，不讓訊息本身失敗。 */
    private HumanOptions.Workspace workspaceState(Task task, FlowRun flow) {
        try {
            if (!flow.workspaceReady || !workspaces.exists(task.id())) return HumanOptions.Workspace.NONE;
            String head = workspaces.headSha(task.id());
            if (workspaces.clean(task.id())) return new HumanOptions.Workspace(head, true);
            return new HumanOptions.Workspace(head, false, workspaces.uncommittedPaths(task.id()),
                    workspaces.uncommittedFingerprint(task.id()));
        } catch (Exception e) {
            return HumanOptions.Workspace.NONE;
        }
    }

    /** 額度已滿且現場可辨識時才有延長授權碼；其餘情況回傳 null，按鈕與文字都不會出現。 */
    private String extensionToken(Task task, FlowRun flow) {
        if (!AutomaticHandoff.extensionGrantsRoom(flow)) return null;
        try {
            String head = flow.workspaceReady && workspaces.exists(task.id()) ? workspaces.headSha(task.id()) : null;
            return AutomaticHandoff.extensionToken(flow, head);
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                    "無法建立延長授權碼：" + Diagnostics.describe(e));
            return null;
        }
    }
    /**
     * 計畫通過系統的機械檢查時自動核准（由配置 autoApprovePlanWhenValid 開啟）。
     *
     * 檢查的是同一份 Traceability 規則：涵蓋全部原子驗收項目、每條情境有反例、
     * 操作契約可執行。不是放寬標準，是不要在系統已經驗過的地方再等人按一次。
     * 發布與需求變更仍然必須真人核准。
     * 只回傳需重訂的契約問題。未開啟自動核准時仍由原核准閘門處理。
     */
    String autoApprovePlan(Task task, FlowRun flow, String plan) {
        if (plan == null || flow.pendingPlanRevision != null || !flow.snapshot.definition().project().autoApprovePlanWhenValid()
                || PlanApproval.blockingReason(flow, plan) == null) return null;
        var report = flow.receipts.get(plan);
        String invalid = Traceability.planReason(report, flow, java.util.Set.of(plan));
        if (invalid != null) return invalid;
        String digest = Traceability.digest(report);
        flow.planApprovals.put(plan, new PlanApproval(plan, digest, flow.baselineRevision,
                flow.snapshot.revision(), flow.acceptanceOwner, java.time.Instant.now().toString()));
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                "測試計畫通過系統機械檢查，依配置自動核准：" + plan + "／" + digest
                        + "；未降低驗收標準，開 PR 依任務快照設定");
        String text = StagedDelivery.plan(flow).map(p -> "準備計畫依設定通過系統檢查並自動核准。尚待獨立驗收：" + StagedDelivery.ids(flow))
                .orElse("測試計畫已通過系統檢查（涵蓋全部驗收項目、每條情境都有反例、操作可執行），依設定自動核准。")
                + "\n要看內容請按「檢視測試計畫」。發布仍然需要你核准。";
        postCard(task, text, HumanGate.single(task.id(), text, "檢視測試計畫", "檢視測試計畫"), "檢視測試計畫");
        return null;
    }

    void presentPlan(Task task, FlowRun flow, String plan) {
        presentPlan(task, flow, plan, true);
    }
    /** pending=false：計畫已核准，只是叫出來看，不附核准按鈕。 */
    void presentPlan(Task task, FlowRun flow, String plan, boolean pending) {
        try {
            var pages = PlanReview.pages(task.id(), plan, flow.receipts.get(plan), pending);
            for (String page : pages) {
                String sent = pending && page.equals(pages.getLast())
                        ? slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), page,
                            PlanReview.buttons(new PlanReview.Decision(task.id(), plan, Traceability.digest(flow.receipts.get(plan)), flow.snapshot.revision(), flow.baselineRevision)))
                        : slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), page);
                if (sent == null) {
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "計畫呈現未完成，請重新檢視測試計畫");
                    return;
                }
            }
        } catch (IllegalArgumentException e) {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), e.getMessage());
        }
    }
    /**
     * 交接通知：以剛跑完的角色身分 tag 下一棒。
     *
     * 舊版管線每次換手都會發，改成配置式引擎後漏掉了 —— 少了它，討論串裡看不出
     * 是誰把工作交給誰，被交接的角色也收不到通知。
     *
     * 這是「可見的交接」而不是觸發機制：實際執行順序仍然由這個引擎決定，
     * 被 tag 的角色不會因為這則訊息而自己動起來。
     */
    void handoff(Task task, FlowRun flow, Node from, Node to, boolean blocked) throws Exception {
        if (to == null || to.kind() != Kind.AGENT || from.role().equals(to.role())) return;
        var roles = flow.snapshot.definition().roles();
        Role fromRole = roles.get(from.role()), toRole = roles.get(to.role());
        if (fromRole == null || toRole == null) return;
        slack.postConfigured(fromRole, task.slackChannel(), task.slackThreadTs(),
                slack.mention(Identity.of(to.role(), toRole.name())) + " "
              + (blocked ? "我這邊受阻，系統已自動交給你分析與分派。" : "我這邊完成了，換你接手。")
              + "（節點 " + from.role() + " → " + to.role() + "）"
              + "\n配置=" + flow.snapshot.revision()
              + (blocked && flow.lastBlockReason != null ? "\n原因=" + Diagnostics.clip(flow.lastBlockReason, 900) : "")
              + (flow.workspacePath == null ? "\n尚未建立任務工作區" : "\n工作區=" + flow.workspacePath + "\ncommit=" + workspaces.headSha(task.id())));
    }

    /** 工作圖待核准時貼出計畫摘要與核准按鈕；摘要內容由 {@link DynamicPlan#approvalSummary} 產生。 */
    void presentGraph(Task task, FlowRun flow, String plannerNode, JsonNode plan) {
        String command = "核准工作圖 " + plannerNode + " " + Traceability.digest(plan);
        String text = "*工作圖待核准（任務 #" + task.id() + "）*\n" + DynamicPlan.approvalSummary(plan)
                + "\n核准後系統依此重生流程並開始執行（不代表核准 PR）。";
        var approve = new HumanOptions.Option(HumanOptions.GRAPH_APPROVE, "核准工作圖", "依此計畫重生流程並執行", command);
        postCard(task, text, HumanGate.blocks(task.id(), text, List.of(approve)), command);
    }

    void postCard(Task task, String text, List<com.slack.api.model.block.LayoutBlock> blocks, String command) {
        if (slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), text, blocks) == null)
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    text + "\n（按鈕無法顯示時可輸入：補充 #" + task.id() + " " + command + "）");
    }

    /** 動態任務每個工作項轉移後，由觀察者（{@link WorkObserver}）貼出工作圖進度；回報失敗不影響流程。 */
    void postWorkGraphProgress(Task task, FlowRun flow) {
        try {
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    "任務 #" + task.id() + " 工作圖 " + WorkObserver.planProgress(flow));
        } catch (RuntimeException e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "工作圖進度回報略過：" + Diagnostics.clip(e.getMessage(), 200));
        }
    }

    /** 依設定決定貼摘要或完整報告；預設摘要。 */
    String describe(JsonNode report, FlowRun flow, Node node) {
        var routes = routeLabels(flow, node, report);
        return props.briefReports()
                ? com.zipe.aiteam.slack.SlackReport.brief(report, routes)
                : com.zipe.aiteam.slack.SlackReport.render(report, routes);
    }

    /**
     * 「下一步」的白話說明完全由配置推導：依 route 指向的節點類型與負責角色的顯示名稱組成。
     * 節點名稱每個專案都不同，程式裡不能寫死任何一個。
     */
    static java.util.function.Function<String, String> routeLabels(FlowRun flow, Node node) {
        return routeLabels(flow, node, null);
    }
    static java.util.function.Function<String, String> routeLabels(FlowRun flow, Node node, JsonNode report) {
        return route -> {
            String target = node == null || node.routes() == null ? route : node.routes().getOrDefault(route, route);
            if ("human".equals(target) || "end".equals(target)) return SlackReport.GENERIC_ROUTES.apply(target);
            Node next = AgentDispatch.effective(flow, target);
            if (next == null) return route;
            if (AgentDispatch.enabled(next) && report != null) {
                String selected = report.path("handoff").path("role").asText();
                if (next.candidateRoles().contains(selected)) next = next.withRole(selected);
            }
            if (next.kind() == Kind.APPROVAL) return "進入發布核准（" + route + "）";
            if (next.kind() == Kind.END) return SlackReport.GENERIC_ROUTES.apply("end");
            Role role = flow.snapshot.definition().roles().get(next.role());
            String who = role == null ? next.role() : role.name();
            String what = switch (next.gate()) {
                case IMPLEMENTATION -> "交給 " + who + " 實作修正";
                case VERIFICATION -> "交給 " + who + " 驗收";
                case REVIEW -> "交給 " + who + " 審查";
                case TEST_PLAN -> "交給 " + who + " 重新規劃測試";
                case REQUIREMENTS -> "需求要重新確認（由 " + who + " 整理）";
                case REPORT -> "交給 " + who + " 分析判斷";
                case SERVICE -> "交給 " + who + " 建置服務、修正並檢查可用性";
            };
            return what + "（" + route + "）";
        };
    }

    /** 摘要模式才需要告訴使用者完整報告怎麼拿；full 模式加這句只是雜訊。 */
    String fullReportHint(Task task, String node) {
        return props.briefReports()
                ? "\n\n完整報告：補充 #" + task.id() + " 檢視完整報告"
                  + (node == null || node.isBlank() ? "" : " " + node)
                : "";
    }
    /**
     * 獨立驗證本輪跑了瀏覽器 E2E 時，把保留的截圖以主 App 貼到討論串給人看（2026-11-15）。
     * 截圖不是判定依據；任何失敗只留說明與稽核，不改變收據與流程。
     */
    void shareE2eScreenshots(Task task, FlowRun flow) {
        var receipt = flow.independentEvidence;
        if (receipt == null || receipt.e2eScreenshots() == null) return;
        try {
            var shots = verifier.e2eScreenshots(task.id(), receipt.head());
            int videos = (int) shots.stream().filter(c -> BrowserE2e.isVideo(c.file())).count();
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    BrowserE2e.screenshotNote(task.id(), receipt.head(), shots.size() - videos, videos));
            if (shots.isEmpty()) return;
            String error = slack.uploadSystem(task.slackChannel(), task.slackThreadTs(), shots);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, error == null ? AuditLog.ACTION_STATE : AuditLog.ACTION_ERROR,
                    "瀏覽器 E2E 截圖與影片" + (error == null ? "已上傳 " + (shots.size() - videos) + " 張截圖、" + videos + " 支影片"
                            : "上傳失敗（" + error + "）"));
            if (error != null) slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    Attachments.note(new Attachments.Selection(shots, List.of()), error));
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "瀏覽器 E2E 截圖處理失敗：" + Diagnostics.describe(e));
        }
    }
    /**
     * 沙箱 E2E 收據核對通過後，把固定執行器取回的截圖與影片以主 App 貼到討論串（2026-12-04）。
     * 不是判定依據；任何失敗只留說明與稽核，不改變收據與流程。
     */
    void shareSandboxMedia(Task task, JsonNode report) {
        try {
            String job = SandboxE2e.receiptJob(report);
            if (job == null) return;
            var media = SandboxE2e.media(props.homePath(), task.id(), job);
            int videos = (int) media.stream().filter(c -> BrowserE2e.isVideo(c.file())).count();
            String head = report.path("_sandbox_e2e_receipt").path("head").asText("");
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    SandboxE2e.mediaNote(task.id(), head, media.size() - videos, videos));
            if (media.isEmpty()) return;
            String error = slack.uploadSystem(task.slackChannel(), task.slackThreadTs(), media);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, error == null ? AuditLog.ACTION_STATE : AuditLog.ACTION_ERROR,
                    "沙箱 E2E 截圖與影片" + (error == null ? "已上傳 " + (media.size() - videos) + " 張截圖、" + videos + " 支影片"
                            : "上傳失敗（" + error + "）"));
            if (error != null) slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(),
                    Attachments.note(new Attachments.Selection(media, List.of()), error));
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "沙箱 E2E 截圖與影片處理失敗：" + Diagnostics.describe(e));
        }
    }
    /** 報告宣告的附件：系統驗證後上傳到討論串。任何失敗只留說明與稽核，不改變階段結果。 */
    void attach(Task task, FlowRun flow, Node node, Role role, JsonNode report) {
        if (!Attachments.enabled(flow) || !report.path("attachments").isArray() || report.path("attachments").isEmpty()) return;
        try {
            var selection = Attachments.select(report, executor.workingDirectory(task, flow, node), flow.snapshot.definition().attachments());
            String error = selection.accepted().isEmpty() ? null
                    : slack.uploadConfigured(role, task.slackChannel(), task.slackThreadTs(), selection.accepted());
            String names = String.join("、", selection.accepted().stream().map(Attachments.Candidate::name).toList());
            if (!selection.accepted().isEmpty())
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, error == null ? AuditLog.ACTION_STATE : AuditLog.ACTION_ERROR,
                        "節點 " + flow.node + " 附件" + (error == null ? "已上傳：" : "上傳失敗（" + error + "）：") + names);
            if (!selection.rejected().isEmpty())
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED,
                        "節點 " + flow.node + " 附件未通過檢查：" + String.join("；", selection.rejected()));
            String note = Attachments.note(selection, error);
            if (!note.isEmpty()) slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), note);
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "附件處理失敗：" + Diagnostics.describe(e));
            slack.post(Identity.SYSTEM, task.slackChannel(), task.slackThreadTs(), "附件處理失敗，未上傳任何檔案；階段結果不受影響。");
        }
    }
}
