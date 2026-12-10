package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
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
