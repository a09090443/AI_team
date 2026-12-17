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

    @Test void preflightChecksTheInstantiatedOperationAndEveryAcceptance() throws Exception {
        var loaded = TeamCatalog.load(Path.of("teams/node-web-dynamic.json"), key -> tmp.resolve("repo").toString());
        var raw = mapper.valueToTree(loaded.definition());
        var project = (com.fasterxml.jackson.databind.node.ObjectNode) raw.path("project");
        project.putObject("autonomy").put("autonomousResolution", true);
        var d = mapper.treeToValue(raw, TeamDefinition.class);
        var plan = mapper.readTree("""
            {"final_goal":"交付","items":[
              {"id":"wp","role":"tester","template":"plan-tmpl","objective":"計畫","depends_on":[],"acceptance_ids":["AC1"]},
              {"id":"wi","role":"builder","template":"impl-tmpl","objective":"實作","depends_on":["wp"],"acceptance_ids":["AC1"]},
              {"id":"wv","role":"tester","template":"verify-tmpl","objective":"驗收","depends_on":["wp","wi"],"acceptance_ids":["AC1"]},
              {"id":"wr","role":"security_auditor","template":"review-tmpl","objective":"審查","depends_on":["wv"],"acceptance_ids":["AC1"]}
            ],"preflight":[{"acceptance_id":"AC1","item":"wv","operation":"npm-test","method":"read CI","fallback":"consult"}]}
            """);
        var graph = DynamicPlan.instantiate(d, d.project().dynamicPlan().templates(), plan, "intake", "triage", "approval");
        AutonomousResolution.validatePlan(graph, plan);
        var check = (com.fasterxml.jackson.databind.node.ObjectNode) plan.path("preflight").get(0);
        check.put("operation","unregistered");
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("無此授權操作");
        check.put("operation","");
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("限寫");
        check.put("item","wi");
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("審查");
        check.put("item","wr");
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("不符");
        check.put("acceptance_id","AC2");
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("不符");
        ((com.fasterxml.jackson.databind.node.ArrayNode) plan.path("preflight")).removeAll();
        assertThatThrownBy(() -> AutonomousResolution.validatePlan(graph, plan)).hasMessageContaining("AC1");
    }

    @Test void invalidCrossRoleChecksGetOneSeparateRepairBeforeEscalation() throws Exception {
        for (String name : List.of("node-web", "maven-library")) {
            var snapshot = TeamCatalog.load(Path.of("teams/" + name + ".json"), key -> tmp.resolve("repo").toString());
            var tree = mapper.valueToTree(snapshot).deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
            var flow = new FlowRun();
            flow.snapshot = mapper.treeToValue(tree,TeamDefinition.Snapshot.class);
            flow.node = "triage";
            var node = flow.snapshot.definition().nodes().get(flow.node);
            var schema = mapper.readTree(AutonomousResolution.schema(snapshot.assets().get(node.schema()),flow,node));
            var ids = schema.at("/properties/resolution/items/properties/resource_checks/items/properties/node/enum");
            assertThat(ids.toString()).contains("triage").doesNotContain("service, deploy");
            var report = mapper.readTree("""
                {"route":"human","resolution":[{"problem":"p","attempt":"a","alternative":"b","collaboration":"c",
                "evidence":"abc","owner_reason":"d","recommendation":"e","blocker":"POLICY",
                "resource_checks":[{"node":"service, deploy","operation":"","basis":"b","remaining":"r"}]}]}
                """);
            var receipt = new SystemOperationRunner.Receipt("abc","check",List.of(),".",1,"","","","");
            var receipts = List.of(receipt);
            assertThat(AutonomousResolution.assess(flow,node,report,null,receipts,()->{throw new AssertionError();}))
                    .isEqualTo(AutonomousResolution.Decision.RECONSIDER);
            assertThat(flow.systemRetries).containsOnlyKeys("triage#resolution-format");
            assertThat(com.zipe.aiteam.review.ResourcePolicy.retry(flow,report)).contains("resource_checks[0].node");
            flow = mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
            assertThat(AutonomousResolution.assess(flow,node,report,null,receipts)).isEqualTo(AutonomousResolution.Decision.EXHAUSTED);
            var check = (com.fasterxml.jackson.databind.node.ObjectNode)report.at("/resolution/0/resource_checks/0");
            check.put("node","triage").put("operation","unknown");
            assertThat(com.zipe.aiteam.review.ResourcePolicy.retry(flow,report)).contains("[0].operation");
            check.put("operation","");
            assertThat(AutonomousResolution.assess(flow,node,report,null,receipts,()->true)).isEqualTo(AutonomousResolution.Decision.RECONSIDER);
            assertThat(AutonomousResolution.assess(flow,node,report,null,receipts,()->false)).isEqualTo(AutonomousResolution.Decision.EVIDENCED);
        }
    }

    @Test void escalationChecksRealEvidenceAndKeepsLegacySchemas() throws Exception {
        for (String name : List.of("node-web", "maven-library")) {
            var snapshot = TeamCatalog.load(Path.of("teams/" + name + ".json"), key -> tmp.resolve("repo").toString());
            FlowRun flow = new FlowRun();
            flow.snapshot = snapshot;
            flow.node = "triage";
            var node = snapshot.definition().nodes().get(flow.node);
            var report = mapper.readTree("""
                {"route":"human","resolution":[{"problem":"p","attempt":"a","alternative":"b","collaboration":"c",
                "evidence":"abc","owner_reason":"d","recommendation":"e"}]}
                """);
            String original = snapshot.assets().get(node.schema());
            var legacy = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(snapshot.definition());
            legacy.withObject("/project/autonomy").remove("autonomousResolution");
            flow.snapshot = new TeamDefinition.Snapshot("legacy", mapper.treeToValue(legacy, TeamDefinition.class), snapshot.repository(), snapshot.assets());
            assertThat(AutonomousResolution.schema(original, flow, node)).isEqualTo(original);
            assertThat(AutonomousResolution.assess(flow,node,report,null,List.of())).isEqualTo(AutonomousResolution.Decision.CONTINUE);
            flow.snapshot = snapshot;
            assertThat(AutonomousResolution.schema(original, flow, node)).contains("resolution");
            var receipt = new SystemOperationRunner.Receipt("abc","check",List.of(),".",1,"","","","");
            assertThat(AutonomousResolution.assess(flow,node,report,null,List.of(receipt))).isEqualTo(AutonomousResolution.Decision.EVIDENCED);
            var drift = mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
            assertThat(AutonomousResolution.assess(drift,node,report,null,List.of(receipt), () -> true))
                    .isEqualTo(AutonomousResolution.Decision.RECONSIDER);
            assertThat(AutonomousResolution.assess(drift,node,report,null,List.of(receipt), () -> true))
                    .isEqualTo(AutonomousResolution.Decision.EXHAUSTED);
            assertThat(AutonomousResolution.assess(flow,node,report,null,List.of())).isEqualTo(AutonomousResolution.Decision.RECONSIDER);
            var restored = mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
            assertThat(AutonomousResolution.assess(restored,node,report,null,List.of())).isEqualTo(AutonomousResolution.Decision.EXHAUSTED);
        }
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

    @Test void optionalWorkOutputsAreBoundedAndOlderPlansStillWork() throws Exception {
        var p = (com.fasterxml.jackson.databind.node.ObjectNode) plan("""
            {"final_goal":"g","items":[{"id":"w1","role":"builder","objective":"o",
              "depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}]}""");
        assertThat(DynamicPlan.reason(p, definition, baseline)).isNull();
        var item = (com.fasterxml.jackson.databind.node.ObjectNode) p.path("items").get(0);
        item.putArray("deliverables").add("可重驗的成果");
        item.putArray("completion_criteria").add("原始證據符合 AC1 至 AC3");
        assertThat(DynamicPlan.reason(p, definition, baseline)).isNull();
        assertThat(WorkBrief.outputs(item, "deliverables")).containsExactly("可重驗的成果");
        item.putArray("completion_criteria").add(" ");
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("completion_criteria");
        item.putArray("completion_criteria").add("x".repeat(501));
        assertThat(DynamicPlan.reason(p, definition, baseline)).contains("completion_criteria");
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

    @Test void bundledDynamicPlanConfigLoadsAndValidates() throws Exception {
        // 內附的 dynamicPlan 示範配置必須能通過 TeamCatalog.load（含完整 validate）與資產讀取，證明資產真實可用。
        java.nio.file.Path repo = tmp.resolve("dynrepo");
        Files.createDirectories(repo.resolve(".git"));
        var snapshot = TeamCatalog.load(Path.of("teams/node-web-dynamic.json"), key -> repo.toString());
        var def = snapshot.definition();
        assertThat(DynamicPlan.enabled(def)).isTrue();
        var policy = def.project().dynamicPlan();
        assertThat(policy.planner()).isEqualTo("planner");
        assertThat(policy.templates().keySet()).contains("plan-tmpl", "impl-tmpl", "verify-tmpl", "review-tmpl");
        assertThat(policy.observeDriftBudget()).isEqualTo(2);
        assertThat(snapshot.assets()).containsKey("schemas/work-plan.json").containsKey("prompts/planner.md");

        // 端到端：用這份配置的範本跑一個計畫，instantiate 後須通過完整 validate（證明範本真能組成合法流程）。
        JsonNode base = mapper.readTree("{\"requirements\":[{\"id\":\"R1\",\"acceptance_items\":[{\"id\":\"AC1\"}]}]}");
        JsonNode plan = mapper.readTree("""
            {"final_goal":"交付","items":[
              {"id":"wp","role":"tester","template":"plan-tmpl","objective":"計畫","depends_on":[],"acceptance_ids":["AC1"]},
              {"id":"wi","role":"builder","template":"impl-tmpl","objective":"實作","depends_on":["wp"],"acceptance_ids":["AC1"]},
              {"id":"wv","role":"tester","template":"verify-tmpl","objective":"驗收","depends_on":["wp","wi"],"acceptance_ids":["AC1"]},
              {"id":"wr","role":"security_auditor","template":"review-tmpl","objective":"審查","depends_on":["wv"],"acceptance_ids":["AC1"]}
            ]}""");
        assertThat(DynamicPlan.reason(plan, def, base)).isNull();
        assertThat(DynamicPlan.templateReason(plan, def, policy.templates())).isNull();
        var regenerated = DynamicPlan.instantiate(def, policy.templates(), plan, "intake", "triage", "approval");
        TeamCatalog.validate(regenerated); // 不合法會丟例外 → 測試失敗
        assertThat(regenerated.nodes().keySet()).contains("wp", "wi", "wv", "wr");
        assertThat(regenerated.project().dynamicPlan()).isNull(); // 重生後已清空
    }

    @Test void rejectsEmptyItemsAndMissingGoal() throws Exception {
        assertThat(DynamicPlan.reason(plan("{\"final_goal\":\"g\",\"items\":[]}"), definition, baseline)).contains("缺少 items");
        assertThat(DynamicPlan.reason(plan("{\"items\":[{\"id\":\"w1\",\"role\":\"builder\",\"objective\":\"o\",\"acceptance_ids\":[\"AC1\"]}]}"),
                definition, baseline)).contains("final_goal");
    }
}
