package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 唯一協調角色具有派工決策權；工作單與實際權限、驗收契約分離。 */
final class CentralDispatch {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Order(String issuer, String node, String role, String objective, List<String> acceptanceIds,
                 List<String> deliverables, List<String> completionCriteria, String reason, String rework,
                 String baseline, String configuration, String head, String inputs) {}

    /** DISPATCH 稽核的固定格式；監控頁以「節點=」「角色=」解析。 */
    static String auditLine(Order o) {
        return "節點=" + o.node() + "；角色=" + o.role() + "；原因=" + Objects.toString(o.reason(), "")
                + "；返工=" + Objects.toString(o.rework(), "") + "；目標=" + Objects.toString(o.objective(), "");
    }

    static boolean enabled(FlowRun f) { return f.snapshot.definition().coordination() != null && !f.dialogue; }
    static String dispatcher(FlowRun f) { return f.snapshot.definition().coordination().dispatcher(); }
    static String role(TeamDefinition d) { return d.nodes().get(d.coordination().dispatcher()).role(); }
    static boolean coordinator(FlowRun f, Node n) { return enabled(f) && n != null && Objects.equals(role(f.snapshot.definition()), n.role()); }
    static boolean worker(FlowRun f, Node n) { return enabled(f) && n != null && n.kind() == Kind.AGENT && !coordinator(f, n); }

    static void validate(TeamDefinition d) {
        if (d.coordination() == null) return;
        TeamCatalog.require(d.coordination().dispatcher() != null && !d.coordination().dispatcher().isBlank(), "coordination.dispatcher 不可為空");
        Node dispatcher = d.nodes().get(d.coordination().dispatcher());
        TeamCatalog.require(d.version() >= 2 && dispatcher != null && dispatcher.kind() == Kind.AGENT
                && dispatcher.gate() == Gate.REPORT && dispatcher.scope() == Scope.READ_ONLY, "coordination.dispatcher 須為 v2 唯讀 REPORT 節點");
        String role = dispatcher.role();
        TeamCatalog.require(Objects.equals(d.nodes().get(d.entry()).role(), role), "需求與總控必須是同一協調角色");
        d.nodes().forEach((id, n) -> {
            if (n.kind() != Kind.AGENT) return;
            if (role.equals(n.role())) {
                TeamCatalog.require(n.scope() == Scope.READ_ONLY && Set.of(Gate.REPORT, Gate.REQUIREMENTS).contains(n.gate()), "總控不能兼任實作或獨立驗收／審查：" + id);
                TeamCatalog.require(n.candidateRoles() == null || n.candidateRoles().stream().allMatch(role::equals), "總控節點不可改派其他角色：" + id);
            } else {
                Node blocked = d.nodes().get(n.blocked());
                TeamCatalog.require(blocked != null && role.equals(blocked.role()), "專業角色受阻必須回同一協調角色：" + id);
                TeamCatalog.require(dispatcher.routes() != null && dispatcher.routes().containsValue(id), "總控缺少工作節點路線：" + id);
                TeamCatalog.require(!AgentDispatch.roles(n).contains(role), "總控不能是專業工作的候選角色：" + id);
                TeamCatalog.require(n.protectedPathFallback() == null || !role.equals(n.protectedPathFallback().role()), "總控不能代寫受保護路徑：" + id);
            }
        });
        var dynamic = d.project().dynamicPlan();
        if (dynamic != null) TeamCatalog.require(role.equals(d.nodes().get(dynamic.planner()).role())
                && dynamic.triage().equals(d.coordination().dispatcher()), "planner 與分流須使用同一總控角色");
    }

    static String inputs(FlowRun f, String id, String head) {
        Node n = AgentDispatch.effective(f, id);
        var raw = new StringBuilder(id).append('|').append(f.snapshot.revision()).append('|').append(f.baselineRevision)
                .append('|').append(head).append('|').append(f.supplements).append('|').append(IssueTracker.enabled(f) ? IssueTracker.revision(f) : "");
        var deps = new LinkedHashSet<>(n.requires() == null ? List.<String>of() : n.requires());
        if (n.plan() != null) deps.add(n.plan());
        for (String dep : deps) raw.append('|').append(dep).append('=').append(f.receipts.containsKey(dep) ? Traceability.digest(f.receipts.get(dep)) : "");
        f.blockedFindings.forEach((key, value) -> raw.append('|').append(key).append('=').append(Traceability.digest(value)));
        return DispatchInput.hash(raw.toString());
    }

    static boolean valid(FlowRun f, Node node, String head) {
        Order o = f.workOrders.get(f.node);
        return o != null && Objects.equals(o.node(), f.node) && Objects.equals(o.role(), node.role())
                && Objects.equals(o.configuration(), f.snapshot.revision()) && Objects.equals(o.baseline(), f.baselineRevision)
                && Objects.equals(o.inputs(), inputs(f, f.node, head));
    }

    /** 已核准的工作圖就是總控預先派好的佇列；正常首次派發不額外呼叫模型。 */
    static boolean planned(FlowRun f, String head) {
        JsonNode item = WorkBrief.item(f, f.node);
        if (!enabled(f) || !f.workGraphInstantiated || f.workGraphApproval == null || item == null
                || f.workOrders.containsKey(f.node) || !f.blockedFindings.isEmpty()
                || !Objects.equals(f.workGraphApproval.baseline(), f.baselineRevision)
                || !Objects.equals(f.workGraphApproval.planRevision(), Traceability.digest(f.workPlan))) return false;
        Node node = AgentDispatch.effective(f, f.node);
        if (!Objects.equals(item.path("role").asText(), node.role())) return false;
        AgentDispatch.save(f, new AgentDispatch.Assignment(f.workGraphApproval.planner(), f.node, node.role(),
                "依總控已核准工作圖派發", item.path("objective").asText()));
        f.workOrders.put(f.node, new Order(f.workGraphApproval.planner(), f.node, node.role(), item.path("objective").asText(),
                WorkBrief.strings(item.path("acceptance_ids")), WorkBrief.outputs(item, "deliverables"), WorkBrief.outputs(item, "completion_criteria"),
                "依總控已核准工作圖派發", "首次執行", f.baselineRevision, f.snapshot.revision(), head, inputs(f, f.node, head)));
        return true;
    }

    static String controlViolation(FlowRun f, Node node, JsonNode report) {
        if (!worker(f, node) || report == null) return null;
        for (String field : List.of("route", "handoff", "work_order", "consult", "issue_updates")) {
            JsonNode value = report.get(field);
            if (value != null && !value.isNull() && !(value.isTextual() && value.asText().isBlank()) && !(value.isArray() && value.isEmpty()))
                return "專業角色只能回報成果、證據與問題，不得選擇路線、派工或直接諮詢：" + field;
        }
        return null;
    }

    static String schema(String original, FlowRun f, Node n) throws Exception {
        if (!enabled(f) || f.pinReview != null) return original;
        ObjectNode root = (ObjectNode) JSON.readTree(original);
        ObjectNode props = (ObjectNode) root.path("properties");
        if (worker(f, n)) {
            for (String key : List.of("route", "handoff", "consult")) props.remove(key);
            var required = root.putArray("required");
            JSON.readTree(original).path("required").forEach(v -> { if (!Set.of("route", "handoff", "consult").contains(v.asText())) required.add(v); });
            if (props.path("issue_updates").isObject()) ((ObjectNode) props.path("issue_updates")).put("maxItems", 0);
        } else {
            ObjectNode packet = JSON.createObjectNode().put("additionalProperties", false);
            packet.putArray("type").add("object").add("null");
            var fields = packet.putObject("properties");
            for (String key : List.of("node", "role", "objective", "reason", "rework"))
                fields.putObject(key).put("type", "string").put("minLength", 1).put("maxLength", 2000);
            for (String key : List.of("acceptance_ids", "deliverables", "completion_criteria")) {
                var list = fields.putObject(key).put("type", "array").put("minItems", 1).put("maxItems", limit(key));
                list.putObject("items").put("type", "string").put("minLength", 1).put("maxLength", 500);
            }
            packet.set("required", JSON.valueToTree(List.of("node", "role", "objective", "reason", "rework", "acceptance_ids", "deliverables", "completion_criteria")));
            props.set("work_order", packet); root.withArray("required").add("work_order");
            if (props.path("route").isObject() && n.routes() != null && !n.routes().isEmpty())
                ((ObjectNode) props.path("route")).set("enum", JSON.valueToTree(n.routes().keySet()));
        }
        return root.toString();
    }

    static Order parse(FlowRun f, Node source, String target, JsonNode report) {
        if (!coordinator(f, source)) throw new IllegalArgumentException("只有總協調角色可以核發工作單");
        JsonNode o = report.path("work_order");
        Node node = f.snapshot.definition().nodes().get(target);
        if (node == null || node.kind() != Kind.AGENT || coordinator(f, node)) {
            if (!o.isMissingNode() && !o.isNull()) throw new IllegalArgumentException("此路線不應附專業工作單");
            return null;
        }
        if (!AgentDispatch.targets(source).contains(target) || !o.isObject() || !target.equals(o.path("node").asText()))
            throw new IllegalArgumentException("工作單缺漏、目標不符或超出配置路線：" + target);
        var keys = new LinkedHashSet<String>(); o.fieldNames().forEachRemaining(keys::add);
        if (!keys.equals(Set.of("node", "role", "objective", "reason", "rework", "acceptance_ids", "deliverables", "completion_criteria")))
            throw new IllegalArgumentException("工作單欄位不符；不得加入權限、核准或任意操作");
        for (String key : List.of("node", "role", "objective", "reason", "rework"))
            if (!o.path(key).isTextual() || o.path(key).asText().isBlank() || o.path(key).asText().length() > 2000)
                throw new IllegalArgumentException("工作單缺少有效 " + key);
        for (String key : List.of("acceptance_ids", "deliverables", "completion_criteria"))
            if (!o.path(key).isArray() || o.path(key).isEmpty() || o.path(key).size() > limit(key)
                    || WorkBrief.strings(o.path(key)).stream().anyMatch(v -> v.isBlank() || v.length() > 500)
                    || java.util.stream.StreamSupport.stream(o.path(key).spliterator(), false).anyMatch(v -> !v.isTextual()))
                throw new IllegalArgumentException("工作單缺少有效 " + key);
        String role = o.path("role").asText();
        if (!AgentDispatch.roles(node).contains(role)) throw new IllegalArgumentException("工作單角色未獲此階段授權：" + role);
        JsonNode baseline = source.gate() == Gate.REQUIREMENTS ? report : Traceability.baseline(f);
        var validRefs = new HashSet<String>();
        if (baseline != null) for (JsonNode r : baseline.path("requirements")) for (JsonNode a : r.path("acceptance_items")) validRefs.add(a.path("id").asText());
        var refs = WorkBrief.strings(o.path("acceptance_ids"));
        if (!validRefs.containsAll(refs) || new HashSet<>(refs).size() != refs.size())
            throw new IllegalArgumentException("工作單引用未知或重複驗收項目");
        return new Order(f.node, target, role, o.path("objective").asText(), refs, WorkBrief.strings(o.path("deliverables")),
                WorkBrief.strings(o.path("completion_criteria")), o.path("reason").asText(), o.path("rework").asText(), null, null, null, null);
    }

    private static int limit(String key) { return key.equals("acceptance_ids") ? 64 : key.equals("deliverables") ? 8 : 12; }

    static void save(FlowRun f, Order o, String head) {
        if (o == null) return;
        f.workOrders.put(o.node(), new Order(o.issuer(), o.node(), o.role(), o.objective(), o.acceptanceIds(), o.deliverables(), o.completionCriteria(),
                o.reason(), o.rework(), f.baselineRevision, f.snapshot.revision(), head, inputs(f, o.node(), head)));
        f.pendingDispatch = null;
    }

    static String notice(FlowRun f, Node node) {
        if (!enabled(f) || f.pinReview != null) return "";
        if (worker(f, node)) return "\n【集中協調】本輪只執行工作單，成果、證據、問題及需協助事項一律回報總協調者；不填 route／handoff／consult，不對其他角色派工。"
                + "新問題寫入 summary 與 failure_report 交總控整理分類，issue_updates 填空陣列；既有 issue_checks 仍須依實際證據填寫。\n";
        return "\n【唯一派工角色】你是全隊總協調者。所有專業角色只向你回報，你先核對原始需求、有效基準、全隊既有能力與證據，再決定工作。"
                + "\n系統建議接續節點：" + f.pendingDispatch + "；這是待整理的工作，不代表問題已解決。"
                + "\n指派專業角色時，route 仍只選已配置路線，work_order 必填 node、role、objective、acceptance_ids、deliverables、completion_criteria、reason、rework。"
                + "每個欄位需具體且與本輪有關，工作單不能新增權限。其他路線 work_order=null。"
                + "\n返工列出缺口、實際要改什麼、須補的新證據與重驗條件；首次填首次執行。相同原因沒有新方法或改變時不得原樣重派。"
                + "\n本角色無能力不等於團隊無能力；先核對配置角色與操作。已登記 DECISION 不得自行降級，核准與驗收仍由系統強制。"
                + "\n各工作節點：" + f.snapshot.definition().nodes().entrySet().stream().filter(e -> worker(f, e.getValue()))
                    .map(e -> e.getKey() + "：" + e.getValue().gate() + "／候選 " + AgentDispatch.roles(e.getValue())
                            + "／操作 " + OperationContract.forNode(f.snapshot.definition(), e.getKey()).keySet()
                            + "／有效結果 " + f.receipts.containsKey(e.getKey()) + "／受阻 " + f.blockedFindings.containsKey(e.getKey())).toList()
                + "\n角色能力與既有工具（不新增授權）：" + f.snapshot.definition().roles().entrySet().stream()
                    .map(e -> e.getKey() + "：" + e.getValue().runtime() + "／" + Objects.toString(e.getValue().capabilities(), "未另列描述")
                            + "／" + e.getValue().tools()).toList() + "\n";
    }
}
