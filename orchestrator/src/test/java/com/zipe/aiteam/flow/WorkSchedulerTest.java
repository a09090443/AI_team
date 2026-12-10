package com.zipe.aiteam.flow;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 排程器是讓工作圖日後能安全驅動的前提：必須先證明它對既有配置的判斷與現行單節點流程一致。
 * 這裡驗證（1）三份真實配置的 next 鏈皆拓樸尊重 dependsOn；（2）循序順序終止於 approval；
 * （3）nextSequential 逐步重現線性配置的單節點推進；（4）受阻／退回狀態時 nextSequential 讓位給現行驅動。
 */
class WorkSchedulerTest {

    @TempDir Path tmp;

    private WorkGraph load(String file) throws Exception {
        Path repo = tmp.resolve(file.replace('/', '_'));
        Files.createDirectories(repo.resolve(".git"));
        Snapshot snapshot = TeamCatalog.load(Path.of(file), key -> repo.toString());
        return WorkGraph.fromDefinition(snapshot.definition());
    }

    @Test void everySampleConfigSequentialChainRespectsDependencies() throws Exception {
        // 排程器可安全循序驅動的前提：手寫的 next 鏈不違反宣告的 requires。
        for (String file : List.of("teams/node-web.json", "teams/maven-library.json", "teams/gradle-fullstack.json")) {
            WorkGraph graph = load(file);
            assertThat(WorkScheduler.respectsDependencies(graph)).as("%s 的 next 鏈應拓樸尊重 dependsOn", file).isTrue();
            // 循序順序以 approval 收尾（APPROVAL 沒有 next）。
            List<String> order = WorkScheduler.sequentialOrder(graph);
            assertThat(order).doesNotHaveDuplicates();
            assertThat(graph.item(order.getLast()).kind()).isEqualTo(Kind.APPROVAL);
        }
    }

    @Test void nodeWebSequentialOrderMatchesConfiguredChain() throws Exception {
        WorkGraph graph = load("teams/node-web.json");
        assertThat(WorkScheduler.sequentialOrder(graph))
                .containsExactly("intake", "plan", "implementation", "frontend", "verification", "review", "approval");
    }

    @Test void mavenLibrarySequentialOrderMatchesConfiguredChain() throws Exception {
        WorkGraph graph = load("teams/maven-library.json");
        assertThat(WorkScheduler.sequentialOrder(graph))
                .containsExactly("intake", "design", "plan", "implementation", "verification", "review", "approval");
    }

    @Test void nextSequentialReproducesSingleNodeProgression() throws Exception {
        // 從空集合逐步取 nextSequential，應完全重現線性配置的單節點推進順序（與現行驅動一致、每步至多一項）。
        WorkGraph graph = load("teams/node-web.json");
        List<String> expected = WorkScheduler.sequentialOrder(graph);
        Set<String> completed = new LinkedHashSet<>();
        List<String> walked = new ArrayList<>();
        Optional<String> next;
        while ((next = WorkScheduler.nextSequential(graph, completed)).isPresent()) {
            walked.add(next.get());
            completed.add(next.get());
        }
        assertThat(walked).isEqualTo(expected);
        assertThat(WorkScheduler.nextSequential(graph, completed)).isEmpty(); // 全部完成後沒有下一步
    }

    @Test void nextSequentialDefersWhenDependencyNotYetSatisfied() {
        // 若循序鏈的下一項依賴尚未滿足（代表受阻／退回等非 happy-path），排程器回 empty，交由現行驅動處理。
        Map<String, Node> nodes = new LinkedHashMap<>();
        nodes.put("a", new Node(Kind.AGENT, "r", "s.json", Scope.READ_ONLY, Gate.REPORT, false,
                List.of(), null, "b", "human", Map.of(), List.of(), 3, 900, 40, null));
        nodes.put("b", new Node(Kind.AGENT, "r", "s.json", Scope.READ_ONLY, Gate.REPORT, false,
                List.of(), null, "end", "human", Map.of(), List.of("c"), 3, 900, 40, null));
        nodes.put("c", new Node(Kind.AGENT, "r", "s.json", Scope.READ_ONLY, Gate.REPORT, false,
                List.of(), null, "end", "human", Map.of(), List.of(), 3, 900, 40, null));
        WorkGraph g = WorkGraph.fromDefinition(new TeamDefinition(2, "t", null, null, "a", 24, nodes));
        // a 完成後，循序鏈下一項是 b，但 b 依賴 c（不在 a→b 的前向鏈上、尚未完成）→ 讓位。
        assertThat(WorkScheduler.nextSequential(g, Set.of("a"))).isEmpty();
    }
}
