package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition;
import com.zipe.aiteam.flow.WorkGraph;
import com.zipe.aiteam.flow.WorkItem;
import com.zipe.aiteam.flow.WorkObserver;

import java.util.*;

/**
 * 把任務快照的配置投影成工作圖（{@link WorkGraph#fromDefinition}），狀態沿用 {@link WorkObserver#statuses}。
 * 靜態配置與 dynamicPlan 重生後的定義走同一條路，不分專案。
 */
public final class WorkGraphView {
    private WorkGraphView() {}

    public record GraphNode(String id, String kind, String role, String roleName, String runtime, String model, String gate, String scope,
                            String status, int visits, int maxVisits, boolean current, boolean hasReceipt, boolean blocked,
                            String objective, JsonNode workOrder) {}
    public record GraphEdge(String from, String to, String type, String label) {}
    public record Result(String revision, String entry, String current, String activeNode, String progress,
                         List<GraphNode> nodes, List<GraphEdge> edges, List<String> terminals, List<String> history, String warning) {}

    /** 目前快照的工作圖。 */
    public static Result current(FlowRun flow, JsonNode tree) {
        return build(flow.snapshot, flow, tree, true);
    }

    /** 歷次配置遷移／重生前的工作圖（只有結構，狀態以當時無法還原，一律 PENDING）。 */
    public static Result history(FlowRun flow, JsonNode tree, int index) {
        if (index < 0 || index >= flow.migrationHistory.size()) throw new IllegalArgumentException("沒有這個歷史版本");
        return build(flow.migrationHistory.get(index), flow, tree, false);
    }

    private static Result build(TeamDefinition.Snapshot snapshot, FlowRun flow, JsonNode tree, boolean live) {
        TeamDefinition definition = snapshot.definition();
        WorkGraph projected;
        String warning = null;
        try { projected = WorkGraph.fromDefinition(definition); }
        catch (IllegalArgumentException e) {
            // 依賴邊無效時仍畫出節點，只是不算 READY；監控頁不因此失敗。
            Map<String, WorkItem> items = new LinkedHashMap<>();
            definition.nodes().forEach((id, node) -> items.put(id, new WorkItem(id, node.kind(), node.role(), node.gate(), node.scope(),
                    node.workspace(), List.of(), node.next(), node.blocked(), node.routes(), node.candidateRoles(), null, List.of())));
            projected = new WorkGraph(definition.entry(), items);
            warning = "工作圖依賴無效：" + e.getMessage();
        }
        final WorkGraph graph = projected;
        Map<String, WorkObserver.Status> statuses = live ? WorkObserver.statuses(graph, flow) : Map.of();
        Map<String, String> objectives = objectives(tree);
        JsonNode orders = tree == null ? null : tree.path("workOrders");
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();
        Set<String> terminals = new LinkedHashSet<>();
        for (WorkItem item : graph.items().values()) {
            TeamDefinition.Node node = definition.nodes().get(item.id());
            TeamDefinition.Role role = item.role() == null ? null : definition.roles().get(item.role());
            JsonNode order = live && orders != null && orders.has(item.id()) ? orders.get(item.id()) : null;
            String objective = order != null && order.hasNonNull("objective") ? order.get("objective").asText() : objectives.get(item.id());
            nodes.add(new GraphNode(item.id(), name(item.kind()), item.role(), role == null ? null : role.name(),
                    role == null ? null : role.runtime(), role == null ? null : role.model(), name(item.gate()), name(item.scope()),
                    live ? statuses.getOrDefault(item.id(), WorkObserver.Status.PENDING).name() : WorkObserver.Status.PENDING.name(),
                    live ? flow.visits.getOrDefault(item.id(), 0) : 0, node == null ? 0 : node.maxVisits(),
                    live && item.id().equals(flow.node), live && flow.receipts.containsKey(item.id()),
                    live && flow.blockedFindings.containsKey(item.id()), objective, order));
            for (String dependency : item.dependsOn()) edges.add(new GraphEdge(dependency, item.id(), "depends", "依賴"));
            edge(edges, terminals, graph, item.id(), item.sequentialNext(), "next", "下一步");
            edge(edges, terminals, graph, item.id(), item.blocked(), "blocked", "受阻");
            if (item.routes() != null)
                new TreeMap<>(item.routes()).forEach((label, target) -> edge(edges, terminals, graph, item.id(), target, "route", label));
        }
        List<String> history = new ArrayList<>();
        for (TeamDefinition.Snapshot old : flow.migrationHistory) history.add(old.revision());
        return new Result(snapshot.revision(), definition.entry(), live ? flow.node : null, live ? flow.activeNode : null,
                live ? WorkObserver.progressLine(statuses) : null, nodes, edges, List.copyOf(terminals), history, warning);
    }

    private static void edge(List<GraphEdge> edges, Set<String> terminals, WorkGraph graph, String from, String to, String type, String label) {
        if (to == null || to.isBlank()) return;
        if (!graph.items().containsKey(to)) terminals.add(to);
        edges.add(new GraphEdge(from, to, type, label));
    }

    /** 已核准工作計畫裡各工作項的目標（重生後節點 ID 與工作項 ID 相同）。 */
    private static Map<String, String> objectives(JsonNode tree) {
        Map<String, String> result = new HashMap<>();
        if (tree == null) return result;
        for (JsonNode item : tree.path("workPlan").path("items"))
            if (item.hasNonNull("id") && item.hasNonNull("objective")) result.put(item.get("id").asText(), item.get("objective").asText());
        return result;
    }

    private static String name(Enum<?> value) { return value == null ? null : value.name(); }
}
