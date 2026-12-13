package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.flow.TeamDefinition;
import com.zipe.aiteam.task.Checkpoint;

import java.util.*;

/**
 * 記憶分層（見 configurable-team.md「記憶分層」）：
 * 共同記憶＝flow_run 快照裡跨 CLI／角色／session 保存、由協調器組裝進提示的內容；
 * 角色私有記憶＝各 CLI 自己的對話 session。後者內容不經系統保存，這裡只列 session 中繼資料。
 */
public final class MemoryLayers {
    /** flow_run.context 的上限，直接取 FlowContext 的滾動淘汰上限。 */
    static final int CONTEXT_LIMIT = com.zipe.aiteam.flow.FlowContext.MAX;

    private MemoryLayers() {}

    public record Section(String key, String label, String description, int entries, int chars, Integer limit, JsonNode content) {}
    public record Session(String node, String role, String runtime, String model, String sessionId, String completedAt) {}
    public record CheckpointView(String role, String runtime, String model, String sessionId, String reason) {}
    public record Result(List<Section> shared, List<Session> sessions, CheckpointView checkpoint, String privateNote) {}

    private static final List<String[]> SHARED = List.of(
            new String[]{"context", "交接紀錄", "滾動交接，超量淘汰最舊段落"},
            new String[]{"workPlan", "工作計畫", "planner 產出、真人核准的最終目標與各工作項"},
            new String[]{"workOrders", "工作單", "總控核發、綁版本的最新工作單（每節點一張）"},
            new String[]{"receipts", "報告收據", "各節點通過時的結構化報告"},
            new String[]{"blockedFindings", "受阻發現", "未解除的受阻報告，必定注入下游"},
            new String[]{"issueInventory", "問題清單", "共用契約的完整問題清單"},
            new String[]{"issueEvidence", "問題證據", "驗收／審查逐項證據"},
            new String[]{"board", "共享看板", "角色間的公告、決議與待辦"},
            new String[]{"consultations", "諮詢答覆", "角色之間已完成的問答"});

    public static Result compute(JsonNode flow, TeamDefinition definition, List<MonitorQueries.AttemptRow> attempts, Checkpoint checkpoint) {
        List<Section> shared = new ArrayList<>();
        if (flow != null) {
            for (String[] spec : SHARED) {
                JsonNode value = flow.get(spec[0]);
                if (value == null || value.isNull()) value = com.fasterxml.jackson.databind.node.NullNode.instance;
                int entries = value.isContainerNode() ? value.size() : value.isTextual() && !value.asText().isEmpty() ? 1 : 0;
                int chars = value.isTextual() ? value.asText().length() : value.isNull() ? 0 : value.toString().length();
                shared.add(new Section(spec[0], spec[1], spec[2], entries, chars, "context".equals(spec[0]) ? CONTEXT_LIMIT : null, value));
            }
        }
        List<Session> sessions = new ArrayList<>();
        for (MonitorQueries.AttemptRow attempt : attempts) {
            String role = null, runtime = null, model = null;
            if (definition != null) {
                TeamDefinition.Node node = definition.nodes().get(attempt.node());
                role = node == null ? null : node.role();
                TeamDefinition.Role r = role == null ? null : definition.roles().get(role);
                if (r != null) { runtime = r.runtime(); model = r.model(); }
            }
            sessions.add(new Session(attempt.node(), role, runtime, model, attempt.sessionId(), attempt.completedAt()));
        }
        CheckpointView cp = checkpoint == null ? null
                : new CheckpointView(checkpoint.role(), checkpoint.runtime(), checkpoint.model(), checkpoint.sessionId(), checkpoint.reason());
        return new Result(shared, sessions, cp,
                "角色私有記憶是各 CLI 自己的對話 session，內容不經系統保存、也不由監控頁讀取；換 session 或 CLI 時不會延續，不能當交接管道。");
    }
}
