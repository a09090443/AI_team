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
