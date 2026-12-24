package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.task.QaGate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 對照已保存基準，不讓角色自行宣稱覆蓋完整。 */
public final class Traceability {
    private Traceability() {}

    static void requireField(com.fasterxml.jackson.databind.node.ArrayNode required, String name) {
        if (java.util.stream.StreamSupport.stream(required.spliterator(), false)
                .noneMatch(key -> name.equals(key.asText()))) required.add(name);
    }
    /** 需求與驗收項目 ID。teams/schemas/requirements.json 的 pattern 必須一致，模型輸出時就受限（#1005 寫 AC-1.1 被退回重寫）。 */
    static final String ID = "[A-Za-z][A-Za-z0-9_-]{0,63}";
    public static String requirementsReason(JsonNode report) {
        if (report == null) return "缺少需求基準";
        if (!text(report, "summary")) return "需求基準缺少摘要";
        if (!report.path("out_of_scope").isArray() || !report.path("open_questions").isArray()) return "缺少需求範圍／待確認問題";
        for (JsonNode item : report.path("out_of_scope"))
            if (!item.isTextual() || item.asText().isBlank()) return "排除範圍須為具體文字";
        if (!report.path("open_questions").isEmpty()) return "需求尚有待確認問題，必須由真人釐清";
        JsonNode requirements = report.path("requirements");
        if (!requirements.isArray() || requirements.isEmpty()) return "沒有可驗收需求";
        Set<String> ids = new HashSet<>();
        Set<String> acceptanceIds = new HashSet<>();
        boolean atomicAcceptance = requirements.get(0).has("acceptance_items");
        for (JsonNode requirement : requirements) {
            String id = requirement.path("id").asText();
            if (!id.matches(ID) || !ids.add(id)) return "需求 ID 無效或重複：" + id;
            for (String field : List.of("description", "acceptance", "source"))
                if (!text(requirement, field)) return "需求 " + id + " 缺少 " + field;
            if (!Set.of("FUNCTIONAL", "NON_FUNCTIONAL").contains(requirement.path("kind").asText())) return "需求類型無效：" + id;
            if (atomicAcceptance != requirement.has("acceptance_items")) return "需求原子驗收項目不可部分缺漏";
            if (atomicAcceptance) {
                JsonNode items = requirement.path("acceptance_items");
                if (!items.isArray() || items.isEmpty()) return "需求 " + id + " 沒有原子驗收項目";
                for (JsonNode item : items) {
                    String acceptanceId = item.path("id").asText();
                    if (!acceptanceId.matches(ID) || !acceptanceIds.add(acceptanceId))
                        return "驗收項目 ID 無效或重複：" + acceptanceId;
                    if (!text(item, "criterion") || !text(item, "dimension"))
                        return "驗收項目 " + acceptanceId + " 缺少 criterion 或 dimension";
                }
            }
        }
        return null;
    }
    /** 只檢查需求契約形狀。缺少操作仍保存基準，讓後續規劃能帶著原目標交回分流。 */
    static String requirementsReason(JsonNode report, FlowRun flow) {
        String reason = firstProblem(() -> requirementsReason(report),
                () -> com.zipe.aiteam.review.TaskContract.problem(report,flow));
        if (reason != null || !AutonomousResolution.capabilityPlanning(flow)) return reason;
        Set<String> ids = new LinkedHashSet<>();
        report.path("requirements").forEach(r -> r.path("acceptance_items").forEach(i -> ids.add(i.path("id").asText())));
        JsonNode checks = report.path("delivery_checks");
        try {
            TeamCatalog.require(!ids.isEmpty() && checks.isArray(), "需求基準缺少原子驗收或 delivery_checks");
            boolean essential = false;
            for (JsonNode check : checks) {
                String id = check.path("acceptance_id").asText();
                TeamCatalog.require(ids.remove(id), "交付核對引用未知或重複的驗收 ID：" + id);
                TeamCatalog.require(text(check, "owner") && flow.snapshot.definition().roles().containsKey(check.path("owner").asText())
                                && text(check, "repair") && text(check, "recheck") && check.path("essential").isBoolean()
                                && check.path("operations").isArray(), "交付核對缺少有效負責角色、修復或重驗條件：" + id);
                com.zipe.aiteam.review.ResourcePolicy.validateScope(flow,check,id);
                essential |= check.path("essential").booleanValue();
                for (JsonNode op : check.path("operations")) {
                    TeamCatalog.require(text(op, "node") && text(op, "operation"), "必要操作缺少節點或操作 ID，請核對唯一匹配或提出具名配置草案：" + id);
                    TeamCatalog.require(AutonomousResolution.consistent(flow.snapshot.definition(), op),
                            "操作提案與同節點既有授權不符，不可覆寫：" + id);
                }
            }
            TeamCatalog.require(ids.isEmpty(), "未安排交付核對：" + ids);
            TeamCatalog.require(essential, "需求須指定至少一項必要成果");
            return null;
        } catch (IllegalArgumentException e) { return e.getMessage(); }
    }

    public static JsonNode baseline(FlowRun flow) {
        return flow.snapshot.definition().nodes().entrySet().stream().filter(e -> e.getValue().gate() == Gate.REQUIREMENTS)
                .map(Map.Entry::getKey).map(flow.receipts::get).filter(Objects::nonNull).findFirst().orElse(null);
    }
    public static String planReason(JsonNode plan, FlowRun flow) {
        return planReason(plan, flow, flow.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == Gate.TEST_PLAN)
                .filter(e -> e.getKey().equals(flow.node) || Objects.equals(flow.receipts.get(e.getKey()), plan))
                .map(Map.Entry::getKey).toList());
    }

    static String planReason(JsonNode plan, FlowRun flow, Collection<String> matchingPlans) {
        String invalid = firstProblem(
                () -> QaGate.planReason(plan), () -> requirementsReason(baseline(flow), flow),
                () -> FileComparison.planReason(plan), () -> JsonAdditionsComparison.planReason(plan, flow.snapshot.definition()),
                () -> ProtectedPathFallback.planReason(plan), () -> com.zipe.aiteam.review.EvidenceCycle.validatePlan(flow,plan));
        if (invalid != null) return invalid;
        if (flow.baselineRevision == null || !flow.baselineRevision.equals(plan.path("baseline_revision").asText()))
            return "測試計畫引用的需求基準版本不符";
        Set<String> expected = new HashSet<>(), covered = new HashSet<>();
        Map<String, String> acceptanceOwners = new HashMap<>();
        baseline(flow).path("requirements").forEach(r -> expected.add(r.path("id").asText()));
        baseline(flow).path("requirements").forEach(r -> r.path("acceptance_items").forEach(
                item -> acceptanceOwners.put(item.path("id").asText(), r.path("id").asText())));
        Set<String> coveredAcceptance = new HashSet<>();
        boolean requireOperations = flow.snapshot.definition().nodes().values().stream()
                .filter(n -> n.gate() == Gate.TEST_PLAN)
                .map(Node::schema).map(flow.snapshot.assets()::get).filter(Objects::nonNull)
                .anyMatch(schema -> schema.contains("\"operation_ids\""));
        Set<String> allowedOperations = VerificationPlan.operationIds(flow.snapshot.definition(), matchingPlans);
        for (JsonNode scenario : plan.path("scenarios")) {
            JsonNode refs = scenario.path("requirement_ids");
            if (!refs.isArray() || refs.isEmpty()) return "情境 " + scenario.path("id").asText() + " 未連結需求 ID";
            Set<String> unique = new HashSet<>();
            for (JsonNode ref : refs) {
                if (!ref.isTextual() || !expected.contains(ref.asText()) || !unique.add(ref.asText())) return "情境引用未知或重複需求 ID：" + ref;
                covered.add(ref.asText());
            }
            if (!acceptanceOwners.isEmpty()) {
                String scenarioId = scenario.path("id").asText();
                if (!text(scenario, "counterexample")) return "情境 " + scenarioId + " 缺少 counterexample";
                JsonNode acceptanceRefs = scenario.path("acceptance_ids");
                if (!acceptanceRefs.isArray() || acceptanceRefs.isEmpty()) return "情境 " + scenarioId + " 未連結驗收項目 ID";
                Set<String> uniqueAcceptance = new HashSet<>();
                for (JsonNode ref : acceptanceRefs) {
                    String acceptanceId = ref.asText();
                    String owner = acceptanceOwners.get(acceptanceId);
                    if (!ref.isTextual() || owner == null || !uniqueAcceptance.add(acceptanceId))
                        return "情境引用未知或重複驗收項目 ID：" + ref;
                    if (!unique.contains(owner)) return "情境 " + scenarioId + " 的驗收項目 " + acceptanceId + " 未連結所屬需求 " + owner;
                    coveredAcceptance.add(acceptanceId);
                }
            }
            if (requireOperations) {
                JsonNode operations = scenario.path("operation_ids");
                if (!operations.isArray() || operations.isEmpty())
                    return "情境 " + scenario.path("id").asText() + " 未引用 operation_ids";
                Set<String> uniqueOperations = new HashSet<>();
                for (JsonNode operation : operations) {
                    String id = operation.asText();
                    if (!operation.isTextual() || !allowedOperations.contains(id) || !uniqueOperations.add(id))
                        return "情境引用未知、未授權或重複 operation_id：" + operation;
                }
            }
        }
        // 依 project.autonomy.deferUnverifiable 延後的驗收項目算作已涵蓋（DeferredAcceptance）；未開啟時為空集合。
        Set<String> deferred;
        try {
            deferred = DeferredAcceptance.deferred(plan, flow, acceptanceOwners);
            var accounted = new HashSet<>(coveredAcceptance);
            accounted.addAll(deferred);
            var remaining = StagedDelivery.validate(flow,plan,accounted);
            AutonomousResolution.requireDelivery(flow, plan, deferred, remaining);
            coveredAcceptance.addAll(remaining);
            remaining.forEach(id -> covered.add(acceptanceOwners.get(id)));
        }
        catch (IllegalArgumentException e) { return e.getMessage(); }
        coveredAcceptance.addAll(deferred);
        deferred.forEach(id -> covered.add(acceptanceOwners.get(id)));
        expected.removeAll(covered);
        if (!expected.isEmpty()) return "測試計畫遺漏需求：" + new TreeSet<>(expected);
        if (!acceptanceOwners.isEmpty()) {
            Set<String> missing = new TreeSet<>(acceptanceOwners.keySet());
            missing.removeAll(coveredAcceptance);
            if (!missing.isEmpty()) return "測試計畫遺漏原子驗收項目：" + missing;
        }
        return SandboxE2e.planReason(flow, plan);
    }
    @SafeVarargs
    private static String firstProblem(java.util.function.Supplier<String>... checks) {
        return Arrays.stream(checks).map(java.util.function.Supplier::get).filter(Objects::nonNull).findFirst().orElse(null);
    }

    public static String executionReason(Node node, JsonNode report, FlowRun flow) {
        JsonNode plan = flow.receipts.get(node.plan());
        String invalid = planReason(plan, flow, Collections.singleton(node.plan()));
        if (invalid != null) return invalid;
        if (!Objects.equals(flow.baselineRevision, report.path("baseline_revision").asText())
                || !digest(plan).equals(report.path("plan_revision").asText())) return "驗收引用舊需求或舊測試計畫";
        return firstProblem(() -> flow.contract(node).check(report), () -> QaGate.executionReason(plan, report));
    }
    public static String digest(JsonNode value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException("不能計算契約版本", e); }
    }
    private static boolean text(JsonNode node, String field) { return node.path(field).isTextual() && !node.path(field).asText().isBlank(); }

    /** 任何被重做的節點，其相依報告都失效；歷史 stage/audit 不刪除。 */
    public static void invalidate(FlowRun flow, String id) {
        Set<String> removed = new HashSet<>(); removed.add(id);
        boolean changed;
        do {
            changed = false;
            for (var entry : flow.snapshot.definition().nodes().entrySet()) {
                Node n = entry.getValue();
                if ((n.requires() != null && n.requires().stream().anyMatch(removed::contains)) || removed.contains(n.plan()))
                    changed |= removed.add(entry.getKey());
            }
        } while (changed);
        // 先全部存下再移除：存的時候要記錄各自前置結果的摘要。
        for (String key : removed) ReceiptReuse.retire(flow, key);
        for (String key : removed) { flow.receipts.remove(key); flow.heads.remove(key); }
        Node current = flow.snapshot.definition().nodes().get(id);
        // 審查只讀取驗收前已產生的系統收據；重做其他階段才使收據失效。
        // 服務部署不改產品程式（product_code_changed=false 才通過），開發後部署也不提交，收據仍對應同一個 HEAD。
        if (current == null || (current.gate() != Gate.REVIEW && current.gate() != Gate.SERVICE)) flow.independentEvidence = null;
        flow.approvalHead = null;
    }
}
