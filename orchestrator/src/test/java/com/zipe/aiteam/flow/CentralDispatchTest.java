package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

class CentralDispatchTest {
    @TempDir Path tmp;
    final ObjectMapper json = new ObjectMapper();
    FlowRun flow;
    @BeforeEach void setup() throws Exception { flow = configured("teams/node-web.json"); }

    FlowRun configured(String file) throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        Snapshot snapshot = TeamCatalog.load(Path.of(file), key -> tmp.resolve("repo").toString());
        ObjectNode def = json.valueToTree(snapshot.definition());
        enable(def);
        TeamDefinition d = json.treeToValue(def, TeamDefinition.class);
        TeamCatalog.validate(d);
        FlowRun f = new FlowRun(new Snapshot("central", d, snapshot.repository(), snapshot.assets()));
        f.node = "triage"; f.baselineRevision = "baseline";
        f.receipts.put("intake", json.readTree("{\"summary\":\"使用者目的\",\"requirements\":[{\"id\":\"R1\",\"acceptance_items\":[{\"id\":\"R1-A1\",\"criterion\":\"實際送達\"}]}]}"));
        return f;
    }

    static void enable(ObjectNode def) {
        def.putObject("coordination").put("dispatcher", "triage");
        ObjectNode routes = (ObjectNode) def.path("nodes").path("triage").path("routes");
        String role = def.path("nodes").path("triage").path("role").asText();
        def.path("nodes").fields().forEachRemaining(e -> {
            if ("AGENT".equals(e.getValue().path("kind").asText()) && !role.equals(e.getValue().path("role").asText())) routes.put(e.getKey(), e.getKey());
        });
    }

    ObjectNode report(String target) throws Exception {
        ObjectNode report = json.createObjectNode().put("route", target);
        ObjectNode o = report.putObject("work_order").put("node", target)
                .put("role", flow.snapshot.definition().nodes().get(target).role()).put("objective", "補原始失敗證據並重驗")
                .put("reason", "既有寫入角色可處理").put("rework", "上輪只有自陳，本輪補命令與輸出");
        o.putArray("acceptance_ids").add("R1-A1"); o.putArray("deliverables").add("原始輸出及還原證據");
        o.putArray("completion_criteria").add("正常版成功、反例失敗");
        return report;
    }

    @ParameterizedTest @ValueSource(strings = {"teams/node-web.json", "teams/maven-library.json"})
    void coordinatorPolicyWorksAcrossProjectTypes(String file) throws Exception {
        flow = configured(file);
        var order = CentralDispatch.parse(flow, flow.snapshot.definition().nodes().get("triage"), "implementation", report("implementation"));
        CentralDispatch.save(flow, order, "head1");
        flow.node = "implementation";
        assertThat(CentralDispatch.valid(flow, flow.snapshot.definition().nodes().get(flow.node), "head1")).isTrue();
        assertThat(CentralDispatch.valid(flow, flow.snapshot.definition().nodes().get(flow.node), "head2")).isFalse();
        flow.baselineRevision = "changed";
        assertThat(CentralDispatch.valid(flow, flow.snapshot.definition().nodes().get(flow.node), "head1")).isFalse();
    }

    @ParameterizedTest @ValueSource(strings={"teams/node-web.json","teams/maven-library.json"})
    void coordinatorCannotRepeatFailedWorkWithCosmeticChanges(String file) throws Exception {
        flow=configured(file);
        flow.executionRecovery=true;
        var source=flow.snapshot.definition().nodes().get("triage");
        var request=report("implementation");
        var job=AgentDispatch.choose(flow,source,"implementation",request);
        AgentDispatch.save(flow,job);
        CentralDispatch.save(flow,CentralDispatch.parse(flow,source,job.node(),request),"v1");
        flow.node=job.node();
        flow.attemptHeads.put(flow.node,"v1");
        flow.blockedFindings.put(flow.node,json.createObjectNode().put("summary","失敗"));
        ContractRecovery.rememberMethod(flow,line->{});
        flow.node="triage";
        var order=(ObjectNode)request.path("work_order");
        order.put("objective","更新描述").put("reason","換個理由");
        assertThatThrownBy(()->AgentDispatch.choose(flow,source,job.node(),request,"v1"))
                .hasMessageContaining("已受阻方法");
        assertThat(AgentDispatch.choose(flow,source,job.node(),request,"v2")).isNotNull();
        order.put("rework","查明不同啟動參數後，以隔離環境重驗");
        assertThat(AgentDispatch.choose(flow,source,job.node(),request,"v1")).isNotNull();
        assertThat(flow.assignmentHistory).hasSize(1);
    }

    @Test void workersCannotDispatchOrDirectlyConsultOrClassifyIssues() throws Exception {
        var worker = flow.snapshot.definition().nodes().get("implementation");
        assertThatThrownBy(() -> CentralDispatch.parse(flow, worker, "implementation", report("implementation"))).hasMessageContaining("只有總協調");
        for (String key : List.of("route", "handoff", "consult", "issue_updates")) {
            var forged = json.createObjectNode();
            if (key.equals("route")) forged.put(key, "verification"); else forged.putArray(key).add("force");
            assertThat(CentralDispatch.controlViolation(flow, worker, forged)).contains(key);
        }
    }

    @Test void aWorkOrderExpiresWhenSupplementOrRequiredEvidenceChanges() throws Exception {
        var source = flow.snapshot.definition().nodes().get("triage");
        CentralDispatch.save(flow, CentralDispatch.parse(flow, source, "implementation", report("implementation")), "head");
        flow.node = "implementation";
        var node = flow.snapshot.definition().nodes().get(flow.node);
        assertThat(CentralDispatch.valid(flow, node, "head")).isTrue();
        flow.supplements++;
        assertThat(CentralDispatch.valid(flow, node, "head")).isFalse();
        flow.supplements--;
        flow.receipts.put(node.requires().getFirst(), json.readTree("{\"summary\":\"new evidence\"}"));
        assertThat(CentralDispatch.valid(flow, node, "head")).isFalse();
    }

    @Test void centralRoleCannotBeAProductWriterOrReassignedByAnUpstreamAgent() throws Exception {
        ObjectNode def = json.valueToTree(flow.snapshot.definition());
        String coordinator = CentralDispatch.role(flow.snapshot.definition());
        ((ObjectNode) def.path("nodes").path("triage")).putArray("candidateRoles").add(coordinator).add("builder");
        var changed = json.treeToValue(def, TeamDefinition.class);
        assertThatThrownBy(() -> CentralDispatch.validate(changed)).hasMessageContaining("不可改派");
        ((ObjectNode) def.path("nodes").path("triage")).remove("candidateRoles");
        ((ObjectNode) def.path("nodes").path("implementation")).put("role", coordinator);
        var writer = json.treeToValue(def, TeamDefinition.class);
        assertThatThrownBy(() -> CentralDispatch.validate(writer)).hasMessageContaining("總控不能兼任");
    }

    @Test void aLocalCapabilityGapCannotCreateADecisionBeforeTheCoordinatorSeesIt() throws Exception {
        var worker = flow.snapshot.definition().nodes().get("verification");
        var report = json.readTree("{\"issue_updates\":[{\"id\":\"I1\",\"scope\":\"DECISION\",\"description\":\"本角色不能暫改產品\"}]}");
        assertThat(CentralDispatch.controlViolation(flow, worker, report)).isNotNull();
        assertThat(flow.issueInventory).isEmpty();
    }

    @Test void workOrderMustBindAuthorizedTargetRoleAndAcceptance() throws Exception {
        var source = flow.snapshot.definition().nodes().get("triage");
        var report = report("implementation");
        ((ObjectNode) report.path("work_order")).put("role", "security_auditor");
        var wrongRole = report;
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, "implementation", wrongRole)).hasMessageContaining("未獲");
        report = report("implementation");
        ((ObjectNode) report.path("work_order")).putArray("acceptance_ids").add("unknown");
        var unknown = report;
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, "implementation", unknown)).hasMessageContaining("未知");
    }

    @Test void workOrderCannotGrantToolsOrOmitEvidenceAndReworkInstructions() throws Exception {
        var source = flow.snapshot.definition().nodes().get("triage");
        var packet = report("implementation");
        ((ObjectNode) packet.path("work_order")).putArray("tools").add("Write");
        var grants = packet;
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, "implementation", grants)).hasMessageContaining("欄位不符");
        packet = report("implementation");
        ((ObjectNode) packet.path("work_order")).put("rework", "");
        var missing = packet;
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, "implementation", missing)).hasMessageContaining("rework");
    }

    @ParameterizedTest @ValueSource(strings = {"teams/node-web.json", "teams/maven-library.json"})
    void blockedPlanReworkRequiresAnAuthorizedVerificationEntry(String file) throws Exception {
        flow = configured(file);
        var definition = flow.snapshot.definition();
        String target = definition.nodes().entrySet().stream().filter(e -> e.getValue().gate() == Gate.TEST_PLAN)
                .findFirst().orElseThrow().getKey();
        var source = definition.nodes().get("triage");
        flow.blockedFindings.put(target, json.createObjectNode().put("status", "BLOCKED"));
        var packet = report(target);
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, target, packet)).hasMessageContaining("須列出");
        var ids = ((ObjectNode) packet.path("work_order")).putArray("operation_ids");
        ids.add("Bash(mvn *)");
        assertThatThrownBy(() -> CentralDispatch.parse(flow, source, target, packet)).hasMessageContaining("未授權", "Bash(mvn *)");
        ids.removeAll().add("project-verification:1");
        assertThat(CentralDispatch.parse(flow, source, target, packet).rework()).contains("project-verification:1");
    }

    @Test void dynamicPlannerSeesActualTemplateOperationsBeforeApproval() throws Exception {
        var snapshot = TeamCatalog.load(Path.of("teams/node-web-dynamic.json"), key -> tmp.resolve("repo").toString());
        var dynamic = new FlowRun(snapshot);
        dynamic.node = snapshot.definition().project().dynamicPlan().planner();
        assertThat(DynamicPlan.plannerNotice(dynamic, snapshot.definition().nodes().get(dynamic.node)))
                .contains("verify-tmpl", "npm-test 工作目錄=. argv=[npm, test]", "npm-build 工作目錄=. argv=[npm, run, build]");
    }

    @Test void protectedSegmentDerivesRestrictedOrderAndPrimaryStartsAtTheAuditedHead() throws Exception {
        var definition = (ObjectNode) json.valueToTree(flow.snapshot.definition());
        var nodes = (ObjectNode) definition.path("nodes");
        ((ObjectNode) nodes.path("implementation")).putObject("protectedPathFallback").put("role", "delegate")
                .putArray("paths").add(".claude/rules/**");
        var roles = (ObjectNode) definition.path("roles");
        roles.set("delegate", ((ObjectNode) roles.path("builder")).deepCopy().put("runtime", "codex"));
        var changed = json.treeToValue(definition, TeamDefinition.class);
        flow.snapshot = new Snapshot("split", changed, flow.snapshot.repository(), flow.snapshot.assets());
        String file = ".claude/rules/task.md";
        flow.receipts.put("plan", json.createObjectNode().set("protected_path_changes", json.createArrayNode().add(file)));
        var primary = changed.nodes().get("implementation");
        var delegate = primary.withRole("delegate");
        CentralDispatch.save(flow, CentralDispatch.parse(flow, changed.nodes().get("triage"), "implementation", report("implementation")), "before");
        flow.node = "implementation";
        flow.beforeHead = "before";
        flow.dispatchSegment = new CentralDispatch.Segment("delegate", "before", List.of(file));
        assertThat(CentralDispatch.executionOrder(flow, delegate).role()).isEqualTo("delegate");
        assertThat(CentralDispatch.executionOrder(flow, delegate).acceptanceIds()).isEmpty();
        assertThat(WorkBrief.notice(flow, delegate)).contains(file, "LIMITED");
        flow.dispatchSegment = new CentralDispatch.Segment("delegate", "before", List.of(".claude/rules/unplanned.md"));
        assertThat(CentralDispatch.executionOrder(flow, delegate)).isNull();
        flow.dispatchSegment = new CentralDispatch.Segment("builder", "audited-commit", List.of());
        assertThat(CentralDispatch.executionOrder(flow, primary).head()).isEqualTo("audited-commit");
        assertThat(flow.workOrders.get(flow.node).head()).isEqualTo("before");
    }

    @Test void workerSchemaHasNoDispatchAuthorityAndOnlyCoordinatorOffersConsultations() throws Exception {
        var n = flow.snapshot.definition().nodes().get("implementation");
        String base = "{\"type\":\"object\",\"properties\":{\"route\":{\"type\":\"string\"},\"summary\":{\"type\":\"string\"}},\"required\":[\"route\",\"summary\"]}";
        JsonNode schema = json.readTree(CentralDispatch.schema(base, flow, n));
        assertThat(schema.path("properties").has("route")).isFalse();
        assertThat(schema.path("required").toString()).doesNotContain("route");
        assertThat(AgentDispatch.offers(flow, n)).isFalse();
        assertThat(Consultation.offers(flow, n)).isFalse();
        assertThat(json.readTree(CentralDispatch.schema(base, flow, flow.snapshot.definition().nodes().get("triage")))
                .path("properties").has("work_order")).isTrue();
    }

    @Test void roleAndNodeNamesAreConfigurationNotJavaConstants() throws Exception {
        ObjectNode def = json.valueToTree(flow.snapshot.definition());
        var nodes = (ObjectNode) def.path("nodes"); var old = nodes.remove("triage"); nodes.set("dispatcher2", old);
        def.path("nodes").forEach(n -> { if ("triage".equals(n.path("blocked").asText())) ((ObjectNode) n).put("blocked", "dispatcher2"); });
        ((ObjectNode) def.path("coordination")).put("dispatcher", "dispatcher2");
        var changed = json.treeToValue(def, TeamDefinition.class);
        TeamCatalog.validate(changed);
    }

    @Test void noPolicyKeepsLegacySchemaAndSerialization() throws Exception {
        var loaded = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("repo").toString());
        FlowRun legacy = new FlowRun(loaded);
        assertThat(CentralDispatch.enabled(legacy)).isFalse();
        assertThat(json.writeValueAsString(legacy)).doesNotContain("workOrders", "pendingDispatch", "coordination");
        assertThat(CentralDispatch.schema("old", legacy, loaded.definition().nodes().get("plan"))).isEqualTo("old");
    }

    @Test void currentWorkItemGoalIsExplicitEvenWithoutThePlannerReportInline() throws Exception {
        flow.node = "implementation";
        flow.workPlan = json.readTree("{\"final_goal\":\"最終使用者結果\",\"items\":[{\"id\":\"implementation\",\"role\":\"builder\",\"objective\":\"只修本工作項\",\"acceptance_ids\":[\"R1-A1\"]}]}");
        assertThat(WorkBrief.notice(flow, flow.snapshot.definition().nodes().get(flow.node)))
                .contains("最終使用者結果", "只修本工作項", "R1-A1", "實際送達", "input_reports");
        flow.node = "verification";
        assertThat(WorkBrief.notice(flow, flow.snapshot.definition().nodes().get(flow.node))).isEmpty();
    }
}
