package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class AgentDispatchTest {
    @TempDir Path temp;
    ObjectMapper mapper = new ObjectMapper();
    FlowRun flow;
    final AgentDispatch.Eligibility all = (node, role) -> List.of();
    @BeforeEach void setup() throws Exception {
        Files.createDirectories(temp.resolve(".git"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), k -> temp.toString()));
    }
    ObjectNode report(String role) {
        ObjectNode report = mapper.createObjectNode();
        report.putObject("handoff").put("role", role).put("reason", "需要容器環境專業").put("instruction", "設計 SIT 環境並列出可驗收成果");
        return report;
    }
    @Test void unverifiedPrerequisiteRequiresCorrectionBeforeDispatch() throws Exception {
        flow.node="triage";
        var team=flow.snapshot.definition();
        var source=team.nodes().get("triage");
        var id=team.nodes().get("deploy").requires().getFirst();
        flow.blockedFindings.put(id,mapper.createObjectNode());
        flow.pendingCompletionBases.put(id,"base");
        assertThat(AutonomousResolution.preflight(flow,"deploy")).isEmpty();
        flow.evidenceRecovery=true;
        flow=mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
        assertThat(AutonomousResolution.dispatchCorrection(flow,source,"deploy")).contains(id,"缺有效前置結果");
        assertThat(AutonomousResolution.preflight(flow,id)).isEmpty();
        flow.pendingCompletionBases.clear();
        assertThat(AutonomousResolution.preflight(flow,"deploy")).isEmpty();
    }

    @Test void failedMethodsSurviveReloadAndCannotBeRetriedByChangingRoleOrReason() throws Exception {
        flow.executionRecovery=true;
        var source=flow.snapshot.definition().nodes().get("intake");
        var request=report("infrastructure");
        var job=AgentDispatch.choose(flow,source,"design",request);
        AgentDispatch.save(flow,job);
        flow.node="design";
        flow.attemptHeads.put("design","v1");
        flow.blockedFindings.put("design",mapper.createObjectNode());
        ContractRecovery.rememberMethod(flow,s->assertThat(s).contains("受阻方法"));
        flow=mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
        flow.node="intake";
        ((ObjectNode)request.path("handoff")).put("reason","另一個理由");
        assertThatThrownBy(()->AgentDispatch.choose(flow,source,"design",request,"v1"))
                .isInstanceOf(AgentDispatch.HandoffFormat.class).hasMessageContaining("已受阻方法");
        var other=new AgentDispatch.Assignment("triage","design","another","different",job.instruction());
        assertThatThrownBy(()->ContractRecovery.requireProgress(flow,other,null,"v1")).isInstanceOf(AgentDispatch.HandoffFormat.class);
        assertThat(AgentDispatch.choose(flow,source,"design",request,"v2")).isNotNull();
        ((ObjectNode)request.path("handoff")).put("instruction","核對另一個入口並取得新的執行收據");
        assertThat(AgentDispatch.choose(flow,source,"design",request,"v1")).isNotNull();
        assertThat(flow.systemRetries).hasSize(1);
    }

    @Test void blockedAssignmentRequiresChangedInstructionsOrEvidence() {
        var source = flow.snapshot.definition().nodes().get("intake");
        var request = report("infrastructure");
        AgentDispatch.save(flow, AgentDispatch.choose(flow, source, "design", request));
        flow.blockedFindings.put("design", mapper.createObjectNode());
        assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "design", request))
                .isInstanceOf(AgentDispatch.HandoffFormat.class).hasMessageContaining("重複相同派工");
        ((ObjectNode)request.path("handoff")).put("instruction", "先比對可寫目錄與上次操作收據");
        assertThat(AgentDispatch.choose(flow, source, "design", request)).isNotNull();
        assertThat(AgentDispatch.notice(flow, source, all)).contains("前次派工");
    }

    @Test void choosesRoleFromCapabilitiesAndRestoresFromSnapshot() throws Exception {
        var source = flow.snapshot.definition().nodes().get("intake");
        var a = AgentDispatch.choose(flow, source, "design", report("infrastructure"));
        AgentDispatch.save(flow, a);
        FlowRun restored = mapper.readValue(mapper.writeValueAsString(flow), FlowRun.class);
        assertThat(AgentDispatch.effective(restored, "design").role()).isEqualTo("infrastructure");
        assertThat(AgentDispatch.effective(restored, "design").scope()).isEqualTo(TeamDefinition.Scope.READ_ONLY);
        assertThat(restored.assignmentHistory).containsExactly(a);
        assertThat(restored.snapshot.definition().nodes().get("design").role()).isEqualTo("architect");
    }
    @Test void reportNamesTheSelectedRoleInsteadOfTheConfiguredDefault() {
        var report = report("infrastructure"); report.put("route", "implementation");
        String label = FlowEngine.routeLabels(flow, flow.snapshot.definition().nodes().get("intake"), report).apply("implementation");
        assertThat(label).contains("Infrastructure Agent").doesNotContain("Architecture Agent");
    }
    @Test void rejectsMissingUnknownAndUnauthorizedChoices() {
        var source = flow.snapshot.definition().nodes().get("intake");
        for (JsonNode report : List.of(mapper.createObjectNode(), report("missing"), report("inspector")))
            assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "design", report)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "implementation", report("infrastructure")))
                .hasMessageContaining("未配置");
        assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "human", report("infrastructure")))
                .hasMessageContaining("必須為 null");
        assertThat(flow.assignments).isEmpty();
    }
    @Test void displayNamesMapToTheOnlyEligibleRoleAndAmbiguityIsAFormatError() {
        // #1044：分流填「QA（verification）」，判斷正確卻因不是 ID「tester」停下來等人。
        var triage = flow.snapshot.definition().nodes().get("triage");
        for (String written : List.of("QA（verification）", "QA Agent", "tester（QA Agent）", " tester "))
            assertThat(AgentDispatch.choose(flow, triage, "verification", report(written)).role()).as(written).isEqualTo("tester");
        assertThat(AgentDispatch.choose(flow, triage, "implementation", report("Infrastructure Agent")).role()).isEqualTo("infrastructure");
        assertThat(AgentDispatch.choose(flow, triage, "implementation", report("Backend（builder）")).role()).isEqualTo("builder");
        // 兩個都符合、或根本不合格的角色都不猜，交由同節點重送。
        for (String written : List.of("builder 或 infrastructure", "Code Reviewer", "inspector"))
            assertThatThrownBy(() -> AgentDispatch.choose(flow, triage, "implementation", report(written)))
                    .as(written).isInstanceOf(AgentDispatch.HandoffFormat.class).hasMessageContaining("資格");
        // 有候選清單的下一階段缺 handoff 也是格式錯誤；沒有候選清單的（verification）不需要 handoff。
        assertThatThrownBy(() -> AgentDispatch.choose(flow, triage, "implementation", mapper.createObjectNode()))
                .isInstanceOf(AgentDispatch.HandoffFormat.class);
        assertThat(AgentDispatch.choose(flow, triage, "verification", mapper.createObjectNode())).isNull();
        assertThat(AgentDispatch.correction(flow, "implementation", "角色不具備下一階段派工資格：x", all))
                .contains("builder（Backend Agent）", "infrastructure（Infrastructure Agent）", "逐字填角色 ID", "照原本內容重送");
    }
    @Test void cannotSmugglePermissionsInHandoff() {
        var report = report("infrastructure"); ((ObjectNode) report.get("handoff")).put("scope", "WORKSPACE");
        assertThatThrownBy(() -> AgentDispatch.choose(flow, flow.snapshot.definition().nodes().get("intake"), "design", report))
                .hasMessageContaining("欄位不合法");
    }
    @Test void fixedServiceRoleAcceptsMatchingHandoffWithoutAllowingReassignment() throws Exception {
        var source = flow.snapshot.definition().nodes().get("intake");
        var a = AgentDispatch.choose(flow, source, "service", report("infrastructure"));
        AgentDispatch.save(flow, a);
        var restored = mapper.readValue(mapper.writeValueAsString(flow), FlowRun.class);
        assertThat(AgentDispatch.effective(restored, "service").role()).isEqualTo("infrastructure");
        assertThat(AgentDispatch.effective(restored, "service").skills()).isEqualTo(flow.snapshot.definition().nodes().get("service").skills());
        assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "service", report("builder")))
                .hasMessageContaining("資格");
        var extra = report("infrastructure"); extra.with("handoff").put("scope", "WORKSPACE");
        assertThatThrownBy(() -> AgentDispatch.choose(flow, source, "service", extra)).hasMessageContaining("欄位不合法");
    }
    @Test void promptListsCapabilitiesAndOnlyExtendsEligibleSchemas() throws Exception {
        var source = flow.snapshot.definition().nodes().get("intake");
        assertThat(AgentDispatch.notice(flow, source, all)).contains("infrastructure", "架構", "handoff", "權限 READ_ONLY");
        String original = flow.snapshot.assets().get(source.schema());
        assertThat(mapper.readTree(AgentDispatch.schema(original, flow, source, all)).path("required").toString()).contains("handoff");
        flow.dialogue = true;
        assertThat(AgentDispatch.schema(original, flow, source, all)).isEqualTo(original);
        assertThat(AgentDispatch.notice(flow, source, all)).isEmpty();
    }
    @Test void reviewerCannotBeAnImplementationCandidate() throws Exception {
        ObjectNode d = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) d.path("roles").path("inspector")).put("capabilities", "審查").withArray("tools").add("Edit");
        ((ObjectNode) d.path("nodes").path("implementation")).withArray("candidateRoles").add("inspector");
        assertThatThrownBy(() -> TeamCatalog.validate(mapper.treeToValue(d, TeamDefinition.class)))
                .hasMessageContaining("獨立審查");
    }
    @Test void writableCandidateNeedsExplicitWriteTools() throws Exception {
        ObjectNode d = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) d.path("roles").path("infrastructure")).putArray("tools").add("Read");
        assertThatThrownBy(() -> TeamCatalog.validate(mapper.treeToValue(d, TeamDefinition.class)))
                .hasMessageContaining("工具");
    }
    @Test void legacySnapshotsStayOnTheirOriginalRoles() throws Exception {
        FlowRun legacy = new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), k -> temp.toString()));
        ObjectNode json = mapper.valueToTree(legacy); json.remove(List.of("assignments", "assignmentHistory"));
        FlowRun restored = mapper.treeToValue(json, FlowRun.class);
        assertThat(restored.assignments).isEmpty(); assertThat(restored.assignmentHistory).isEmpty();
        assertThat(AgentDispatch.effective(restored, "implementation").role()).isEqualTo("builder");
        assertThat(AgentDispatch.choose(restored, restored.snapshot.definition().nodes().get("plan"), "implementation", mapper.createObjectNode())).isNull();
    }
    @Test void triageCanReassignAndKeepsPreviousDecision() {
        AgentDispatch.save(flow, AgentDispatch.choose(flow, flow.snapshot.definition().nodes().get("intake"), "design", report("architect")));
        flow.node = "triage";
        AgentDispatch.save(flow, AgentDispatch.choose(flow, flow.snapshot.definition().nodes().get("triage"), "design", report("infrastructure")));
        assertThat(AgentDispatch.effective(flow, "design").role()).isEqualTo("infrastructure");
        assertThat(flow.assignmentHistory).extracting(AgentDispatch.Assignment::role).containsExactly("architect", "infrastructure");
    }
}
