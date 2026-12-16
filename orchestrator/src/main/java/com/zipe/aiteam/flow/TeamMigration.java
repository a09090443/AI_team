package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** 能力遷移不改既有路由。分階段任務可明確核准新增通往原獨立服務節點的終態入口。 */
public final class TeamMigration {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public record Preview(String token, String from, String to, List<String> changes) {}
    public static Preview preview(TeamDefinition.Snapshot before, TeamDefinition.Snapshot after) {
        return preview(before,after,Optional.empty());
    }

    static Preview preview(FlowRun flow, TeamDefinition.Snapshot after) {
        var eligible = StagedDelivery.plan(flow).filter(p -> flow.finalDelivery == null && StagedDelivery.route(flow).isEmpty())
                .flatMap(p -> StagedDelivery.unique(flow,TeamDefinition.Gate.REQUIREMENTS));
        return preview(flow.snapshot,after,eligible);
    }

    private static Preview preview(TeamDefinition.Snapshot before, TeamDefinition.Snapshot after, Optional<String> eligible) {
        TeamCatalog.validate(after.definition());
        if (!before.repository().equals(after.repository()) || !before.assets().equals(after.assets()))
            throw new IllegalArgumentException("repository 或提示／schema 資產已變更，不能原地遷移；請另建任務");
        ObjectNode left = MAPPER.valueToTree(before.definition()), right = MAPPER.valueToTree(after.definition());
        // 交付核對改變需求基準形狀，不能沿用舊基準，也不能直接移除必要驗收。
        TeamCatalog.require(left.at("/project/autonomy/capabilityPlanning").asBoolean()
                        == right.at("/project/autonomy/capabilityPlanning").asBoolean(),
                "capabilityPlanning 改變需求基準，請承接成新任務");
        List<String> changes = new ArrayList<>();
        eligible.filter(id -> after.definition().nodes().containsKey(id)).ifPresent(id -> {
            var original = before.definition().nodes().get(id);
            String service = ServiceDelivery.standaloneRoute(new FlowRun(before),original);
            Optional.ofNullable(after.definition().nodes().get(id).routes()).map(routes -> routes.get(ServiceDelivery.STOP))
                    .filter(Objects::nonNull).filter(target -> target.equals(service)).ifPresent(target -> {
                        ((ObjectNode)right.path("nodes").path(id).path("routes")).remove(ServiceDelivery.STOP);
                        changes.add("nodes." + id + ".routes." + ServiceDelivery.STOP + "：新增獨立終態入口 → " + target);
                    });
        });
        // autonomy 是管理者授權的恢復政策（次數有上限、不擴權），與能力設定一樣可原地套用（2026-10-22，#1053）。
        for (String field : List.of("requiredTools", "cachePaths", "buildInstructions", "testInstructions",
                "serviceTarget", "autonomy", "jsonAdditionsComparison")) {
            compareRemove((ObjectNode)left.get("project"), (ObjectNode)right.get("project"), field, "project.", changes);
        }
        compareOperations((ObjectNode)left.get("project"), (ObjectNode)right.get("project"), changes);
        if (!before.definition().roles().keySet().equals(after.definition().roles().keySet()))
            throw new IllegalArgumentException("角色清單已變更，不能原地遷移");
        for (String role : before.definition().roles().keySet()) {
            compareRemove((ObjectNode)left.path("roles").get(role), (ObjectNode)right.path("roles").get(role), "tools", "roles." + role + ".", changes);
            // 同一 runtime 內換模型（例如 sonnet → opus）只影響之後的派工：套用時 activeNode 清空，
            // 下一步開新對話，不會以新模型 --resume 舊模型的 session。runtime 仍在下方整體比對，換引擎照樣拒絕。
            // #1017 續跑時才發現 Backend 還是舊快照的 sonnet，而這是唯一的差異，卻只能另建任務。
            compareRemove((ObjectNode)left.path("roles").get(role), (ObjectNode)right.path("roles").get(role), "model", "roles." + role + ".", changes);
        }
        if (!before.definition().nodes().keySet().equals(after.definition().nodes().keySet()))
            throw new IllegalArgumentException("節點清單已變更，不能原地遷移");
        for (String node : before.definition().nodes().keySet()) {
            // timeoutSeconds 只是資源上限，不改路由或權限；#1053 實作逾時後需原地拉長才能續跑。
            // systemOperations 只改由誰代跑同一組固定操作，不增加可執行的指令或寫入範圍（2026-12-06）。
            for (String field : List.of("writablePaths", "localTestNetwork", "timeoutSeconds", "systemOperations"))
                compareRemove((ObjectNode)left.path("nodes").get(node), (ObjectNode)right.path("nodes").get(node), field, "nodes." + node + ".", changes);
        }
        if (!left.equals(right)) throw new IllegalArgumentException("含 runtime、節點、基準分支、核准政策或其他非能力設定變更；請另建任務");
        var token = MAPPER.createObjectNode().put("from", before.revision()).put("to", after.revision());
        token.set("target", MAPPER.valueToTree(after));
        return new Preview(Traceability.digest(token), before.revision(), after.revision(), List.copyOf(changes));
    }
    private static void compareRemove(ObjectNode left, ObjectNode right, String field, String prefix, List<String> changes) {
        JsonNode a = left.remove(field), b = right.remove(field);
        if (!Objects.equals(a, b)) changes.add(prefix + field + "：" + a + " → " + b);
    }
    private static void compareOperations(ObjectNode left, ObjectNode right, List<String> changes) {
        JsonNode before = left.remove("operations"), after = right.remove("operations");
        Set<String> ids = new TreeSet<>();
        if (before != null) before.fieldNames().forEachRemaining(ids::add);
        if (after != null) after.fieldNames().forEachRemaining(ids::add);
        for (String id : ids) {
            JsonNode a = before == null ? null : before.get(id);
            JsonNode b = after == null ? null : after.get(id);
            if (!Objects.equals(a, b)) changes.add("project.operations." + id + "：" + a + " → " + b);
        }
        if (ids.isEmpty() && !Objects.equals(before, after))
            changes.add("project.operations：" + before + " → " + after);
    }
    public static void apply(FlowRun flow, TeamDefinition.Snapshot target, String token) {
        Preview preview = preview(flow, target);
        if (!preview.token().equals(token) || preview.changes().isEmpty()) throw new IllegalArgumentException("遷移版本過期或沒有差異，請重新預覽");
        flow.migrationHistory.add(flow.snapshot); // 保留完整舊快照，不覆蓋歷史。
        flow.snapshot = target;
        // 已明確改用其他版本的操作不得保留舊候選，歷史仍在舊快照與稽核。
        flow.taskPins.entrySet().removeIf(e -> !Optional.ofNullable(target.definition().project().operations())
                .map(ops -> ops.get(e.getKey())).map(TeamDefinition.Operation::scriptSha256)
                .filter(e.getValue().actual()::equals).isPresent());
        flow.activeNode = null; // 不沿用舊權限／cwd session。
        flow.pendingScriptPin = null; // 釘選值隨新配置重新核對；仍不符時會再停一次。
        flow.independentEvidence = null; flow.approvalHead = null;
        flow.planApprovals.clear(); flow.executionContexts.clear();
        flow.recoveryGrants.clear(); flow.remediationRecoveryGrants.clear();
        // 延長授權綁定舊配置與當時 blocker；不可跨配置沿用，但永久 key／事件歷史仍保留。
        flow.automaticHandoffExtraBudget = 0;
        AutomaticHandoff.clear(flow);
        invalidateVerification(flow);
        flow.context += "\n管理者核准執行能力配置遷移 " + preview.from() + " → " + preview.to()
                + "；既有工作區／需求／計畫保留，先重新派工前檢查；舊執行與核准證據不套用新版本。";
    }

    static void invalidateVerification(FlowRun flow) {
        for (var entry : flow.snapshot.definition().nodes().entrySet()) {
            if (entry.getValue().gate() == TeamDefinition.Gate.VERIFICATION || entry.getValue().gate() == TeamDefinition.Gate.REVIEW) {
                flow.receipts.remove(entry.getKey()); flow.heads.remove(entry.getKey());
            }
        }
    }
}
