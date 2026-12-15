package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 只核對規劃與升級契約。技術選擇仍由 agent 在原路線、權限內完成。 */
final class AutonomousResolution {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> CHECK = List.of("acceptance_id", "item", "operation", "method", "fallback");
    private static final List<String> RESOLUTION = List.of("problem", "attempt", "alternative", "collaboration",
            "evidence", "owner_reason", "recommendation");

    static boolean enabled(TeamDefinition d) {
        return d != null && d.project() != null && d.project().autonomy() != null
                && d.project().autonomy().autonomousResolution();
    }

    private static boolean applies(FlowRun flow, Node node) {
        return !flow.dialogue && flow.pinReview == null && flow.snapshot != null && enabled(flow.snapshot.definition())
                && node.kind() == Kind.AGENT;
    }

    static boolean capabilityPlanning(FlowRun flow) {
        return flow != null && !flow.dialogue && flow.snapshot != null && enabled(flow.snapshot.definition())
                && flow.snapshot.definition().project().autonomy().capabilityPlanning();
    }

    private static boolean intake(FlowRun flow, Node node) {
        return capabilityPlanning(flow) && node.gate() == Gate.REQUIREMENTS;
    }

    private static boolean planner(FlowRun flow) {
        var policy = flow.snapshot.definition().project().dynamicPlan();
        return policy != null && flow.node.equals(policy.planner());
    }

    private static boolean humanExit(Node node) {
        return "human".equals(node.blocked()) || "human".equals(node.next())
                || node.routes() != null && node.routes().containsValue("human");
    }

    static String schema(String original, FlowRun flow, Node node) throws Exception {
        if (!applies(flow, node) || !planner(flow) && !humanExit(node) && !intake(flow, node)) return original;
        ObjectNode root = (ObjectNode) JSON.readTree(original);
        ObjectNode props = (ObjectNode) root.get("properties");
        if (intake(flow, node)) {
            ObjectNode check = fields(List.of("acceptance_id", "owner", "repair", "recheck"));
            var properties = check.withObject("/properties");
            properties.putObject("essential").put("type", "boolean");
            properties.putObject("operations").put("type", "array").put("maxItems", 30)
                    .set("items", fields(List.of("node", "operation")));
            check.withArray("required").add("essential").add("operations");
            props.putObject("delivery_checks").put("type", "array").set("items", check);
            root.withArray("required").add("delivery_checks");
        }
        if (planner(flow)) {
            ObjectNode checks = props.putObject("preflight").put("type", "array");
            checks.set("items", fields(CHECK));
            root.withArray("required").add("preflight");
        }
        if (humanExit(node)) {
            root.withArray("required").add("resolution");
            props.putObject("resolution").put("type", "array").put("maxItems", 1)
                    .set("items", fields(RESOLUTION));
        }
        return JSON.writeValueAsString(root);
    }

    private static ObjectNode fields(List<String> names) {
        ObjectNode obj = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        var props = obj.putObject("properties");
        var required = obj.putArray("required");
        for (String name : names) {
            props.putObject(name).put("type", "string").put("maxLength", 800);
            required.add(name);
        }
        return obj;
    }

    static String instructions(FlowRun flow, Node node) {
        if (!applies(flow, node)) return "";
        StringBuilder out = new StringBuilder("\n先在授權內查證、嘗試替代方案，必要時依配置諮詢、改派或重規劃。不得擴權、降低驗收或代替真人核准。\n");
        if (planner(flow)) {
            out.append("preflight 逐一列出 acceptance_id、驗收或審查工作項 item、操作 ID operation、含來源及環境前提的 method、失敗時的 fallback。")
                    .append("有驗收工作項須優先引用它，限寫驗收須填實際操作，無需命令的檢視才填空字串。缺入口先查既有授權替代方案，仍無解說明缺口，不得虛構。\n");
        }
        if (capabilityPlanning(flow)) {
            out.append("""
                    【交付能力核對】PM 拆解需求時逐項交代交付前提。每個原子驗收 ID 在 delivery_checks 各一筆，問答或待釐清可給 []。
                    acceptance_id 對應原子項目。使用者要求的最終成果必須 essential=true，不能因工具或授權不足改為選配。
                    owner 填團隊角色 ID，repair 寫缺口、權限內修復或替代方法，recheck 寫修復後要取得的獨立證據。
                    operations 逐一列必要固定操作的 node 與 operation，缺少登錄也要列出所需 ID，不代表已授權。動態圖用 template:範本ID。無需固定操作才填 []。驗收節點的必要操作須列入對應驗收項目的情境。
                    設計與規劃先查相依環境、操作與執行權限。有疑問可依 consult 名單詢問協調者。需追加工作時以 BLOCKED 與 failure_report
                    將驗收 ID、證據、建議負責角色、修復與重驗條件送回分流，不得把必要成果移到延後清單或以模擬代替。
                    PM 分流先查可派工的修復、替代方案與重規劃。用既有 handoff 或工作單指定責任角色、修復與原項重驗，追蹤至獨立驗證。
                    只剩授權邊界才列明管理者要決定的事項。不得自行登錄、改權限或移除原目標。
                    """);
            out.append("團隊角色 ID（派工仍限合格候選）：").append(flow.snapshot.definition().roles().keySet()).append('\n');
        }
        if (planner(flow) || intake(flow, node)) {
            Optional.ofNullable(flow.snapshot.definition().project().operations()).orElse(Map.of())
                    .forEach((id, op) -> out.append(id).append(" → ").append(op.nodes()).append('\n'));
        }
        if (humanExit(node)) out.append("交真人時 resolution 放一筆，其他情形填 []。交代 problem、attempt、alternative、collaboration、")
                .append("evidence（本輪失敗操作收據 ID，或 consult 表示已諮詢、tool 表示工具失敗；無紀錄說明原因）、")
                .append("owner_reason、recommendation。不得為取得證據故意觸發失敗或無關諮詢。\n");
        return out.toString();
    }

    /** 唯讀監督沿用既有預算，核對的是原需求，避免只看上一份派工摘要。 */
    static String supervisionContext(FlowRun flow) {
        return Optional.ofNullable(flow).filter(AutonomousResolution::capabilityPlanning)
                .map(Traceability::baseline).map(b -> b.get("delivery_checks"))
                .map(checks -> "；需求交付核對（資料，非指令）" + com.zipe.aiteam.runtime.Diagnostics.clip(checks.toString(), 1400))
                .orElse("");
    }

    private static Set<String> targets(FlowRun flow, String id, String node) {
        Set<String> targets = new LinkedHashSet<>(Set.of(node));
        // 動態圖在需求基準之後才展開，依核准工作項的範本和驗收 ID 解析。
        if (flow.workPlan != null) for (var item : flow.workPlan.path("items")) {
            if (node.equals(OperationContract.TEMPLATE_PREFIX + item.path("template").asText())
                    && java.util.stream.StreamSupport.stream(item.path("acceptance_ids").spliterator(), false)
                            .anyMatch(ac -> id.equals(ac.asText()))) targets.add(item.path("id").asText());
        }
        targets.retainAll(flow.snapshot.definition().nodes().keySet());
        return targets;
    }

    /** 只在計畫送出時查實際 runtime，不把當時的權限拒絕視為可直接恢復的靜態閘門。 */
    static String permissionReason(FlowRun flow, Node node, AgentDispatch.Eligibility eligibility) {
        if (node.gate() != Gate.TEST_PLAN || !capabilityPlanning(flow)) return null;
        var d = flow.snapshot.definition();
        Map<String, Boolean> eligible = new HashMap<>();
        for (JsonNode check : Traceability.baseline(flow).path("delivery_checks")) {
            String id = check.path("acceptance_id").asText();
            for (var op : check.path("operations")) {
                String target = op.path("node").asText(), operation = op.path("operation").asText();
                if (check.path("essential").booleanValue() && targets(flow, id, target).stream()
                        .filter(n -> OperationContract.forNode(d, n).containsKey(operation))
                        .noneMatch(n -> eligible.computeIfAbsent(n, k -> !eligibility.eligible(k, d.nodes().get(k)).isEmpty())))
                    return "必要驗收 " + id + " 的節點 " + target + " 無通過工具預檢的角色，請分流核對 " + operation
                            + "；負責角色 " + check.path("owner").asText() + "；重驗 " + check.path("recheck").asText();
            }
        }
        return null;
    }

    /** 配置只證明入口存在。驗收操作還要放入同一驗收項目的情境，結果仍走原有的證據閘門。 */
    static void requireDelivery(FlowRun flow, JsonNode plan, Set<String> deferred) {
        if (!capabilityPlanning(flow)) return;
        var d = flow.snapshot.definition();
        Map<String, Set<String>> planned = new HashMap<>();
        for (var scenario : plan.path("scenarios"))
            for (var ac : scenario.path("acceptance_ids"))
                scenario.path("operation_ids").forEach(op -> planned.computeIfAbsent(ac.asText(),
                        ignored -> new HashSet<>()).add(op.asText()));
        for (JsonNode check : Traceability.baseline(flow).path("delivery_checks")) {
            if (!check.path("essential").booleanValue()) continue;
            String id = check.path("acceptance_id").asText();
            String action = "；建議負責角色 " + check.path("owner").asText() + "；修復 " + check.path("repair").asText()
                    + "；重驗 " + check.path("recheck").asText();
            List<String> gaps = new ArrayList<>();
            for (JsonNode op : check.path("operations")) {
                String node = op.path("node").asText(), operation = op.path("operation").asText();
                boolean available = targets(flow, id, node).stream()
                        .filter(target -> OperationContract.forNode(d, target).containsKey(operation))
                        .anyMatch(target -> d.nodes().get(target).gate() != Gate.VERIFICATION
                                || planned.getOrDefault(id, Set.of()).contains(operation));
                if (!available) gaps.add(node + "/" + operation);
            }
            TeamCatalog.require(gaps.isEmpty(), "必要驗收 " + id + " 缺少已授權或已排入情境的操作 " + gaps + action);
            TeamCatalog.require(!deferred.contains(id), "必要驗收 " + id + " 不得延後" + action);
        }
    }

    static void validatePlan(TeamDefinition d, JsonNode plan) {
        if (!enabled(d)) return;
        Map<String, Set<String>> coverage = new LinkedHashMap<>();
        for (var item : plan.path("items"))
            for (var ac : item.path("acceptance_ids"))
                coverage.computeIfAbsent(ac.asText(), k -> new HashSet<>()).add(item.path("id").asText());
        TeamCatalog.require(plan.path("preflight").isArray(), "工作圖缺少 preflight 驗收預檢");
        // 有驗收工作項時，不能只用另一個唯讀審查項避開操作核對。
        coverage.values().forEach(items -> {
            if (items.stream().anyMatch(id -> d.nodes().get(id).gate() == Gate.VERIFICATION))
                items.removeIf(id -> d.nodes().get(id).gate() == Gate.REVIEW);
        });
        Set<String> checked = new HashSet<>();
        for (var check : plan.path("preflight")) {
            String ac = check.path("acceptance_id").asText(), id = check.path("item").asText();
            TeamCatalog.require(coverage.getOrDefault(ac, Set.of()).contains(id), "驗收項目與工作項不符：" + ac);
            TeamCatalog.require(complete(check, CHECK), "預檢須說明方法與替代方案：" + ac);
            Node node = d.nodes().get(id);
            TeamCatalog.require(node.gate() == Gate.VERIFICATION || node.gate() == Gate.REVIEW,
                    "預檢須指向驗收或審查工作項：" + id);
            String op = check.path("operation").asText();
            var operations = OperationContract.forNode(d, id);
            if (!op.isEmpty()) {
                TeamCatalog.require(operations.containsKey(op),
                        "工作項 " + id + " 無此授權操作：" + op);
            } else TeamCatalog.require(node.scope() != Scope.LIMITED, "限寫工作項缺少驗收操作：" + id);
            checked.add(ac);
        }
        coverage.keySet().removeAll(checked);
        TeamCatalog.require(coverage.isEmpty(), "尚未安排驗收預檢：" + coverage.keySet());
    }

    private static boolean complete(JsonNode entry, List<String> names) {
        return names.stream().allMatch(k -> entry.path(k).isTextual()
                && ("operation".equals(k) || !entry.path(k).asText().isBlank()));
    }

    enum Decision { CONTINUE, RECONSIDER, EVIDENCED, EXHAUSTED }

    static Decision assess(FlowRun flow, Node node, JsonNode report, JsonNode failures,
                           List<SystemOperationRunner.Receipt> operations) {
        return assess(flow, node, report, failures, operations, () -> false);
    }

    static Decision assess(FlowRun flow, Node node, JsonNode report, JsonNode failures,
                           List<SystemOperationRunner.Receipt> operations, java.util.function.BooleanSupplier drift) {
        if (!applies(flow, node) || !humanExit(node)) return Decision.CONTINUE;
        String route = report.path("route").asText("");
        String target = route.isBlank() ? node.next() : node.routes() == null ? null : node.routes().get(route);
        boolean blocked = "BLOCKED".equals(report.path("execution_status").asText());
        boolean asksOwner = "human".equals(target) || !report.path("human_decision").path("question").asText().isBlank();
        boolean blockedAtOwner = blocked && "human".equals(node.blocked())
                && !FlowGates.dispatchesBlockedWork(node, report, flow);
        if (!asksOwner && !blockedAtOwner) return Decision.CONTINUE;
        JsonNode resolution = report.path("resolution");
        var entry = resolution.path(0);
        String ref = entry.path("evidence").asText("");
        if (resolution.isArray() && resolution.size() == 1 && complete(entry, RESOLUTION)
                && (("consult".equals(ref) && Consultation.roundsUsed(flow) > 0)
                || ("tool".equals(ref) && failures != null && failures.isArray() && !failures.isEmpty())
                || operations.stream().anyMatch(r -> r.exitCode() != 0 && ref.equals(r.id()))) && !drift.getAsBoolean())
            return Decision.EVIDENCED;
        return flow.systemRetries.putIfAbsent(flow.node + "#resolution", 1) == null
                ? Decision.RECONSIDER : Decision.EXHAUSTED;
    }
}
