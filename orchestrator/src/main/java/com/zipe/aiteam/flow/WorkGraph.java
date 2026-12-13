package com.zipe.aiteam.flow;

import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 任務導向工作圖：把配置的固定流程圖（{@code nodes} / {@code entry} / {@code requires} /
 * {@code next} / {@code blocked} / {@code routes}）投影成「帶顯式依賴的工作項集合」。
 *
 * <p>核心觀念：線性流程只是 DAG 的退化特例——每一項 {@code dependsOn} 前一項就是一條循序鏈。
 * 既有的三份內附配置都能無損投影成工作圖，這是「任務導向、可平行、帶依賴」重構的共同模型，
 * 也是 planner（動態拆解）、{@code WorkScheduler}（依賴排程）與觀察者未來共用的資料結構。</p>
 *
 * <p><b>依賴邊 vs 控制邊</b>：{@link WorkItem#dependsOn()} 是依賴邊（要等哪一步完成才能開始），
 * 由配置的 {@code requires} 而來，保證無環，是排程與平行判斷的唯一依據。
 * {@code sequentialNext} / {@code blocked} / {@code routes} 是控制邊（下一步往哪走、受阻去哪），
 * 控制流可以有環（分流↔實作），不參與 readiness 與拓樸排序。</p>
 *
 * <p>本類別是純資料與圖演算法，<b>不驅動執行、不讀寫 {@link FlowRun}、不改變任何既有行為</b>（A1）。
 * 之後由排程器維護各工作項的實際狀態時，才會把狀態持久化進快照。</p>
 *
 * <p>{@code entry} 是靜態配置投影的單一入口；由 planner 動態產生的多根工作圖沒有單一入口，
 * 此時 {@code entry} 為 null，起始工作項以 {@code readyItems(空集合)} 得到（可能多個）。</p>
 */
public record WorkGraph(String entry, Map<String, WorkItem> items) {

    public WorkGraph {
        // 以 LinkedHashMap 保留插入順序（Map.copyOf 不保序）：進度回報與顯示需要確定的工作項順序。
        items = Collections.unmodifiableMap(new LinkedHashMap<>(items));
    }

    /**
     * 由團隊配置投影出工作圖。每個節點（AGENT／APPROVAL）對應一個工作項；
     * {@code end} / {@code human} 是保留目標而非節點，不會成為工作項。
     * 依賴邊取自各節點的 {@code requires}。
     */
    public static WorkGraph fromDefinition(TeamDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        Map<String, WorkItem> items = new LinkedHashMap<>();
        definition.nodes().forEach((id, node) -> items.put(id, WorkItem.fromNode(id, node)));
        WorkGraph graph = new WorkGraph(definition.entry(), items);
        graph.validateDependencies();
        return graph;
    }

    /** 檢查依賴邊：全部指向存在的工作項、不自依賴、整體無環。動態 planner 產出的圖未經配置驗證，須靠這裡把關。 */
    public void validateDependencies() {
        if (entry != null && !items.containsKey(entry)) throw new IllegalArgumentException("工作圖入口不存在：" + entry);
        for (WorkItem item : items.values()) {
            for (String dependency : item.dependsOn()) {
                if (dependency.equals(item.id())) throw new IllegalArgumentException("工作項自依賴：" + item.id());
                if (!items.containsKey(dependency))
                    throw new IllegalArgumentException("工作項 " + item.id() + " 依賴不存在的 " + dependency);
            }
        }
        // 能完整拓樸排序即代表無環；topologicalOrder 無環時回傳全部節點。
        if (topologicalOrder().size() != items.size())
            throw new IllegalArgumentException("工作圖依賴形成循環");
    }

    /**
     * 依賴邊的拓樸排序（Kahn 演算法）。有環時只回傳能排進去的部分（size &lt; items）；
     * {@link #validateDependencies()} 以此判斷有無循環。排序在入度相同時沿配置宣告順序，結果穩定。
     */
    public List<String> topologicalOrder() {
        Map<String, Integer> indegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        for (String id : items.keySet()) { indegree.put(id, 0); dependents.put(id, new ArrayList<>()); }
        for (WorkItem item : items.values())
            for (String dependency : item.dependsOn()) {
                indegree.merge(item.id(), 1, Integer::sum);
                dependents.get(dependency).add(item.id());
            }
        Deque<String> queue = new ArrayDeque<>();
        indegree.forEach((id, degree) -> { if (degree == 0) queue.add(id); });
        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String id = queue.poll();
            order.add(id);
            for (String dependent : dependents.get(id))
                if (indegree.merge(dependent, -1, Integer::sum) == 0) queue.add(dependent);
        }
        return order;
    }

    /**
     * 已完成 {@code completed} 的這些工作項後，哪些工作項的依賴全部滿足、現在可以開始（排除已完成的）。
     *
     * <p>依賴滿足是派工的<b>必要非充分</b>條件：是否真的派工還要看控制流是否到達該項。
     * 例如分流節點的 {@code requires} 為空，依賴上永遠 ready，但只有其他節點受阻時控制流才進入它。
     * 未來的排程器（A2）會把 readiness 與控制流可達性結合，本方法只回答依賴面。</p>
     */
    public Set<String> readyItems(Set<String> completed) {
        Set<String> ready = new LinkedHashSet<>();
        for (WorkItem item : items.values())
            if (!completed.contains(item.id()) && completed.containsAll(item.dependsOn())) ready.add(item.id());
        return ready;
    }

    /** 某個工作項此刻是否可以開始（依賴全部在 {@code completed} 中、且自己尚未完成）。 */
    public boolean isReady(String id, Set<String> completed) {
        WorkItem item = items.get(id);
        return item != null && !completed.contains(id) && completed.containsAll(item.dependsOn());
    }

    /** 直接依賴 {@code id} 的工作項（反向依賴邊）；供排程器在某項完成時找出可能因此解鎖的後續項。 */
    public Set<String> dependents(String id) {
        Set<String> result = new LinkedHashSet<>();
        for (WorkItem item : items.values())
            if (item.dependsOn().contains(id)) result.add(item.id());
        return result;
    }

    /** 只取目前工作項的祖先，含間接依賴。獨立分支不會互相阻擋。 */
    public List<String> prerequisites(String id) {
        List<String> order = topologicalOrder();
        Set<String> needed = new HashSet<>(items.get(id).dependsOn());
        for (String candidate : order.reversed())
            if (needed.contains(candidate)) needed.addAll(items.get(candidate).dependsOn());
        return order.stream().filter(needed::contains).toList();
    }

    public WorkItem item(String id) { return items.get(id); }
}
