package com.zipe.aiteam.flow;

import java.util.*;

/**
 * 工作圖的排程判斷：在不改變既有驅動（{@code FlowEngine.runFlow}）的前提下，先把「下一步該跑哪個工作項」
 * 的決策抽成可被測試驗證的純函式。這是讓排程器日後能安全接手驅動（Phase A2 的 drive-switch、B 的 planner、
 * D 的真並行）的前提——必須先證明它對既有配置的判斷與現行流程一致。
 *
 * <p>本類別<b>不讀寫 {@link FlowRun}、不呼叫 runtime、不改變任何行為</b>；只對 {@link WorkGraph} 與
 * 一組「已完成的工作項」做計算。</p>
 *
 * <p>兩種就緒的分工，不要混淆：</p>
 * <ul>
 *   <li><b>循序（本類別）</b>：沿 {@code next} 的前向流程「下一個單一工作項」，對應現行單節點驅動的推進，用來證明一致。</li>
 *   <li><b>平行（{@link WorkGraph#readyItems}）</b>：整張圖裡依賴已滿足的所有工作項，可能多於一個；
 *       真並行執行由之後的 opt-in 開關開啟時才會用到。</li>
 * </ul>
 */
public final class WorkScheduler {
    private WorkScheduler() {}

    /** 保留目標：不是工作項，而是流程終點。 */
    private static final Set<String> RESERVED = Set.of("end", "human");

    /**
     * 沿 {@code sequentialNext}（配置的 {@code next}）從 {@code entry} 走出的「無受阻循序順序」，
     * 終止於 {@code end}／{@code human}、沒有 next 的節點（例如 APPROVAL），或遇到重複（防環）。
     *
     * <p>這等同 {@code runFlow} 在沒有任何受阻、沿用或退回時的推進順序（happy path），
     * 也是循序流程（第 7 點）的表達。</p>
     */
    public static List<String> sequentialOrder(WorkGraph graph) {
        List<String> order = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String id = graph.entry();
        while (id != null && !RESERVED.contains(id) && seen.add(id)) {
            WorkItem item = graph.item(id);
            if (item == null) break;
            order.add(id);
            id = item.sequentialNext();
        }
        return order;
    }

    /**
     * 循序順序是否「拓樸尊重依賴」：順序中每一項的 {@code dependsOn} 都排在它之前。
     *
     * <p>這是排程器可以安全地循序驅動的前提：配置手寫的 {@code next} 鏈若違反了宣告的 {@code requires}，
     * 排程器就不能把 next 當成有效執行序。三份內附配置都應通過（見測試），平行化只是在不違反依賴的範圍內重排獨立項。</p>
     */
    public static boolean respectsDependencies(WorkGraph graph) {
        List<String> order = sequentialOrder(graph);
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < order.size(); i++) position.put(order.get(i), i);
        for (int i = 0; i < order.size(); i++) {
            WorkItem item = graph.item(order.get(i));
            for (String dependency : item.dependsOn()) {
                Integer at = position.get(dependency);
                if (at == null || at >= i) return false; // 依賴不在序列中、或排在自己之後／同位
            }
        }
        return true;
    }

    /**
     * happy-path 的下一個待執行工作項：循序順序中第一個尚未完成的工作項；若它的依賴已全部滿足就回傳它，
     * 否則回 empty（代表進入受阻／退回等非 happy-path 狀態，交由現行驅動處理，排程器不插手）。
     *
     * <p>結果至多一項，對應現行單節點驅動「下一步跑哪個節點」的推進；用來證明排程器與現行流程一致。
     * 真並行的多項就緒請用 {@link WorkGraph#readyItems}。</p>
     */
    public static Optional<String> nextSequential(WorkGraph graph, Set<String> completed) {
        for (String id : sequentialOrder(graph)) {
            if (completed.contains(id)) continue;
            return completed.containsAll(graph.item(id).dependsOn()) ? Optional.of(id) : Optional.empty();
        }
        return Optional.empty();
    }
}
