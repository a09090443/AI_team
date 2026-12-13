package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 路線 1 的命脈（B2a）：把已核准的工作計畫實例化成一份全新 v2 定義，且必須通過既有 {@link TeamCatalog#validate}。
 * 若成立，重生快照後 runFlow 就能原封不動地驅動動態圖，動態圖也被同一套安全不變量守住。
 */
class DynamicPlanInstantiateTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static Node node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean ws,
                             List<String> writes, Map<String, String> routes) {
        return new Node(kind, role, schema, scope, gate, ws, writes, null, "x", "human", routes, List.of(), 3, 900, 40, null);
    }
    private static Role role(String name, String... tools) {
        return new Role(name, "claude-code", null, "prompts/x.md", null, null, List.of(tools));
    }

    private TeamDefinition base() {
        Map<String, Role> roles = new LinkedHashMap<>();
        roles.put("coordinator", role("PM", "Read", "Grep"));
        roles.put("builder", role("Backend", "Read", "Write", "Edit", "Bash(git *)"));
        roles.put("tester", role("QA", "Read", "Write", "Edit", "Bash(git *)"));
        roles.put("reviewer", role("Reviewer", "Read", "Grep"));
        Map<String, Node> nodes = new LinkedHashMap<>();
        nodes.put("intake", node(Kind.AGENT, "coordinator", "schemas/requirements.json", Scope.READ_ONLY,
                Gate.REQUIREMENTS, false, List.of(), new LinkedHashMap<>(Map.of("question", "end", "human", "human"))));
        nodes.put("triage", node(Kind.AGENT, "coordinator", "schemas/analysis.json", Scope.READ_ONLY,
                Gate.REPORT, false, List.of(), new LinkedHashMap<>(Map.of(
                        "implementation", "oldimpl", "verification", "oldverify", "plan", "oldplan",
                        "requirements", "intake", "human", "human"))));
        nodes.put("approval", new Node(Kind.APPROVAL, null, null, null, null, false, List.of(), null, null, null,
                null, List.of("intake"), 1, 1, 1, null));
        Project project = new Project("Dyn", "AI_TEAM_DYN_REPO", "main", "build", "test",
                List.of("src/**"), null, List.of("npm", "git"),
                new Verification(List.of(List.of("npm", "test")), 1800));
        return new TeamDefinition(2, "dyn", project, roles, "intake", 24, nodes);
    }

    private Map<String, Node> templates() {
        Map<String, Node> t = new LinkedHashMap<>();
        t.put("plan-tmpl", node(Kind.AGENT, "tester", "schemas/plan.json", Scope.READ_ONLY, Gate.TEST_PLAN, false, List.of(), null));
        t.put("impl-tmpl", node(Kind.AGENT, "builder", "schemas/implementation.json", Scope.WORKSPACE, Gate.IMPLEMENTATION, true, List.of(), null));
        t.put("verify-tmpl", node(Kind.AGENT, "tester", "schemas/verification.json", Scope.LIMITED, Gate.VERIFICATION, true, List.of("tests/**"), null));
        t.put("review-tmpl", node(Kind.AGENT, "reviewer", "schemas/review.json", Scope.READ_ONLY, Gate.REVIEW, true, List.of(), null));
        return t;
    }

    private JsonNode plan() throws Exception {
        return mapper.readTree("""
            {"final_goal":"交付登入功能",
             "items":[
               {"id":"wplan","role":"tester","template":"plan-tmpl","objective":"撰寫測試計畫","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]},
               {"id":"wimpl","role":"builder","template":"impl-tmpl","objective":"實作登入","depends_on":["wplan"],"acceptance_ids":["AC1"]},
               {"id":"wverify","role":"tester","template":"verify-tmpl","objective":"執行驗收","depends_on":["wplan","wimpl"],"acceptance_ids":["AC2"]},
               {"id":"wreview","role":"reviewer","template":"review-tmpl","objective":"獨立審查","depends_on":["wverify"],"acceptance_ids":["AC3"]}
             ]}""");
    }

    private final JsonNode baseline = mapper.readTree(
            "{\"requirements\":[{\"id\":\"R1\",\"acceptance_items\":[{\"id\":\"AC1\"},{\"id\":\"AC2\"},{\"id\":\"AC3\"}]}]}");

    DynamicPlanInstantiateTest() throws Exception {}

    @Test void approvedPlanInstantiatesIntoADefinitionThatPassesValidate() throws Exception {
        TeamDefinition b = base();
        JsonNode p = plan();
        assertThat(DynamicPlan.reason(p, b, baseline)).isNull();
        assertThat(DynamicPlan.templateReason(p, b, templates())).isNull();

        TeamDefinition def = DynamicPlan.instantiate(b, templates(), p, "intake", "triage", "approval");

        // 命脈：重生的定義必須通過既有的完整 v2 驗證（不丟例外）。
        assertThatCode(() -> TeamCatalog.validate(def)).doesNotThrowAnyException();

        // 工作項被實例化成帶正確 gate／角色的節點。
        assertThat(def.nodes().keySet()).contains("intake", "wplan", "wimpl", "wverify", "wreview", "triage", "approval");
        assertThat(def.nodes().get("wimpl").gate()).isEqualTo(Gate.IMPLEMENTATION);
        assertThat(def.nodes().get("wimpl").role()).isEqualTo("builder");
        assertThat(def.nodes().get("wimpl").scope()).isEqualTo(Scope.WORKSPACE);
        // 拓樸 next 鏈：intake→wplan→wimpl→wverify→wreview→approval。
        assertThat(def.nodes().get("intake").next()).isEqualTo("wplan");
        assertThat(def.nodes().get("wplan").next()).isEqualTo("wimpl");
        assertThat(def.nodes().get("wreview").next()).isEqualTo("approval");
        // 受阻去 triage；驗收連到唯一測試計畫工作項。
        assertThat(def.nodes().get("wimpl").blocked()).isEqualTo("triage");
        assertThat(def.nodes().get("wverify").plan()).isEqualTo("wplan");
        // 根工作項補 intake 進 requires，讓依賴鏈連回需求基準。
        assertThat(def.nodes().get("wplan").requires()).containsExactly("intake");
        // approval 涵蓋需求基準與所有工作項。
        assertThat(def.nodes().get("approval").requires()).contains("intake", "wplan", "wimpl", "wverify", "wreview");
        // triage 的舊靜態路線被重映射到新工作項。
        assertThat(def.nodes().get("triage").routes()).containsEntry("implementation", "wimpl")
                .containsEntry("verification", "wverify").containsEntry("plan", "wplan")
                .containsEntry("requirements", "intake");
    }

    private TeamDefinition baseWithDynamicPlan(DynamicPlanPolicy dp) {
        TeamDefinition b = base();
        Map<String, Node> nodes = new LinkedHashMap<>(b.nodes());
        nodes.put("planner", node(Kind.AGENT, "coordinator", "schemas/analysis.json", Scope.READ_ONLY, Gate.REPORT, false, List.of(), null));
        Project pj = b.project();
        Project withDp = new Project(pj.name(), pj.repositoryEnv(), pj.baseBranch(), pj.buildInstructions(), pj.testInstructions(),
                pj.protectedPaths(), pj.cachePaths(), pj.requiredTools(), pj.verification(), pj.operations(), pj.requirePlanApproval(),
                pj.autoApprovePlanWhenValid(), pj.serviceTarget(), pj.autonomy(), pj.jsonAdditionsComparison(), pj.focusedHandoffs(),
                pj.projectSkills(), pj.browserE2e(), dp);
        return new TeamDefinition(2, "dyn", withDp, b.roles(), "intake", 24, nodes);
    }

    @Test void dynamicPlanPolicyValidates() {
        var dp = new DynamicPlanPolicy("planner", "triage", "approval", templates());
        assertThatCode(() -> DynamicPlan.validatePolicy(baseWithDynamicPlan(dp))).doesNotThrowAnyException();
    }

    @Test void fixedOperationsFollowTheApprovedVerificationTemplate() throws Exception {
        var definition = mapper.valueToTree(baseWithDynamicPlan(
                new DynamicPlanPolicy("planner", "triage", "approval", templates())));
        var operations = ((ObjectNode) definition.path("project")).putObject("operations");
        operations.set("run-tests", mapper.valueToTree(
                new Operation(List.of("template:verify-tmpl"), ".", List.of("npm", "test"), List.of("tests"))));
        operations.set("check-revision", mapper.valueToTree(
                new Operation(List.of("template:verify-tmpl"), ".", List.of("git", "rev-parse", "HEAD"), List.of())));
        var configured = mapper.treeToValue(definition, TeamDefinition.class);
        OperationContract.validate(configured);
        assertThat(OperationContract.forNode(configured, "planner")).isEmpty();

        var regenerated = DynamicPlan.regenerate(configured, plan(), baseline, "/repo", Map.of(), "intake").definition();
        assertThat(OperationContract.forNode(regenerated, "wverify")).containsOnlyKeys("run-tests", "check-revision");
        assertThat(regenerated.project().operations().get("run-tests").nodes()).containsExactly("wverify");
        assertThat(OperationContract.forNode(regenerated, "wimpl")).isEmpty();

        operations.set("run-tests", mapper.valueToTree(
                new Operation(List.of("template:verify-tmpl"), ".", List.of("npm", "test"), List.of("src"))));
        assertThatThrownBy(() -> OperationContract.validate(mapper.treeToValue(definition, TeamDefinition.class)))
                .hasMessageContaining("操作寫入超出節點政策");
    }

    @Test void dynamicPlanPolicyRejectsBadReferencesAndEmptyTemplates() {
        assertThatThrownBy(() -> DynamicPlan.validatePolicy(baseWithDynamicPlan(
                new DynamicPlanPolicy("ghost", "triage", "approval", templates())))).hasMessageContaining("不存在的節點");
        // triage 指向 APPROVAL 節點 → 類型不符。
        assertThatThrownBy(() -> DynamicPlan.validatePolicy(baseWithDynamicPlan(
                new DynamicPlanPolicy("planner", "approval", "approval", templates())))).hasMessageContaining("triage");
        assertThatThrownBy(() -> DynamicPlan.validatePolicy(baseWithDynamicPlan(
                new DynamicPlanPolicy("planner", "triage", "approval", Map.of())))).hasMessageContaining("templates");
        assertThatThrownBy(() -> DynamicPlan.validatePolicy(baseWithDynamicPlan(
                new DynamicPlanPolicy("planner", "triage", "approval", templates(), 65)))).hasMessageContaining("observeDriftBudget");
    }

    @Test void regeneratedGraphPreservesBuildAndServiceOperationsAndPinsSandboxE2e() throws Exception {
        ObjectNode tree = mapper.valueToTree(baseWithDynamicPlan(
                new DynamicPlanPolicy("planner", "triage", "approval", templates())));
        var nodes = (ObjectNode) tree.path("nodes");
        ((ObjectNode) nodes.path("intake")).put("next", "planner")
                .withObjectProperty("routes").put("implementation", "planner").put("service", "standalone");
        ((ObjectNode) nodes.path("planner")).put("next", "approval").put("blocked", "triage");
        ((ObjectNode) nodes.path("triage")).put("next", "human").putObject("routes")
                .put("human", "human").put("plan", "planner").put("service", "standalone");
        var service = (ObjectNode) mapper.valueToTree(node(Kind.AGENT, "builder", "schemas/service.json",
                Scope.LIMITED, Gate.SERVICE, true, List.of("sandbox/state/**"), null));
        service.put("next", "end").put("blocked", "service_triage").putArray("requires").add("intake");
        nodes.set("standalone", service);
        var handler = (ObjectNode) mapper.valueToTree(node(Kind.AGENT, "coordinator", "schemas/analysis.json",
                Scope.READ_ONLY, Gate.REPORT, false, List.of(), Map.of("service", "standalone", "implementation", "planner")));
        handler.put("next", "human").putArray("requires").add("intake");
        nodes.set("service_triage", handler);
        var project = (ObjectNode) tree.path("project");
        project.put("requirePlanApproval", true).putObject("browserE2e").put("directory", "frontend");
        project.putObject("projectSkills").put("directory", ".agents/skills").put("proposals", true).put("maxOpenProposals", 1);
        project.putObject("autonomy").put("pullRequestSyncRounds", 2);
        ((ArrayNode) project.path("requiredTools")).add("python3");
        var dynamicTemplates = (ObjectNode) project.path("dynamicPlan").path("templates");
        dynamicTemplates.set("service-tmpl", service.deepCopy());
        ((ArrayNode) dynamicTemplates.path("verify-tmpl").path("writablePaths")).add("sandbox/state/**");
        var target = project.putObject("serviceTarget").put("name", "isolated-sandbox");
        target.putObject("checks").put("start", "service-start").put("health", "service-health");
        var operations = project.putObject("operations");
        String client = "/teams/skills/service-build/scripts/client.py";
        operations.set("service-start", mapper.valueToTree(new Operation(
                List.of("standalone", "template:service-tmpl"), ".", List.of("python3", client, "exec", "qa/start.sh"), List.of("sandbox/state"))));
        operations.set("service-health", mapper.valueToTree(new Operation(
                List.of("standalone", "template:service-tmpl"), ".", List.of("python3", client, "exec", "qa/health.sh"), List.of("sandbox/state"))));
        operations.set("build-check", mapper.valueToTree(new Operation(
                List.of("template:impl-tmpl"), ".", List.of("npm", "run", "build"), List.of())));
        String pin = "a".repeat(64);
        operations.set("sandbox-e2e", mapper.valueToTree(new Operation(
                List.of("template:verify-tmpl"), ".", List.of("python3", client, "exec", "qa/e2e.sh"), List.of("sandbox/state"), pin)));
        BrowserE2e.expand(tree);
        var configured = mapper.treeToValue(tree, TeamDefinition.class);
        TeamCatalog.validate(configured);
        var unevaluated = new FlowRun(new TeamDefinition.Snapshot("before-approval", configured, "/repo", Map.of()));
        assertThat(SandboxE2e.publicationReason(unevaluated, "a".repeat(40)))
                .isEqualTo("工作圖核准後才能驗證沙箱部署與 E2E 收據");

        var plan = (ObjectNode) plan();
        var items = (ArrayNode) plan.path("items");
        ((ObjectNode) items.get(2)).putArray("depends_on").add("wplan").add("wdeploy");
        items.insert(2, mapper.readTree("""
                {"id":"wdeploy","role":"builder","template":"service-tmpl","objective":"部署至隔離沙箱",
                 "depends_on":["wimpl"],"acceptance_ids":["AC2"]}
                """));
        var regenerated = DynamicPlan.regenerate(configured, plan, baseline, "/repo", Map.of(), "intake").definition();
        assertThat(OperationContract.forNode(regenerated, "wimpl")).containsKey("build-check").doesNotContainKey("service-start");
        assertThat(OperationContract.forNode(regenerated, "wdeploy")).containsOnlyKeys("service-start", "service-health");
        assertThat(OperationContract.forNode(regenerated, "standalone")).containsOnlyKeys("service-start", "service-health");
        assertThat(regenerated.nodes().get("intake").routes()).containsEntry("service", "standalone");
        assertThat(regenerated.nodes().get("service_triage").routes())
                .containsEntry("implementation", "wplan").containsEntry("service", "standalone");
        assertThat(regenerated.nodes().get("triage").routes())
                .containsEntry("plan", "wplan").containsEntry("service", "wdeploy")
                .containsEntry("wdeploy", "wdeploy").doesNotContainValue("standalone");
        assertThat(regenerated.nodes().get("wdeploy").requires()).containsExactly("intake", "wimpl");
        assertThat(regenerated.nodes().get("wverify").requires()).containsExactly("wplan", "wdeploy");
        assertThat(regenerated.nodes().get("approval").requires()).contains("wdeploy", "wverify", "wreview");
        assertThat(SandboxE2e.deployments(regenerated, "wverify")).containsExactly("wdeploy");
        assertThat(SandboxE2e.operation(regenerated).nodes()).containsExactly("wverify");
        assertThat(SandboxE2e.operation(regenerated).scriptSha256()).isEqualTo(pin);
        assertThat(SandboxE2e.preferred(regenerated)).isTrue();
        var awaitingEvidence = new FlowRun(new TeamDefinition.Snapshot("after-approval", regenerated, "/repo", Map.of()));
        awaitingEvidence.workGraphInstantiated = true;
        awaitingEvidence.node = "wdeploy";
        awaitingEvidence.blockedFindings.put("wdeploy",
                mapper.createObjectNode().put("summary", "Bind for 127.0.0.1:18080 failed: port is already allocated"));
        HandoffContext.recordTransition(awaitingEvidence, "triage");
        awaitingEvidence.node = "triage";
        var triage = regenerated.nodes().get("triage");
        assertThat(ServiceDelivery.graphDeploymentRetryNotice(awaitingEvidence, triage)).contains("route 選 wdeploy");
        assertThat(ServiceDelivery.graphDeploymentRetryReason(awaitingEvidence, triage,
                mapper.createObjectNode().put("route", "service"))).isNull();
        var conflictingRoutes = (ObjectNode) mapper.valueToTree(triage);
        conflictingRoutes.withObjectProperty("routes").put("other-service", "standalone");
        assertThat(ServiceDelivery.graphDeploymentRetryReason(awaitingEvidence,
                mapper.treeToValue(conflictingRoutes, Node.class), mapper.createObjectNode().put("route", "other-service")))
                .contains("須交回原節點 wdeploy");
        var coordinated = tree.deepCopy();
        coordinated.putObject("coordination").put("dispatcher", "triage");
        ((ObjectNode) coordinated.path("nodes").path("triage").path("routes"))
                .put("standalone-service", "standalone");
        var coordinatedDefinition = mapper.treeToValue(coordinated, TeamDefinition.class);
        var coordinatedGraph = DynamicPlan.regenerate(coordinatedDefinition, plan, baseline, "/repo", Map.of(), "intake").definition();
        assertThat(coordinatedGraph.nodes().get("triage").routes())
                .containsEntry("standalone-service", "standalone").containsEntry("service", "wdeploy");
        assertThat(ServiceDelivery.graphDeploymentRetryReason(awaitingEvidence, coordinatedGraph.nodes().get("triage"),
                mapper.createObjectNode().put("route", "standalone-service"))).contains("須交回原節點 wdeploy");
        assertThat(regenerated.nodes().get(triage.routes().get("service")).next()).isEqualTo("wverify");
        awaitingEvidence.node = "wplan";
        assertThat(SandboxE2e.receiptNotice(awaitingEvidence, null, "1008"))
                .contains("inspect-deployment-receipts", "wdeploy", "wverify");
        assertThat(SandboxE2e.receiptRoute(regenerated))
                .isEqualTo(new SandboxE2e.ReceiptRoute("wplan", "wdeploy", "wverify", "isolated-sandbox", List.of("start", "health")));
        assertThat(SandboxE2e.publicationReason(awaitingEvidence, "a".repeat(40)))
                .isEqualTo("缺少目前部署版本的沙箱 E2E 通過收據");

        ((ArrayNode) operations.path("service-health").path("nodes")).add("template:verify-tmpl");
        var sharedHealth = mapper.treeToValue(tree, TeamDefinition.class);
        assertThatThrownBy(() -> DynamicPlan.regenerate(sharedHealth, plan, baseline, "/repo", Map.of(), "intake"))
                .hasMessageContaining("只負責讀取與核對");

        ((ObjectNode) items.get(3)).putArray("depends_on").add("wplan").add("wimpl");
        assertThatThrownBy(() -> DynamicPlan.regenerate(configured, plan, baseline, "/repo", Map.of(), "intake"))
                .hasMessageContaining("沙箱 E2E 需於唯一的部署節點之後");
        var wrongRole = (ObjectNode) items.get(2);
        wrongRole.put("role", "tester");
        assertThatThrownBy(() -> DynamicPlan.regenerate(configured, plan, baseline, "/repo", Map.of(), "intake"))
                .hasMessageContaining("須使用範本配置的角色");
    }

    @Test void rejectsUnknownTemplate() throws Exception {
        JsonNode p = mapper.readTree("""
            {"final_goal":"g","items":[
               {"id":"W1","role":"builder","template":"ghost","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}]}""");
        assertThat(DynamicPlan.templateReason(p, base(), templates())).contains("不存在的範本");
    }

    @Test void rejectsRoleWithoutWriteToolForWritableTemplate() throws Exception {
        // reviewer 只有唯讀工具，不能執行可寫的 impl 範本。
        JsonNode p = mapper.readTree("""
            {"final_goal":"g","items":[
               {"id":"W1","role":"reviewer","template":"impl-tmpl","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}]}""");
        assertThat(DynamicPlan.templateReason(p, base(), templates())).contains("無寫入工具");
    }

    @Test void rejectsRequirementsTemplate() throws Exception {
        Map<String, Node> t = templates();
        t.put("req-tmpl", node(Kind.AGENT, "coordinator", "schemas/requirements.json", Scope.READ_ONLY, Gate.REQUIREMENTS, false, List.of(), null));
        JsonNode p = mapper.readTree("""
            {"final_goal":"g","items":[
               {"id":"W1","role":"coordinator","template":"req-tmpl","depends_on":[],"acceptance_ids":["AC1","AC2","AC3"]}]}""");
        assertThat(DynamicPlan.templateReason(p, base(), t)).contains("不可作為工作項");
    }
}
