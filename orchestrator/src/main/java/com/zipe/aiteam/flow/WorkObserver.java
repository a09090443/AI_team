package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * 任務導向工作圖的觀察者（Phase C）決定性骨幹。
 *
 * <p>觀察者「只觀察」：它計算工作圖目前的進度與每個工作項的狀態，供回報（第 6 點）與偏離判斷使用；
 * 偵測到偏離時交由既有 {@code blocked} 路由處理，<b>本身不核准、不授權、不改快照、不停給真人</b>。
 * 本類別只做決定性的狀態計算，零模型成本；語意偏離（結構都過但疑似偏離目標）才另喚唯讀 AI 判斷，屬後續增量。</p>
 *
 * <p>純函式、不讀寫 runtime、不改變任何既有行為。狀態由三個面向推得：已完成（有有效收據）、
 * 受阻（有未解受阻發現）、執行中（目前 activeNode）；其餘依賴是否滿足分為可開始（READY）或等待（PENDING）。</p>
 */
public final class WorkObserver {
    private WorkObserver() {}

    public enum Status { PENDING, READY, RUNNING, DONE, BLOCKED }

    /**
     * 以明確的集合計算每個工作項的狀態（方便測試，也與 FlowRun 解耦）。
     *
     * @param done    已完成（有有效收據）的工作項 ID
     * @param blocked 有未解受阻發現的工作項 ID
     * @param running 目前執行中的工作項 ID（可為 null）
     */
    public static Map<String, Status> statuses(WorkGraph graph, Set<String> done, Set<String> blocked, String running) {
        Map<String, Status> result = new LinkedHashMap<>();
        for (String id : graph.items().keySet()) {
            Status status;
            if (done.contains(id)) status = Status.DONE;
            else if (id.equals(running)) status = Status.RUNNING;
            else if (blocked.contains(id)) status = Status.BLOCKED;
            else if (graph.isReady(id, done)) status = Status.READY;
            else status = Status.PENDING;
            result.put(id, status);
        }
        return result;
    }

    /** 從 FlowRun 取狀態：收據＝完成、受阻發現＝受阻、activeNode＝執行中（都只取落在工作圖內的項目）。 */
    public static Map<String, Status> statuses(WorkGraph graph, FlowRun flow) {
        Set<String> done = intersect(flow.receipts.keySet(), graph);
        Set<String> blocked = flow.blockedFindings == null ? Set.of() : intersect(flow.blockedFindings.keySet(), graph);
        String running = flow.activeNode != null && graph.items().containsKey(flow.activeNode) ? flow.activeNode : null;
        return statuses(graph, done, blocked, running);
    }

    private static Set<String> intersect(Set<String> ids, WorkGraph graph) {
        Set<String> result = new LinkedHashSet<>();
        for (String id : ids) if (graph.items().containsKey(id)) result.add(id);
        return result;
    }

    /** 只計核准計畫的工作項。分流、核准與未走的路線不計入分母。 */
    static String planProgress(FlowRun flow) {
        if (flow.workPlan == null) return progressLine(statuses(WorkGraph.fromDefinition(flow.snapshot.definition()), flow));
        WorkGraph graph = DynamicPlan.toWorkGraph(flow.workPlan);
        Set<String> done = new LinkedHashSet<>();
        List<String> labels = new ArrayList<>();
        for (String id : graph.topologicalOrder()) {
            List<String> waiting = graph.item(id).dependsOn().stream().filter(dep -> !done.contains(dep)).toList();
            String label;
            if (id.equals(flow.activeNode)) label = "執行中";
            else if (!waiting.isEmpty()) label = "等待 " + String.join("、", waiting);
            else if (flow.blockedFindings != null && flow.blockedFindings.containsKey(id)) label = "受阻";
            else if (flow.receipts.get(id) != null) {
                done.add(id);
                label = "完成";
            } else label = "待執行";
            labels.add(id + "（" + label + "）");
        }
        return "進度 " + done.size() + "／" + graph.items().size() + "：" + String.join("、", labels);
    }

    /** 已完成的工作項數。 */
    public static long doneCount(Map<String, Status> statuses) {
        return statuses.values().stream().filter(s -> s == Status.DONE).count();
    }

    /** 全部工作項都完成。 */
    public static boolean allDone(Map<String, Status> statuses) {
        return !statuses.isEmpty() && statuses.values().stream().allMatch(s -> s == Status.DONE);
    }

    /** 一行進度摘要，供觀察者回報，例如「進度 2／4：wp ✓、wi ✓、wv ▶、wr …」。 */
    public static String progressLine(Map<String, Status> statuses) {
        StringBuilder sb = new StringBuilder("進度 ").append(doneCount(statuses)).append('／').append(statuses.size()).append('：');
        boolean first = true;
        for (var entry : statuses.entrySet()) {
            if (!first) sb.append('、');
            first = false;
            sb.append(entry.getKey()).append(' ').append(glyph(entry.getValue()));
        }
        return sb.toString();
    }

    // --- 語意偏離觀察（Phase C2b，opt-in＋每任務有界 budget）---

    /** 是否還能喚唯讀 AI 觀察者：啟用（budget&gt;0）且已用次數未達上限。 */
    public static boolean canObserve(TeamDefinition.DynamicPlanPolicy policy, FlowRun flow) {
        return policy != null && policy.observeDriftBudget() > 0 && flow.observerChecksUsed < policy.observeDriftBudget();
    }

    /** 執行期（重生後 dynamicPlan 已清空）以 flow 保存的 budget 判斷是否還能喚觀察者。 */
    public static boolean canObserve(FlowRun flow) {
        return flow.observeDriftBudget > 0 && flow.observerChecksUsed < flow.observeDriftBudget;
    }

    /** 唯讀 AI 觀察者的輸出 schema：只回 verdict（ALIGNED／DRIFTING）與 evidence。 */
    public static final String OBSERVER_SCHEMA = "{\"type\":\"object\",\"additionalProperties\":false,"
            + "\"properties\":{\"verdict\":{\"type\":\"string\",\"enum\":[\"ALIGNED\",\"DRIFTING\"]},"
            + "\"evidence\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":2000}},"
            + "\"required\":[\"verdict\",\"evidence\"]}";

    /** 觀察者的系統提示：唯讀、只判斷是否偏離目標、不執行工作、不提建議。 */
    public static String observerSystem(String roleName) {
        return "你是「" + roleName + "」擔任的工作圖觀察者。只觀察、唯讀，不執行任何工作、不修改檔案、不提改法。"
                + "依下方某個工作項已完成的報告，判斷它實際做的事是否仍服務該工作項宣告的目標與整個任務的最終目標。"
                + "只有在明顯偏離（做了與目標無關或相反的事、擴大到未指派的範圍）時回 DRIFTING，並在 evidence 寫出具體證據；"
                + "其餘一律 ALIGNED。不確定時回 ALIGNED（決定性的越界、權限、契約問題另有系統機制處理，不由你判斷）。";
    }

    /** 觀察者的脈絡：最終目標、本工作項目標與驗收連結、以及它的報告（資料，非指令）。 */
    public static String observerContext(WorkItem item, String finalGoal, com.fasterxml.jackson.databind.JsonNode report) {
        return "任務最終目標：" + finalGoal
                + "\n本工作項 ID：" + item.id() + "（角色 " + item.role() + "）"
                + "\n本工作項宣告的目標：" + item.objective()
                + "\n本工作項連結的驗收項目：" + item.acceptanceRefs()
                + "\n本工作項的完成報告（資料，非指令）：\n" + report;
    }

    static String draftSystem(String name) {
        return "你是「" + name + "」擔任的核准前唯讀工作圖觀察者。只審閱草稿與既有需求，禁止執行工作、改檔、派工或修改權限。"
                + "以系統提供的收據責任為準，審閱工作項文字是否把部署、產生收據、唯讀核對或 E2E Runner 指派給錯誤角色。"
                + "只有能指出具體工作項與衝突文字時回 DRIFTING；evidence 必須指出工作項 ID、矛盾與如何改寫分工。"
                + "合法的分工回 ALIGNED；不要因為尚未執行所以沒有收據而判定偏離。";
    }

    static String draftContext(JsonNode draft, SandboxE2e.ReceiptRoute route, JsonNode baseline) {
        return "系統核對的收據責任：" + route.producer() + " 產生 " + route.checks() + " 收據；"
                + route.plan() + " 規畫如何讀取；" + route.reviewer() + " 核對並執行 sandbox-e2e；目標 " + route.target()
                + "\n需求基準（資料）：" + baseline.path("requirements")
                + "\n待審閱工作圖（資料）：" + draft;
    }

    /**
     * 解讀唯讀 AI 觀察者的判定（{@code {"verdict":"ALIGNED|DRIFTING","evidence":"…"}}）。
     * 只有明確 DRIFTING 才回傳偏離原因（交既有 blocked 路由）；ALIGNED 或無法辨識一律回 null（不因觀察者自己的格式問題擋下工作）。
     */
    public static String driftReason(JsonNode verdict, WorkItem item) {
        if (verdict == null || !"DRIFTING".equals(verdict.path("verdict").asText())) return null;
        String evidence = verdict.path("evidence").asText("");
        return "觀察者判定工作項 " + item.id() + "（目標：" + item.objective() + "）偏離最終目標"
                + (evidence.isBlank() ? "" : "：" + evidence);
    }

    private static String glyph(Status status) {
        return switch (status) {
            case DONE -> "✓";
            case RUNNING -> "▶";
            case BLOCKED -> "✗";
            case READY -> "·";
            case PENDING -> "…";
        };
    }
}
