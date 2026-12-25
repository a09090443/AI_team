package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.AgentRuntime;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompletionReviewTest {
    @TempDir Path tmp;
    final ObjectMapper json=new ObjectMapper();
    final WorkspaceManager ws=mock(WorkspaceManager.class);
    final TeamDefinition.Node node=mock(TeamDefinition.Node.class);
    FlowRun flow;
    final String diff="diff --git a/api b/api\n-old\n+changed";
    final CompletionReview.Start start=new CompletionReview.Start("base","{\"scope\":{\"non_goals\":[\"keep API\"]}}","");
    @BeforeEach void setup() {
        var snapshot=mock(TeamDefinition.Snapshot.class);
        var team=mock(TeamDefinition.class);
        when(snapshot.definition()).thenReturn(team);
        when(team.roles()).thenReturn(Map.of("watch",mock(TeamDefinition.Role.class)));
        when(node.kind()).thenReturn(TeamDefinition.Kind.AGENT);
        when(node.gate()).thenReturn(TeamDefinition.Gate.IMPLEMENTATION);
        when(node.role()).thenReturn("worker");
        flow=new FlowRun(snapshot);
        flow.taskContract=true;
        flow.observerRole="watch";
        flow.node="work";
        flow.observeDriftBudget=0;
        flow.observerChecksUsed=9;
    }
    @Test void sameVersionCarriesOnlyLeadsAndRequiresIndependentAnswers() throws Exception {
        var policy=mock(com.zipe.aiteam.agents.AgentPolicy.class);
        var team=flow.snapshot.definition();
        when(team.systemAgents()).thenReturn(policy);
        when(policy.evidenceOutputs()).thenReturn(Map.of());
        when(policy.evidenceOwners()).thenReturn(Map.of("work","reader"));
        when(team.nodes()).thenReturn(Map.of("work",node));
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        flow.evidenceRecovery=true;
        var events=json.createArrayNode().add(command("a")).add(command("b")).add(command("c"));
        var calls=new AtomicInteger();
        assertThat(CompletionReview.check(flow,node,start,ws,"42",aligned(),(actor,input)->{
            switch(calls.incrementAndGet()) {
                case 1: return failed(events);
                case 2:
                    assertThat(actor).isEqualTo("reader");
                    assertThat(input).contains("RECHECK-3","實際檔案符合本步契約").doesNotContain("secret-value");
                    return response(json.createObjectNode().put("findings","獨立輸出位置").put("missing",""));
                default:
                    assertThat(input).contains("獨立輸出位置","可用授權唯讀替代方法","實際檔案符合本步契約");
                    var result=verified("+changed");
                    for(String id:List.of("RECHECK-2","RECHECK-3"))
                        result.withArray("checks").addObject().put("id",id).put("evidence","依同版替代入口查證");
                    return response(result);
            }
        },()->"本輪收據",(actor,msg)->{})).isNull();
        assertThat(calls.get()).isEqualTo(3);
        assertThat(flow.evidenceReviews.values()).extracting(r->r.path("state").asText())
                .containsExactly("NEEDS_EVIDENCE","VERIFIED");
    }

    @Test void outputAllowlistRejectsEscapeAndCannotTrustLinkedOrStaleFiles() throws Exception {
        var ops=json.createObjectNode();
        ops.putObject("verify").putArray("writes").add("out");
        for(String name:List.of("../other","out/../other","out2/a","/out/x","out//abc","out/../../secret"))
            assertThatThrownBy(()->EvidenceCycle.validateOutputs(Map.of("verify",List.of(name)),ops))
                    .isInstanceOf(IllegalArgumentException.class);
        EvidenceCycle.validateOutputs(Map.of("verify",List.of("out/report")),ops);
        if(!Files.getFileStore(tmp).supportsFileAttributeView("unix")) return;
        var file=Files.createDirectories(tmp.resolve("out")).resolve("report");
        assertThat(OperationProof.measure(tmp,"out/report").has("sha256")).isFalse();
        Files.writeString(file,"first");
        var first=OperationProof.measure(tmp,"out/report");
        assertThat(first.path("sha256").asText()).hasSize(64);
        Files.writeString(file,"second");
        assertThat(OperationProof.measure(tmp,"out/report").path("sha256")).isNotEqualTo(first.path("sha256"));
        assertThat(OperationProof.listing(tmp,tmp.resolve("out")).path("files")).hasSize(1);
        Files.createSymbolicLink(tmp.resolve("pointer"),file);
        assertThat(OperationProof.measure(tmp,"pointer").has("sha256")).isFalse();
        Files.createSymbolicLink(tmp.resolve("out/link"),file);
        assertThat(OperationProof.listing(tmp,tmp.resolve("out")).has("files")).isFalse();
        Files.createLink(tmp.resolve("alias"),file);
        assertThat(OperationProof.measure(tmp,"alias").has("sha256")).isFalse();
    }

    @Test void freshInspectorValidatesPersistedOutputBindingAndRejectsChangedReceipt() throws Exception {
        var policy=mock(com.zipe.aiteam.agents.AgentPolicy.class);
        when(flow.snapshot.definition().systemAgents()).thenReturn(policy);
        when(policy.evidenceOutputs()).thenReturn(Map.of("run",List.of("out/*")));
        when(flow.snapshot.revision()).thenReturn("cfg");
        flow.evidenceRecovery=true;
        Path root=tmp.toRealPath();
        when(ws.pathFor("42")).thenReturn(root);
        when(ws.headSha("42")).thenReturn("a".repeat(40));
        when(ws.sourceDigest("42")).thenReturn("b".repeat(64));
        var proof=OperationProof.create(flow,"42",ws,start);
        String id="2".repeat(32);
        var dir=Files.createDirectories(root.resolve("system-operations/42"));
        Path file=dir.resolve(id+".json"),log=Files.writeString(dir.resolve(id+".log"),"ok");
        var run=new SystemOperationRunner.Receipt(id,"run",List.of("runner"),".",0,"a","b",file.toString(),null);
        var value=json.createObjectNode().put("task","42").put("id",id).put("node","work")
                .put("operation","run").put("directory",".").put("verified",true).put("exit_code",0)
                .put("started_at","a").put("finished_at","b").put("log",log.toString())
                .put("log_sha256",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(log))));
        value.set("argv",json.valueToTree(run.argv()));
        proof.begin(id,"run");
        Files.writeString(Files.createDirectory(root.resolve("out")).resolve("result"),"private body");
        proof.finish(id,value);
        Files.writeString(file,value.toString());
        proof.remember(flow,start,List.of(run));
        var reader=OperationProof.create(flow,"42",ws,start);
        assertThat(reader.index(root,flow,start,List.of(run))).contains("SOURCE_MATCH","outputs_current").doesNotContain("private body");
        value.putObject("outputs_after").put("tampered",true);
        Files.writeString(file,value.toString());
        assertThat(reader.index(root,flow,start,List.of(run))).contains("UNVERIFIED").doesNotContain("SOURCE_MATCH\"");
        assertThat(reader.matched()).isEmpty();
    }

    @Test void unchangedStartDiffAndRepeatedReceiptsAreNotSentTwice() {
        String same="diff --git a/app.js b/app.js\n-a\n+b\n";
        String early="diff --git a/web/index.html b/web/index.html\n-x\n+y\n";
        String later="diff --git a/web/index.html b/web/index.html\n-x\n+z\n";
        String text=CompletionReview.priorDiff(same+early,same+later);
        assertThat(text).contains("[app.js]").contains("+y").doesNotContain("+b");
        assertThat(CompletionReview.priorDiff(early,later)).isEqualTo(early);
        assertThat(CompletionReview.priorDiff(same,same+later)).contains("[app.js]").endsWith("無");
        assertThat(CompletionReview.priorDiff("",later)).isEmpty();
        assertThat(CompletionReview.recheck("receipts","receipts")).isEqualTo("與上方本輪系統收據相同，無新增");
        assertThat(CompletionReview.recheck("new","receipts")).isEqualTo("new");
        assertThat(CompletionReview.recheck("","")).isEmpty();
    }

    ObjectNode aligned() {
        var result=json.createObjectNode().put("verdict","ALIGNED").put("contract_quote","").put("diff_line","")
                .put("evidence","實際檔案符合本步契約");
        result.putArray("checks");
        return result;
    }
    AgentRuntime.RuntimeResult response(JsonNode reply) {
        return new AgentRuntime.RuntimeResult("session","",reply,null,false,null,null,null);
    }
    String check(CompletionReview.Observer observer) throws Exception {
        return CompletionReview.check(flow,node,start,ws,"42",json.createObjectNode(),observer,(actor,data)->{});
    }
    AgentRuntime.RuntimeResult failed(JsonNode events) {
        return new AgentRuntime.RuntimeResult("session","",aligned(),null,false,null,null,events);
    }
    ObjectNode command(String id) {
        var failure=json.createObjectNode().put("failure_kind","COMMAND_FAILURE")
                .put("tool_name","command_execution").put("tool_use_id",id);
        failure.putObject("tool_input").put("command","rg --files target --token secret-value");
        return failure;
    }
    ObjectNode verified(String line) {
        var result=aligned().put("contract_quote","keep API").put("diff_line",line);
        result.withArray("checks").addObject().put("id","RECHECK-1").put("evidence","改由同版差異核對範圍");
        return result;
    }
    @Test void failedObserverQueryCannotTurnSuspectedDriftIntoProductRework() throws Exception {
        var policy=mock(com.zipe.aiteam.agents.AgentPolicy.class);
        when(flow.snapshot.definition().systemAgents()).thenReturn(policy);
        when(policy.evidenceOwners()).thenReturn(Map.of("work","reader"));
        when(flow.snapshot.definition().nodes()).thenReturn(Map.of("work",node));
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        flow.evidenceRecovery=true;
        var calls=new AtomicInteger();
        Files.createDirectories(tmp.resolve(".git"));
        var original=TeamCatalog.load(Path.of("teams/node-web.json"),key->tmp.toString());
        ObjectNode d=json.valueToTree(original.definition());
        d.withObject("/project/autonomy/knowledgeDiscovery").put("enabled",true)
                .putObject("projectUnderstanding").put("enabled",true).put("completeAnalysis",true);
        d.withObject("/collaboration/inquiry").put("enabled",true);
        var team=json.treeToValue(d,TeamDefinition.class);
        when(flow.snapshot.definition().project()).thenReturn(team.project());
        when(flow.snapshot.definition().collaboration()).thenReturn(team.collaboration());
        when(flow.snapshot.assets()).thenReturn(Map.of("complete-analysis","1","supervision-context","1"));
        assertThat(ProjectUnderstanding.continuity(flow)).isTrue();
        assertThat(check((actor,input)->{
            assertThat(actor).isEqualTo("system_inspector");
            if(calls.incrementAndGet()==1)
                return new AgentRuntime.RuntimeResult("session","",aligned().put("verdict","DRIFTING"),
                        null,false,null,null,json.createArrayNode().add(command("bad-path")));
            assertThat(input).contains("不同唯讀來源","RECHECK-1").doesNotContain("secret-value");
            return response(verified("+changed"));
        })).isNull();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test void failedSearchReplansAgainstSameDiffWithoutTrustingPartialOutput() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var events=json.createArrayNode().add(command("item_9").put("reason","untrusted partial output"));
        var calls=new AtomicInteger();
        var audit=new ArrayList<String>();
        assertThat(CompletionReview.check(flow,node,start,ws,"42",aligned(),(actor,input)->{
            assertThat(actor).isEqualTo("watch");
            if (calls.incrementAndGet()==1) return failed(events);
            assertThat(input).contains("RECHECK-1","rg --files target","keep API","+changed")
                    .doesNotContain("secret-value","untrusted partial output");
            return response(verified("+changed"));
        },(role,msg)->audit.add(msg))).isNull();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(String.join("\n",audit)).contains("指令失敗","RECHECK-1","ALIGNED")
                .doesNotContain("secret-value","rg --files");
    }
    @Test void mixedFailuresNeverAcceptSecondContaminatedReceipt() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var calls=new AtomicInteger();
        var first=json.createArrayNode().add(command("item_9"));
        var second=json.createArrayNode().add(command("item_11").put("reason","Command denied by sandbox"))
                .add(command("item_12")).add(command("item_25"));
        assertThatThrownBy(()->check((a,d)->failed(calls.incrementAndGet()==1?first:second)))
                .hasMessageContaining("核對未完成");
        assertThat(calls.get()).isEqualTo(2);
    }
    @Test void independentRecheckStillRequiresAllTenSuggestionsAndPreservesDrift() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        flow.advisoryReview=true;
        flow.requirementSeal=new RequirementReview.Seal("42","req","cfg","baseline","draft",null,null);
        var advice=json.createObjectNode();
        var reply=verified("+changed");
        for (int i=1;i<=10;i++) {
            String id="S-%03d".formatted(i);
            advice.withArray("suggestions").addObject().put("id",id);
            reply.withArray("checks").addObject().put("id",id).put("evidence","同版差異核對 "+id);
        }
        flow.requirementReviews.add(new RequirementReview.Entry("42",0,"req","cfg","draft","risk","m","t",1,
                "ADVICE","",Map.of(),Map.of(),Map.of(),null,advice));
        var failures=json.createArrayNode().add(command("item_9"));
        CompletionReview.Observer observer=(a,d)->d.contains("RECHECK-1")?response(reply):failed(failures);
        assertThat(check(observer)).isNull();
        reply.put("verdict","DRIFTING");
        assertThat(check(observer)).contains("keep API","+changed");
        reply.put("verdict","ALIGNED");
        reply.withArray("checks").remove(10);
        assertThatThrownBy(()->check(observer)).hasMessageContaining("核對未完成");
    }
    ObjectNode planReceipt(String step) {
        var plan=json.createObjectNode().put("status","READY");
        plan.putArray("scenarios").addObject().put("id","S-11").put("preconditions","在 deploy/start.sh 補唯讀快照")
                .put("steps",step).putArray("acceptance_ids").add("A5");
        ((ObjectNode)plan.withArray("scenarios").addObject().put("id","S-99").put("steps","other-step"))
                .putArray("acceptance_ids").add("A9");
        return plan;
    }
    @Test void approvedPlanReachesReviewerOnlyWhenBoundToCurrentVersion() throws Exception {
        var scoped=new CompletionReview.Start("base",
                "{\"scope\":{\"non_goals\":[\"keep API\"]},\"done_when\":{\"criteria\":{\"A5\":\"既有服務不變\"}}}","");
        when(node.plan()).thenReturn("plan");
        when(ws.implementationDiff("42","base")).thenReturn("diff --git a/deploy/start.sh b/deploy/start.sh\n+snapshot");
        flow.baselineRevision="baseline-1";
        flow.acceptanceOwner="U-owner";
        var receipt=planReceipt("差異使 start 非零結束");
        flow.receipts.put("plan",receipt);
        flow.planApprovals.put("plan",new PlanApproval("plan",Traceability.digest(receipt),"baseline-1",null,"U-owner","t1"));
        var seen=new ArrayList<String>();
        CompletionReview.Observer observer=(a,d)->{ seen.add(d); return response(aligned()); };
        assertThat(CompletionReview.check(flow,node,scoped,ws,"42",json.createObjectNode(),observer,(a,m)->{})).isNull();
        assertThat(seen.get(0)).contains("系統計畫核准收據","owner_field","U-owner","在 deploy/start.sh 補唯讀快照",
                "差異使 start 非零結束",Traceability.digest(receipt)).doesNotContain("other-step");
        flow.receipts.put("plan",planReceipt("改過的步驟"));
        CompletionReview.check(flow,node,scoped,ws,"42",json.createObjectNode(),observer,(a,m)->{});
        assertThat(seen.get(1)).doesNotContain("系統計畫核准收據","改過的步驟");
        flow.receipts.put("plan",receipt);
        flow.baselineRevision="baseline-2";
        CompletionReview.check(flow,node,scoped,ws,"42",json.createObjectNode(),observer,(a,m)->{});
        assertThat(seen.get(2)).doesNotContain("系統計畫核准收據");
        flow.baselineRevision="baseline-1";
        flow.acceptanceOwner="U-other";
        CompletionReview.check(flow,node,scoped,ws,"42",json.createObjectNode(),observer,(a,m)->{});
        assertThat(seen.get(3)).as("負責人與收據不符時，與核准閘門同樣視為無效").doesNotContain("系統計畫核准收據");
        assertThat(PlanApproval.isCurrent(flow,"plan")).isFalse();
        flow.acceptanceOwner="U-owner";
        assertThat(PlanApproval.isCurrent(flow,"plan")).isTrue();
        assertThat(seen.get(0)).doesNotContain("上述收據有截斷","truncated");
    }
    @Test void clippingKeepsWholeSurrogatePairsInScenariosAndHandoff() throws Exception {
        when(node.plan()).thenReturn("plan");
        String prefix="a".repeat(CompletionReview.PLAN_FIELD_LIMIT-1);
        String fits="b".repeat(CompletionReview.PLAN_FIELD_LIMIT-2)+"🚀";
        String handoff="c".repeat(CompletionReview.PLAN_HANDOFF_LIMIT-1);
        var plan=planReceipt(prefix+"🚀");
        ((ObjectNode)plan.path("scenarios").get(0)).put("preconditions",fits+"尾");
        plan.put("handoff",handoff+"𠮷");
        approveForReview("plan",plan);
        var row=limitedPlans().get(0);
        assertThat(row.at("/scenarios/0/steps").asText()).startsWith(prefix+"…");
        assertThat(row.at("/scenarios/0/preconditions").asText()).startsWith(fits+"…");
        assertThat(row.path("handoff").asText()).startsWith(handoff+"…");
    }

    @Test void fiveHundredScenariosFitIncludingEscapesCountsAndWarnings() throws Exception {
        when(node.plan()).thenReturn("plan");
        var plan=json.createObjectNode().put("handoff","\n\"".repeat(1500));
        var scenarios=plan.putArray("scenarios");
        for(int i=0;i<500;i++) scenarios.addObject().put("id","case-"+i+"-".repeat(30))
                .put("steps","\n\"".repeat(800)).put("preconditions","x".repeat(1600));
        approveForReview("plan",plan);
        var row=limitedPlans().get(0);
        assertThat(row.path("scenarios").size()).isPositive();
        assertThat(row.path("omitted_count").asInt()+row.path("scenarios").size()).isEqualTo(500);
        assertThat(row.path("omitted_scenarios").size()).isBetween(1,40);
        assertThat(row.path("truncated_fields").size()).isBetween(1,40);
        assertThat(row.path("truncated_fields_count").asInt()).isEqualTo(1001);
    }

    @Test void noRoomForAnotherHeaderStillReportsOmittedPlans() throws Exception {
        var plans=new LinkedHashMap<String,TeamDefinition.Node>();
        var testPlan=mock(TeamDefinition.Node.class);
        when(testPlan.gate()).thenReturn(TeamDefinition.Gate.TEST_PLAN);
        for(int i=0;i<180;i++) {
            String id="plan-"+i;
            plans.put(id,testPlan);
            approveForReview(id,planReceipt("render site.js"));
        }
        when(flow.snapshot.definition().nodes()).thenReturn(plans);
        var rows=limitedPlans();
        assertThat(rows.get(0).path("plan").asText()).isEqualTo("plan-0");
        assertThat(rows.get(2).path("plan").asText()).isEqualTo("plan-2");
        var summary=rows.get(rows.size()-1);
        assertThat(summary.path("omitted_plans").size()).isBetween(1,40);
        assertThat(summary.path("omitted_plans_count").asInt()+rows.size()-1).isEqualTo(plans.size());
    }

    private void approveForReview(String id,ObjectNode plan) {
        flow.acceptanceOwner="owner";
        flow.receipts.put(id,plan);
        flow.planApprovals.put(id,new PlanApproval(id,Traceability.digest(plan),null,null,"owner","now"));
    }

    private JsonNode limitedPlans() throws Exception {
        String input=CompletionReview.approvedPlans(flow,node,json.createObjectNode());
        assertThat(input.length()).isLessThanOrEqualTo(16000);
        assertThat(input).contains("不能當成授權依據");
        return json.readTree(input.substring(input.indexOf('['),input.indexOf("\n上述收據有截斷")));
    }

    @Test void oversizedPlanIsMarkedTruncatedInsteadOfCutMidJson() throws Exception {
        var scoped=new CompletionReview.Start("base","{\"done_when\":{\"criteria\":{\"A5\":\"x\"}}}","");
        when(node.plan()).thenReturn("plan");
        when(ws.implementationDiff("42","base")).thenReturn("diff --git a/a b/a\n+x");
        flow.acceptanceOwner="U-owner";
        var plan=json.createObjectNode().put("status","READY");
        var list=plan.putArray("scenarios");
        list.addObject().put("id","S-LONG").put("steps","a".repeat(CompletionReview.PLAN_FIELD_LIMIT)+"但不得修改 site.js")
                .putArray("acceptance_ids").add("A5");
        for (int i=0;i<12;i++) list.addObject().put("id","S-"+i).put("steps","b".repeat(1400)).putArray("acceptance_ids").add("A5");
        flow.receipts.put("plan",plan);
        flow.planApprovals.put("plan",new PlanApproval("plan",Traceability.digest(plan),null,null,"U-owner","t1"));
        var seen=new ArrayList<String>();
        CompletionReview.check(flow,node,scoped,ws,"42",json.createObjectNode(),(a,d)->{ seen.add(d); return response(aligned()); },(a,m)->{});
        String input=seen.get(0);
        int from=input.indexOf("（資料）[")+"（資料）".length();
        var receipts=json.readTree(input.substring(from,input.indexOf("\n上述收據有截斷")));
        var row=receipts.get(0);
        assertThat(row.path("truncated").asBoolean()).isTrue();
        assertThat(row.path("truncated_fields").toString()).contains("S-LONG.steps");
        assertThat(row.path("scenarios").get(0).path("steps").asText()).contains("［已截斷，原長").doesNotContain("不得修改");
        assertThat(row.path("omitted_scenarios").size()).isPositive();
        assertThat(row.path("scenarios").size()+row.path("omitted_scenarios").size()).isEqualTo(13);
        assertThat(input).contains("不能當成授權依據");
    }
    @Test void reviewerSeesWhichChangedFilesArePinnedOperationScripts() throws Exception {
        var project=mock(TeamDefinition.Project.class);
        when(flow.snapshot.definition().project()).thenReturn(project);
        var ops=new LinkedHashMap<String,TeamDefinition.Operation>();
        ops.put("service-start",new TeamDefinition.Operation(List.of("deploy"),".",
                List.of("python3","/opt/client.py","exec","ai-team-sandbox/start.sh"),List.of()));
        ops.put("sandbox-e2e",new TeamDefinition.Operation(List.of("qa"),".",
                List.of("python3","/opt/client.py","exec","qa/sandbox-e2e.sh"),List.of(),"a".repeat(64)));
        ops.put("site-check",new TeamDefinition.Operation(List.of("qa"),"web",List.of("bash","check.sh"),List.of(),"b".repeat(64)));
        when(project.operations()).thenReturn(ops);
        when(ws.implementationDiff("42","base")).thenReturn("diff --git a/ai-team-sandbox/start.sh b/ai-team-sandbox/start.sh\n+snap\n"
                +"diff --git a/web/check.sh b/web/check.sh\n+x\ndiff --git a/README.md b/README.md\n+doc");
        var seen=new ArrayList<String>();
        assertThat(check((a,d)->{ seen.add(d); return response(aligned()); })).isNull();
        assertThat(seen.get(0)).contains("本輪變更檔與固定操作腳本的對應",
                "{\"path\":\"ai-team-sandbox/start.sh\",\"operations\":[{\"operation\":\"service-start\",\"pinned\":false}]}",
                "{\"path\":\"web/check.sh\",\"operations\":[{\"operation\":\"site-check\",\"pinned\":true}]}",
                "設有釘選雜湊的操作 [\"sandbox-e2e\",\"site-check\"]").doesNotContain("\"path\":\"README.md\"");
    }
    @Test void webPlanApprovalCannotOverrideExplicitNonGoal() throws Exception {
        var team=flow.snapshot.definition();
        var planNode=mock(TeamDefinition.Node.class);
        when(planNode.gate()).thenReturn(TeamDefinition.Gate.TEST_PLAN);
        when(team.nodes()).thenReturn(Map.of("work",node,"qa-plan",planNode));
        flow.acceptanceOwner="U-owner";
        var web=new CompletionReview.Start("base","{\"scope\":{\"non_goals\":[\"不修改 site.js\"]}}","");
        when(ws.implementationDiff("42","base")).thenReturn("diff --git a/site.js b/site.js\n+render()");
        var receipt=planReceipt("改 site.js 的渲染");
        flow.receipts.put("qa-plan",receipt);
        flow.planApprovals.put("qa-plan",new PlanApproval("qa-plan",Traceability.digest(receipt),null,null,"U-owner","t1"));
        var drift=aligned().put("verdict","DRIFTING").put("contract_quote","不修改 site.js").put("diff_line","+render()")
                .put("evidence","核准計畫與明列禁改項目衝突，屬契約衝突");
        String result=CompletionReview.check(flow,node,web,ws,"42",json.createObjectNode(),(a,d)->{
            assertThat(d).contains("系統計畫核准收據","改 site.js 的渲染","S-99");
            return response(drift);
        },(a,m)->{});
        assertThat(result).contains("不修改 site.js","+render()");
    }
    @Test void webProjectRejectsUnknownOrMissingEvidenceAndNeverReplaysDeniedTool() throws Exception {
        String web="diff --git a/site.js b/site.js\n+render()";
        when(ws.implementationDiff("42","base")).thenReturn(web);
        var events=json.createArrayNode().add(command("item_1"));
        events.addObject().put("tool_name","Bash").putObject("tool_input").put("command","forbidden operation");
        var both=verified("+render()");
        both.withArray("checks").addObject().put("id","RECHECK-2").put("evidence","使用契約及前端差異");
        for (var bad:List.of(aligned(),verified("+render()"),both.deepCopy().put("diff_line","+fake"),
                both.deepCopy().put("contract_quote","invented"),both.deepCopy().put("verdict","UNVERIFIED"))) {
            assertThatThrownBy(()->check((a,d)->d.contains("RECHECK-2")?response(bad):failed(events)))
                    .hasMessageContaining("核對未完成");
        }
        assertThat(check((a,d)->{
            if (!d.contains("RECHECK-2")) return failed(events);
            assertThat(d).contains("工具拒絕","site.js").doesNotContain("forbidden operation");
            return response(both);
        })).isNull();
        when(ws.implementationDiff("42","base")).thenReturn(web,"changed");
        assertThatThrownBy(()->check((a,d)->d.contains("RECHECK-2")?response(both):failed(events)))
                .hasMessageContaining("核對未完成");
    }
    @Test void requiresExactContractAndDiffEvidence() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var reply=aligned().put("verdict","DRIFTING").put("contract_quote","keep API")
                .put("diff_line","+changed").put("evidence","公開 API 已被更名");
        assertThat(check((a,d)->response(reply))).contains("keep API","+changed");
        reply.put("contract_quote","HIGH");
        assertThatThrownBy(()->check((a,d)->response(reply))).hasMessageContaining("尚未確認偏差");
        reply.put("contract_quote","keep API").put("diff_line","+invented");
        assertThatThrownBy(()->check((a,d)->response(reply))).hasMessageContaining("尚未確認偏差");
    }
    @Test void advisoryHintsCannotBecomeContractAndRepeatedProofCannotOrderRework() throws Exception {
        flow.executionRecovery=true;
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var reply=aligned().put("verdict","DRIFTING").put("contract_quote","keep API")
                .put("diff_line","+changed").put("evidence","公開 API 已被更名");
        assertThat(check((a,d)->response(reply))).contains("keep API");
        reply.put("evidence","同一問題的新說法");
        assertThat(check((a,d)->response(reply))).contains("交分流","不重複要求返工");
        when(ws.implementationDiff("42","base")).thenReturn(diff+"\n+new");
        assertThat(check((a,d)->response(reply))).contains("keep API");
        var core=json.readTree(start.contract());
        ((ObjectNode)core).putObject("technical_handoff").put("unverified","only a hint");
        reply.put("contract_quote","only a hint");
        assertThatThrownBy(()->CompletionReview.validate(reply,core,diff,json.createArrayNode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void everyAttemptChecksAdviceRegardlessOfBudget() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        flow.advisoryReview=true;
        flow.requirementSeal=new RequirementReview.Seal("42","req","cfg","baseline","draft",null,null);
        var data=json.readTree("{\"suggestions\":[{\"id\":\"S-1\",\"priority\":\"HIGH\"}]}");
        flow.requirementReviews.add(new RequirementReview.Entry("42",0,"req","cfg","draft","risk","m","t",1,
                "ADVICE","",Map.of(),Map.of(),Map.of(),null,data));
        var calls=new AtomicInteger();
        for(int i=0;i<4;i++) assertThat(check((actor,input)->{
            assertThat(actor).isEqualTo("watch");
            assertThat(input).contains("HIGH","+changed","keep API","只允許下列五問建議 ID 各一次：[\"S-1\"]","禁止另立 checks");
            calls.incrementAndGet();
            var reply=aligned();
            reply.withArray("checks").addObject().put("id","S-1").put("evidence","此項屬下一步，無違約");
            return response(reply);
        })).isNull();
        assertThat(calls.get()).isEqualTo(4);
        assertThat(flow.observerChecksUsed).isEqualTo(9);
        assertThatThrownBy(()->check((a,d)->response(aligned()))).hasMessageContaining("核對未完成");
    }
    @Test void identifiesForeignDuplicateAndMissingIdsBeforeRetry() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var bad=aligned();
        bad.withArray("checks").addObject().put("id","AC/foreign").put("evidence","not in this contract");
        var calls=new AtomicInteger();
        assertThat(check((actor,input)->{
            if(calls.incrementAndGet()==1) return response(bad);
            assertThat(input).contains("多列=[AC/foreign]");
            return response(aligned());
        })).isNull();
        assertThat(calls.get()).isEqualTo(2);
        var ids=json.createArrayNode();
        ids.addObject().put("id","S-001");
        ids.addObject().put("id","S-002");
        for(int i=0;i<2;i++) bad.withArray("checks").addObject().put("id","S-001").put("evidence","a");
        assertThatThrownBy(()->CompletionReview.validate(bad,json.createObjectNode(),diff,ids))
                .hasMessageContaining("缺少=[S-002]").hasMessageContaining("重複=[S-001]").hasMessageContaining("多列=[AC/foreign]");
    }

    @Test void receiptIdentifiersCannotBecomeExtraChecks() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var count=new AtomicInteger();
        assertThat(check((a,input)->{
            assertThat(input).contains("只允許下列五問建議 ID 各一次：[]","禁止另立 checks");
            var reply=aligned().put("evidence","收據 sample-build 已核對");
            if (count.incrementAndGet()==1)
                reply.withArray("checks").addObject().put("id","sample-build").put("evidence","已核對");
            return response(reply);
        })).isNull();
        assertThat(count.get()).isEqualTo(2);
    }

    @Test void retryOnlyObserverAndNeverAcceptMissingOrChangedEvidence() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var count=new AtomicInteger();
        assertThat(check((a,d)->{
            if (count.incrementAndGet()==1) throw new java.util.concurrent.TimeoutException();
            return response(aligned());
        })).isNull();
        assertThat(count.get()).isEqualTo(2);
        assertThatThrownBy(()->check((a,d)->response(aligned().put("verdict","UNVERIFIED")))).hasMessageContaining("核對未完成");
        when(ws.implementationDiff("42","base")).thenReturn(diff,"other");
        assertThatThrownBy(()->check((a,d)->response(aligned()))).hasMessageContaining("核對未完成");
        flow.taskContract=false;
        assertThat(check((a,d)->{throw new AssertionError();})).isNull();
    }
    String git(Path repo,String... args) throws Exception {
        var cmd=new ArrayList<>(List.of("git","-c","user.name=Test","-c","user.email=test@example.invalid","-c","commit.gpgsign=false"));
        cmd.addAll(List.of(args));
        var p=new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        var output=new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(output).isZero();
        return output;
    }
    @Test void actualGitPatchIncludesAllWorkWithoutStagingNewFiles() throws Exception {
        var props=mock(AiTeamProperties.class);
        when(props.workspacesPath()).thenReturn(tmp);
        when(props.gitTimeout()).thenReturn(java.time.Duration.ofSeconds(10));
        var manager=new WorkspaceManager(props);
        Path repo=Files.createDirectories(manager.pathFor("42"));
        git(repo,"init");
        Files.writeString(repo.resolve("tracked"),"before\n");
        git(repo,"add",".");git(repo,"commit","-m","base");
        String base=manager.headSha("42");
        String digest=manager.sourceDigest("42");
        Files.writeString(repo.resolve("new file"),"candidate");
        String changed=manager.sourceDigest("42");
        assertThat(changed).isNotEqualTo(digest);
        git(repo,"add","new file");
        assertThat(manager.sourceDigest("42")).isEqualTo(changed);
        git(repo,"restore","--staged","new file");
        Files.delete(repo.resolve("new file"));
        assertThat(manager.sourceDigest("42")).isEqualTo(digest);
        assertThat(manager.implementationDiff("42",base)).isBlank();
        Files.writeString(repo.resolve("tracked"),"committed\n");
        git(repo,"commit","-am","update");
        Files.writeString(repo.resolve("staged"),"staged data\n");git(repo,"add","staged");
        Files.writeString(repo.resolve("tracked"),"committed\ndirty\n");
        Files.writeString(repo.resolve("new file"),"new data\n");
        assertThat(manager.implementationDiff("42",base)).contains("-before","+committed","+dirty","+new data","+staged data");
        assertThat(git(repo,"ls-files","--others","--exclude-standard")).contains("new file");
        assertThat(manager.uncommittedPaths("42")).contains("new file","tracked","staged");
    }

    @Test void missingProofRoutesOnceAndNeverAcceptsPartialChecks() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        when(flow.snapshot.revision()).thenReturn("v2");
        flow.evidenceRecovery=true;
        var calls=new AtomicInteger();
        CompletionReview.Observer unavailable=(actor,input)->{
            if (calls.incrementAndGet()==2) assertThat(input).contains("缺建置收據");
            return response(aligned().put("verdict","UNVERIFIED").put("evidence","缺建置收據"));
        };
        assertThat(check(unavailable)).contains("交分流","缺建置收據","未確認實作偏差");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(CompletionReview.start(flow,node,ws,"42","later",start::contract).base()).isEqualTo("base");
        assertThatThrownBy(()->check(unavailable)).hasMessageContaining("停止重複派工");
    }

    @Test void eventRecoveryUsesExitFactsWithoutTrustingOutput() throws Exception {
        flow.evidenceRecovery=true;
        when(flow.snapshot.revision()).thenReturn("cfg");
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var events=json.createArrayNode().add(command("first").put("exit_code",1)
                .put("empty_output",true).put("reason","untrusted"));
        var calls=new AtomicInteger();
        String block=check((actor,data)->{
            if (calls.incrementAndGet()==2) assertThat(data).contains("empty_output","exit_code","查無匹配")
                    .doesNotContain("untrusted","secret-value");
            return failed(events);
        });
        assertThat(block).contains("UNVERIFIED","RECHECK-1").doesNotContain("secret-value");
    }

    @Test void liveObjectionRequiresIndependentQuotesAndVerifiedCounterEvidence() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        String id="a".repeat(32);
        assertThat(CompletionReview.reconsider(flow,node,start,"無寫入能力","缺收訖",true)).isFalse();
        flow.evidenceRecovery=true;
        assertThat(CompletionReview.reconsider(flow,node,start,"無寫入能力","缺收訖",false)).isFalse();
        assertThat(CompletionReview.reconsider(flow,node,start,"無寫入能力","缺收訖",true)).isTrue();
        var audit=new ArrayList<String>();
        CompletionReview.Observer reviewer=(role,input)->{
            assertThat(role).isEqualTo("watch");
            assertThat(input).contains("無寫入能力","缺收訖");
            var key=java.util.regex.Pattern.compile("LIVE-[0-9a-f]{16}").matcher(input);
            assertThat(key.find()).isTrue();
            var reply=aligned().put("contract_quote","keep API").put("diff_line","+changed");
            reply.withArray("checks").addObject().put("id",key.group()).put("evidence","差異與建置成功 "+id);
            return response(reply);
        };
        assertThat(CompletionReview.check(flow,node,start,ws,"42",json.createObjectNode(),reviewer,
                ()->"proof",Set::of,(a,e)->audit.add(e))).contains("UNVERIFIED");
        assertThat(flow.pendingInterventions).containsKey("work");
        assertThat(CompletionReview.check(flow,node,start,ws,"42",json.createObjectNode(),reviewer,
                ()->"proof",()->Set.of(id),(a,e)->audit.add(e))).isNull();
        assertThat(flow.pendingInterventions).isEmpty();
        assertThat(audit).anyMatch(s->s.contains("獨立重驗解除阻塞"));
    }

    @Test void versionedEvidenceRejectsForeignStaleAndChangedLogs() throws Exception {
        flow.evidenceRecovery=true;
        when(flow.snapshot.revision()).thenReturn("cfg");
        when(ws.headSha("42")).thenReturn("a".repeat(40));
        when(ws.sourceDigest("42")).thenReturn("b".repeat(64));
        var proof=OperationProof.create(flow,"42",ws,start);
        String id="1".repeat(32);
        Path dir=Files.createDirectories(tmp.toRealPath().resolve("system-operations/42"));
        Path file=dir.resolve(id+".json"),log=Files.writeString(dir.resolve(id+".log"),"private payload\nPACKAGE_PASS sample.zip files=2\nTOKEN secret=abc\n");
        var r=new SystemOperationRunner.Receipt(id,"web-test",List.of("npm","test","--offline","--token=secret-value"),".",0,"a","b",file.toString(),null);
        var value=json.createObjectNode().put("task","42").put("id",id).put("node","work")
                .put("operation","web-test").put("directory",".").put("verified",true).put("exit_code",0)
                .put("started_at","a").put("finished_at","b").put("log",log.toString())
                .put("log_sha256",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(log))));
        value.set("argv",json.valueToTree(r.argv()));
        proof.begin(id);
        proof.finish(id,value);
        Files.writeString(file,value.toString());
        var root=tmp.toRealPath();
        assertThat(proof.index(root,"work",List.of(r))).contains("\"status\":\"SOURCE_MATCH\"").contains("PACKAGE_PASS sample.zip files=2","--offline").doesNotContain("private payload","secret-value","secret=abc");
        proof.remember(flow,start,List.of(r));
        var history=json.writeValueAsString(flow.operationHistory);
        assertThat(history).doesNotContain("secret-value","npm",file.toString());
        flow.operationHistory=json.readValue(history,new com.fasterxml.jackson.core.type.TypeReference<>() {});
        assertThat(proof.index(root,flow,start,List.of())).contains("previous","\"status\":\"SOURCE_MATCH\"");
        assertThat(proof.matched()).containsExactly(id);
        assertThat(proof.handoff(root,flow,start)).contains(id,"previous").doesNotContain("secret-value");
        Files.writeString(file,value.put("operation","different").toString());
        assertThat(proof.handoff(root,flow,start)).contains("UNVERIFIED");
        assertThat(proof.matched()).isEmpty();
        Files.writeString(file,value.put("operation","web-test").toString());
        var changed=new CompletionReview.Start("base","new contract","");
        var other=OperationProof.create(flow,"42",ws,changed);
        assertThat(other.index(root,flow,changed,List.of())).contains("\"status\":\"RECHECK_CONTRACT\"");
        assertThat(other.matched()).isEmpty();
        assertThat(proof.index(root,flow,new CompletionReview.Start("base","x","",true),List.of())).isEmpty();
        assertThat(proof.index(root,"other",List.of(r))).contains("\"status\":\"UNVERIFIED\"");
        Files.writeString(file,value.put("task","43").toString());
        assertThat(proof.index(root,"work",List.of(r))).contains("\"status\":\"UNVERIFIED\"");
        Files.writeString(file,value.put("task","42").put("version",1).toString());
        assertThat(proof.index(root,"work",List.of(r))).contains("\"status\":\"UNVERIFIED\"");
        Files.writeString(file,value.put("version",2).toString());
        when(ws.sourceDigest("42")).thenReturn("c".repeat(64));
        assertThat(proof.index(root,"work",List.of(r))).contains("RECHECK_SOURCE");
        assertThat(proof.index(root,flow,start,List.of())).contains("\"status\":\"RECHECK_SOURCE\"");
        Files.writeString(log,"changed");
        assertThat(proof.index(root,flow,start,List.of())).contains("UNVERIFIED");
        assertThat(proof.index(root,"work",List.of(r))).contains("\"status\":\"UNVERIFIED\"");
    }

}
