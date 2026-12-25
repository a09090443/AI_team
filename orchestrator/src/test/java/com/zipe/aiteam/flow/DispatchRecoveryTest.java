package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.agents.*;
import com.zipe.aiteam.agents.DispatchRecovery.*;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.zipe.aiteam.agents.AgentPolicy.*;

class DispatchRecoveryTest {
    @TempDir Path tmp;
    final ObjectMapper json=new ObjectMapper();
    final List<String> calls=new ArrayList<>();
    final List<State> states=new ArrayList<>();
    FlowRun flow;
    ObjectNode report;
    Task task=new Task("42","channel","thread","user","替服務新增測試計畫");
    FlowReports reports;
    LiveSupervisor supervisor;
    Path repo;
    String next="plan";
    @BeforeEach void setup() throws Exception {
        repo=Files.createDirectories(tmp.resolve("repo"));
        Files.createDirectory(repo.resolve(".git"));
        var snap=TeamCatalog.load(Path.of("teams/node-web.json"),key->switch(key) {
            case "AI_TEAM_NODE_REPO","AI_TEAM_REPO" -> repo.toString();
            case "AI_TEAM_SYSTEM_AGENTS" -> "true";
            default -> null;
        });
        flow=new FlowRun(snap);
        enable();
        report=json.createObjectNode().put("summary","測試計畫").put("route","implementation");
        report.putObject("handoff").put("role","invalid").put("reason","排程").put("instruction","準備測試計畫");
        wire();
    }
    void enable() throws Exception {
        ObjectNode tree=json.valueToTree(flow.snapshot.definition());
        // 模擬移除前封存的角色與模型，後續重啟與派工測試仍走舊快照。
        var role=tree.withObject("/roles").putObject(SUPERVISOR);
        role.put("name","AI Team｜執行監督").put("runtime","claude-code").put("model","haiku")
                .put("prompt","system-agents/"+SUPERVISOR+".md").putArray("tools").add("Read").add("Grep").add("Glob");
        var assets=new TreeMap<>(flow.snapshot.assets());
        SystemAgentsTest.restoreCoordinator(tree,assets);
        tree.withObject("/project/autonomy").put("dispatchRecovery",true);
        var team=json.treeToValue(tree,TeamDefinition.class);
        assets.put(role.path("prompt").asText(),"獨立查證決策與反證。");
        DispatchRecovery.configure(team,assets,key->assets.put(key,Files.readString(Path.of("teams",key))));
        flow.snapshot=new TeamDefinition.Snapshot(TeamCatalog.revision(team,repo.toString(),assets),team,repo.toString(),assets);
    }
    void cycle() throws Exception {
        ObjectNode tree=json.valueToTree(flow.snapshot.definition());
        tree.withObject("/systemAgents/evidenceOutputs");
        flow.snapshot=new TeamDefinition.Snapshot("cycle",json.treeToValue(tree,TeamDefinition.class),
                repo.toString(),flow.snapshot.assets());
    }
    @Test void fixedRoutePreflightReturnsToPlanningWithoutSpendingTheRepair() throws Exception {
        cycle();
        flow.node="triage";
        var source=flow.snapshot.definition().nodes().get(flow.node);
        String key=flow.node+AgentDispatch.FORMAT_RETRY;
        String reason="missing prerequisite";
        assertThatThrownBy(()->reports.checkDispatch(task,flow,source,"deploy",report,null,null,reason,null,source.role()))
                .hasMessageContaining(reason);
        assertThat(calls).isEmpty();
        assertThat(flow.systemRetries).doesNotContainKey(key);
        assertThat(ReportRecovery.claim("42",flow,source,report,reason,null,null,null,reason)).isNotNull();
        assertThat(ReportRecovery.claim("42",flow,source,report,reason,null,null,null,reason)).isNull();
        assertThat(AutonomousResolution.options(flow,source,Set.of("deploy"))).contains("deploy","required");
        assertThat(flow.routeChecks).hasSize(1);
    }
    @Test void nodeWebUsesProjectProofsAndKeepsTwoSlotsForRecovery() throws Exception {
        assertThat(com.zipe.aiteam.review.EvidenceCycle.enabled(flow)).isFalse();
        cycle();
        var team=flow.snapshot.definition();
        var plan=team.nodes().get("plan");
        var schema=com.zipe.aiteam.review.EvidenceCycle.planSchema(flow,plan,flow.snapshot.assets().get(plan.schema()));
        assertThat(json.readTree(schema).at("/properties/scenarios/items/properties/proof/required")).hasSize(5);
        var scenario=report.putArray("scenarios").addObject().put("id","cart");
        assertThat(com.zipe.aiteam.review.EvidenceCycle.validatePlan(flow,report)).isNotNull();
        var proof=scenario.putObject("proof").put("source","重整後讀取同一筆購物車")
                .put("alternative","同版瀏覽器重驗").put("producer",team.nodes().get("implementation").role())
                .put("verifier","tester").put("required_at","verification");
        assertThat(com.zipe.aiteam.review.EvidenceCycle.validatePlan(flow,report)).isNull();
        proof.put("producer","tester");
        assertThat(com.zipe.aiteam.review.EvidenceCycle.validatePlan(flow,report)).isNotNull();
        int hold=com.zipe.aiteam.review.EvidenceCycle.reserve(flow,LiveSupervisor.Priority.DISPATCH,false);
        assertThat(hold).isEqualTo(2);
        for(int i=0;i<2;i++) supervisor.decision("42","stage",LiveSupervisor.Priority.DISPATCH,"case"+i,false,false,hold,
                facts->new LiveSupervisor.Assessment("ALIGNED",LiveSupervisor.Concern.ROLE,"checked"));
        assertThat(supervisor.budget("42")).containsEntry("remaining",2);
    }

    boolean requireProof;
    boolean supplyRead;
    boolean objectOnce;
    String recovery="REVISE", patchAction="REVISE";

    void scoped() throws Exception {
        cycle();
        ObjectNode tree=json.valueToTree(flow.snapshot.definition());
        tree.withObject("/project/autonomy").put("scopeRecovery",true).put("autonomousResolution",true).put("capabilityPlanning",true);
        tree.withObject("/resources").put("enabled",true);
        flow.snapshot=new TeamDefinition.Snapshot("scoped",json.treeToValue(tree,TeamDefinition.class),
                repo.toString(),flow.snapshot.assets());
        requireProof=true;
        wire();
    }
    @Test void scopedRoutesCannotTreatAnInferenceAsAnOwnerDecision() throws Exception {
        scoped();
        flow.node="triage";
        var team=flow.snapshot.definition();
        var triage=team.nodes().get(flow.node);
        String prompt=AutonomousResolution.instructions(flow,triage);
        assertThat(prompt).contains("退回","未要求","intake");
        var intake=team.nodes().get("intake");
        assertThat(AutonomousResolution.instructions(flow,intake)).contains("明示禁止","verification_scope");
        var schema=json.readTree(AutonomousResolution.schema(flow.snapshot.assets().get(intake.schema()),flow,intake));
        assertThat(schema.at("/properties/delivery_checks/items/required").toString()).contains("product_scope","verification_scope","authority");
        var entry=report.putArray("resolution").addObject().put("blocker","OWNER");
        var checks=entry.putArray("resource_checks");
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(flow,entry,()->fail("不得消耗監督額度"))).isFalse();
        assertThat(com.zipe.aiteam.review.ResourcePolicy.retry(flow,report)).contains("intake");
        for(String id:new TreeSet<>(triage.routes().values())) {
            var target=team.nodes().get(id);
            if(target!=null && target.kind()==TeamDefinition.Kind.AGENT)
                checks.addObject().put("node",id).put("operation","").put("basis","需求第 4 條明文禁止外部部署").put("remaining","無獲准環境");
        }
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(flow,entry,()->true)).isFalse();
        assertThat(com.zipe.aiteam.review.ResourcePolicy.confirm(flow,entry,()->false)).isTrue();
        assertThat(com.zipe.aiteam.review.EvidenceCycle.reserve(flow,LiveSupervisor.Priority.INCIDENT,false)).isOne();
    }
    @Test void explicitProhibitionCannotSealAConflictingDraft() throws Exception {
        scoped();
        var row=json.createObjectNode();
        com.zipe.aiteam.review.ResourcePolicy.deliveryFields(flow).forEach(k->row.put(k,"依版本 1 核對"));
        row.put("authority","禁止傳送至外部").put("verification_scope","外部平台驗收").put("scope_status","CONFLICT");
        assertThatThrownBy(()->com.zipe.aiteam.review.ResourcePolicy.validateScope(flow,row,"B1"))
                .hasMessageContaining("B1").hasMessageContaining("不得自行解除禁令");
        row.put("verification_scope","已登錄的隔離測試").put("scope_status","COMPATIBLE");
        com.zipe.aiteam.review.ResourcePolicy.validateScope(flow,row,"B1");
        row.remove("authority");
        assertThatThrownBy(()->com.zipe.aiteam.review.ResourcePolicy.validateScope(flow,row,"B1")).hasMessageContaining("authority");
    }
    @Test void summaryCannotCloseScopedRecovery() throws Exception {
        scoped();
        assertThatThrownBy(this::check).isInstanceOf(IllegalArgumentException.class);
        assertThat(states).contains(State.VERIFYING,State.BLOCKED).doesNotContain(State.VERIFIED);
    }
    @Test void freshObjectionReusesDiagnosisAndRequiresIndependentRead() throws Exception {
        scoped();
        supplyRead=true;
        objectOnce=true;
        report.withObject("/handoff").put("role","tester").put("reason","原始理由");
        var outcome=check();
        assertThat(outcome.assignment().role()).isEqualTo("tester");
        assertThat(states).containsExactly(State.DETECTED,State.DIAGNOSED,State.ASSIGNED,State.RETURNED,State.VERIFYING,State.VERIFIED);
        assertThat(calls).hasSize(3);
        assertThat(supervisor.budget("42")).containsEntry("remaining",1);
    }
    @ParameterizedTest
    @ValueSource(strings={"REPLAN","REVISE"})
    void replanUsesOriginalReadOnlyStageAndIndependentVerification(String choice) throws Exception {
        scoped();
        objectOnce=true;
        recovery=choice;
        patchAction="REPLAN";
        report.withObject("/handoff").put("role","tester").put("reason","待釐清");
        assertThatThrownBy(this::check).isInstanceOf(ReplanRequested.class);
        assertThat(calls).hasSize(choice.equals("REPLAN")?1:2);
        assertThat(flow.systemRetries).containsKey(flow.node+AgentDispatch.FORMAT_RETRY);
        flow.pendingDispatchReview=null;
        flow=json.readValue(json.writeValueAsBytes(flow),FlowRun.class);
        supplyRead=true;
        report.withObject("/handoff").put("instruction","依已確認的隔離範圍設計購物車測試");
        assertThat(check().assignment().role()).isEqualTo("tester");
        assertThat(flow.dispatchReplan).isNull();
        assertThat(states).endsWith(State.VERIFYING,State.VERIFIED);
        assertThat(supervisor.budget("42")).containsEntry("remaining",1);
    }
    @ParameterizedTest
    @ValueSource(strings={"same","missingRead","version"})
    void replanCannotBypassValidationOrRetryAgain(String mode) throws Exception {
        scoped();
        objectOnce=true;
        recovery="REPLAN";
        report.withObject("/handoff").put("role","tester");
        assertThatThrownBy(this::check).isInstanceOf(ReplanRequested.class);
        flow.pendingDispatchReview=null;
        if(!mode.equals("same")) report.withObject("/handoff").put("instruction","核對商品清單");
        if(mode.equals("version")) flow.baselineRevision="changed";
        assertThatThrownBy(this::check).isInstanceOf(Fault.class);
        int used=calls.size();
        assertThatThrownBy(this::check).isInstanceOf(Fault.class);
        assertThat(calls).hasSize(used);
        assertThat(states).doesNotContain(State.VERIFIED);
    }
    @Test void explicitBlockDoesNotSpendARepairOrTriggerAnotherDiagnosis() throws Exception {
        scoped();
        objectOnce=true;
        recovery="BLOCK";
        report.withObject("/handoff").put("role","tester");
        assertThatThrownBy(this::check).hasMessageContaining("請補查交接原文");
        assertThat(states).containsExactly(State.DETECTED,State.DIAGNOSED,State.BLOCKED);
        assertThat(calls).hasSize(1);
        assertThat(flow.systemRetries).doesNotContainKey(flow.node+AgentDispatch.FORMAT_RETRY);
    }
    void wire() throws Exception {
        var props=mock(AiTeamProperties.class);
        when(props.homePath()).thenReturn(tmp);
        when(props.logsPath()).thenReturn(tmp.resolve("logs"));
        when(props.userHome()).thenReturn(tmp.resolve("user"));
        Files.createDirectories(tmp.resolve("flow-assets").resolve(task.id()).resolve(flow.snapshot.revision()));
        var runtimes=new ArrayList<AgentRuntime>();
        for(String id:List.of("claude-code","codex")) {
            var runtime=mock(AgentRuntime.class);
            when(runtime.id()).thenReturn(id);
            when(runtime.sessionTranscript(any(),eq("fresh"))).thenReturn(Optional.of(tmp.resolve("session.jsonl")));
            when(runtime.statePaths(any())).thenReturn(List.of(tmp.resolve("state")));
            when(runtime.escalationPins(any())).thenReturn(List.of());
            when(runtime.permitsCommand(any(),any())).thenReturn(true);
            when(runtime.execute(any(),any())).thenAnswer(call->{
                AgentRuntime.RuntimeRequest r=call.getArgument(0);
                calls.add(r.role());
                return result(answer(r));
            });
            runtimes.add(runtime);
        }
        var audit=mock(AuditLog.class);
        var store=mock(TaskStore.class);
        doAnswer(invocation->{
            FlowRun saved=invocation.getArgument(1);
            var decoded=json.readValue(json.writeValueAsBytes(saved),FlowRun.class);
            states.add(decoded.dispatchIncidents.values().iterator().next().state());
            return null;
        }).when(store).saveFlow(any(),any());
        var ws=mock(WorkspaceManager.class);
        when(ws.pathFor(task.id())).thenReturn(repo);
        var exec=new ConfiguredExecutor(props,new RuntimeRegistry(runtimes),mock(ExecutionSandbox.class),ws,store);
        supervisor=new LiveSupervisor(props,audit,true,true);
        ReflectionTestUtils.setField(exec,"supervisor",supervisor);
        reports=new FlowReports(null,null,props,store,exec,ws,null,audit,null,null,null,null,null,null);
    }
    AgentRuntime.RuntimeResult result(JsonNode answer) {
        return new AgentRuntime.RuntimeResult("fresh","",answer,null,false,null,"",null);
    }
    JsonNode answer(AgentRuntime.RuntimeRequest r) throws Exception {
        var keys=json.readTree(r.jsonSchema()).path("properties");
        if(keys.has("sources")) {
            assertThat(Files.readString(r.systemPromptFile())).contains("開啟依據原檔").doesNotContain("只看提供的摘要");
            var item=json.createObjectNode().put("verdict","ALIGNED").put("concern","ROLE").put("evidence","依據交接規格");
            var files=item.putArray("sources");
            if(supplyRead) {
                files.add("contract.md");
                Files.writeString(tmp.resolve("session.jsonl"),"""
                        {"sessionId":"fresh","timestamp":"%s","type":"assistant","message":{"content":[{"type":"tool_use","id":"a","name":"Read","input":{"file_path":"contract.md"}}]}}
                        {"sessionId":"fresh","timestamp":"%s","type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"a","content":"test plan"}]}}
                        """.formatted(java.time.Instant.now(),java.time.Instant.now()));
            }
            return item;
        }
        if(requireProof && objectOnce && keys.has("verdict")) {
            objectOnce=false;
            return json.createObjectNode().put("verdict","NEEDS_EVIDENCE").put("concern","ROLE").put("evidence","請補查交接原文").put("recovery",recovery);
        }
        if(keys.has("incident")) {
            var event=flow.dispatchIncidents.values().iterator().next();
            return json.valueToTree(new Order(event.id(),"REVISE",event.producer(),"候選無此角色","更正選角","確認測試專業"));
        }
        if(keys.has("action") && keys.has("role"))
            return json.createObjectNode().put("action",patchAction).put("role","tester").put("reason","符合 test.plan");
        if(keys.has("reason")) return json.createObjectNode().put("role","tester").put("reason","符合 test.plan");
        return json.createObjectNode().put("verdict","ALIGNED").put("concern","ROLE").put("evidence","已核對 tester 職責");
    }
    Outcome check() {
        return reports.checkDispatch(task,flow,flow.snapshot.definition().nodes().get(flow.node),next,report,null,null,null,null,flow.snapshot.definition().nodes().get(flow.node).role());
    }
    @Test void wrongProposalIsRepairedByItsProducerAndIndependentlyVerified() {
        var outcome=check();
        assertThat(outcome.assignment().role()).isEqualTo("tester");
        assertThat(outcome.report().at("/handoff/instruction")).isEqualTo(report.at("/handoff/instruction"));
        assertThat(report.at("/handoff/role").asText()).isEqualTo("invalid");
        assertThat(calls).hasSize(3);
        assertThat(calls.get(0)).endsWith(SUPERVISOR);
        assertThat(calls.get(1)).endsWith("coordinator");
        assertThat(calls.get(2)).endsWith(".live");
        assertThat(states).containsExactly(State.DETECTED,State.DIAGNOSED,State.ASSIGNED,State.RETURNED,State.VERIFYING,State.VERIFIED);
        assertThat(flow.assignmentHistory).isEmpty();
    }
    @Test void centralOrderChangesOnlyRoleAndReason() throws Exception {
        ObjectNode definition=json.valueToTree(flow.snapshot.definition());
        CentralDispatchTest.enable(definition);
        var team=json.treeToValue(definition,TeamDefinition.class);
        flow.snapshot=new TeamDefinition.Snapshot("central",team,repo.toString(),flow.snapshot.assets());
        flow.node="triage";
        flow.baselineRevision="base";
        flow.receipts.put("intake",json.readTree("""
                {"requirements":[{"acceptance_items":[{"id":"AC1"}]}]}
                """));
        report=json.createObjectNode().put("route","plan");
        var work=report.putObject("work_order").put("node","plan").put("objective","測試計畫")
                .put("reason","不合格").put("role","unknown").put("rework","重新核對");
        work.putArray("acceptance_ids").add("AC1");
        work.putArray("deliverables").add("測試計畫");
        work.putArray("completion_criteria").add("核對 AC1");
        var fixed=check();
        var order=CentralDispatch.parse(flow,team.nodes().get(flow.node),next,fixed.report());
        assertThat(order.role()).isEqualTo("tester");
        assertThat(order.acceptanceIds()).containsExactly("AC1");
        assertThat(work.path("role").asText()).isEqualTo("unknown");
        assertThat(calls.get(1)).endsWith(COORDINATOR);
    }

    @Test void restartUsesOriginalStageWithMatchingScopeOnly() throws Exception {
        flow.activeNode=flow.node;
        var node=flow.snapshot.definition().nodes().get(flow.node);
        var marker=json.createArrayNode().add("denied");
        var event=new Event("key",flow.node,next,"coordinator",Kind.PROPOSAL,"handoff","invalid",List.of("tester"),
                "version",State.RETURNED,null,null,"待驗");
        flow.dispatchIncidents.put("key",event);
        DispatchRecovery.pin(flow,event,report,marker,node.role());
        task.putStage(new com.zipe.aiteam.task.StageOutcome(flow.node,null,report,null,1));
        var restored=json.readValue(json.writeValueAsBytes(flow),FlowRun.class);
        JsonNode result=DispatchRecovery.resume(restored,node,task,target->"version",
                ()->{throw new AssertionError("重複執行");},AgentRuntime.RuntimeResult::permissionDenials);
        assertThat(result).isEqualTo(marker);
        assertThatThrownBy(()->DispatchRecovery.resume(restored,node,task,target->"new",()->false,r->true))
                .hasMessageContaining("禁止自動重送");
        report.put("route","another");
        assertThatThrownBy(()->DispatchRecovery.resume(restored,node,task,target->"version",()->false,r->true))
                .hasMessageContaining("收據");
    }

    @Test void noRecursiveRepairWhenDeliveryIsUncertain() throws Exception {
        check();
        var e=flow.dispatchIncidents.values().iterator().next();
        flow.dispatchIncidents.put(e.id(),new Event(e.id(),e.source(),e.target(),e.producer(),e.kind(),e.field(),e.actual(),
                e.eligible(),e.version(),State.ASSIGNED,e.order(),null,"等待收據"));
        flow=json.readValue(json.writeValueAsBytes(flow),FlowRun.class);
        calls.clear();
        assertThatThrownBy(this::check).hasMessageContaining("禁止重送");
        assertThat(calls).isEmpty();
    }

    @Test void terminalWithoutAgentNeverCreatesAnIncident() {
        report.remove("handoff");
        next="human";
        assertThat(check().assignment()).isNull();
        assertThat(calls).isEmpty();
        assertThat(flow.dispatchIncidents).isEmpty();
    }
    @Test void invalidEvidenceAndPartialRepliesCannotBeUsed() {
        var denied=new AgentRuntime.RuntimeResult("id","",report,null,false,null,null,json.createArrayNode().add("DENIED"));
        assertThatThrownBy(()->DispatchRecovery.verified(denied,true)).isInstanceOf(Fault.class);
        assertThatThrownBy(()->DispatchRecovery.checked(result(null))).isInstanceOf(Fault.class);
        var truncated=json.createObjectNode().put("role","tester");
        assertThatThrownBy(()->AgentPolicy.confirmOrRecheck(flow,"coordinator",List.of("tester","builder"),
                "tester","facts",truncated,null,s->{},IllegalArgumentException::new)).isInstanceOf(Fault.class);
    }
    @ParameterizedTest @ValueSource(strings={"EVIDENCE","REPLAN","BLOCK"})
    void adviceIsNotProofAndCannotProduceAnAssignment(String action) {
        String owner=switch(action) { case "EVIDENCE" -> "tester"; case "REPLAN" -> COORDINATOR; default -> ""; };
        var ctx=new Context(flow,"42","coordinator","implementation","handoff","retry",Map::of,()->"version",
                new Channel() {
                    public JsonNode call(Request request) {
                        calls.add(request.actor());
                        if(request.diagnosis()) return json.valueToTree(new Order(request.id(),action,owner,
                                "未取得必要工具","查替代方案","重驗候選"));
                        return json.createObjectNode().put("finding","替代驗證入口").put("source","project");
                    }
                    public void checkpoint(Event e){states.add(e.state());}
                });
        assertThatThrownBy(()->DispatchRecovery.execute(ctx,report,(candidate,decision,id)->{
            throw new Fault(Kind.ELIGIBILITY,"無合格候選");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).containsExactlyElementsOf(owner.isEmpty()?List.of(SUPERVISOR):List.of(SUPERVISOR,owner));
        assertThat(states).endsWith(State.BLOCKED).doesNotContain(State.VERIFIED);
        assertThat(flow.assignmentHistory).isEmpty();
    }
    @Test void newSnapshotsRejectInvalidDispatchThenAcceptCorrectionWithoutSupervisor() throws Exception {
        var root=Files.createDirectories(tmp.resolve("teams"));
        try(var files=Files.walk(Path.of("teams"))) {
            for(var src:files.filter(Files::isRegularFile).toList()) {
                var dest=root.resolve(Path.of("teams").relativize(src));
                Files.createDirectories(dest.getParent());
                Files.copy(src,dest);
            }
        }
        var config=root.resolve("node-web.json");
        var tree=(ObjectNode)json.readTree(config.toFile());
        tree.withObject("/project/autonomy").put("dispatchRecovery",true);
        json.writeValue(config.toFile(),tree);
        var env=Map.of("AI_TEAM_SYSTEM_AGENTS","true","AI_TEAM_NODE_REPO",repo.toString());
        var loaded=TeamCatalog.load(config,env::get);
        assertThat(loaded.assets()).doesNotContainKeys(DispatchRecovery.SCHEMA,DispatchRecovery.PROMPT);
        assertThat(DispatchRecovery.enabled(loaded.definition())).isFalse();
        flow=new FlowRun(json.readValue(json.writeValueAsBytes(loaded),TeamDefinition.Snapshot.class));
        wire();
        assertThatThrownBy(this::check).isInstanceOf(AgentDispatch.HandoffFormat.class);
        assertThat(flow.dispatchIncidents).isEmpty();
        ((ObjectNode)report.path("handoff")).put("role","tester");
        assertThat(check().assignment().role()).isEqualTo("tester");
        assertThat(calls).isEmpty();
        assertThatThrownBy(()->TeamCatalog.load(config,k->k.equals("AI_TEAM_SYSTEM_AGENTS")?"false":env.get(k)))
                .hasMessageContaining("dispatchRecovery");
        var old=TeamCatalog.load(Path.of("teams/node-web.json"),env::get);
        assertThat(DispatchRecovery.enabled(old.definition())).isFalse();
        assertThat(json.writeValueAsString(old.definition())).doesNotContain("dispatchRecovery");
    }

    @Test void missingBudgetDoesNotMeanAligned() {
        ReflectionTestUtils.setField(supervisor,"limit",0);
        assertThatThrownBy(this::check).hasMessageContaining("UNAVAILABLE").isInstanceOf(IllegalArgumentException.class);
        assertThat(flow.systemRetries).doesNotContainKey(flow.node+AgentDispatch.FORMAT_RETRY);
        assertThat(calls).isEmpty();
        assertThat(states).endsWith(State.BLOCKED);
    }
    @Test void noFinalReviewNoAdvance() {
        ReflectionTestUtils.setField(supervisor,"limit",1);
        assertThatThrownBy(this::check).isInstanceOf(IllegalArgumentException.class);
        assertThat(states).endsWith(State.BLOCKED);
        assertThat(flow.assignmentHistory).isEmpty();
    }
    @ParameterizedTest @ValueSource(ints={499,500,501,502,555,1500})
    void noDisplayLimitOnEvidence(int length) {
        var reason="依據".repeat(length/2)+"文".repeat(length%2);
        var proof=confirm(flow,"coordinator",List.of("tester","builder"),"tester","facts",
                (a,b,c,d)->result(json.createObjectNode().put("role","tester").put("reason",reason)),s->{},IllegalArgumentException::new);
        assertThat(proof).endsWith(reason);
    }
    @Test void blankReasonAndMissingFieldsAreInvalid() {
        for(String reason:List.of("","  ")) assertThatThrownBy(()->confirm(flow,"coordinator",List.of("tester","builder"),"tester","facts",
                (a,b,c,d)->result(json.createObjectNode().put("role","tester").put("reason",reason)),s->{},IllegalArgumentException::new))
                .isInstanceOf(Fault.class).hasMessageContaining("非空白");
    }

    @ParameterizedTest @ValueSource(strings={"wrongOwner","wrongId","extraField","wrongRole","stale","noChange","denied"})
    void invalidRepairsNeverReachAcceptance(String mode) {
        var version=new java.util.concurrent.atomic.AtomicReference<>("a");
        var ctx=new Context(flow,"42","coordinator","plan","handoff","retry",()->Map.of("tester",List.of()),version::get,
                new Channel(){
                    public JsonNode call(Request r) {
                        if(mode.equals("denied")) throw new SecurityException();
                        if(r.diagnosis()) return json.valueToTree(new Order(mode.equals("wrongId")?"stale":r.id(),"REVISE",
                                mode.equals("wrongOwner")?"builder":"coordinator","原角色不符","修正","核對"));
                        if(mode.equals("stale")) version.set("b");
                        var reply=json.createObjectNode().put("role",mode.equals("wrongRole")?"builder":"tester").put("reason","排程");
                        if(mode.equals("extraField")) reply.put("instruction","新增操作");
                        return reply;
                    }
                    public void checkpoint(Event e){states.add(e.state());}
                });
        if(mode.equals("noChange")) report.withObject("/handoff").put("role","tester");
        assertThatThrownBy(()->DispatchRecovery.execute(ctx,report,(doc,decision,id)->{
            if(!id.isBlank()) throw new AssertionError("invalid repair reached recheck");
            throw new IllegalArgumentException("不合格");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(states).endsWith(State.BLOCKED);
    }
}
