package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.agents.*;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static com.zipe.aiteam.agents.AgentPolicy.*;

class SystemAgentsTest {
    @TempDir Path root;
    final ObjectMapper json=new ObjectMapper();
    final Map<String,String> env=new HashMap<>();
    @BeforeEach void setup() throws Exception {
        Files.createDirectory(root.resolve(".git"));
        env.put("AI_TEAM_REPO",root.toString());
        env.put("AI_TEAM_NODE_REPO",root.toString());
        env.put("AI_TEAM_SYSTEM_AGENTS","true");
    }
    FlowRun load(String id) throws Exception {
        return new FlowRun(TeamCatalog.load(Path.of("teams/"+id+".json"),env::get));
    }

    @ParameterizedTest @ValueSource(strings={"gradle-fullstack","maven-library","node-web","node-web-dynamic"})
    void splitAndFreeze(String id) throws Exception {
        var f=load(id);
        var d=f.snapshot.definition();
        assertThat(d.roles().keySet().stream().filter(key->system(d,key)).toList())
                .containsExactly(INSPECTOR,TOOLSMITH);
        assertThat(withoutSupervisor(d)).isTrue();
        assertThat(reviewActor(f,d.nodes().get(d.entry()))).isEmpty();
        assertThat(f.snapshot.assets()).doesNotContainKeys("system-agents/"+SUPERVISOR+".md","system-agents/"+COORDINATOR+".md");
        assertThat(d.systemAgents().models().keySet()).noneMatch(k->k.startsWith("supervisor.") || k.startsWith("coordinator."));
        assertThat(supervisor(f,"observer")).isEqualTo("observer");
        env.put("AI_TEAM_SYSTEM_SUPERVISOR_LIVE_RUNTIME","unused");
        env.put("AI_TEAM_SYSTEM_COORDINATOR_DISPATCH_RUNTIME","unused");
        assertThat(load(id).snapshot.revision()).isEqualTo(f.snapshot.revision());
        assertThat(d.nodes().get(d.entry()).role()).isNotEqualTo(COORDINATOR);
        for (var idToDispatch:d.systemAgents().dispatchers()) {
            f.node=idToDispatch;
            var node=d.nodes().get(f.node);
            assertThat(node.role()).isEqualTo(d.nodes().get(d.entry()).role());
            assertThat(assignmentNotice(d,node)).contains("專案 PM").doesNotContain("系統總控");
            f.pendingInterventions.put(f.node,"drift");
            assertThat(AgentRouting.stage(f,node,node.executionRole(d))).isEqualTo(node.executionRole(d));
        }
        assertThat(d.roles().get(INSPECTOR).botTokenEnv()).isNull();
        assertThat(d.roles().get(INSPECTOR).reasoningEffort()).isEqualTo("medium");
        assertThat(d.roles().get("tester").botTokenEnv()).isNotBlank();
        env.put("AI_TEAM_SYSTEM_INSPECTOR_COMPLETION_EFFORT","high");
        assertThat(load(id).snapshot.revision()).isNotEqualTo(f.snapshot.revision());
        var saved=json.readValue(json.writeValueAsBytes(f.snapshot),TeamDefinition.Snapshot.class);
        assertThat(AgentRouting.inspect(new FlowRun(saved),INSPECTOR).reasoningEffort()).isEqualTo("medium");
        env.remove("AI_TEAM_SYSTEM_AGENTS");
        var previous=load(id);
        assertThat(previous.snapshot.definition().systemAgents()).isNull();
        assertThat(withoutSupervisor(previous.snapshot.definition())).isFalse();
        var entry=previous.snapshot.definition().nodes().get(d.entry());
        assertThat(reviewActor(previous,entry)).contains(entry.role());
        assertThat(json.writeValueAsString(previous.snapshot.definition())).doesNotContain("systemAgents");
    }
    static void restoreCoordinator(ObjectNode tree,Map<String,String> assets) throws Exception {
        String path="system-agents/"+COORDINATOR+".md";
        assets.put(path,"依專案 PM 的需求基準協調派工。");
        tree.withObject("/roles").putObject(COORDINATOR).put("name","AI Team｜任務協調")
                .put("runtime","claude-code").put("model","claude-sonnet-5-6").put("prompt",path)
                .putArray("tools").add("Read").add("Grep").add("Glob");
        for(var id:tree.at("/systemAgents/dispatchers"))
            tree.withObject("/nodes/"+id.asText()).put("role",COORDINATOR).remove("model");
        try(var in=SystemAgentsTest.class.getResourceAsStream("/system-agents/models.json")) {
            tree.withObject("/systemAgents/models").setAll((ObjectNode)new ObjectMapper().readTree(in));
        }
    }
    FlowRun oldSnapshot() throws Exception {
        var snap=load("node-web").snapshot;
        ObjectNode tree=json.valueToTree(snap.definition());
        var assets=new TreeMap<>(snap.assets());
        restoreCoordinator(tree,assets);
        var team=json.treeToValue(tree,TeamDefinition.class);
        return new FlowRun(new TeamDefinition.Snapshot(TeamCatalog.revision(team,snap.repository(),assets),team,snap.repository(),assets));
    }
    @Test void projectDispatchChecksEligibilityWithoutSecondModel() throws Exception {
        var f=load("node-web");
        AgentPolicy.DispatchReview unexpected=(a,b,c,d)->fail("不應額外呼叫系統總控");
        var eligible=List.of("builder","frontend");
        assertThat(confirm(f,"tester",eligible,"builder","facts",unexpected,s->fail(s),IllegalArgumentException::new)).isEmpty();
        assertThatThrownBy(()->confirm(f,"tester",eligible,"unknown","facts",unexpected,s->fail(s),IllegalArgumentException::new))
                .hasMessageContaining("提案不在已核准候選內");
    }
    @Test void multipleQualifiedCandidatesNeedIndependentAgreement() throws Exception {
        var f=oldSnapshot();
        var audit=new ArrayList<String>();
        var eligible=List.of("builder","frontend");
        AgentPolicy.DispatchReview review=(actor,prompt,context,schema)->{
            assertThat(actor).isSameAs(f.snapshot.definition().roles().get(COORDINATOR));
            return new RuntimeResult(null,"",json.createObjectNode().put("role","builder").put("reason","專業符合"),0d,false,null,"",null);
        };
        confirm(f,"tester",eligible,"builder","facts",review,audit::add,IllegalArgumentException::new);
        assertThat(audit).hasSize(1);
        assertThatThrownBy(()->confirm(f,"tester",eligible,"frontend","facts",review,audit::add,IllegalArgumentException::new))
                .hasMessageContaining("總控建議 builder");
        assertThatThrownBy(()->confirm(f,"tester",eligible,"builder","facts",(a,b,c,d)->null,audit::add,IllegalArgumentException::new))
                .hasMessageContaining("未能獨立確認");
    }

    @Test void specialtyBeforeTools() throws Exception {
        var f=load("gradle-fullstack");
        var team=f.snapshot.definition();
        assertThat(projectRoles(team)).doesNotContainKeys(INSPECTOR,COORDINATOR,SUPERVISOR,TOOLSMITH);
        assertThat(TeamRoster.stages(team,"infrastructure")).doesNotContainKey("implementation");
        assertThat(assignmentNotice(team,team.nodes().get("triage"))).contains("backend.implement","evidence.collect");
        assertThat(missing(f,"implementation","infrastructure",List.of())).isNotEmpty();
        assertThat(missing(f,"implementation","frontend",List.of())).isNotEmpty();
        assertThat(missing(f,"implementation","builder",List.of("blocked"))).containsExactly("blocked");
        assertThat(missing(f,"implementation","builder",List.of())).isEmpty();
        var web=load("node-web").snapshot.definition();
        assertThat(projectCandidate(web,"frontend","builder")).isFalse();
        assertThat(projectCandidate(web,"frontend","frontend")).isTrue();
        assertThat(projectCandidate(web,"frontend",INSPECTOR)).isFalse();
    }
    @Test void triageCannotReassignImplementationForMissingProof() throws Exception {
        var f=load("gradle-fullstack");
        f.node="triage";
        var source=f.snapshot.definition().nodes().get(f.node);
        f.pendingCompletionBases.put("implementation","same-source");
        var report=json.createObjectNode();
        var handoff=report.putObject("handoff").put("reason","非作者，有同樣工具").put("instruction","補查同版測試收據");
        for(String role:List.of("infrastructure","frontend",INSPECTOR,"tester")) {
            handoff.put("role",role);
            assertThatThrownBy(()->AgentDispatch.choose(f,source,"implementation",report))
                    .isInstanceOf(AgentDispatch.HandoffFormat.class).hasMessageContaining("派工資格");
        }
        assertThat(f.assignments).isEmpty();
        handoff.put("role","builder").put("instruction","修正產品缺陷");
        assertThat(AgentDispatch.choose(f,source,"implementation",report).role()).isEqualTo("builder");
        env.put("AI_TEAM_SYSTEM_AGENTS","false");
        var old=load("gradle-fullstack");
        old.node="triage";
        handoff.put("role","infrastructure");
        assertThat(AgentDispatch.choose(old,old.snapshot.definition().nodes().get(old.node),"implementation",report).role())
                .isEqualTo("infrastructure");
    }

    @Test void oneIndependentOrderWithoutProductAssignment() throws Exception {
        var f=load("gradle-fullstack"); f.node="implementation";
        var calls=new ArrayList<String>();
        for(int i=0;i<2;i++) {
            var notice=EvidenceWork.collect(f,"builder",INSPECTOR,"version","contract","gap","facts",(agent,prompt)->{
                calls.add(agent);
                return new RuntimeResult(null,"",json.createObjectNode().put("findings","XML").put("missing","exit"),0d,false,null,"",null);
            },(a,b)->{});
            assertThat(notice).contains("XML","exit");
        }
        assertThat(calls).containsExactly("tester");
        assertThat(f.assignments).isEmpty();
        assertThat(EvidenceWork.collect(f,"tester",INSPECTOR,"other","contract","gap","facts",null,null)).isEmpty();
    }
    @Test void dispatchDecisionFrozenForVisit() throws Exception {
        var f=oldSnapshot(); f.node="triage";
        var n=f.snapshot.definition().nodes().get(f.node);
        var base=n.executionRole(f.snapshot.definition());
        assertThat(AgentRouting.stage(f,n,base).model()).contains("sonnet");
        f.pendingInterventions.put("implementation","drift");
        assertThat(AgentRouting.stage(f,n,base).model()).contains("sonnet");
        f.visits.put(f.node,2);
        assertThat(AgentRouting.stage(f,n,base).model()).contains("opus");
        f.pendingInterventions.clear();
        f.visits.put(f.node,3);
        assertThat(AgentRouting.stage(f,n,base).model()).contains("sonnet");
    }
    @Test void projectUsesEvidencedAssessmentAndNeverFailureCountAlone() throws Exception {
        env.put("AI_TEAM_PROJECT_BUILDER_DEEP_MODEL","claude-opus-5-6");
        var f=load("gradle-fullstack"); f.node="implementation";
        var d=f.snapshot.definition(); var node=d.nodes().get(f.node);
        var base=node.executionRole(d);
        f.systemRetries.put("retry",99);
        var baseline=json.createObjectNode();
        var assessment=baseline.putObject("task_assessment").put("level","L3").put("risk","HIGH");
        f.receipts.put(d.entry(),baseline);
        assertThat(AgentRouting.stage(f,node,base)).isEqualTo(base);
        assessment.put("evidence_refs","source.java:12");
        f.visits.put(f.node,2);
        assertThat(AgentRouting.stage(f,node,base).model()).isEqualTo("claude-opus-5-6");
        f.pendingInterventions.put(f.node,"dispute");
        assertThat(AgentRouting.inspect(f,INSPECTOR).reasoningEffort()).isEqualTo("high");
        f.pendingCompletionBases.put(f.node,"base");
        assertThat(AgentRouting.inspect(f,INSPECTOR).reasoningEffort()).isEqualTo("xhigh");
    }

    @ParameterizedTest @ValueSource(strings={"gradle-fullstack","maven-library","node-web"})
    void optionalInspectorKeepsExecutionChecksAndOldSnapshots(String id) throws Exception {
        var previous=load(id).snapshot;
        var tree=json.readTree(Path.of("teams/"+id+".json").toFile());
        tree.withObject("/systemAgents").put("inspectorEnabled",false);
        var assets=new HashMap<String,String>();
        AgentPolicy.compile(json,tree,env::get,assets);
        var team=json.treeToValue(tree,TeamDefinition.class);
        assertThat(team.roles()).doesNotContainKey(INSPECTOR).containsKey(TOOLSMITH);
        assertThat(assets).doesNotContainKey("system-agents/"+INSPECTOR+".md");
        assertThat(inspectionEnabled(team)).isFalse();
        assertThat(AgentPolicy.materialize(team,Map.of()).inspectorEnabled()).isFalse();
        var restored=json.readValue(json.writeValueAsBytes(previous),TeamDefinition.Snapshot.class);
        assertThat(inspectionEnabled(restored.definition())).isTrue();
        assertThat(restored.definition().roles()).containsKey(INSPECTOR);
        var flow=FlowRun.newTask(new TeamDefinition.Snapshot("test",team,previous.repository(),assets));
        var runner=team.nodes().get("implementation");
        assertThat(com.zipe.aiteam.review.CompletionReview.required(flow,runner)).isTrue();
        assertThat(com.zipe.aiteam.review.CompletionReview.check(flow,runner,null,null,"test",null,
                (actor,data)->{throw new AssertionError(actor);},(actor,event)->{throw new AssertionError(event);})).isNull();
    }

    @ParameterizedTest @ValueSource(strings={"gradle-fullstack","maven-library","node-web"})
    void rolesCanBeReenabledIndependently(String id) throws Exception {
        var original=json.readTree(Path.of("teams/"+id+".json").toFile());
        for(boolean coordinator:List.of(false,true)) for(boolean supervisor:List.of(false,true)) {
            var tree=original.deepCopy();
            tree.withObject("/systemAgents").put("coordinatorEnabled",coordinator)
                    .put("supervisorEnabled",supervisor).put("inspectorEnabled",false);
            var assets=new TreeMap<String,String>();
            AgentPolicy.compile(json,tree,env::get,assets);
            var team=json.treeToValue(tree,TeamDefinition.class);
            TeamCatalog.validate(team);
            var restored=json.readValue(json.writeValueAsBytes(team),TeamDefinition.class);
            var p=restored.systemAgents();
            assertThat(hasCoordinator(restored)).isEqualTo(coordinator);
            assertThat(withoutSupervisor(restored)).isEqualTo(!supervisor);
            assertThat(restored.roles()).doesNotContainKey(INSPECTOR);
            assertThat(p.models().containsKey("coordinator.dispatch")).isEqualTo(coordinator);
            assertThat(p.models().containsKey("supervisor.live")).isEqualTo(supervisor);
            assertThat(assets.containsKey("system-agents/"+COORDINATOR+".md")).isEqualTo(coordinator);
            assertThat(assets.containsKey("system-agents/"+SUPERVISOR+".md")).isEqualTo(supervisor);
            for(var dispatcher:p.dispatchers()) {
                var role=restored.nodes().get(dispatcher).role();
                assertThat(role).isEqualTo(coordinator ? COORDINATOR : restored.nodes().get(restored.entry()).role());
                assertThat(validDispatcher(restored,role)).isTrue();
            }
        }
    }

    @Test void inspectorOffKeepsRequirementSealWithoutCallingProjectReviewer() throws Exception {
        var tree=json.readTree(Path.of("teams/node-web.json").toFile());
        tree.withObject("/systemAgents").put("inspectorEnabled",false);
        tree.withObject("/project/autonomy").put("capabilityPlanning",true).put("autonomousResolution",true)
                .putObject("requirementReview").put("reviewer","tester").put("maxRevisions",1);
        AgentPolicy.compile(json,tree,env::get,new HashMap<>());
        var team=json.treeToValue(tree,TeamDefinition.class);
        com.zipe.aiteam.review.RequirementReview.validate(team);
        var f=FlowRun.newTask(new TeamDefinition.Snapshot("test",team,root.toString(),Map.of()));
        var task=new com.zipe.aiteam.task.Task("42","channel","thread","owner","sample");
        var draft=json.createObjectNode().put("route","implementation").put("summary","sample");
        assertThat(com.zipe.aiteam.review.RequirementReview.evaluate(task,f,draft,null,"",
                input->{throw new AssertionError("unexpected reviewer");},()->{},e->{throw new AssertionError();}))
                .isEqualTo(com.zipe.aiteam.review.RequirementReview.Outcome.ACCEPT);
        com.zipe.aiteam.review.RequirementReview.seal(task,f,team.nodes().get(team.entry()),draft);
        assertThat(f.requirementSeal).isNotNull();
        assertThat(f.requirementReviews).isEmpty();
        assertThat(f.executionRecovery).isTrue();
    }

    @Test void fiveQuestionsAndFirstMissingEvidenceStayMedium() throws Exception {
        var tree=json.readTree(Path.of("teams/node-web.json").toFile());
        tree.withObject("/project/autonomy").put("capabilityPlanning",true).put("autonomousResolution",true)
                .putObject("requirementReview").put("reviewer","security_auditor").put("maxRevisions",1);
        AgentPolicy.compile(json,tree,env::get,new HashMap<>());
        var team=json.treeToValue(tree,TeamDefinition.class);
        com.zipe.aiteam.review.RequirementReview.validate(team);
        assertThat(com.zipe.aiteam.review.RequirementReview.policy(team).reviewer()).isEqualTo(INSPECTOR);
        assertThat(team.roles().get(INSPECTOR).reasoningEffort()).isEqualTo("medium");
        var f=load("node-web");
        f.node="implementation";
        f.pendingCompletionBases.put(f.node,"missing");
        assertThat(AgentRouting.inspect(f,INSPECTOR).reasoningEffort()).isEqualTo("medium");
    }

    @Test void reassignmentUsesSelectedRoleAndRespectsCeiling() throws Exception {
        env.put("AI_TEAM_PROJECT_FRONTEND_DEEP_MODEL","deep-model");
        env.put("AI_TEAM_MODEL_MAX_ESCALATIONS","1");
        var f=load("node-web");
        f.node="implementation";
        var d=f.snapshot.definition();
        var assigned=d.nodes().get(f.node).withRole("frontend");
        f.pendingInterventions.put(f.node,"challenge");
        f.pendingCompletionBases.put(f.node,"missing");
        assertThat(AgentRouting.stage(f,assigned,assigned.executionRole(d)).model()).isEqualTo("deep-model");
        assertThat(AgentRouting.inspect(f,INSPECTOR).reasoningEffort()).isEqualTo("high");
        assertThat(projectCandidate(d,f.node,assigned.role())).isFalse();
    }

    @Test void invalidOverrideCannotCrossRuntimeSilently() {
        env.put("AI_TEAM_SYSTEM_INSPECTOR_RUNTIME","claude-code");
        assertThatThrownBy(()->load("node-web")).hasMessageContaining("模型");
    }
}
