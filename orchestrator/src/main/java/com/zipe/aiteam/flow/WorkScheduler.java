package com.zipe.aiteam.flow;

import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 排程只決定順序、必要輸入與合法目的地。收據的有效性仍由各閘門驗證。 */
public final class WorkScheduler {
    private WorkScheduler() {}

    record Inputs(List<String> required, boolean planned) {}

    static Inputs inputs(FlowRun flow, Node node) {
        return inputs(flow, flow.node, node);
    }

    static Inputs inputs(FlowRun flow, String id, Node node) {
        WorkGraph graph = flow.workGraphInstantiated && flow.workPlan != null
                ? DynamicPlan.toWorkGraph(flow.workPlan) : null;
        boolean planned = graph != null && graph.item(id) != null;
        Set<String> required = new LinkedHashSet<>();
        if (planned) required.addAll(graph.prerequisites(id));
        if (node.requires() != null) required.addAll(node.requires());
        return new Inputs(List.copyOf(required), planned);
    }

    record Route(String destination, boolean selected, boolean confirmRequirements, String deployment) {}

    static Route route(FlowRun flow, Node node, JsonNode report) {
        String choice = report.path("route").asText("");
        if (choice.isBlank()) {
            String deploy = IssueTracker.deferredDeploy(flow, node, report);
            String next = SandboxE2e.documentRoute(flow).filter(id -> id.equals(node.next()) && node.gate() == Gate.IMPLEMENTATION)
                    .map(id -> flow.snapshot.definition().nodes().get(id).next()).orElse(node.next());
            return new Route(deploy == null ? next : deploy, false, false, deploy);
        }
        String confirmation = IssueTracker.systemRequirementsRoute(flow, node, choice);
        if (confirmation != null) return new Route(confirmation, false, true, null);
        if (node.routes() == null || !node.routes().containsKey(choice))
            throw new IllegalStateException("報告選擇未配置的 route，拒絕派工：" + choice);
        return new Route(node.routes().get(choice), true, false, null);
    }

    /** 自主分流限快照已配置的受阻出口。舊快照仍由具寫入能力的實作節點處理。 */
    record FailureRoute(String target, String observation) {}

    static FailureRoute failureTarget(FlowRun flow, Node node) {
        var definition = flow.snapshot.definition();
        Node handler = node.blocked() == null ? null : definition.nodes().get(node.blocked());
        if (AutonomousResolution.enabled(definition) && handler != null && handler.kind() == Kind.AGENT
                && handler.gate() == Gate.REPORT && handler.routes() != null && !handler.routes().isEmpty()
                && !node.blocked().equals(flow.node)) return new FailureRoute(node.blocked(), BranchRetirement.AGENT);
        String target = FlowEngine.implementationOwner(flow, node);
        return new FailureRoute(target, target == null ? BranchRetirement.UNAVAILABLE : BranchRetirement.LEGACY);
    }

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
