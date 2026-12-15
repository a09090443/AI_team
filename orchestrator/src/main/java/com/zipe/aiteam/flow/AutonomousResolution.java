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

    private static boolean planner(FlowRun flow) {
        var policy = flow.snapshot.definition().project().dynamicPlan();
        return policy != null && flow.node.equals(policy.planner());
    }

    private static boolean humanExit(Node node) {
        return "human".equals(node.blocked()) || "human".equals(node.next())
                || node.routes() != null && node.routes().containsValue("human");
    }

    static String schema(String original, FlowRun flow, Node node) throws Exception {
        if (!applies(flow, node) || !planner(flow) && !humanExit(node)) return original;
        ObjectNode root = (ObjectNode) JSON.readTree(original);
        ObjectNode props = (ObjectNode) root.get("properties");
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
            var ops = flow.snapshot.definition().project().operations();
            if (ops != null) ops.forEach((id, op) -> out.append(id).append(" → ").append(op.nodes()).append('\n'));
        }
        if (humanExit(node)) out.append("交真人時 resolution 放一筆，其他情形填 []。交代 problem、attempt、alternative、collaboration、")
                .append("evidence（本輪失敗操作收據 ID，或 consult 表示已諮詢、tool 表示工具失敗；無紀錄說明原因）、")
                .append("owner_reason、recommendation。不得為取得證據故意觸發失敗或無關諮詢。\n");
        return out.toString();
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
