package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 建置既有服務與開發產品分流；不把設定檔產出當成服務已啟動。 */
public final class ServiceDelivery {
    private ServiceDelivery() {}

    private static final String EXEC = "exec", SUCCESS = "SUCCEEDED";
    static final String STOP = "stop";
    static final Map<String,String> STOP_CHECKS = Map.of(STOP, "service-stop", "stopped", "service-stopped");

    private record Goal(String status, Map<String,String> checks) {}

    static boolean independentGoal(FlowRun flow, JsonNode ops) {
        var names = new HashSet<String>();
        for (var op : ops) {
            var target = flow.snapshot.definition().nodes().get(op.path("node").asText());
            if (target == null || target.gate() != Gate.SERVICE || !names.add(op.path("operation").asText())) return false;
        }
        return names.equals(Set.copyOf(STOP_CHECKS.values()));
    }

    static boolean finalStage(FlowRun flow, Node node) {
        return flow.finalDelivery != null && Objects.equals(node,flow.snapshot.definition().nodes().get(flow.finalDelivery.node()))
                && StagedDelivery.active(flow,flow.finalDelivery.head());
    }

    static boolean stopping(FlowRun flow, Node node) {
        return node != null && !postDevelopment(node) && (finalStage(flow,node) || Optional.ofNullable(Traceability.baseline(flow))
                .map(b -> b.path("route").asText()).filter(STOP::equals).isPresent());
    }

    // Only executor-owned, verified jobs for the current task, node and HEAD enter this batch.
    static String stopEvidence(FlowRun flow, JsonNode report, OperationJobs.Batch batch,
                               java.util.function.Predicate<OperationJobs.Job> superseded) {
        var ops = OperationContract.forNode(flow.snapshot.definition(), Optional.ofNullable(flow.finalDelivery)
                .map(FlowRun.FinalDelivery::node).orElse(flow.node));
        var target = flow.snapshot.definition().project().serviceTarget();
        var jobs = batch.jobs().stream().filter(j -> target.name().equals(j.target()))
                .sorted(Comparator.comparingLong(OperationJobs.Job::updated).reversed()).toList();
        String missing = "缺少本次停止與停止後查核的固定執行器收據，或後續作業使結果失效";
        // A failed probe may be repeated without replaying the side effect. Never skip a different operation.
        var pair = jobs.stream().limit(1).flatMap(probe -> java.util.stream.Stream.concat(
                java.util.stream.Stream.of(probe), jobs.stream().skip(1)
                    .dropWhile(j -> EXEC.equals(j.action()) && Objects.equals(j.script(), probe.script()))
                    .limit(1))).toList();
        if (pair.size() != 2 || pair.getFirst().updated() <= pair.getLast().updated()
                || superseded.test(pair.getLast())) return missing;
        // A later valid pair cannot erase an earlier successful side effect in this batch.
        if (jobs.stream().filter(j -> EXEC.equals(j.action()) && SUCCESS.equals(j.state())
                && Objects.equals(j.script(), pair.getLast().script())).count() > 1)
            return "同一操作已有多筆成功停止收據，無法證明只執行一次，請勿重送";
        int index = 0;
        for (String name : List.of("stopped", STOP)) {
            var job = pair.get(index++);
            var op = ops.get(STOP_CHECKS.get(name));
            if (job.pending() || job.result() == null || op == null || op.argv().size() != 4 || !op.argv().get(3).equals(job.script())
                    || op.scriptSha256() == null || !op.scriptSha256().equals(job.result().path("runner_sha256").asText())
                    || !EXEC.equals(job.action()) || !SUCCESS.equals(job.state())
                    || !java.util.stream.StreamSupport.stream(report.path("checks").spliterator(), false)
                        .anyMatch(c -> name.equals(c.path("name").asText()) && job.id().equals(c.path("evidence").asText()))) return missing;
        }
        return null;
    }

    static void validate(TeamDefinition definition) {
        var nodes = definition.nodes().entrySet().stream().filter(e -> e.getValue().gate() == Gate.SERVICE).toList();
        for (var entry : nodes) {
            Node node = entry.getValue();
            TeamCatalog.require(definition.version() >= 2 && node.scope() == Scope.LIMITED && node.workspace()
                    && node.plan() == null && (node.routes() == null || node.routes().isEmpty()),
                    "服務建置須限寫工作區、無 QA 計畫且不自行分流：" + entry.getKey());
            // 開發後部署可能先進沙箱 QA，也可能回審查，兩者都不能直接進 PR 核准。
            Node after = definition.nodes().get(node.next());
            TeamCatalog.require("end".equals(node.next()) || SandboxE2e.isQa(definition, node.next())
                    || (after != null && after.gate() == Gate.REVIEW),
                    "服務建置成功後須直接結束、回到審查節點，或接配置的沙箱 QA：" + entry.getKey());
            TeamCatalog.require(node.requires() != null && node.requires().stream()
                    .anyMatch(id -> definition.nodes().get(id).gate() == Gate.REQUIREMENTS), "服務建置缺需求基準");
        }
        ServiceTarget target = definition.project().serviceTarget();
        if (target == null) return; // 未提供目標時，可載入配置，但禁止執行／宣稱完成。
        var policy = definition.project().dynamicPlan();
        List<String> templates = policy == null || policy.templates() == null ? List.of()
                : policy.templates().entrySet().stream().filter(e -> e.getValue() != null && e.getValue().gate() == Gate.SERVICE)
                        .map(e -> OperationContract.TEMPLATE_PREFIX + e.getKey()).toList();
        TeamCatalog.require((!nodes.isEmpty() || !templates.isEmpty()) && target.name() != null && !target.name().isBlank()
                && target.name().length() <= 200 && target.checks() != null && target.checks().size() <= 12
                && target.checks().keySet().containsAll(Set.of("start", "health")), "服務目標須有名稱、start 與 health 操作");
        for (var entry : nodes) for (var check : target.checks().entrySet()) {
            TeamCatalog.require(check.getKey().matches("[a-z][a-z0-9_-]*")
                    && OperationContract.forNode(definition, entry.getKey()).containsKey(check.getValue()),
                    "服務檢查引用未配置給該節點的操作：" + check.getKey());
        }
        for (String template : templates) for (var check : target.checks().entrySet())
            TeamCatalog.require(check.getKey().matches("[a-z][a-z0-9_-]*")
                            && OperationContract.forNode(definition, template).containsKey(check.getValue()),
                    "服務範本缺少目標檢查操作：" + template + "／" + check.getKey());
        definition.nodes().values().stream().filter(n -> n.gate() == Gate.REQUIREMENTS && n.routes() != null)
                .map(n -> n.routes().get(STOP)).filter(Objects::nonNull).forEach(id -> {
                    var ops = OperationContract.forNode(definition, id);
                    TeamCatalog.require(nodes.stream().anyMatch(e -> e.getKey().equals(id) && !postDevelopment(e.getValue()))
                            && STOP_CHECKS.values().stream().map(ops::get).filter(Objects::nonNull)
                            .filter(OperationContract::pinnedSandboxScript)
                            .map(op -> op.argv().get(3)).distinct().count() == 2, "停止路線須有獨立服務節點及兩個不同的 exec 操作");
                });
        var unaffected = target.deployUnaffectedPaths();
        if (unaffected != null) {
            TeamCatalog.require(!unaffected.isEmpty() && unaffected.size() <= 20, "serviceTarget.deployUnaffectedPaths 若有設定須為 1～20 條");
            unaffected.forEach(DocOnlyChanges::validate);
            // 部署與檢查本身執行的腳本一定影響部署結果，不能宣告為「不影響部署」。
            for (String operation : target.checks().values()) {
                var op = definition.project().operations().get(operation);
                if (op != null && op.argv().size() == 4)
                    TeamCatalog.require(!PathRules.allows(unaffected, op.argv().get(3)),
                            "serviceTarget.deployUnaffectedPaths 不能涵蓋部署檢查腳本：" + op.argv().get(3));
            }
        }
    }

    static String readiness(FlowRun flow) {
        return flow.snapshot.definition().project().serviceTarget() == null
                ? "系統尚未配置部署目標與建置工具，這不代表使用者未提供主機。請先核對原始需求及補充，由部署工具維護者完成目標登錄；不要要求使用者自行安裝 SSH、Docker 或重填已提供資料。目前尚未啟動服務。" : null;
    }

    static boolean sensitivePath(String path) {
        String normalized = path.replace('\\', '/');
        return Arrays.stream(normalized.split("/")).anyMatch(part -> part.equals(".secrets") || part.equals(".ssh")
                || part.equals(".env") || (part.startsWith(".env.") && !part.endsWith(".example") && !part.endsWith(".template")))
                || normalized.endsWith(".pem") || normalized.endsWith(".key");
    }

    static String blockingReason(JsonNode report, FlowRun flow) {
        return blockingReason(report, flow, flow.snapshot.definition().nodes().get(flow.node));
    }

    static String blockingReason(JsonNode report, FlowRun flow, Node node) {
        String missing = readiness(flow);
        if (missing != null) return missing;
        var target = flow.snapshot.definition().project().serviceTarget();
        boolean stop = stopping(flow, node);
        Goal goal = stop ? new Goal("STOPPED", STOP_CHECKS) : new Goal("RUNNING", target.checks());
        if (!goal.status().equals(report.path("service_status").asText())
                || !target.name().equals(report.path("target").asText())) return "服務尚未在核准目標啟動或停止，或回報目標不符";
        if (!report.path("product_code_changed").isBoolean() || report.path("product_code_changed").asBoolean(true)) return "修改產品程式須走開發流程，不能以服務建置略過驗收";
        JsonNode checks = report.path("checks");
        if (!checks.isArray()) return "缺少服務啟動與可用性證據";
        JsonNode baseline = Traceability.baseline(flow);
        if (baseline == null) return "服務建置缺少需求基準";
        Set<String> expected = new HashSet<>(), covered = new HashSet<>();
        baseline.path("requirements").forEach(r -> r.path("acceptance_items").forEach(a -> expected.add(a.path("id").asText())));
        boolean postDev = node != null && postDevelopment(node);
        var remaining = StagedDelivery.ids(flow);
        if (finalStage(flow,node)) expected.retainAll(remaining);
        if (expected.isEmpty()) return "服務需求缺少可核對的驗收項目";
        Set<String> seen = new HashSet<>();
        for (JsonNode check : checks) {
            String name = check.path("name").asText();
            if (!seen.add(name) || !check.path("operation_id").asText().equals(goal.checks().get(name))) return "服務檢查未對應核准操作或重複";
            if (!"PASS".equals(check.path("status").asText()) || !check.path("exit_code").isIntegralNumber()
                    || check.path("exit_code").asInt(-1) != 0
                    || !check.path("evidence").isTextual() || check.path("evidence").asText().isBlank()) return "服務檢查失敗或缺少執行證據：" + name;
            // 開發後部署可以在 QA 前或後。沒有交給部署的項目時允許空陣列。
            // 嚴格結構化輸出的 runtime 在舊快照的 schema（minItems 1）下只能填空字串，空字串視同沒有對應（#1071）；
            // 延後項目是否由 health 涵蓋仍在下方核對。單獨服務建置仍須每項對應、合計涵蓋全部驗收項目。
            if (!check.path("acceptance_ids").isArray() || (!postDev && check.path("acceptance_ids").isEmpty()))
                return "服務檢查缺少驗收項目對應：" + name;
            for (JsonNode id : check.path("acceptance_ids")) {
                if (postDev && id.isTextual() && id.asText().isBlank()) continue;
                if (!id.isTextual() || !expected.contains(id.asText()) || postDev && remaining.contains(id.asText()))
                    return "服務檢查引用未知驗收項目或不屬於本階段的項目：" + id;
                if (!postDev || "health".equals(name)) covered.add(id.asText());
            }
        }
        if (!seen.equals(goal.checks().keySet())) return "服務檢查未涵蓋全部核准項目";
        // 開發後部署只負責部署項目，不能代替 QA 或獨立驗收。
        if (postDev) {
            Set<String> deferred = IssueTracker.deploymentItems(flow, node);
            deferred.removeAll(covered);
            if (!deferred.isEmpty()) return "部署 health 未涵蓋延後的驗收項目：" + deferred;
        } else if (!covered.equals(expected)) return "服務檢查未涵蓋全部需求驗收項目";
        if (!report.path("uncertainties").isArray() || !report.path("uncertainties").isEmpty()) return "服務仍有未核實事項";
        return null;
    }

    static String notice(FlowRun flow, Node node) {
        return notice(flow, node, List.of());
    }

    /** pendingCommits：工作區相對基準尚未交付的 commit（承接任務帶著前任務的成果），只在節點能選只部署路線時提示。 */
    static String notice(FlowRun flow, Node node, List<String> pendingCommits) {
        if (flow.snapshot.definition().nodes().values().stream().noneMatch(n -> n.gate() == Gate.SERVICE)) return "";
        // 範本內附 service 節點但預設不開；未設定目標時先講清楚，任務才不會走進 service 再被擋停。
        if (flow.snapshot.definition().project().serviceTarget() == null)
            return "\n【服務建置】本配置的 service 路線尚未由管理者設定部署目標（serviceTarget），目前無法啟動服務，不要選 service 路線。"
                    + "使用者要求建立或部署服務時，如實說明需由管理者啟用服務目標；不要改成只交付設定檔或文件，也不要求使用者自行安裝主機軟體。";
        if (node.gate() == Gate.SERVICE) return serviceNotice(flow, node);
        String text = "\n【服務建置與開發分流】只要求啟動既有服務時，走配置的啟動路線，"
                + "由 Infrastructure 角色建置、檢查、修復與重驗，不要求先寫 QA 計畫或跑無關的完整前後端回歸。"
                + "需要修改產品程式或交付既有修改則維持開發流程，依節點分工保留必要的驗收。"
                + "缺主機／權限時只詢問實際缺少的資訊，不自行改成交付文件。"
                + "\n管理者配置的服務目標與檢查操作：" + flow.snapshot.definition().project().serviceTarget();
        text += deploymentRoutes(flow, node);
        String standalone = standaloneRoute(flow, node);
        if (standalone != null && pendingCommits != null && !pendingCommits.isEmpty()) {
            // #1007：intake 只看到「開發已做完」就選只部署路線，承接來的 commit 因此不會進 PR。
            text += "\n【未交付的修改】任務工作區已有 " + pendingCommits.size() + " 個尚未合併到基準的 commit："
                    + String.join("；", pendingCommits.subList(0, Math.min(5, pendingCommits.size())))
                    + (pendingCommits.size() > 5 ? "…" : "")
                    + "。只部署路線（" + standalone + "）結束後不開 PR，這些修改不會交付。";
            text += "需求要交付這些修改時走開發流程。" + flow.snapshot.definition().nodes().entrySet().stream()
                    .filter(e -> postDevelopment(e.getValue())).map(e -> "部署階段（" + e.getKey() + "）")
                    .sorted().collect(java.util.stream.Collectors.joining("、"));
        }
        if (standalone != null && node.gate() == Gate.REPORT && node.routes().containsKey("implementation"))
            text += "\n部署查出必須修改產品程式才能解決時，選 implementation 路線改走開發流程；依配置驗證與審查，不要交真人代改程式。";
        return text;
    }

    private static String serviceNotice(FlowRun flow, Node node) {
        var target = flow.snapshot.definition().project().serviceTarget();
        if (stopping(flow, node))
            return "\n【停止既有服務】核准目標 " + target.name() + "，僅執行 " + STOP_CHECKS + "，先 stop 再 stopped。禁止啟動或部署。每項 evidence 只填對應 job ID。"+ (finalStage(flow,node) ? "本輪為系統派入的獨立停止階段，即使原需求走開發流程也適用停止規則。checks.acceptance_ids 只填 " + StagedDelivery.ids(flow) : "");
        String text = "\n依核准操作建置並啟動，逐項執行檢查 " + target + "。失敗先在本階段修正後重驗；"
                + "無法修正則 BLOCKED 交分流。checks 只填本次實際操作的結果與 log／呼叫 ID，不能引用舊任務成功報告。"
                + "只產出設定檔不能填 RUNNING；不得修改產品程式、建立未核准外部資源、刪除既有資料或輸出憑證。"
                + "\nchecks.operation_id只填配置中的原操作ID，不要附加冒號、job或請求ID；工作編號與收據ID放在evidence。"
                + "持久作業回OPERATION_PENDING且next=call_again時再執行同一指令接著等；next=handback才交回本輪模型，系統會等待後接續；不要把等待填成PASS，也不要重送已成功start。";
        if (!postDevelopment(node)) return text + "允許路徑內的檔案由系統核對後代為提交，不需要自行 commit。";
        return text + "\n【開發後部署】本輪只負責目前提交的部署及可用性，成功後交給 " + node.next()
                + "。不能把後續獨立驗收當成本輪操作。部署腳本限允許路徑，系統保存後移出工作區，不提交、不進 PR。"
                + "本次 health 必須實測的延後項目 " + IssueTracker.deploymentItems(flow, node)
                + "。checks 的 acceptance_ids 只填本輪部署項目，無項目填 []。";
    }

    /** 開發後部署接沙箱 QA 或審查，獨立服務節點的靜態出口為 end。 */
    static boolean postDevelopment(Node node) {
        return node.gate() == Gate.SERVICE && !"end".equals(node.next());
    }

    /** 部署失敗的原工作項以實際交接與受阻證據辨識，不從角色摘要或路線名稱猜測。 */
    private static String blockedGraphDeployment(FlowRun flow, Node triage) {
        var incoming = flow.incomingHandoff;
        if (!flow.workGraphInstantiated || incoming == null || !flow.node.equals(incoming.target())
                || triage.routes() == null || !flow.blockedFindings.containsKey(incoming.source())) return null;
        Node source = flow.snapshot.definition().nodes().get(incoming.source());
        if (source == null || !postDevelopment(source) || !flow.node.equals(source.blocked())
                || !triage.routes().containsValue(incoming.source())) return null;
        return incoming.source();
    }

    static String graphDeploymentRetryNotice(FlowRun flow, Node triage) {
        String source = blockedGraphDeployment(flow, triage);
        if (source == null) return "";
        return "\n本輪受阻交接來自工作圖的部署節點 " + source
                + "。若是連接埠、環境或服務狀態等可修復阻礙，route 選 " + source
                + "，摘要指明先修復什麼、使用同一來源如何重驗；由原部署角色繼續，成功後交工作圖的 QA。"
                + "只有查證必須改實作或需求時才改派其他階段。既有核准與權限照常適用。";
    }

    static String graphDeploymentRetryReason(FlowRun flow, Node triage, JsonNode report) {
        String source = blockedGraphDeployment(flow, triage);
        if (source == null) return null;
        String chosen = triage.routes().get(report.path("route").asText());
        Node next = chosen == null ? null : flow.snapshot.definition().nodes().get(chosen);
        return next != null && next.gate() == Gate.SERVICE && !source.equals(chosen)
                ? "工作圖部署返工須交回原節點 " + source + "，所選服務節點不是這次的受阻來源" : null;
    }

    /** 路徑落在任一 SERVICE 節點的可寫範圍內。 */
    static boolean deploymentPath(FlowRun flow, String path) {
        return flow.snapshot.definition().nodes().values().stream()
                .anyMatch(n -> n.gate() == Gate.SERVICE && PathRules.allows(n.writablePaths(), path));
    }

    /** 移出的部署檔仍在 git 歷史，部署階段可取回沿用。 */
    static String retrieval(String commit) {
        return commit == null || commit.isBlank() ? ""
                : "內容仍在 commit " + commit + "，部署階段需要時可用 git show " + commit + ":<路徑> 取回沿用。";
    }

    /** 節點路線中只部署（next=end）的 SERVICE 節點；沒有則 null。 */
    static String standaloneRoute(FlowRun flow, Node node) {
        var nodes = flow.snapshot.definition().nodes();
        if (node.routes() == null) return null;
        return node.routes().values().stream()
                .filter(id -> nodes.containsKey(id) && nodes.get(id).gate() == Gate.SERVICE && !postDevelopment(nodes.get(id)))
                .findFirst().orElse(null);
    }

    private static String deploymentRoutes(FlowRun flow, Node node) {
        var team = flow.snapshot.definition();
        var text = new StringBuilder();
        Optional.ofNullable(node.routes()).orElse(Map.of()).forEach((route, id) -> {
            var target = team.nodes().get(id);
            if (target != null && postDevelopment(target))
                text.append("\n需要部署時選 ").append(route).append(" 路線交部署階段（").append(route)
                        .append(" → ").append(id).append(" → ").append(target.next()).append("）。只能指派該節點已授權的操作 ")
                        .append(OperationContract.forNode(team, id).keySet()).append("，不能用它執行獨立驗收。");
        });
        return text.toString();
    }

    static boolean serviceStage(FlowRun flow, Node node) {
        return node.gate() == Gate.SERVICE || (node.gate() == Gate.REPORT && node.routes() != null
                && node.routes().values().stream().anyMatch(id -> flow.snapshot.definition().nodes().containsKey(id)
                    && flow.snapshot.definition().nodes().get(id).gate() == Gate.SERVICE));
    }
}
