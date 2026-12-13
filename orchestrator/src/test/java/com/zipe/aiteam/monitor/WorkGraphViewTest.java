package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamCatalog;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 工作圖投影不分專案：每份內附配置都能畫出來，且每個節點都有狀態、每條邊都指向節點或終點。 */
class WorkGraphViewTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path tmp;

    @ParameterizedTest
    @ValueSource(strings = {"teams/node-web.json", "teams/maven-library.json", "teams/gradle-fullstack.json", "teams/node-web-dynamic.json"})
    void everyBundledTeamProjectsToADrawableGraph(String file) throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        var snapshot = TeamCatalog.load(Path.of(file), key -> tmp.resolve("repo").toString());
        var flow = new FlowRun(snapshot);
        var result = WorkGraphView.current(flow, JSON.valueToTree(flow));

        assertThat(result.warning()).isNull();
        assertThat(result.nodes()).hasSize(snapshot.definition().nodes().size())
                .allSatisfy(n -> assertThat(n.status()).isIn("PENDING", "READY", "RUNNING", "DONE", "BLOCKED"));
        var ids = result.nodes().stream().map(WorkGraphView.GraphNode::id).toList();
        assertThat(result.edges()).allSatisfy(e -> {
            assertThat(ids).contains(e.from());
            assertThat(ids.contains(e.to()) || result.terminals().contains(e.to())).as(e.toString()).isTrue();
        });
        assertThat(result.nodes().stream().filter(WorkGraphView.GraphNode::current)).hasSize(1);
    }
}
