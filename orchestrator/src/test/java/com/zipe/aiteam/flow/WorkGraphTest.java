package com.zipe.aiteam.flow;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 工作圖是把既有固定流程圖投影成「帶依賴的工作項集合」。核心主張：既有配置 = 退化的工作圖，
 * 且依賴邊（requires）保證無環、能以 readiness 遞進完成。這裡用手建的菱形依賴驗證平行偵測與圖演算法，
 * 再以三份真實內附配置驗證無損投影。
 */
class WorkGraphTest {

    /** 只給 fromDefinition 用的最小節點：fromDefinition 只讀 kind/role/gate/scope/workspace/requires/next/blocked/routes/candidateRoles。 */
    private static Node agent(String... requires) {
        return new Node(Kind.AGENT, "builder", "schemas/x.json", Scope.READ_ONLY, Gate.REPORT, false,
                List.of(), null, "end", "human", Map.of(), List.of(requires), 3, 900, 40, null);
    }
    private static Node approval(String... requires) {
        return new Node(Kind.APPROVAL, null, null, null, null, false,
                List.of(), null, null, null, null, List.of(requires), 1, 900, 1, null);
    }
    private static TeamDefinition def(String entry, Map<String, Node> nodes) {
        return new TeamDefinition(2, "t", null, null, entry, 24, nodes);
    }

    @Test void projectsNodesOneToOneWithDependencyEdges() {
        WorkGraph graph = WorkGraph.fromDefinition(def("a", new LinkedHashMap<>(Map.of(
                "a", agent(), "b", agent("a"), "c", agent("a"), "d", agent("b", "c")))));
        assertThat(graph.entry()).isEqualTo("a");
        assertThat(graph.items().keySet()).containsExactlyInAnyOrder("a", "b", "c", "d");
        assertThat(graph.item("d").dependsOn()).containsExactlyInAnyOrder("b", "c");
        assertThat(graph.item("a").dependsOn()).isEmpty();
        // 投影時目標與驗收連結留空（planner 之後填）。
        assertThat(graph.item("a").objective()).isNull();
        assertThat(graph.item("a").acceptanceRefs()).isEmpty();
    }

    @Test void readinessExposesParallelBranches() {
        WorkGraph graph = WorkGraph.fromDefinition(def("a", new LinkedHashMap<>(Map.of(
                "a", agent(), "b", agent("a"), "c", agent("a"), "d", agent("b", "c")))));
        assertThat(graph.readyItems(Set.of())).containsExactly("a");
        // a 完成後 b、c 同時可開始：這就是依賴圖能平行的部分（第 4 點）。
        assertThat(graph.readyItems(Set.of("a"))).containsExactlyInAnyOrder("b", "c");
        assertThat(graph.readyItems(Set.of("a", "b"))).containsExactly("c");
        assertThat(graph.readyItems(Set.of("a", "b", "c"))).containsExactly("d");
        assertThat(graph.readyItems(Set.of("a", "b", "c", "d"))).isEmpty();
        assertThat(graph.isReady("d", Set.of("a", "b"))).isFalse();
        assertThat(graph.isReady("d", Set.of("a", "b", "c"))).isTrue();
    }

    @Test void dependentsAreReverseEdges() {
        WorkGraph graph = WorkGraph.fromDefinition(def("a", new LinkedHashMap<>(Map.of(
                "a", agent(), "b", agent("a"), "c", agent("a"), "d", agent("b", "c")))));
        assertThat(graph.dependents("a")).containsExactlyInAnyOrder("b", "c");
        assertThat(graph.dependents("d")).isEmpty();
    }

    @Test void topologicalOrderRespectsDependencies() {
        WorkGraph graph = WorkGraph.fromDefinition(def("a", new LinkedHashMap<>(Map.of(
                "a", agent(), "b", agent("a"), "c", agent("a"), "d", agent("b", "c")))));
        List<String> order = graph.topologicalOrder();
        assertThat(order).containsExactlyInAnyOrder("a", "b", "c", "d");
        assertThat(order.indexOf("a")).isLessThan(order.indexOf("b"));
        assertThat(order.indexOf("a")).isLessThan(order.indexOf("c"));
        assertThat(order.indexOf("b")).isLessThan(order.indexOf("d"));
        assertThat(order.indexOf("c")).isLessThan(order.indexOf("d"));
    }

    @Test void cyclicDependenciesAreRejected() {
        Map<String, Node> nodes = new LinkedHashMap<>();
        nodes.put("a", agent("b"));
        nodes.put("b", agent("a"));
        assertThatThrownBy(() -> WorkGraph.fromDefinition(def("a", nodes)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("循環");
    }

    @Test void missingEntryIsRejected() {
        assertThatThrownBy(() -> WorkGraph.fromDefinition(def("missing",
                new LinkedHashMap<>(Map.of("a", agent())))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("入口");
    }

    // --- 以三份真實內附配置驗證「既有配置 = 退化的工作圖」 ---

    @TempDir Path tmp;

    private WorkGraph load(String file) throws Exception {
        Path repo = tmp.resolve(file.replace('/', '_'));
        Files.createDirectories(repo.resolve(".git"));
        Snapshot snapshot = TeamCatalog.load(Path.of(file), key -> repo.toString());
        return WorkGraph.fromDefinition(snapshot.definition());
    }

    @Test void sampleConfigsProjectLosslesslyAndRunByReadiness() throws Exception {
        for (String file : List.of("teams/node-web.json", "teams/maven-library.json", "teams/gradle-fullstack.json")) {
            Snapshot snapshot = TeamCatalog.load(Path.of(file), key -> {
                try { Path repo = tmp.resolve(file.replace('/', '_')); Files.createDirectories(repo.resolve(".git")); return repo.toString(); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            TeamDefinition definition = snapshot.definition();
            WorkGraph graph = WorkGraph.fromDefinition(definition); // 不丟例外 = 依賴存在且無環

            // 每個節點都投影成一個工作項，入口一致。
            assertThat(graph.items().keySet()).isEqualTo(definition.nodes().keySet());
            assertThat(graph.entry()).isEqualTo(definition.entry());

            // 能以 readiness 從空集合逐步完成全部工作項：證明依賴圖可由 ready-set 排程器依序執行。
            Set<String> completed = new LinkedHashSet<>();
            int guard = 0;
            while (completed.size() < graph.items().size() && guard++ <= graph.items().size()) {
                Set<String> ready = graph.readyItems(completed);
                assertThat(ready).as("%s 尚未完成卻無可開始項，代表依賴卡死", file).isNotEmpty();
                completed.addAll(ready);
            }
            assertThat(completed).as("%s 的工作圖應能完全展開", file).isEqualTo(graph.items().keySet());
        }
    }

    @Test void nodeWebEntryAndFirstDependencyMatchConfig() throws Exception {
        WorkGraph graph = load("teams/node-web.json");
        assertThat(graph.entry()).isEqualTo("intake");
        // plan 依賴 intake：intake 完成前 plan 不可開始，完成後可開始。
        assertThat(graph.isReady("plan", Set.of())).isFalse();
        assertThat(graph.isReady("plan", Set.of("intake"))).isTrue();
        // approval 依賴全部實作／計畫／驗收／審查，缺一不可。
        assertThat(graph.item("approval").dependsOn())
                .contains("intake", "implementation", "plan", "verification", "review", "frontend");
    }
}
