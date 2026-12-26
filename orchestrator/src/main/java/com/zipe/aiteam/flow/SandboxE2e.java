package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.DocumentImages;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** Opt-in QA after deployment, backed by the sandbox executor journal. */
final class SandboxE2e {
    static final String OPERATION = "sandbox-e2e";
    static final String DEPLOYMENT_RECEIPTS = "inspect-deployment-receipts";
    private static final String GENERATION = "_sandbox_e2e_deployment";
    private static final String EVIDENCE = "_sandbox_e2e_receipt";
    private static final String VERIFIED_DEPLOYMENT_RECEIPTS = "_deployment_receipts";
    /** 沿用的部署收據：記下服務實際部署時的 HEAD 與後來只改了哪些檔案（系統寫入，不採信 agent）。 */
    private static final String CARRIED = "_sandbox_e2e_carried";
    /** 這次部署代號下 QA 完全沒有執行 sandbox-e2e：同節點補跑即可，不需分流。 */
    static final String MISSING_RUN = "本次部署之後還沒有執行 sandbox-e2e（部署已換代，先前部署的 E2E 收據不適用）";
    static final String MISSING_RUN_RETRY = "#sandbox-e2e-missing";

    private SandboxE2e() {}

    static boolean compatible(TeamDefinition team, Node node, String operation) {
        return node.gate()!=Gate.VERIFICATION || (operation(team)==null && !preferred(team))
                || !BrowserE2e.OP_E2E.equals(operation);
    }

    static Operation operation(TeamDefinition team) {
        return team.project().operations() == null ? null : team.project().operations().get(OPERATION);
    }

    /** 已授權的服務目標優先；缺 Runner 或部署故障均不代表沒有沙箱。 */
    static boolean preferred(TeamDefinition team) {
        var project = team.project();
        return project.serviceTarget() != null && (project.browserE2e() != null || operation(team) != null
                || project.operations() != null && project.operations().containsKey(BrowserE2e.OP_E2E));
    }

    private static String configurationReason(TeamDefinition team) {
        return preferred(team) && operation(team) == null
                ? "已有授權部署目標，E2E 必須驗收沙箱系統；缺少 sandbox-e2e 操作與部署後 QA 路線，不能改用本機測試放行" : null;
    }

    static boolean isQa(TeamDefinition team, String node) {
        Operation operation = operation(team);
        return operation != null && node != null && operation.nodes().contains(node);
    }

    static List<String> deployments(TeamDefinition team, String qa) {
        return team.nodes().entrySet().stream().filter(e -> ServiceDelivery.postDevelopment(e.getValue())
                && qa.equals(e.getValue().next())).map(java.util.Map.Entry::getKey).toList();
    }

    record ReceiptRoute(String plan, String producer, String reviewer, String target, List<String> checks) {}

    /** Derive ownership from the executable graph and the administrator's checks. */
    static ReceiptRoute receiptRoute(TeamDefinition team) {
        var runner = operation(team);
        if (runner == null) return null;
        String reviewer = runner.nodes().getFirst();
        var producers = deployments(team, reviewer);
        if (producers.size() != 1) return null;
        var target = team.project().serviceTarget();
        var checks = List.of("prepare", "start", "health").stream().filter(target.checks()::containsKey).toList();
        return new ReceiptRoute(team.nodes().get(reviewer).plan(), producers.getFirst(), reviewer, target.name(), checks);
    }

    static void validateReceiptRoute(TeamDefinition team) {
        var route = receiptRoute(team);
        if (route == null) return;
        var checks = team.project().serviceTarget().checks();
        var producerOperations = OperationContract.forNode(team, route.producer());
        var reviewerOperations = OperationContract.forNode(team, route.reviewer());
        for (String check : route.checks()) {
            String operationId = checks.get(check);
            Operation operation = producerOperations.get(operationId);
            TeamCatalog.require(operation != null && !reviewerOperations.containsKey(operationId)
                            && operation.argv().size() >= 3 && operation.argv().size() <= 4
                            && operation.argv().get(1).endsWith("/skills/service-build/scripts/client.py")
                            && (operation.argv().size() == 3 && check.equals(operation.argv().get(2))
                                || operation.argv().size() == 4 && "exec".equals(operation.argv().get(2))),
                    "部署收據的 " + check + " 須由 " + route.producer() + " 的固定服務執行器產生，"
                            + route.reviewer() + " 只負責讀取與核對");
        }
        TeamCatalog.require(route.checks().stream().map(checks::get).distinct().count() == route.checks().size(),
                "每項部署檢查須有不同的固定操作，才能核對獨立收據");
    }

    static String receiptNotice(FlowRun flow, Path home, String task) {
        var route = receiptRoute(flow.snapshot.definition());
        if (route == null || documentRoute(flow).isPresent() || !List.of(route.plan(), route.reviewer()).contains(flow.node)) return "";
        String notice = "\n內建唯讀驗收 " + DEPLOYMENT_RECEIPTS + "："
                + route.producer() + " 在 " + route.target() + " 執行 " + route.checks()
                + " 並產生收據；" + route.reviewer() + " 只核對收據。涉及部署目標、順序、結束碼或提交的情境，"
                + "在 operation_ids 引用此項，steps 說明比對內容，勿填部署節點的操作 ID。"
                + "實際 E2E 情境仍須引用 sandbox-e2e。";
        if (!flow.node.equals(route.reviewer())) return notice;
        if (receiptScenarios(flow.receipts.get(route.plan())).isEmpty()) return notice;
        var receipts = deploymentReceipts(flow, route, home, task);
        return notice + "\n固定執行器部署收據：" + (receipts == null ? "缺少完整可核對的收據" : receipts);
    }

    private static ObjectNode deploymentReceipts(FlowRun flow, ReceiptRoute route, Path home, String task) {
        var report = flow.receipts.get(route.producer());
        String head = flow.heads.get(route.producer());
        if (report == null || head == null) return null;
        String deployedHead = report.path(CARRIED).path("head").asText(head);
        var jobs = new OperationJobs(home).read(task, route.producer(), deployedHead).jobs();
        if (jobs.stream().anyMatch(job -> !route.target().equals(job.target()))) return null;
        var receipts = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("target", route.target()).put("head", head).put("deployedHead", deployedHead)
                .put("deployment", generation(flow, route.producer()));
        var output = receipts.putArray("checks");
        var usedJobs = new java.util.HashSet<String>();
        long previous = 0;
        for (String check : route.checks()) {
            String evidence = "";
            for (JsonNode result : report.path("checks"))
                if (check.equals(result.path("name").asText())) evidence = result.path("evidence").asText();
            var team = flow.snapshot.definition();
            var operationId = team.project().serviceTarget().checks().get(check);
            var operation = OperationContract.forNode(team, route.producer()).get(operationId);
            if (operation == null || operation.argv().size() < 3) return null;
            String action = operation.argv().get(2);
            String script = operation.argv().size() == 4 ? operation.argv().get(3) : "";
            var matching = jobs.stream().filter(job -> "SUCCEEDED".equals(job.state())
                    && action.equals(job.action()) && script.equals(job.script())).toList();
            var job = OperationJobs.reported(matching, route.target(), evidence, "");
            if (job == null || !usedJobs.add(job.id())) return null;
            long completed = job.result().path("completed").asLong();
            if (completed <= 0 || completed < previous) return null;
            previous = completed;
            output.addObject().put("check", check).put("job", job.id()).put("completed", completed).put("exitCode", 0);
        }
        return receipts;
    }

    static void requireDeploymentPin(FlowRun flow, Node node, WorkspaceManager workspaces, String task) throws Exception {
        var team = flow.snapshot.definition();
        if (!ServiceDelivery.postDevelopment(node) || !isQa(team, node.next())) return;
        Operation runner = operation(team);
        String script = runner.argv().get(3);
        try {
            String head = workspaces.headSha(task);
            String content = workspaces.readCommittedText(task, head, script, 1_048_576);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8)));
            // 內容確定不同：交負責人核准新版（ScriptPinChange），不當成系統錯誤。
            if (!hash.equals(runner.scriptSha256()))
                throw new ScriptPinChange.Changed(new ScriptPinChange.Pending(OPERATION, script, runner.scriptSha256(), hash, head));
            OperationContract.scriptPin(OPERATION, runner, workspaces.pathFor(task));
        } catch (WorkspaceManager.WorkspaceException | IllegalStateException | java.io.IOException e) {
            throw new IllegalStateException("部署前無法核對沙箱 Runner：" + script
                    + "；請審閱已提交的 Runner 並核對任務快照的 SHA-256。尚未執行部署。", e);
        }
    }

    static void validate(TeamDefinition team) {
        Operation operation = operation(team);
        if (operation == null) return;
        var target = team.project().serviceTarget();
        TeamCatalog.require(team.version() >= 2 && target != null && target.checks() != null
                && team.project().requirePlanApproval(), "沙箱 E2E 須有授權部署目標與測試計畫核准");
        TeamCatalog.require(OperationContract.pinnedSandboxScript(operation),
                "沙箱 E2E 操作須在工作區根目錄透過固定 client.py exec 執行已配置的可提交腳本");
        var nodes = team.nodes();
        var qaId = operation.nodes().getFirst();
        // 範本的權限已由 OperationContract 驗證；重生後才有實際 QA 與部署依賴可驗證。
        if (DynamicPlan.enabled(team) && qaId.startsWith(OperationContract.TEMPLATE_PREFIX)) return;
        Node qa = nodes.get(qaId);
        List<String> deploys = deployments(team, qaId);
        Operation start = team.project().operations().get(target.checks().get("start"));
        TeamCatalog.require(qa.gate() == Gate.VERIFICATION && qa.scope() == Scope.LIMITED
                && start != null && operation.writes().size() == 1 && operation.writes().equals(start.writes())
                && deploys.size() == 1 && qa.requires().contains(deploys.getFirst()),
                "沙箱 E2E 需於唯一的部署節點之後由 QA 驗收，操作寫入須限於既有佇列");
        String deploy = deploys.getFirst();
        Node deployment = nodes.get(deploy);
        Node review = nodes.get(qa.next());
        var approvals = nodes.values().stream().filter(n -> n.kind() == Kind.APPROVAL).toList();
        var implementations = deployment.requires().stream().map(nodes::get).filter(n -> n.gate() == Gate.IMPLEMENTATION).toList();
        TeamCatalog.require(!implementations.isEmpty()
                && implementations.stream().allMatch(n -> n.requires().contains(qa.plan()) && !qa.role().equals(n.role()))
                && qa.role().equals(nodes.get(qa.plan()).role())
                && !deployment.requires().contains(qaId) && review != null && review.gate() == Gate.REVIEW
                && review.requires().contains(qaId) && !deployment.role().equals(qa.role()) && !approvals.isEmpty()
                && approvals.stream().allMatch(n -> n.requires().containsAll(List.of(deploy, qaId, qa.next()))),
                "沙箱 E2E 須由獨立 QA 執行，且部署、QA 與審查必須列為發布前置");
    }

    // 只接受無服務操作且有固定獨立 QA 的靜態文件路線，工作圖仍依原核准契約執行。
    static java.util.Optional<String> documentDeployment(FlowRun f) {
        var team = f.snapshot.definition();
        return java.util.Optional.ofNullable(team.project().verification())
                .filter(v -> v.allowDocumentPlan() && v.docOnlyPaths() != null && !v.docOnlyPaths().isEmpty())
                .filter(v -> !f.systemRetries.containsKey(REPLAN) && !f.workGraphInstantiated && !DynamicPlan.enabled(team) && team.project().requirePlanApproval())
                .map(v -> Traceability.baseline(f))
                .filter(b -> b.path("route").asText().equals(LIGHT_ROUTE) && b.path("delivery_checks").isArray()
                        && !b.path("delivery_checks").isEmpty()
                        && items(b.path("delivery_checks")).allMatch(c -> c.path("operations").isArray()
                            && c.path("operations").isEmpty()))
                .flatMap(b -> StagedDelivery.unique(f, Gate.VERIFICATION))
                .filter(qa -> isQa(team, qa) && !AgentDispatch.enabled(team.nodes().get(qa)))
                .flatMap(qa -> deployments(team, qa).stream().findFirst())
                .filter(id -> team.nodes().get(id).requires().stream().map(team.nodes()::get)
                        .filter(n -> n.gate() == Gate.IMPLEMENTATION).allMatch(n -> id.equals(n.next())));
    }

    static final String REPLAN = "#document-plan-expanded";
    private static final String LIGHT_ROUTE = "light";
    private static java.util.stream.Stream<JsonNode> items(JsonNode array) {
        return java.util.stream.StreamSupport.stream(array.spliterator(), false);
    }

    static boolean contentPlan(JsonNode plan) {
        var allowed = java.util.Set.of(OperationContract.INSPECT_CONTENT, FileComparison.OPERATION);
        return plan != null && plan.path("scenarios").isArray() && !plan.path("scenarios").isEmpty()
                && plan.path("deferred_acceptance").isEmpty() && plan.path(StagedDelivery.FIELD).isEmpty()
                && items(plan.path("scenarios")).allMatch(s -> s.path("operation_ids").isArray()
                    && !s.path("operation_ids").isEmpty()
                    && items(s.path("operation_ids")).allMatch(op -> allowed.contains(op.asText())));
    }

    static java.util.Optional<String> documentRoute(FlowRun f) {
        var nodes = f.snapshot.definition().nodes();
        return documentDeployment(f).filter(id ->
                contentPlan(f.receipts.get(nodes.get(nodes.get(id).next()).plan())));
    }

    static boolean documentEvidence(FlowRun f, String head) {
        var r = f.independentEvidence;
        return r != null && head != null && head.equals(r.head()) && Objects.equals(f.baselineRevision, r.baseline())
                && f.snapshot.revision().equals(r.configuration()) && r.docOnly()
                && DocumentImages.allowed(f,f.snapshot.definition().project().verification().docOnlyPaths(),r.docOnlyChanges());
    }

    static String planReason(FlowRun flow, JsonNode plan) {
        var team = flow.snapshot.definition();
        String configuration = configurationReason(team);
        if (operation(team) == null || contentPlan(plan) && documentDeployment(flow).isPresent()) return configuration;
        for (JsonNode scenario : plan.path("scenarios"))
            for (JsonNode id : scenario.path("operation_ids"))
                if (BrowserE2e.OP_E2E.equals(id.asText()))
                    return "已有授權部署目標，E2E 情境須引用 sandbox-e2e，不能以本機 e2e 代替沙箱驗收";
        for (JsonNode scenario : plan.path("scenarios"))
            for (JsonNode id : scenario.path("operation_ids")) if (OPERATION.equals(id.asText())) return null;
        return "測試計畫必須包含使用 sandbox-e2e 的真實沙箱驗收情境";
    }

    private static List<OperationJobs.Job> successfulStarts(OperationJobs.Batch batch,String target,List<String> argv) {
        String script = argv.stream().skip(3).findFirst().orElse("");
        return batch.jobs().stream().filter(job -> "SUCCEEDED".equals(job.state()) && target.equals(job.target())
                && argv.size() >= 3 && argv.get(2).equals(job.action()) && script.equals(job.script())
                && job.result().path("source_sha256").asText().matches("[0-9a-f]{64}")).toList();
    }

    static void announce(FlowRun flow, Node node, com.zipe.aiteam.task.Task task,
                         com.zipe.aiteam.slack.SlackNotifier slack, OperationJobs.Batch prior,
                         java.nio.file.Path home, String head) {
        java.util.Optional.ofNullable(slack).filter(s -> node.gate()==Gate.SERVICE && head!=null
                && isQa(flow.snapshot.definition(),node.next()) && !flow.dialogue).ifPresent(s -> {
            var project=flow.snapshot.definition().project();
            var target=project.serviceTarget();
            var argv=project.operations().get(target.checks().get("start")).argv();
            var existing=successfulStarts(prior,target.name(),argv).stream().map(OperationJobs.Job::id).collect(java.util.stream.Collectors.toSet());
            var current = new OperationJobs(home).read(task.id(),flow.node,head);
            successfulStarts(current,target.name(),argv).stream()
                    .max(java.util.Comparator.comparingLong(OperationJobs.Job::updated))
                    .ifPresent(j -> s.post(com.zipe.aiteam.slack.SlackNotifier.Identity.SYSTEM,
                            task.slackChannel(),task.slackThreadTs(),"任務 #"+task.id()+"｜"
                            + java.util.Map.of(true,"查核既有部署，沿用啟動收據 ",false,"本輪新增部署啟動收據 ").get(existing.contains(j.id()))
                            + j.id().substring(0,8)+"，版本 "+head.substring(0,Math.min(12,head.length()))+"。健康與驗收結果另行核對。"));
        });
    }

    static final String QA_HANDOFF = "approved-qa-handoff";
    static final String CARRY_QA = "v2";
    static boolean verifiesAfterDeploy(FlowRun flow, String deploy, JsonNode issue) {
        return verifiesAfterDeploy(flow, flow.snapshot.definition().nodes().get(deploy), issue);
    }

    private static boolean verifiesAfterDeploy(FlowRun flow, Node deployment, JsonNode issue) {
        if (!"REPAIR".equals(issue.path("scope").asText())) return false;
        var team = flow.snapshot.definition();
        if (deployment == null || !isQa(team, deployment.next())) return false;
        Node qa = team.nodes().get(deployment.next());
        if (flow.receipts.get(qa.plan()) == null || PlanApproval.blockingReason(flow, qa.plan()) != null) return false;
        var covered = new java.util.HashSet<String>();
        var sandboxCovered = new java.util.HashSet<String>();
        for (JsonNode scenario : flow.receipts.get(qa.plan()).path("scenarios")) {
            scenario.path("requirement_ids").forEach(ref -> covered.add(ref.asText()));
            for (JsonNode id : scenario.path("operation_ids"))
                if (OPERATION.equals(id.asText())) scenario.path("requirement_ids").forEach(ref -> sandboxCovered.add(ref.asText()));
        }
        JsonNode requirements = issue.path("requirement_ids");
        if (!requirements.isArray() || requirements.isEmpty()) return false;
        // Earlier snapshots delegated only mixed or sandbox issues. Never defer uncovered requirements.
        var refs = java.util.stream.StreamSupport.stream(requirements.spliterator(), false).map(JsonNode::asText).toList();
        return !sandboxCovered.isEmpty() && covered.containsAll(refs)
                && (refs.stream().anyMatch(sandboxCovered::contains)
                    || flow.snapshot.assets().containsKey(QA_HANDOFF) && qa.gate() == Gate.VERIFICATION
                        && ServiceDelivery.postDevelopment(deployment)
                        && refs.stream().allMatch(ref -> !ref.isBlank()));
    }

    static String notice(FlowRun flow, Node node) {
        var team = flow.snapshot.definition();
        if (node.gate() == Gate.SERVICE && isQa(team, node.next()))
            return "\n本輪只負責部署與健康檢查，完成後交配置的 QA 節點（" + node.next() + "）執行已核准計畫。"
                    + "target 只填配置的目標名稱 " + team.project().serviceTarget().name() + "，網址與容器說明寫在摘要。"
                    + "checks 的 start 證據須填固定執行器的目前 HEAD 成功 job ID；HEAD 改變時執行新版 start。"
                    + "不要在部署階段要求 sandbox-e2e 操作，也不要重送同版本已成功的啟動作業。"
                    + "交後續 QA 驗證的 REPAIR 僅限下列編號可依核准計畫留 OPEN，部署本身成功時回 COMPLETED。"
                    + flow.issueInventory.entrySet().stream().filter(e -> verifiesAfterDeploy(flow, node, e.getValue())).map(java.util.Map.Entry::getKey).sorted().toList()
                    + "。其他問題請逐項核實，不足時說明需要的修復、權限或計畫調整，不得假報通過。"
                    + "後續 QA 尚未執行寫在摘要及 issue_checks，不列為部署本身的 uncertainties；"
                    + "部署或健康檢查確有未核實事項仍須 BLOCKED，不得填 PASS。";
        if (node.gate() == Gate.TEST_PLAN && documentDeployment(flow).isPresent())
            return "\n純文件需求若只需讀檔核對，全部情境只引用 inspect-content 或 compare-unchanged-files。從通過預檢的候選人挑能處理文件、寫入範圍最小的角色，別為了部署選人。"
                    + "涉及服務、程式行為或非文件變更時，計畫必須包含 sandbox-e2e。";
        if (node.gate() == Gate.VERIFICATION && documentRoute(flow).isPresent())
            return "\n純文件計畫，依已核准的情境逐項讀檔驗收並附證據，不部署或執行沙箱操作。";
        if (preferred(team) && (node.gate() == Gate.TEST_PLAN || node.gate() == Gate.VERIFICATION)) {
            String configuration = configurationReason(team);
            return "\nE2E 環境（系統查得）：已有授權部署目標 " + team.project().serviceTarget().name()
                    + "，優先使用沙箱系統。以系統核實的本次部署或沿用部署為準，QA 仍須在新提交執行 sandbox-e2e 測試真實前後端；"
                    + "本機預覽、Mock API 與本機獨立驗證收據不能取代沙箱驗收。沙箱故障或版本不符時交既有部署／分流路線修復，不得降成本機通過。"
                    + (configuration == null ? "計畫至少包含一個 sandbox-e2e 情境，列測試資料、預期及反例。" + MEDIA
                    : "配置缺口：" + configuration + "；回報缺口，由既有配置維護流程補齊，不自行新增目標或擴權。");
        }
        return "";
    }

    private static final String MEDIA = "Runner 放進環境變數 AI_TEAM_E2E_ARTIFACTS 目錄的 .png／.webm，會在通過後由系統取回並貼到討論串，"
                + "系統核對收據時會在 QA 報告補上 _sandbox_e2e_receipt.screenshots／videos（取回的張數與支數）；需求要求留下截圖或錄影時，說明由系統取回即可，不需要另外的檢查操作。"
                + "截圖與影片只給人看，判定仍以斷言與執行器收據為準。";

    private static String startEvidence(JsonNode report) {
        String evidence = "";
        for (JsonNode check : report.path("checks"))
            if ("start".equals(check.path("name").asText())) evidence = check.path("evidence").asText();
        return evidence;
    }

    private static boolean trustedStartCommand(List<String> argv) {
        return (argv.size() == 3 || argv.size() == 4)
                && argv.get(1).endsWith("/skills/service-build/scripts/client.py")
                && (argv.size() == 3 ? "start" : "exec").equals(argv.get(2));
    }

    static String deploymentReason(FlowRun flow, String nodeId, JsonNode report, Path home, String task, String head) {
        var team = flow.snapshot.definition();
        Node node = team.nodes().get(nodeId);
        if (node == null || !ServiceDelivery.postDevelopment(node) || !isQa(team, node.next())) return null;
        var target = team.project().serviceTarget();
        Operation start = team.project().operations().get(target.checks().get("start"));
        var argv = start.argv();
        if (!trustedStartCommand(argv))
            return "沙箱 QA 前的啟動操作須使用可核對收據的固定服務執行器";
        String evidence = startEvidence(report);
        // 沿用的部署（carryDeployment）：啟動收據在服務實際部署時的 HEAD 底下。
        String deployed = report.path(CARRIED).path("head").asText("");
        if (!deployed.isBlank()) head = deployed;
        var jobs = successfulStarts(new OperationJobs(home).read(task, nodeId, head),target.name(),argv);
        var started = OperationJobs.reported(jobs, target.name(), evidence, "");
        if (started == null)
            return "缺少目前提交的可信沙箱啟動收據；請執行目前 HEAD 的 start 並在 checks.evidence 引用成功 job ID";
        return com.zipe.aiteam.task.DeploymentLedger.replacedReason(home, target.name(), started.updated(), task);
    }

    static void stampDeployment(FlowRun flow, JsonNode report) {
        Operation operation = operation(flow.snapshot.definition());
        if (operation != null && deployments(flow.snapshot.definition(), operation.nodes().getFirst()).contains(flow.node)) {
            ((ObjectNode) report).put(GENERATION, UUID.randomUUID().toString());
            ((ObjectNode) report).remove(CARRIED); // 只有系統沿用時才會有；agent 自己寫的不算。
        }
    }

    /** 可沿用的前次部署：恢復用的報告（已更新 CARRIED）、服務實際部署時的 HEAD、之後的變更檔案。 */
    record Carry(JsonNode report, String deployedHead, List<String> changed) {}

    /**
     * 實作之後的新 commit 只改了 {@code serviceTarget.deployUnaffectedPaths} 宣告的路徑（例如驗收腳本）時，
     * 沙箱上跑的服務與前次部署相同，沿用前次部署（保留部署代號），不重新部署（#1073：兩次只改 qa/ 仍各重跑一輪部署）。
     * 條件全部由系統查得：配置版本與需求基準相同、工作區乾淨、git diff 全在宣告路徑內、新增待修項須能依原核准計畫交 QA、
     * 前次啟動之後沒有其他作業動過同一目標、舊報告重新通過節點閘門。任何一項不成立就照常部署。
     */
    static Carry carryDeployment(FlowRun flow, String nodeId, Node node, String head, boolean clean,
                                 WorkspaceManager workspaces, Path home, String task) {
        var team = flow.snapshot == null ? null : flow.snapshot.definition();
        var target = team == null ? null : team.project().serviceTarget();
        if (target == null || target.deployUnaffectedPaths() == null || flow.dialogue || head == null || !clean) return null;
        // 分流直接派回部署時，不能讓純測試差異抵銷明確的重部署要求。
        var edge = flow.incomingHandoff;
        boolean dispatched = edge != null && nodeId.equals(edge.target())
                && team.nodes().values().stream().anyMatch(n -> edge.source().equals(n.blocked()));
        if (dispatched || flow.changeTarget != null || !ServiceDelivery.postDevelopment(node) || !isQa(team, node.next())) return null;
        JsonNode prior = flow.priorReceipts.get(nodeId);
        if (prior == null || !flow.snapshot.revision().equals(prior.path("configuration").asText())
                || flow.baselineRevision == null || !flow.baselineRevision.equals(prior.path("baseline").asText(null))) return null;
        JsonNode report = prior.path("report");
        if (!report.path(GENERATION).asText("").matches("[0-9a-f-]{36}")) return null;
        String deployed = report.path(CARRIED).path("head").asText(prior.path("head").asText(""));
        if (!deployed.matches("[0-9a-f]{40,64}") || deployed.equals(head)) return null;
        List<String> changed;
        try { changed = workspaces.changedPathsBetween(task, deployed, head); }
        catch (WorkspaceManager.WorkspaceException | RuntimeException e) { return null; }
        if (changed.isEmpty() || !changed.stream().allMatch(p -> PathRules.allows(target.deployUnaffectedPaths(), p))) return null;
        // 前次啟動作業之後，任何其他作業（含其他任務）動過同一目標，就不能確定沙箱上還是這次的服務。
        Operation start = team.project().operations().get(target.checks().get("start"));
        var jobs = new OperationJobs(home);
        var starts = successfulStarts(jobs.read(task, nodeId, deployed), target.name(), start.argv());
        var started = OperationJobs.reported(starts, target.name(), startEvidence(report), "");
        if (!trustedStartCommand(start.argv()) || started == null
                || jobs.targetTouchedSince(target.name(), started.updated(), task, nodeId, deployed)) return null;
        ObjectNode restored = report.deepCopy();
        var carried = restored.putObject(CARRIED);
        carried.put("head", deployed).put("start_job", started.id());
        changed.stream().limit(50).forEach(carried.withArray("changed")::add);
        return IssueTracker.carryDeploymentIssues(flow, nodeId, prior, restored)
                && FlowGates.blockingReason(node, restored, flow) == null ? new Carry(restored, deployed, changed) : null;
    }

    static String attest(FlowRun flow, JsonNode report, Path home, String task, String head) {
        var team = flow.snapshot.definition();
        String configuration = configurationReason(team);
        if (configuration != null || !isQa(team, flow.node)) return configuration;
        var output = (ObjectNode) report;
        output.remove(EVIDENCE);
        String deploy = deployments(team, flow.node).getFirst();
        String generation = generation(flow, deploy);
        if (generation.isBlank() || !Objects.equals(head, flow.heads.get(deploy))) return "缺少目前提交的沙箱部署收據";
        String target = team.project().serviceTarget().name();
        String script = operation(team).argv().get(3);
        var job = new OperationJobs(home).read(task, flow.node, head).jobs().stream()
                .filter(j -> "exec".equals(j.action()) && target.equals(j.target()) && script.equals(j.script())
                        && generation.equals(j.deploymentGeneration()))
                .reduce((a, b) -> b).orElse(null);
        if (job == null) return MISSING_RUN;
        if (!"SUCCEEDED".equals(job.state()) || !executedScenarios(job.result(), head))
            return "缺少同版本、同次部署的沙箱 E2E 通過收據，或實際執行情境數為零";
        var media = media(home, task, job.id());
        int videos = (int) media.stream().filter(c -> BrowserE2e.isVideo(c.file())).count();
        output.putObject(EVIDENCE).put("job", job.id()).put("deployment", generation).put("head", head)
                .put("screenshots", media.size() - videos).put("videos", videos);
        output.remove(VERIFIED_DEPLOYMENT_RECEIPTS);
        var route = receiptRoute(team);
        var scenarios = receiptScenarios(flow.receipts.get(route.plan()));
        if (!scenarios.isEmpty()) {
            var receipts = deploymentReceipts(flow, route, home, task);
            if (receipts == null) return "缺少部署節點的完整固定執行器收據，無法核對部署情境";
            for (JsonNode scenario : report.path("scenario_results")) {
                if (!scenarios.remove(scenario.path("scenario_id").asText())) continue;
                String evidence = scenario.path("evidence").asText();
                for (JsonNode check : receipts.path("checks")) {
                    if (!evidence.contains(check.path("job").asText()))
                        return "部署收據情境須列出核對的各筆作業 ID：" + scenario.path("scenario_id").asText();
                }
            }
            if (!scenarios.isEmpty()) return "QA 報告缺少部署收據核對情境：" + scenarios;
            output.set(VERIFIED_DEPLOYMENT_RECEIPTS, receipts);
        }
        return null;
    }

    private static java.util.Set<String> receiptScenarios(JsonNode plan) {
        var ids = new java.util.HashSet<String>();
        if (plan != null) for (JsonNode scenario : plan.path("scenarios")) {
            for (JsonNode operation : scenario.path("operation_ids"))
                if (DEPLOYMENT_RECEIPTS.equals(operation.asText())) ids.add(scenario.path("id").asText());
        }
        return ids;
    }

    /**
     * 固定執行器在沙箱 E2E 通過後取回的截圖與影片（ssh_executor.collect_artifacts）：
     * &lt;home&gt;/operation-artifacts/&lt;task&gt;/&lt;job&gt;/，截圖在前。只給人看，不是判定依據。
     */
    static List<Attachments.Candidate> media(Path home, String task, String job) {
        if (home == null || task == null || !task.matches("[0-9]+") || job == null || !job.matches("[0-9a-f]{32}")) return List.of();
        return BrowserE2e.screenshotCandidates(home.resolve("operation-artifacts").resolve(task).resolve(job));
    }

    /** QA 收據引用的沙箱 E2E 作業；沒有時回 null。 */
    static String receiptJob(JsonNode report) {
        String job = report == null ? "" : report.path(EVIDENCE).path("job").asText("");
        return job.isBlank() ? null : job;
    }

    /** 沙箱 E2E 通過後給討論串的說明；沒有畫面時指出 Runner 要把檔案放進 AI_TEAM_E2E_ARTIFACTS。 */
    static String mediaNote(String taskId, String head, int screenshots, int videos) {
        String commit = head == null ? "" : head.substring(0, Math.min(7, head.length()));
        String passed = "任務 #" + taskId + " 沙箱 E2E 已通過（部署版本 commit " + commit + "）";
        if (screenshots == 0 && videos == 0) return passed + "，但沒有取回截圖或影片：Runner 要把 Playwright 的 .png／.webm "
                + "複製到環境變數 AI_TEAM_E2E_ARTIFACTS 指向的目錄（專案的 playwright.config 也要開 screenshot／video）。";
        List<String> parts = new java.util.ArrayList<>();
        if (screenshots > 0) parts.add(screenshots + " 張截圖");
        if (videos > 0) parts.add(videos + " 支影片");
        return passed + "，以下是沙箱測試留下的 " + String.join("、", parts) + "，供人檢視；判定以測試斷言與執行器收據為準。";
    }

    static String publicationReason(FlowRun flow, String head) {
        String configuration = configurationReason(flow.snapshot.definition());
        Operation operation = operation(flow.snapshot.definition());
        if (operation == null || documentRoute(flow).isPresent() && documentEvidence(flow, head)) return configuration;
        String qa = operation.nodes().getFirst();
        if (qa.startsWith("template:")) return "工作圖核准後才能驗證沙箱部署與 E2E 收據";
        List<String> deploymentNodes = deployments(flow.snapshot.definition(), qa);
        if (deploymentNodes.size() != 1) return "沙箱 E2E 缺少唯一的部署節點，無法發布";
        String deploy = deploymentNodes.getFirst();
        JsonNode result = flow.receipts.get(qa);
        String generation = generation(flow, deploy);
        if (head == null || result == null || generation.isBlank() || !head.equals(flow.heads.get(deploy))
                || !generation.equals(result.path(EVIDENCE).path("deployment").asText())
                || !head.equals(result.path(EVIDENCE).path("head").asText()))
            return "缺少目前部署版本的沙箱 E2E 通過收據";
        return null;
    }

    private static String generation(FlowRun flow, String deploy) {
        JsonNode receipt = flow.receipts.get(deploy);
        return receipt == null ? "" : receipt.path(GENERATION).asText();
    }

    private static boolean executedScenarios(JsonNode result, String head) {
        if (result == null || !head.matches("[0-9a-f]{40,64}")
                || !result.path("source_sha256").asText().matches("[0-9a-f]{64}")) return false;
        String marker = "EXEC_OUTPUT: AI_TEAM_SANDBOX_E2E_PASS " + head + " ";
        for (JsonNode line : result.path("evidence"))
            if (line.asText().startsWith(marker) && line.asText().substring(marker.length()).matches("[1-9][0-9]{0,8}")) return true;
        return false;
    }
}
