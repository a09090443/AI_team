package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 把總控的任務專屬目標與系統契約放在一起，不讓執行角色自行從歷史拼湊工作單。 */
final class WorkBrief {
    static final String CONTRACT = "contracts/work-brief-v1";
    static final String HEADER = "\n【本輪工作單（總控來源；不擴權）】\n";
    private static final ObjectMapper JSON = new ObjectMapper();

    static JsonNode item(FlowRun flow, String id) {
        if (flow.workPlan != null) for (JsonNode item : flow.workPlan.path("items"))
            if (id.equals(item.path("id").asText())) return item;
        return null;
    }

    static boolean enabled(FlowRun flow) {
        return !flow.dialogue && flow.pinReview == null && flow.snapshot.assets().containsKey(CONTRACT);
    }

    static List<String> outputs(JsonNode item, String key) {
        var values = strings(item.path(key));
        return values.isEmpty() ? List.of(key.equals("deliverables")
                ? "本階段 schema 要求的產物與可查核原始證據" : "逐項滿足列出的驗收條件，通過本階段系統契約") : values;
    }

    static String notice(FlowRun flow, Node node) {
        var contract=flow.contract(node);
        var order = CentralDispatch.executionOrder(flow, node);
        JsonNode item = item(flow, flow.node);
        if (!contract.compact() && (!enabled(flow) || order==null && item==null)) return "";
        var brief = JSON.createObjectNode();
        brief.put("node", flow.node).put("role", node.role()).put("gate", node.gate().name())
                .put("scope", flow.dispatchSegment != null && flow.dispatchSegment.delegated() ? Scope.LIMITED.name() : node.scope().name())
                .put("baseline", flow.baselineRevision)
                .put("configuration", flow.snapshot.revision()).put("starting_head", CentralDispatch.executionHead(flow));
        var baseline = Traceability.baseline(flow);
        brief.put("final_goal", flow.workPlan != null ? flow.workPlan.path("final_goal").asText()
                : baseline == null ? "以原始需求為準" : baseline.path("summary").asText());
        List<String> refs = List.of();
        if (order != null) {
            brief.put("objective",order.objective());
            refs=order.acceptanceIds();
            brief.put("issuer", order.issuer()).put("reason", order.reason()).put("rework", order.rework());
            brief.set("deliverables", JSON.valueToTree(order.deliverables()));
            brief.set("completion_criteria", JSON.valueToTree(order.completionCriteria()));
        } else if (item!=null) {
            brief.put("objective",item.path("objective").asText());
            refs=strings(item.path("acceptance_ids"));
            brief.put("issuer", flow.workGraphApproval == null ? "planner" : flow.workGraphApproval.planner());
            brief.set("deliverables", JSON.valueToTree(outputs(item, "deliverables")));
            brief.set("completion_criteria", JSON.valueToTree(outputs(item, "completion_criteria")));
        }
        brief.set("acceptance_ids", JSON.valueToTree(refs));
        var criteria = brief.putArray("acceptance_criteria");
        if (baseline != null) for (JsonNode r : baseline.path("requirements"))
            for (JsonNode a : r.path("acceptance_items")) if (refs.contains(a.path("id").asText())) criteria.add(a);
        var segment = flow.dispatchSegment;
        brief.set("writable_paths", JSON.valueToTree(segment != null && segment.delegated() ? segment.files()
                : node.writablePaths() == null ? List.of() : node.writablePaths()));
        brief.set("protected_paths", JSON.valueToTree(flow.snapshot.definition().project().protectedPaths()));
        var inputs = brief.putObject("input_reports");
        var required = HandoffContext.directInputs(node);
        for (String id : required) inputs.put(id, flow.receipts.containsKey(id) ? Traceability.digest(flow.receipts.get(id)) : "MISSING");
        brief.set("open_findings", JSON.valueToTree(flow.blockedFindings.keySet()));
        if (contract.compact()) return contract.render(brief,AutonomousRecovery.timeoutSeconds(flow,flow.node,node));
        return HEADER + brief + "\n只完成本輪目標；原始需求與有效核准基準優先於摘要。工作單不新增權限，空路徑清單不代表可任意寫入。"
                + "不能完成或與原意矛盾時，不得改寫需求或放寬驗收；"
                + (CentralDispatch.enabled(flow) ? "回報總協調者整理，不自行指派其他角色。\n" : "循既有配置的協作與受阻路線處理。\n");
    }

    static List<String> strings(JsonNode array) {
        var result = new ArrayList<String>();
        if (array != null && array.isArray()) array.forEach(v -> result.add(v.asText()));
        return List.copyOf(result);
    }
}
