package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/**
 * planner 動態拆解的輸出契約驗證（Phase B1）。planner 是模型、輸出不可信，所以結構必須被驗證：
 * ID 合法唯一、角色存在、依賴指向存在項且無環、驗收連結都存在於需求基準且完整覆蓋。
 */
class DynamicPlanTest {

    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path tmp;
    private TeamDefinition definition;
    private JsonNode baseline;

    @BeforeEach void setup() throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve(".git"));
        definition = TeamCatalog.load(Path.of("teams/node-web.json"), key -> repo.toString()).definition();
        // 需求基準：兩個需求、三個驗收項目。
        baseline = mapper.readTree("""
            {"requirements":[
              {"id":"R1","acceptance_items":[{"id":"AC1"},{"id":"AC2"}]},
              {"id":"R2","acceptance_items":[{"id":"AC3"}]}
            ]}""");
    }

    private JsonNode plan(String json) throws Exception { return mapper.readTree(json); }

    @Test void acceptsAWellFormedPlanAndProjectsToAMultiRootGraph() throws Exception {
        // builder 與 tester 兩個獨立根（都只認領驗收、互不依賴），再由一個 review 匯流。
        JsonNode p = plan("""
            {"final_goal":"交付登入功能並通過驗收",
             "items":[
               {"id":"w1","role":"builder","objective":"實作登入 API","depends_on":[],"acceptance_ids":["AC1","AC2"]},
               {"id":"w2","role":"tester","objective":"撰寫前端 E2E","depends_on":[],"acceptance_ids":["AC3"]},
               {"id":"w3","role":"security_auditor","objective":"審查","depends_on":["w1","w2"],"acceptance_ids":["AC1"]}
             ]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).isNull();

        WorkGraph graph = DynamicPlan.toWorkGraph(p);
        assertThat(graph.entry()).isNull(); // 多根動態圖沒有單一入口
        assertThat(graph.items().keySet()).containsExactlyInAnyOrder("w1", "w2", "w3");
        assertThat(graph.item("w1").objective()).isEqualTo("實作登入 API");
        assertThat(graph.item("w1").acceptanceRefs()).containsExactly("AC1", "AC2");
        // w1、w2 無依賴 → 一開始就同時可執行（平行根，第 4 點）。
        assertThat(graph.readyItems(Set.of())).containsExactlyInAnyOrder("w1", "w2");
        assertThat(graph.readyItems(Set.of("w1", "w2"))).containsExactly("w3");
    }

    @Test void rejectsIncompleteAcceptanceCoverage() throws Exception {
        JsonNode p = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":[],"acceptance_ids":["AC1","AC2"]}
             ]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("未覆蓋驗收項目", "AC3");
    }

    @Test void rejectsUnknownAcceptanceId() throws Exception {
        JsonNode p = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":[],"acceptance_ids":["AC1","AC2","AC3","AC9"]}
             ]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("未知或重複的驗收項目 ID");
    }

    @Test void rejectsUnknownRole() throws Exception {
        JsonNode p = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"nobody","objective":"o","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("不存在的角色");
    }

    @Test void rejectsDuplicateOrInvalidId() throws Exception {
        JsonNode dup = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":[],"acceptance_ids":["AC1","AC2"]},
               {"id":"w1","role":"tester","objective":"o","depends_on":[],"acceptance_ids":["AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(dup, definition, baseline)).contains("ID 無效或重複");
        JsonNode bad = plan("""
            {"final_goal":"g","items":[
               {"id":"AC-1.1","role":"builder","objective":"o","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(bad, definition, baseline)).contains("ID 無效或重複");
    }

    @Test void rejectsSelfDependencyAndCycles() throws Exception {
        JsonNode self = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":["w1"],"acceptance_ids":["AC1","AC2","AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(self, definition, baseline)).contains("自依賴");
        JsonNode cycle = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":["w2"],"acceptance_ids":["AC1"]},
               {"id":"w2","role":"tester","objective":"o","depends_on":["w1"],"acceptance_ids":["AC2","AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(cycle, definition, baseline)).contains("循環");
    }

    @Test void rejectsDependencyOnMissingItem() throws Exception {
        JsonNode p = plan("""
            {"final_goal":"g","items":[
               {"id":"w1","role":"builder","objective":"o","depends_on":["W9"],"acceptance_ids":["AC1","AC2","AC3"]}
             ]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("依賴不存在的 W9");
    }

    @Test void rejectsEmptyItemsAndMissingGoal() throws Exception {
        assertThat(DynamicPlan.reason(plan("{\"final_goal\":\"g\",\"items\":[]}"), definition, baseline)).contains("缺少 items");
        assertThat(DynamicPlan.reason(plan("{\"items\":[{\"id\":\"w1\",\"role\":\"builder\",\"objective\":\"o\",\"acceptance_ids\":[\"AC1\"]}]}"),
                definition, baseline)).contains("final_goal");
    }
}
