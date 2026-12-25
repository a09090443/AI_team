package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.review.*;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectKnowledgeTest {
    @Test void consultationAndRecoveryKeepTheLastDraftAndOnlyResumeCurrentAnswers() throws Exception {
        enableQ0();
        f.node="intake";
        f.visits.put(f.node,2);
        String contract=Files.readString(Path.of("teams/schemas/requirements.json"));
        var initial=json.createObjectNode();
        initial.putArray("requirements").addObject().put("id","Article").putArray("acceptance_items")
                .addObject().put("id","Published").put("criterion","only published articles");
        new DraftRevision(f,contract,"request","owner").merge(f,initial);
        var saved=f.revisionDraft;
        var interim=json.createObjectNode();
        interim.putArray("requirements");
        interim.putArray("consult").addObject().put("role","tester");
        interim.withObject("/source_plan/knowledge").putArray("sources");
        new DraftRevision(f,contract,"request","owner").merge(f,interim);
        ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get(f.node),git,repo).record(interim);
        assertThat(f.revisionDraft).isSameAs(saved);
        f.consultations.add(new Consultation.Answer(f.node,1,1,0,"owner","earlier","question","why","text","LOW","source"));
        f.consultations.add(new Consultation.Answer(f.node,2,1,0,"owner","tester","question","why","text","LOW","source"));
        f.systemRetries.put(AutonomousRecovery.EXTENDED_KEY+f.node,1);
        f=json.readValue(json.writeValueAsString(f),FlowRun.class);
        var revision=new DraftRevision(f,contract,"request","owner");
        assertThat(revision.prompt()).contains("逾時恢復","tester","KEEP:0:0","Published").doesNotContain("earlier");
        assertThat(revision.schema()).contains("KEEP:0:0");
        var change=json.createObjectNode();
        var row=change.putArray("requirements").addObject().put("id","Other");
        var items=row.putArray("acceptance_items").add("KEEP:0:0");
        assertThatThrownBy(()->revision.merge(f,change)).isInstanceOf(IllegalArgumentException.class);
        row.put("id","Article");
        items.add("KEEP:0:0");
        assertThatThrownBy(()->revision.merge(f,change)).isInstanceOf(IllegalArgumentException.class);
        items.remove(1);
        items.addObject().put("id","Hidden").put("criterion","exclude unpublished");
        revision.merge(f,change);
        assertThat(change.at("/requirements/0/acceptance_items/0/criterion").asText()).isEqualTo("only published articles");
        assertThat(change.at("/requirements/0/acceptance_items/1/id").asText()).isEqualTo("Hidden");
        assertThat(new DraftRevision(f,contract,"changed","owner").prompt()).isEmpty();
    }

    private com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest q0Request() {
        return new com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest("1","inspect",repo,repo.resolve("system"),
                "original",java.util.List.of("Read"),"{\"type\":\"object\",\"properties\":{},\"required\":[]}",
                null,10,Duration.ofSeconds(300),new com.zipe.aiteam.sandbox.SandboxPolicy(java.util.List.of(),
                java.util.List.of(),512,100,30),"model","high");
    }

    private void enableQ0() throws Exception { enableQ0(false); }

    private void enableQ0(boolean complete) throws Exception {
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/knowledgeDiscovery").put("decisionReview",true)
                .putObject("projectUnderstanding").put("enabled",true).put("completeAnalysis",complete);
        d.withObject("/collaboration/inquiry").put("enabled",true).put("purposeReview",true);
        var team=json.treeToValue(d,TeamDefinition.class);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        ProjectKnowledge.pin(team,assets);
        AgentInquiry.pin(team,assets);
        f=new FlowRun(new TeamDefinition.Snapshot("q0",team,repo.toString(),assets));
    }

    private com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult replyQ0(String path,String anchor) {
        var body=json.createObjectNode().put("answer","ok");
        body.putObject("project_understanding").put("purpose","文章查詢").put("scope","檢查發佈條件")
                .put("recheck","查詢介面變更須重驗").putArray("sources").addObject()
                .put("path",path).put("anchor",anchor).put("finding","僅查已發佈文章");
        return new com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult(null,body.toString(),body,null,false,null,null,null);
    }

    @Test void serviceMayRecheckOnlyTheSameHeadOnce() throws Exception {
        enableQ0(true);
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        var service=d.withObject("/nodes/intake").deepCopy().put("gate","SERVICE").put("scope","LIMITED");
        d.withObject("/nodes").set("inspect",service);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        assets.put(SandboxE2e.QA_HANDOFF,"v1");
        f=new FlowRun(new TeamDefinition.Snapshot("new",json.treeToValue(d,TeamDefinition.class),repo.toString(),assets));
        f.node="inspect";
        var calls=new java.util.ArrayList<String>();
        var result=ProjectUnderstanding.consult(f.node,Duration.ofSeconds(60),()->head,()->false,
                (stage,hint,time)->{
                    calls.add(stage);
                    var check=ProjectUnderstanding.begin(f,"STAGE","tester",q0Request(),git);
                    return check.finish(replyQ0("guide.md","Search the published articles"+(hint.isEmpty()?" incorrect":"")));
                });
        assertThat(calls).containsExactly("inspect","inspect-q0-retry");
        assertThat(result.structuredOutput().path("answer").asText()).isEqualTo("ok");
        assets.remove(SandboxE2e.QA_HANDOFF);
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"STAGE","tester",q0Request(),git)
                .finish(replyQ0("guide.md","Search the published articles incorrect"))).hasMessageContaining("未命中");
    }

    @Test void serviceRecheckIgnoresCommandFailuresButNotPermissionDenials() throws Exception {
        enableQ0(true);
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        var service=d.withObject("/nodes/intake").deepCopy().put("gate","SERVICE").put("scope","LIMITED");
        d.withObject("/nodes").set("inspect",service);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        assets.put(SandboxE2e.QA_HANDOFF,"v1");
        f=new FlowRun(new TeamDefinition.Snapshot("new",json.treeToValue(d,TeamDefinition.class),repo.toString(),assets));
        f.node="inspect";
        var failure=json.createObjectNode().put("tool_name","command_execution").put("failure_kind","COMMAND_FAILURE");
        var failed=json.createArrayNode().add(failure.deepCopy()).add(failure.deepCopy());
        var calls=new java.util.ArrayList<String>();
        var result=ProjectUnderstanding.consult(f.node,Duration.ofSeconds(60),()->head,()->false,
                (stage,hint,time)->{
                    calls.add(stage);
                    var reply=replyQ0("guide.md","Search the published articles"+(hint.isEmpty()?" incorrect":""));
                    var check=ProjectUnderstanding.begin(f,"STAGE","tester",q0Request(),git);
                    return check.finish(new com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult(null,reply.rawText(),
                            reply.structuredOutput(),null,false,null,null,failed));
                });
        assertThat(calls).containsExactly("inspect","inspect-q0-retry");
        assertThat(result.structuredOutput().path("answer").asText()).isEqualTo("ok");
        var mixed=failed.deepCopy().add(json.createObjectNode().put("tool_name","Bash"));
        var bad=replyQ0("guide.md","Search the published articles incorrect");
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"STAGE","tester",q0Request(),git)
                .finish(new com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult(null,bad.rawText(),bad.structuredOutput(),
                        null,false,null,null,mixed))).hasMessageContaining("未命中").hasMessageContaining("請按本版原文補查");
    }

    @Test void consultationRechecksTheWholeAnswerOnceWithoutEchoingSensitiveText() throws Exception {
        enableQ0(true);
        var invalid=replyQ0("app.js","query = publishedOnly");
        var sources=(ArrayNode)invalid.structuredOutput().at("/project_understanding/sources");
        for (String anchor:java.util.List.of("const query","publishedOnly","DB_PASSWORD=\"$PASSWORD\" run.sh"))
            sources.addObject().put("path","app.js").put("anchor",anchor).put("finding","check");
        ((ObjectNode)invalid.structuredOutput()).put("answer","rejected");
        var calls=new java.util.ArrayList<String>();
        var result=ProjectUnderstanding.consult("plan-consult",Duration.ofSeconds(60),()->head,()->false,
                (stage,hint,time)->{
                    calls.add(stage);
                    var check=ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git);
                    if (calls.size()==1) return check.finish(invalid);
                    assertThat(hint).contains("來源 #4 anchor","遮蔽","8–120","短標題").doesNotContain("PASSWORD","rejected");
                    assertThat(time).isLessThan(Duration.ofSeconds(60));
                    return check.finish(replyQ0("guide.md","Search the published articles"));
                });
        assertThat(calls).containsExactly("plan-consult","plan-consult-q0-retry");
        assertThat(result.structuredOutput().path("answer").asText()).isEqualTo("ok");
        assertThat(f.understanding).extracting(r->r.path("status").asText()).containsExactly("NEEDS_EVIDENCE","CITED");
        assertThat(f.understanding.toString()).doesNotContain("PASSWORD");
    }

    @Test void consultationStopsOnRepeatedMissChangedHeadCancellationOrExhaustedTime() throws Exception {
        enableQ0();
        var calls=new java.util.ArrayList<String>();
        ProjectUnderstanding.ConsultationCall miss=(stage,hint,time)->{
            calls.add(stage);
            return ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git)
                    .finish(replyQ0("app.js","no such content"));
        };
        var budget=Duration.ofSeconds(60);
        assertThatThrownBy(()->ProjectUnderstanding.consult("q",budget,()->head,()->false,miss)).hasMessageContaining("未命中");
        assertThatThrownBy(()->ProjectUnderstanding.consult("changed",budget,()->"new",()->false,miss)).hasMessageContaining("未命中");
        assertThatThrownBy(()->ProjectUnderstanding.consult("stop",budget,()->head,()->true,miss)).hasMessageContaining("未命中");
        assertThatThrownBy(()->ProjectUnderstanding.consult("late",Duration.ofSeconds(1),()->head,()->false,miss)).hasMessageContaining("未命中");
        assertThat(calls).containsExactly("q","q-q0-retry","changed","stop","late");
    }

    @Test void consultationRejectsDuplicatePairAndDoesNotRetryOtherFailures() throws Exception {
        enableQ0();
        var duplicate=replyQ0("app.js","query = publishedOnly");
        var sources=(ArrayNode)duplicate.structuredOutput().at("/project_understanding/sources");
        sources.add(sources.get(0).deepCopy());
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git).finish(duplicate))
                .hasMessageContaining("來源 #2").hasMessageContaining("重複");
        var calls=new java.util.ArrayList<String>();
        assertThatThrownBy(()->ProjectUnderstanding.consult("q",Duration.ofSeconds(60),()->head,()->false,
                (stage,hint,time)->{ calls.add(stage); throw new AgentRuntime.RuntimeExecutionException("runtime"); }))
                .hasMessage("runtime");
        ProjectUnderstanding.consult("ok",Duration.ofSeconds(60),()->head,()->false,(stage,hint,time)->{
            calls.add(stage);
            return ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git)
                    .finish(replyQ0("app.js","query = publishedOnly"));
        });
        assertThat(calls).containsExactly("q","ok");
    }

    @Test void longAnalysisKeepsEvidenceAndRejectsInvalidAnchors() throws Exception {
        enableQ0(true);
        var req=ProjectUnderstanding.prepare(f,"tester",q0Request());
        var fields=json.readTree(req.jsonSchema()).at("/properties/project_understanding/properties");
        assertThat(fields.path("scope").has("maxLength")).isFalse();
        assertThat(fields.at("/sources/items/properties/finding").has("maxLength")).isFalse();
        assertThat(fields.at("/sources/items/properties/anchor/maxLength").asInt()).isEqualTo(120);
        assertThat(fields.at("/sources/items/properties/path/maxLength").asInt()).isEqualTo(320);
        String text="內容完整".repeat(4000);
        var response=replyQ0("app.js","query = publishedOnly");
        ((ObjectNode)response.structuredOutput().path("project_understanding")).put("scope",text);
        ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",req,git).finish(response);
        assertThat(f.understanding.getLast().path("scope").asText()).isEqualTo(text);
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",req,git)
                .finish(replyQ0("app.js","a".repeat(204)))).hasMessageContaining("來源");
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",req,git)
                .finish(replyQ0("../app.js","query = publishedOnly"))).hasMessageContaining("來源");
        enableQ0();
        assertThat(json.readTree(ProjectUnderstanding.prepare(f,"tester",q0Request()).jsonSchema())
                .at("/properties/project_understanding/properties/scope/maxLength").asInt()).isEqualTo(320);
    }

    @Test void pausedReviewKeepsThePriorBudgetAndDoesNotTurnQuotaIntoVerdict() throws Exception {
        enableQ0(true);
        scopedReport();
        assertThatThrownBy(()->evaluate(input->{ throw new com.zipe.aiteam.runtime.QuotaExceeded("no quota"); }))
                .hasCauseInstanceOf(com.zipe.aiteam.runtime.QuotaExceeded.class);
        assertThat(f.requirementReviews).isEmpty();
        assertThat(f.recoveryAttempts.toString()).contains("QUOTA_WAIT");
    }

    @Test void isolatedEditCannotChangeCheckOwnerOrApproval() throws Exception {
        enableQ0(true);
        f.node="intake";
        String schema="""
                {"type":"object","properties":{"delivery_checks":{"type":"array","items":{"type":"object",
                "properties":{"repair":{"type":"string"},"recheck":{"type":"string"}}}}}}
                """;
        var base=json.createObjectNode();
        base.putArray("delivery_checks").addObject().put("acceptance_id","A").put("owner","web")
                .put("repair","fallback").put("recheck","static");
        new DraftRevision(f,schema,"task","owner").merge(f,base);
        var edit=new DraftRevision(f,schema,"task","owner");
        var patch=json.createObjectNode();
        var change=patch.putArray("delivery_checks").addObject().put("base","KEEP:0").put("field","owner").put("value","other");
        assertThatThrownBy(()->edit.merge(f,patch)).hasMessageContaining("補正");
        change.put("field","recheck").put("value","browser and API");
        edit.merge(f,patch);
        assertThat(patch.at("/delivery_checks/0/owner").asText()).isEqualTo("web");
        assertThat(patch.at("/delivery_checks/0/recheck").asText()).isEqualTo("browser and API");
        assertThat(patch.at("/delivery_checks/0/repair").asText()).isEqualTo("fallback");
    }

    @Test void segmentedDraftRestoresExactlyAndRejectsCorruption() throws Exception {
        enableQ0(true);
        f.node="intake";
        String contract=Files.readString(Path.of("teams/schemas/requirements.json"));
        var draft=json.createObjectNode();
        String detail="驗收資料🧪".repeat(17000);
        draft.putArray("requirements").addObject().put("id","Article").put("text",detail);
        new DraftRevision(f,contract,"task","owner").merge(f,draft);
        f=json.readValue(json.writeValueAsBytes(f),FlowRun.class);
        assertThat(f.revisionDraft.segments()).hasSizeGreaterThan(1);
        var current=new DraftRevision(f,contract,"task","owner");
        var expected=json.readTree(contract).at("/properties/requirements");
        var actual=json.readTree(current.schema()).at("/properties/requirements");
        assertThat(current.matchesAlternative(f,"requirements",expected,actual)).isTrue();
        ((com.fasterxml.jackson.databind.node.ArrayNode)actual.path("anyOf")).addObject().put("type","boolean");
        assertThat(current.matchesAlternative(f,"requirements",expected,actual)).isFalse();
        assertThat(new DraftRevision(f,contract,"other","owner").matchesAlternative(f,"requirements",expected,actual)).isFalse();
        var patch=json.createObjectNode().put("requirements","KEEP");
        new DraftRevision(f,contract,"task","owner").merge(f,patch);
        assertThat(patch.at("/requirements/0/text").asText()).isEqualTo(detail);
        var saved=f.revisionDraft;
        f.revisionDraft=new DraftRevision.Saved(saved.binding(),saved.digest(),null,null,
                saved.segments().subList(1,saved.segments().size()));
        assertThatThrownBy(()->new DraftRevision(f,contract,"task","owner")).hasMessageContaining("分段");
    }

    @Test void dispatchVerifiesCurrentAlternativesAndRequiresFullHandoff() throws Exception {
        enableQ0(true);
        f.node="intake";
        var task=new Task("1","C","1.1","owner","original");
        var node=f.snapshot.definition().nodes().get(f.node);
        String contract=f.snapshot.assets().get(node.schema());
        var draft=json.createObjectNode();
        draft.putArray("requirements").addObject().put("id","Article").put("text","published");
        f.receipts.put("example",json.createObjectNode().put("reference","content".repeat(3000)));
        new DraftRevision(f,contract,"original",node.role()).merge(f,draft);
        var rev=new DraftRevision(f,contract,"original",node.role());
        assertThat(rev.schema()).contains("KEEP");
        var request=q0Request();
        var prompt=new StringBuilder("original");
        Path reference=repo.resolve("reference.json");
        HandoffContext.appendReports(prompt,f,node,reference);
        var req=ProjectUnderstanding.prepare(f,node.role(),new AgentRuntime.RuntimeRequest("1",f.node,repo,
                request.systemPromptFile(),prompt.toString(),request.allowedTools(),rev.schema(),null,10,
                request.timeout(),request.sandboxPolicy(),"model","high"));
        String system=DispatchInput.system("");
        var problems=DispatchInput.inspect(task,f,node,req,system,reference,rev);
        assertThat(problems).extracting(DispatchInput.Problem::code).doesNotContain("SCHEMA_MODE","HANDOFF_FILE");
        assertThat(DispatchInput.inspect(task,f,node,req,system,null))
                .extracting(DispatchInput.Problem::code).contains("SCHEMA_MODE","HANDOFF_FILE");
        Files.writeString(reference,"{}");
        assertThat(DispatchInput.inspect(task,f,node,req,system,reference,rev))
                .extracting(DispatchInput.Problem::code).contains("HANDOFF_FILE");
    }

    @Test void routedObserversUsePinnedReadOnlyRequestsAndIndependentDeadlines() throws Exception {
        enableQ0(true);
        var registry=mock(RuntimeRegistry.class);
        var fast=mock(AgentRuntime.class);
        var deep=mock(AgentRuntime.class);
        when(registry.require("claude-code")).thenReturn(fast);
        when(registry.require("codex")).thenReturn(deep);
        var props=mock(AiTeamProperties.class);
        when(props.logsPath()).thenReturn(repo);
        Files.createDirectories(repo.resolve("1"));
        var supervisor=new LiveSupervisor(props,null,true,true);
        var d=(ObjectNode)json.valueToTree(f.snapshot.definition());
        var route=d.withObject("/project/autonomy/knowledgeDiscovery/projectUnderstanding/reviewRouting");
        route.put("inspectorSeconds",600).put("consultSeconds",900);
        route.putObject("live").put("runtime","claude-code").put("model","fast").put("seconds",60);
        route.putObject("dispatch").put("runtime","claude-code").put("model","dispatch").put("seconds",90);
        route.putObject("deep").put("runtime","codex").put("model","check").put("reasoningEffort","medium").put("seconds",600);
        f=new FlowRun(new TeamDefinition.Snapshot("q0",json.treeToValue(d,TeamDefinition.class),repo.toString(),f.snapshot.assets()));
        for(var p:LiveSupervisor.Priority.values()) {
            var binding=supervisor.forReview(f,registry,p);
            boolean live=p==LiveSupervisor.Priority.ROUTINE, dispatch=p==LiveSupervisor.Priority.DISPATCH;
            assertThat(binding.reviewer(null)).isSameAs(live||dispatch ? fast : deep);
            assertThat(binding.assess(binding.reviewer(null),q0Request(),"a".repeat(900)+"end","facts",req->{
                assertThat(req.timeout()).isEqualTo(Duration.ofSeconds(live?60:dispatch?90:600));
                assertThat(req.maxTurns()).isEqualTo(live?2:dispatch?6:12);
                assertThat(req.model()).isEqualTo(live?"fast":dispatch?"dispatch":"check");
                assertThat(req.reasoningEffort()).isEqualTo(live||dispatch?null:"medium");
                assertThat(req.prompt()).endsWith("end");
                assertThat(req.allowedTools()).containsExactly("Read","Grep","Glob");
                assertThat(req.resumeSessionId()).isNull();
                var reply=mock(AgentRuntime.RuntimeResult.class);
                when(reply.structuredOutput()).thenReturn(json.createObjectNode().put("verdict","ALIGNED").put("evidence","verified"));
                return reply;
            })).isEqualTo("ALIGNED");
        }
        assertThat(supervisor.reviewer(null)).isNull();
    }

    @Test void completeAnalysisScalesSupervisionBudgetByPriorityOnly() throws Exception {
        var registry=mock(RuntimeRegistry.class);
        var props=mock(AiTeamProperties.class);
        when(props.logsPath()).thenReturn(repo);
        Files.createDirectories(repo.resolve("1"));
        var supervisor=new LiveSupervisor(props,null,true,true);
        for(boolean complete:new boolean[]{true,false}) {
            enableQ0(complete);
            for(var p:LiveSupervisor.Priority.values()) {
                var binding=supervisor.forReview(f,registry,p);
                boolean live=p==LiveSupervisor.Priority.ROUTINE, dispatch=p==LiveSupervisor.Priority.DISPATCH;
                assertThat(binding.assess(mock(AgentRuntime.class),q0Request(),"goal","facts",req->{
                    assertThat(req.timeout()).isEqualTo(Duration.ofSeconds(!complete||live?60:dispatch?120:300));
                    assertThat(req.maxTurns()).isEqualTo(!complete||live?2:dispatch?6:12);
                    var reply=mock(AgentRuntime.RuntimeResult.class);
                    when(reply.structuredOutput()).thenReturn(json.createObjectNode().put("verdict","ALIGNED").put("evidence","verified"));
                    return reply;
                })).isEqualTo("ALIGNED");
            }
        }
    }

    @Test void routingRejectsIncompatibleDeadlines() throws Exception {
        var fast=new ProjectKnowledge.Policy.Reviewer("claude-code","haiku",null,60);
        var deep=new ProjectKnowledge.Policy.Reviewer("codex","review","medium",600);
        assertThatThrownBy(()->new ProjectKnowledge.Policy.ReviewRouting(deep,fast,deep,600,900))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new ProjectKnowledge.Policy.ReviewRouting(fast,fast,deep,601,900))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new ProjectKnowledge.Policy.Understanding(false,true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oldContractIsUnchangedAndQ0PreservesRuntimeAndBusinessContract() throws Exception {
        var request=q0Request();
        assertThat(ProjectUnderstanding.prepare(f,"tester",request)).isSameAs(request);
        enableQ0();
        var active=ProjectUnderstanding.prepare(f,"tester",request);
        assertThat(active.sandboxPolicy()).isSameAs(request.sandboxPolicy());
        assertThat(active.reasoningEffort()).isEqualTo("high");
        assertThat(active.allowedTools()).isEqualTo(request.allowedTools());
        assertThat(json.readTree(active.jsonSchema()).path("required").toString()).contains("project_understanding");
        for (String kind:java.util.List.of("STAGE","CONSULT","LIVE_REVIEW","OBSERVER","SUPPORT","RULES")) {
            var result=ProjectUnderstanding.begin(f,kind,"tester",active,git).finish(replyQ0("app.js","query = publishedOnly"));
            assertThat(result.structuredOutput().toString()).isEqualTo("{\"answer\":\"ok\"}");
        }
        f=json.treeToValue(json.valueToTree(f),FlowRun.class);
        assertThat(f.understanding).hasSize(6);
        assertThat(f.understanding.toString()).doesNotContain("query = publishedOnly");
        assertThat(ProjectUnderstanding.prepare(f,"tester",request).prompt()).contains("app.js");
        assertThat(ProjectUnderstanding.prepare(f,"other",request).prompt()).doesNotContain("app.js");
    }

    @Test void partialMatchesOnlyGuideCorrectionAndNeverBecomeProofs() throws Exception {
        enableQ0();
        var reply=replyQ0("app.js","query = publishedOnly WRONG");
        var sources=(com.fasterxml.jackson.databind.node.ArrayNode)reply.structuredOutput().at("/project_understanding/sources");
        sources.addObject().put("path","guide.md").put("anchor","Wrong published articles").put("finding","必須補查");
        var check=ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git);
        assertThatThrownBy(()->check.finish(reply)).hasMessageContaining("#1 app.js 候選行[1]")
                .hasMessageContaining("#2 guide.md 候選行[2]");
        assertThat(f.understanding.getLast().path("sources").size()).isZero();
        assertThat(f.understanding.getLast().path("status").asText()).isEqualTo("NEEDS_EVIDENCE");
    }

    @Test void failedAttemptsFollowOnlyTheSameVisitAndNeverPromotePartialResults() throws Exception {
        enableQ0();
        var original=q0Request();
        var schema="""
                {"properties":{"title":{"maxLength":3},"routes":{"anyOf":[{"items":{"anyOf":[{"properties":{"url":{}},"required":["url"]},{"type":"string"}]}},{"type":"string"}]}}}
                """;
        var req=new com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest("1","inspect",repo,original.systemPromptFile(),
                "input",original.allowedTools(),schema,null,10,original.timeout(),original.sandboxPolicy(),"model");
        var log=repo.resolve("test.antigravity.jsonl");
        var row=json.createObjectNode();
        row.putObject("step_update").put("step_type","agent_response").put("state","DONE")
                .put("text_delta","{\"title\":\"long title\",\"routes\":[{\"secret\":\"privateTest\"},{},\"KEEP:1\"]}");
        String failed=row+"\n{\"step_update\":{\"step_type\":\"finish\",\"state\":\"ERROR\"}}\n";
        Files.writeString(log,failed+failed.replace("ERROR","DONE")+failed+"{");
        var cleanup=new com.zipe.aiteam.sandbox.SandboxUnitCleanup.Result(
                com.zipe.aiteam.sandbox.SandboxUnitCleanup.Status.UNKNOWN,"unit","");
        var timeout=new com.zipe.aiteam.runtime.RuntimeTimedOut("antigravity",req.timeout(),log,log,cleanup);
        ProjectUnderstanding.timedOut(f,"tester",req,timeout);
        f=json.readValue(json.writeValueAsString(f),FlowRun.class);
        assertThat(ProjectUnderstanding.recoveryNotice(f,"tester","inspect")).contains("$.routes[].url=2","$.title maxLength:3=2","重複違反契約","TIMEOUT_MODEL");
        assertThat(f.recoveryAttempts.toString()).doesNotContain("privateTest","secret");
        assertThat(f.revisionDraft).isNull();
        assertThat(f.systemRetries).isEmpty();
        assertThat(ProjectUnderstanding.recoveryNotice(f,"other","inspect")).doesNotContain("TIMEOUT_MODEL","$.routes");
        f.visits.merge(f.node,1,Integer::sum);
        assertThat(ProjectUnderstanding.recoveryNotice(f,"tester","inspect")).doesNotContain("TIMEOUT_MODEL","$.routes");
    }

    @Test void unsealedAdviceOnlyReachesTheMatchingDraft() throws Exception {
        enableQ0(true);
        f.node="intake";
        f.advisoryReview=true;
        var t=new Task("1","channel","1.0","owner","query articles");
        var source=f.snapshot.definition().nodes().get(f.node);
        var draft=json.createObjectNode().put("scope","articles");
        f.requirementReviews.add(new RequirementReview.Entry("1",0,Traceability.digest(TextNode.valueOf(t.requestText())),
                "q0",Traceability.digest(draft),"tester","model","time",1,"ADVICE","",
                java.util.Map.of("Q4","article test"),java.util.Map.of(),java.util.Map.of(),null));
        assertThat(RequirementReview.dispatchAdvice(t,f,source,draft)).contains("article test");
        assertThat(RequirementReview.dispatchAdvice(t,f,source,draft.put("scope","changed"))).isEmpty();
    }

    @Test void triageInspectsActualHistoricalReceiptsWithoutGrantingApproval() throws Exception {
        enableQ0(true);
        f.node="implementation";
        f.evidenceRecovery=true;
        f.workspaceReady=true;
        var root=repo.toRealPath();
        var ws=mock(WorkspaceManager.class);
        when(ws.headSha("1")).thenReturn(head);
        when(ws.sourceDigest("1")).thenReturn("a".repeat(64));
        var start=new CompletionReview.Start(head,"original contract","");
        var proof=OperationProof.create(f,"1",ws,start);
        String id="d".repeat(32);
        var dir=Files.createDirectories(root.resolve("system-operations/1"));
        var log=Files.writeString(dir.resolve(id+".log"),"ok");
        var file=dir.resolve(id+".json");
        var receipt=new SystemOperationRunner.Receipt(id,"build",java.util.List.of("build"),".",0,"a","b",file.toString(),null);
        var value=json.createObjectNode().put("task","1").put("id",id).put("node","implementation")
                .put("operation","build").put("directory",".").put("verified",true).put("exit_code",0)
                .put("started_at","a").put("finished_at","b").put("log",log.toString())
                .put("log_sha256",java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(log))));
        value.set("argv",json.valueToTree(receipt.argv()));
        proof.begin(id,"build");
        proof.finish(id,value);
        Files.writeString(file,value.toString());
        proof.remember(f,start,java.util.List.of(receipt));
        assertThat(OperationProof.beforeDispatch(root,f,"1",ws)).isEmpty();
        f.node="triage";
        assertThat(OperationProof.beforeDispatch(root,f,"1",ws)).contains("\"status\":\"RECHECK_CONTRACT\"").doesNotContain("SOURCE_MATCH");
        when(ws.sourceDigest("1")).thenReturn("b".repeat(64));
        assertThat(OperationProof.beforeDispatch(root,f,"1",ws)).contains("\"status\":\"RECHECK_SOURCE\"");
        Files.writeString(log,"different");
        assertThat(OperationProof.beforeDispatch(root,f,"1",ws)).contains("\"status\":\"UNVERIFIED\"");
        assertThat(f.receipts).isEmpty();
    }

    @Test void supervisionUsesSealedAnswersAndOnlyInScopeLocations() throws Exception {
        enableQ0(true);
        f.node="implementation";
        f.advisoryReview=true;
        f.baselineRevision="baseline";
        f.requirementSeal=new RequirementReview.Seal("1","request","q0","baseline","draft",null,null);
        f.requirementReviews.add(new RequirementReview.Entry("1",0,"request","q0","draft","tester",
                "model","time",1,"ADVICE","",java.util.Map.of("Q4","查驗文章發布"),java.util.Map.of(),java.util.Map.of(),null));
        ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",q0Request(),git).finish(replyQ0("guide.md","Search the published"));
        f.understanding.add(json.createObjectNode().put("configuration","old").put("generation",0)
                .put("role","stale").put("status","CITED").put("head","prior-head"));
        f.operationHistory.put("implementation",java.util.List.of(new OperationProof.Ref("receipt1","build","old-contract","abc")));
        var context=EvidenceCycle.supervision(f);
        assertThat(context).contains("查驗文章發布","guide.md",head,"receipt1","old-contract")
                .doesNotContain("prior-head","Search the published");
        f.baselineRevision="changed";
        assertThat(EvidenceCycle.supervision(f)).doesNotContain("查驗文章發布");
        var old=new java.util.HashMap<>(f.snapshot.assets());
        old.remove("supervision-context");
        var previous=new FlowRun(new TeamDefinition.Snapshot("q0",f.snapshot.definition(),repo.toString(),old));
        assertThat(ProjectUnderstanding.complete(previous)).isTrue();
        assertThat(EvidenceCycle.supervision(previous)).isEmpty();
    }

    @Test void writerRechecksAgainstDescendantAndNeverAdoptsRejectedFields() throws Exception {
        enableQ0(true);
        f.node="implementation";
        var old=q0Request();
        var req=new AgentRuntime.RuntimeRequest("1",f.node,repo,old.systemPromptFile(),old.prompt(),
                old.allowedTools(),old.jsonSchema(),null,10,old.timeout(),old.sandboxPolicy(),"model");
        var calls=new java.util.ArrayList<String>();
        for (boolean valid:java.util.List.of(true,false)) {
            var result=ProjectUnderstanding.consult(f.node,old.timeout(),()->ProjectKnowledge.head(git,repo),()->false,
                    (stage,hint,time)->{
                        calls.add(stage);
                        var check=ProjectUnderstanding.begin(f,hint.isEmpty()?"STAGE":ProjectUnderstanding.retryKind(f,req),"builder",req,git);
                        if (hint.isEmpty()) {
                            Files.writeString(repo.resolve("guide.md"),"\nextra",StandardOpenOption.APPEND);
                            run("commit","-qam","add example");
                            return check.finish(replyQ0("guide.md","Search the published"));
                        }
                        assertThat(hint).contains(git.knowledgeHead(repo));
                        var answer=replyQ0("guide.md",valid?"Search the published":"No matching citation");
                        ((ObjectNode)answer.structuredOutput()).put("answer","rechecked");
                        return check.finish(answer);
                    });
            assertThat(result.structuredOutput().has("project_understanding")).isFalse();
            if (valid) {
                assertThat(result.structuredOutput().path("answer").asText()).isEqualTo("rechecked");
                assertThat(f.understanding.getLast().path("head").asText()).isEqualTo(git.knowledgeHead(repo));
                assertThat(f.segmentDrift).isNull();
            } else {
                assertThat(result.structuredOutput().has("answer")).isFalse();
                assertThat(result.structuredOutput().path("execution_status").asText()).isEqualTo("BLOCKED");
                assertThat(f.segmentDrift).contains("缺證");
            }
        }
        assertThat(calls).containsExactly("implementation","implementation-q0-retry","implementation","implementation-q0-retry");
        var legacy=new java.util.HashMap<>(f.snapshot.assets());
        legacy.remove("writer-q0-recheck");
        f.snapshot=new TeamDefinition.Snapshot("legacy",f.snapshot.definition(),repo.toString(),legacy);
        assertThatThrownBy(()->ProjectUnderstanding.begin(f,"STAGE","builder",req,git)
                .finish(replyQ0("guide.md","Invalid citation"))).hasMessageContaining("未命中");
    }

    @Test void permissionDenialNeverBecomesAnEvidenceRetry() throws Exception {
        enableQ0(true);
        f.node="implementation";
        var old=q0Request();
        var req=new AgentRuntime.RuntimeRequest("1",f.node,repo,old.systemPromptFile(),old.prompt(),
                old.allowedTools(),old.jsonSchema(),null,10,old.timeout(),old.sandboxPolicy(),"model");
        var calls=new java.util.ArrayList<String>();
        var invalid=replyQ0("guide.md","No matching citation");
        var denied=json.createArrayNode().add(json.createObjectNode().put("tool_name","Write"));
        assertThatThrownBy(()->ProjectUnderstanding.consult(f.node,old.timeout(),()->head,()->false,
                (stage,hint,time)->{
                    calls.add(stage);
                    return ProjectUnderstanding.begin(f,"STAGE","builder",req,git).finish(
                            new AgentRuntime.RuntimeResult(null,"",invalid.structuredOutput(),null,false,null,null,denied));
                })).hasMessageContaining("未命中");
        assertThat(calls).containsExactly("implementation");
    }

    @Test void workspaceCitationSurvivesOnlyAnUnrelatedChangeInADescendant() throws Exception {
        enableQ0(true);
        f.node="implementation";
        var old=q0Request();
        var req=new AgentRuntime.RuntimeRequest("1",f.node,repo,old.systemPromptFile(),old.prompt(),
                old.allowedTools(),old.jsonSchema(),null,10,old.timeout(),old.sandboxPolicy(),"model");
        var write=ProjectUnderstanding.begin(f,"STAGE","builder",req,git);
        var read=ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",q0Request(),git);
        Files.writeString(repo.resolve("app.js"),"const title = 'article';");
        run("commit","-qam","change app");
        write.finish(replyQ0("guide.md","Search the published"));
        assertThat(f.understanding.getLast().path("verifiedHead").asText()).isEqualTo(git.knowledgeHead(repo));
        assertThatThrownBy(()->read.finish(replyQ0("guide.md","Search the published"))).hasMessageContaining("版本已改變");
        var changed=ProjectUnderstanding.begin(f,"STAGE","builder",req,git);
        Files.writeString(repo.resolve("guide.md"),"Updated article instructions");
        run("commit","-qam","change source");
        assertThatThrownBy(()->changed.finish(replyQ0("guide.md","Search the published"))).hasMessageContaining("引用來源");
    }

    @Test void completeObserverRechecksOwnSearchWithoutRedispatchOrTrustingPartialResult() throws Exception {
        enableQ0(true);
        f.node="implementation";
        f.taskContract=true;
        f.evidenceRecovery=true;
        var node=f.snapshot.definition().nodes().get(f.node);
        var ws=mock(WorkspaceManager.class);
        when(ws.implementationDiff("1",head)).thenReturn("+published");
        var start=new CompletionReview.Start(head,"{\"why\":\"published articles\"}","");
        var result=json.createObjectNode().put("verdict","ALIGNED").put("contract_quote","published articles")
                .put("diff_line","+published").put("evidence","checked");
        result.putArray("checks");
        var events=json.createArrayNode();
        events.addObject().put("failure_kind","COMMAND_FAILURE").put("tool_name","command_execution")
                .put("exit_code",1).put("empty_output",true).putObject("tool_input").put("command","search output");
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var audit=new java.util.ArrayList<String>();
        assertThat(CompletionReview.check(f,node,start,ws,"1",report,(actor,input)->{
            if(calls.incrementAndGet()==1) return new AgentRuntime.RuntimeResult("one","",result,null,false,null,null,events);
            assertThat(input).contains("監控者先以不同唯讀來源","唯一清單（每項恰一次）[\"RECHECK-1\"]");
            var clean=result.deepCopy();
            clean.withArray("checks").addObject().put("id","RECHECK-1").put("evidence","Independent diff");
            return new AgentRuntime.RuntimeResult("two","",clean,null,false,null,null,null);
        },(a,m)->audit.add(m))).isNull();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(audit.toString()).contains("未採納原結論");
        var failed=CompletionReview.check(f,node,start,ws,"1",report,(actor,input)->
                new AgentRuntime.RuntimeResult("bad","",result,null,false,null,null,events),(a,m)->{});
        assertThat(failed).contains("UNVERIFIED");
    }

    @Test void fabricatedUnsafeAndStaleQ0SourcesCannotPass() throws Exception {
        enableQ0();
        var check=ProjectUnderstanding.begin(f,"LIVE_REVIEW","tester",q0Request(),git);
        assertThatThrownBy(()->check.finish(replyQ0("app.js","inaccurate example"))).hasMessageContaining("引文未命中");
        assertThatThrownBy(()->check.finish(replyQ0("../guide.md","Search the published"))).hasMessageContaining("無效");
        Files.writeString(repo.resolve("local-notes.md"),"Search the published docs");
        assertThatThrownBy(()->check.finish(replyQ0("local-notes.md","Search the published")))
                .hasMessageContaining("本版 Git 提交").hasMessageContaining("不可用作 Q0 引文");
        run("commit","--allow-empty","-qm","new head");
        assertThatThrownBy(()->check.finish(replyQ0("guide.md","Search the published"))).hasMessageContaining("版本已改變");
        assertThat(f.understanding).allMatch(r->"NEEDS_EVIDENCE".equals(r.path("status").asText()));
    }

    @Test void q0MissingEvidenceCannotSkipCorrectionByRequestingAConsultation() throws Exception {
        enableQ0();
        f.node="intake";
        var old=q0Request();
        var req=new com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest("1",f.node,repo,old.systemPromptFile(),
                old.prompt(),old.allowedTools(),old.jsonSchema(),null,10,old.timeout(),old.sandboxPolicy(),"model");
        var reply=replyQ0("app.js","fabricated citation");
        ((ObjectNode)reply.structuredOutput()).putArray("consult").addObject().put("role","tester");
        var rejected=ProjectUnderstanding.begin(f,"STAGE","author",req,git).finish(reply).structuredOutput();
        assertThat(rejected.size()).isOne();
        assertThat(rejected.has("q0Correction")).isTrue();
        assertThat(Consultation.requested(f,rejected)).isTrue();
        assertThatThrownBy(()->Consultation.parse(f,f.snapshot.definition().nodes().get(f.node),rejected))
                .isInstanceOf(Consultation.Format.class).hasMessageContaining("Q0");
        assertThat(f.requirementReviews).isEmpty();
    }

    @Test void q0DoesNotStoreSensitiveTextOrAcceptAnEmptyClaim() throws Exception {
        enableQ0();
        var check=ProjectUnderstanding.begin(f,"CONSULT","tester",q0Request(),git);
        for (var bad:java.util.List.of(" ","password=not-for-storage")) {
            var reply=replyQ0("app.js","query = publishedOnly");
            ((ObjectNode)reply.structuredOutput().path("project_understanding")).put("purpose",bad);
            assertThatThrownBy(()->check.finish(reply)).hasMessageContaining("purpose");
        }
        assertThat(f.understanding.toString()).doesNotContain("not-for-storage");
    }

    @TempDir Path repo;
    final ObjectMapper json=new ObjectMapper();
    WorkspaceManager git;
    FlowRun f;
    ObjectNode report, knowledge, row;
    String head;
    ProjectKnowledge.Discovery dispatch;

    void run(String... args) throws Exception {
        var command=new java.util.ArrayList<>(java.util.List.of("git","-c","user.name=test","-c","user.email=test@example.invalid"));
        command.addAll(java.util.List.of(args));
        var process=new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String log=new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(log).isZero();
    }

    @BeforeEach void setup() throws Exception {
        run("init","-q");
        Files.writeString(repo.resolve("guide.md"),"Index\nSearch the published articles\n");
        Files.writeString(repo.resolve("app.js"),"const query = publishedOnly;\n");
        run("add","guide.md","app.js");
        run("commit","-qm","fixture");
        var props=mock(AiTeamProperties.class);
        when(props.gitTimeout()).thenReturn(Duration.ofSeconds(10));
        git=new WorkspaceManager(props);
        head=git.knowledgeHead(repo);
        var s=TeamCatalog.load(Path.of("teams/node-web.json"),key->repo.toString());
        ObjectNode d=json.valueToTree(s.definition());
        var a=d.withObject("/project/autonomy").put("autonomousResolution",true).put("capabilityPlanning",true);
        a.putObject("requirementReview").put("reviewer","tester").put("maxRevisions",3)
                .put("sourcePlanning",true).put("evidencePlanning",true);
        a.putObject("knowledgeDiscovery").put("enabled",true);
        f=new FlowRun(new TeamDefinition.Snapshot("test",json.treeToValue(d,TeamDefinition.class),repo.toString(),s.assets()));
        f.node="intake";
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        report=json.createObjectNode();
        report.putArray("requirements").addObject().put("id","R1");
        var plan=report.putObject("source_plan").put("context","test");
        plan.putArray("files");
        plan.putArray("links").addObject().put("id","R1").put("source","USER_TASK")
                .put("ref","request").put("necessity","REQUIRED").put("reason","test");
        knowledge=plan.putObject("knowledge").put("entry","").put("fallback","no index, read guide").put("discovery","read guide").put("conflicts","").put("gaps","");
        row=knowledge.putArray("sources").addObject().put("id","K1").put("kind","guide")
                .put("path","guide.md").put("anchor","published articles").put("finding","search published only");
        row.putArray("requirements").add("R1");
        row.putArray("depends_on");
        for(int i=1;i<=5;i++) report.withObject("/five_questions").put("Q"+i,"answer");
    }

    String check() {
        dispatch.record(report);
        return SourcePlan.problem(f,report);
    }

    @Test void onlyExplicitUnknownTechnicalSourcesCanBeDeferred() {
        knowledge.putArray("sources");
        knowledge.put("gaps","需由執行角色查證替代測試入口");
        assertThat(check()).isNotNull();
        f.executionRecovery=true;
        assertThat(check()).isNull();
        knowledge.put("gaps","");
        assertThat(check()).isNotNull();
        knowledge.put("gaps","待查");
        knowledge.withArray("sources").add(row.put("anchor","this quote does not exist"));
        assertThat(check()).isNotNull();
        knowledge.putArray("sources");
        report.withObject("/source_plan").putArray("links");
        assertThat(check()).isNotNull();
    }

    @Test void invalidReferenceReturnsOriginalChoicesAndRequiresCorrection() {
        row.withArray("requirements").add("LINK:R1");
        assertThat(check()).contains("K1.requirements","LINK:R1","可用 [R1]");
        row.putArray("requirements").add("R1");
        assertThat(check()).isNull();
    }

    @Test void discoveryAndReuse() throws Exception {
        var schema=json.createObjectNode();
        SourcePlan.extend(f,schema.putObject("properties"),schema);
        assertThat(schema.at("/properties/source_plan/properties/knowledge/properties/sources/items/required").toString()).contains("depends_on");
        assertThat(ProjectKnowledge.instructions(f,f.snapshot.definition().nodes().get("intake"))).contains("先探索");
        assertThat(check()).isNull();
        assertThat(knowledge.at("/checks/proofs/0/line").asInt()).isEqualTo(2);
        assertThat(knowledge.at("/checks/proofs/0/line").isInt()).isTrue();
        f.receipts.put("intake",report);
        assertThat(ProjectKnowledge.handoff(f,git,repo)).contains("search published only").doesNotContain("版本改變");
        assertThat(SourcePlan.context(f)).doesNotContain("published articles");
        run("commit","--allow-empty","-qm","next");
        assertThat(ProjectKnowledge.handoff(f,git,repo)).contains("版本改變");
        assertThat(check()).isNotNull();
    }

    @Test void navigationIsDiscoveredAndConnected() throws Exception {
        Files.writeString(repo.resolve("llms.txt"),"Articles reference [guide](guide.md) [unsafe](../outside.md) [remote](https://invalid)");
        run("add","llms.txt");
        run("commit","-qm","navigation");
        head=git.knowledgeHead(repo);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        ProjectKnowledge.pin(f.snapshot.definition(),assets);
        f.snapshot=new TeamDefinition.Snapshot("pinned",f.snapshot.definition(),repo.toString(),assets);
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        assertThat(dispatch.context()).contains("llms.txt","guide.md").doesNotContain("outside.md","https://invalid");
        knowledge.put("entry","K0").put("fallback","");
        var index=knowledge.withArray("sources").insertObject(0).put("id","K0").put("kind","index")
                .put("path","llms.txt").put("anchor","Articles reference").put("finding","follow the guide");
        index.putArray("requirements");
        index.putArray("depends_on");
        assertThat(check()).contains("導航");
        row.withArray("depends_on").add("K0");
        assertThat(check()).isNull();
    }

    @Test void staleGraphFallbackAndTamper() {
        row.put("anchor","removed graph entry");
        assertThat(check()).contains("未命中");
        row.put("path","app.js").put("anchor","query = publishedOnly");
        knowledge.put("gaps","graph outdated, checked implementation");
        assertThat(check()).isNull();
        row.put("finding","changed");
        assertThat(SourcePlan.problem(f,report)).isNotNull();
        row.withArray("depends_on").add("K1");
        assertThat(check()).contains("相依");
        row.withArray("depends_on").removeAll();
        report.withArray("requirements").addObject().put("id","R2");
        assertThat(check()).contains("R2");
    }

    @Test void rejectForgedOutsideAndUntracked() throws Exception {
        Files.writeString(repo.resolve("other.md"),"published articles");
        for(String path:java.util.List.of("../guide.md","other.md",".git/config","/guide.md")) {
            row.put("path",path);
            knowledge.putObject("checks").put("matched",true);
            assertThat(check()).isNotNull();
        }
    }

    @Test void correctionKeepsValidSourcesAndStopsAtBudget() {
        var node=f.snapshot.definition().nodes().get(f.node);
        row.put("anchor","article");
        assertThat(check()).contains("8–120");
        assertThat(RequirementReview.beforeSubmission(f,node,report,null,x->java.util.Optional.empty(),s->{})).isTrue();
        assertThat(f.context).contains("anchor");
        assertThat(RequirementReview.beforeSubmission(f,node,report,null,x->java.util.Optional.empty(),s->{})).isFalse();
        row.put("anchor","published articles");
        assertThat(check()).isNull();
        ObjectNode reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","PASS").put("evidence","[K1] guide.md line 2 confirms publication");
        assertThat(RequirementReview.evaluate(new Task("52","C","1.1","owner","test"),f,report,null,"",
                input->reply,()->{},e->{})).isEqualTo(RequirementReview.Outcome.ACCEPT);
    }

    @Test void oldSnapshotAndLimits() throws Exception {
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy").remove("knowledgeDiscovery");
        f.snapshot=new TeamDefinition.Snapshot("old",json.treeToValue(d,TeamDefinition.class),repo.toString(),f.snapshot.assets());
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        assertThat(dispatch.instructions()).isEmpty();
        assertThat(dispatch.context()).isEmpty();
        ((ObjectNode)report.path("source_plan")).remove("knowledge");
        assertThat(check()).isNull();
        assertThat(ProjectKnowledge.instructions(f,f.snapshot.definition().nodes().get("intake"))).isEmpty();
        assertThat(json.valueToTree(f.snapshot).toString()).doesNotContain("knowledgeDiscovery");
        assertThatThrownBy(()->new ProjectKnowledge.Policy(true,true,25,12000,null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void reviewerMustReferenceRealSource() {
        assertThat(check()).isNull();
        var task=new Task("51","C","1.1","owner","test");
        ObjectNode reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","PASS").put("evidence","[K9] test");
        assertThat(RequirementReview.evaluate(task,f,report,null,"",input->reply,()->{},e->{}))
                .isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews.getLast().verdicts()).containsEntry("Q2","NEEDS_EVIDENCE");
    }
    private ObjectNode adjudication() throws Exception {
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy/knowledgeDiscovery").put("decisionReview",true);
        d.withObject("/project/autonomy/requirementReview").put("maxReviewRetries",1);
        f.snapshot=new TeamDefinition.Snapshot("new",json.treeToValue(d,TeamDefinition.class),repo.toString(),f.snapshot.assets());
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        ((ObjectNode)report.at("/requirements/0")).putArray("acceptance_items").addObject().put("id","A");
        report.putArray("delivery_checks").addObject().put("acceptance_id","A");
        report.withObject("/source_plan").putArray("clauses").addObject().put("id","C").put("link","R1")
                .put("locator","guide.md:2").put("kind","REQUIREMENT").put("condition","public")
                .put("expected","published").put("counterexample","no drafts")
                .put("verification","browser").put("fallback","query").put("acceptance","A");
        assertThat(check()).isNull();
        var reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","PASS").put("evidence","[K1] guide.md line 2 confirms publication");
        reply.putArray("findings");
        reply.putArray("rulings");
        return reply;
    }

    private ObjectNode finding(ObjectNode reply,String id,String... questions) {
        var r=reply.withArray("findings").addObject().put("id",id).put("claim",id+" test")
                .put("source","K1").put("expected","published").put("observed","build only").put("location","guide.md:2")
                .put("recheck","browser").put("withdraw","negative case").put("status","VERIFIED").put("fact","-").put("value","-");
        r.putArray("acceptances").add("A");
        for(String q:questions) {
            r.withArray("questions").add(q);
            reply.withObject("/"+q).put("verdict","REJECT");
        }
        return r;
    }

    private RequirementReview.Outcome evaluate(RequirementReview.Reviewer reviewer) {
        var facts=new java.util.HashMap<>(DecisionReview.facts(f,report,repo,(id,n)->java.util.List.of()));
        facts.put("eligible/build/author","true");
        return RequirementReview.evaluate(new Task("51","C","1.1","owner","test"),f,report,null,"",facts,reviewer,()->{},e->{});
    }

    @Test void maskedRowCannotBeCopiedOrDiscardOtherRows() throws Exception {
        scopedReport();
        String schema="""
            {"type":"object","properties":{"requirements":{"type":"array","items":{"type":"object"}}}}
            """;
        var first=json.createObjectNode();
        var rows=first.putArray("requirements");
        rows.addObject().put("id","A").put("text","password=sensitiveExample");
        rows.addObject().put("id","B").put("text","preserved");
        new DraftRevision(f,schema,"task","owner").merge(f,first);
        f=json.readValue(json.writeValueAsString(f),FlowRun.class);
        var next=new DraftRevision(f,schema,"task","owner");
        assertThat(next.prompt()).contains("/requirements/0","preserved").doesNotContain("sensitiveExample");
        assertThat(next.schema()).contains("KEEP:1").doesNotContain("KEEP:0","\"KEEP\"");
        var patch=json.createObjectNode();
        patch.putArray("requirements").add("KEEP:1").addObject().put("id","A").put("text","verified");
        next.merge(f,patch);
        assertThat(patch.at("/requirements/0/text").asText()).isEqualTo("preserved");
        assertThat(patch.has("_masked")).isFalse();
    }

    @Test void linkNecessityIsAnExplicitChoiceAndNeverInferredFromAnotherKey() throws Exception {
        scopedReport();
        var schema=json.createObjectNode().put("type","object");
        SourcePlan.extend(f,schema.putObject("properties"),schema);
        String raw=schema.toString();
        var draft=new DraftRevision(f,raw,"task","owner");
        var alternatives=json.readTree(draft.schema()).at("/properties/source_plan/properties/links/items/anyOf");
        assertThat(alternatives.size()).isEqualTo(4);
        var first=json.createObjectNode();
        var rows=first.withArray("/source_plan/links");
        for(String level:java.util.List.of("REQUIRED","CONDITIONAL","OPTIONAL","OUT_OF_SCOPE"))
            rows.addObject().putObject(level).put("id","X"+rows.size()).put("ref","guide.md")
                    .put("source","PROJECT_RULE").put("reason","guide");
        draft.merge(f,first);
        assertThat(first.at("/source_plan/links/0/necessity").asText()).isEqualTo("REQUIRED");
        assertThat(first.at("/source_plan/links/3/necessity").asText()).isEqualTo("OUT_OF_SCOPE");
        var saved=f.revisionDraft;
        var retry=new DraftRevision(f,raw,"task","owner");
        assertThat(retry.schema()).contains("KEEP:0");
        assertThat(retry.prompt()).contains("\"OUT_OF_SCOPE\":{\"id\":\"X4\"").doesNotContain("\"necessity\":");
        assertThat(saved.draft().at("/source_plan/links/3/necessity").asText()).isEqualTo("OUT_OF_SCOPE");
        for(String wrong:java.util.List.of("status","classification","kind","disposition")){
            var bad=first.deepCopy();
            var row=bad.withObject("/source_plan/links/0");
            row.set(wrong,row.remove("necessity"));
            var log=repo.resolve("choices.antigravity.jsonl");
            var event=json.createObjectNode();
            event.putObject("step_update").put("step_type","agent_response").put("state","DONE")
                    .put("text_delta",bad.toString());
            Files.writeString(log,event+"\n{\"step_update\":{\"step_type\":\"finish\",\"state\":\"ERROR\"}}\n");
            var issues=com.zipe.aiteam.runtime.AntigravityRuntime.contractIssues(log,retry.schema());
            assertThat(issues).contains("$.source_plan.links[] anyOf:CONDITIONAL|OPTIONAL|OUT_OF_SCOPE|REQUIRED");
            assertThat(issues.toString()).doesNotContain(wrong,"guide.md");
            retry.merge(f,bad);
            assertThat(AgentInquiry.problem(f,bad)).contains("links[0]","necessity");
            assertThat(f.revisionDraft).isSameAs(saved);
        }
        var ambiguous=json.createObjectNode();
        var choice=ambiguous.withArray("/source_plan/links").addObject();
        choice.putObject("REQUIRED");choice.putObject("OPTIONAL");
        retry.merge(f,ambiguous);
        assertThat(ambiguous.has("linkCorrection")).isTrue();
        var patch=json.createObjectNode();
        patch.withArray("/source_plan/links").add("KEEP:1").addObject().putObject("OPTIONAL")
                .put("id","Y").put("ref","guide.md").put("source","PROJECT_RULE").put("reason","optional");
        retry.merge(f,patch);
        assertThat(patch.at("/source_plan/links/0/necessity").asText()).isEqualTo("CONDITIONAL");
        assertThat(patch.at("/source_plan/links/1/necessity").asText()).isEqualTo("OPTIONAL");
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        assets.remove("link-choices");
        f.snapshot=new TeamDefinition.Snapshot("old",f.snapshot.definition(),repo.toString(),assets);
        assertThat(new DraftRevision(f,raw,"task","owner").schema()).isEqualTo(raw);
    }

    @Test void reworkPreservesTypedRowsAndRequiresFreshProof() throws Exception {
        scopedReport();
        String schema="""
            {"type":"object","properties":{"requirements":{"type":"array","items":{"type":"object","properties":{"id":{"type":"string"}}}},
            "source_plan":{"type":"object","properties":{"knowledge":{"type":"object"},
            "links":{"type":"array","items":{"type":"object","required":["id","necessity"]}}}},"inquiry":{"type":"object"}}}
            """;
        var before=new DraftRevision(f,schema,"task","owner");
        assertThat(before.prompt()).isEmpty();
        var first=json.createObjectNode();
        first.putArray("requirements").addObject().put("id","A");
        first.putObject("source_plan").putObject("knowledge").put("entry","example");
        first.putObject("inquiry").put("decision","SUBMIT");
        first.put("summary","password=example");
        first.put("execution_status","INVALID");
        before.merge(f,first);
        f=json.readValue(json.writeValueAsString(f),FlowRun.class);
        var next=new DraftRevision(f,schema,"task","owner");
        assertThat(next.schema()).contains("KEEP:0");
        var extended=(ObjectNode)json.readTree(schema);
        extended.withObject("/properties").putObject("repairs").put("type","array");
        assertThat(new DraftRevision(f,extended.toString(),"task","owner").schema()).contains("KEEP:0");
        extended.withObject("/properties/requirements").put("maxItems",1);
        assertThat(new DraftRevision(f,extended.toString(),"task","owner").prompt()).isEmpty();
        assertThat(next.prompt()).contains("未用 ID").doesNotContain("password=","execution_status","SUBMIT");
        assertThat(next.prompt()).contains("links=[\"id\",\"necessity\"]");
        assertThat(json.readTree(next.schema()).at("/properties/inquiry").has("anyOf")).isFalse();
        assertThat(new DraftRevision(f,schema,"new","owner").prompt()).isEmpty();
        assertThat(new DraftRevision(f,schema,"task","other").prompt()).isEmpty();
        assertThat(new DraftRevision(f,"{}","task","owner").prompt()).isEmpty();
        var patch=json.createObjectNode();
        patch.putArray("requirements").add("KEEP:0").addObject().put("id","B");
        patch.put("source_plan","KEEP");
        next.merge(f,patch);
        assertThat(patch.at("/requirements/0/id").asText()).isEqualTo("A");
        assertThat(patch.at("/requirements/1/id").asText()).isEqualTo("B");
        assertThat(patch.path("source_plan")).isEqualTo(first.path("source_plan"));
        assertThat(patch.has("inquiry")).isFalse();
        assertThat(first.path("requirements").size()).isEqualTo(1);
        ((ObjectNode)f.revisionDraft.draft()).put("summary","changed");
        assertThat(new DraftRevision(f,schema,"task","owner").prompt()).isEmpty();
    }

    @Test void alignsUniqueRelationsButNeverGuessesConflictsOrChangesDisclosure() throws Exception {
        scopedReport();
        var raw=json.createObjectNode();
        raw.putArray("requirements").addObject().put("id","A").putArray("acceptance_items").addObject().put("id","ac");
        var p=raw.putObject("source_plan");
        p.putArray("links").addObject().put("necessity","REQUIRED").put("id","src");
        p.putArray("clauses").addObject().put("link","src").put("acceptance","ac");
        var revision=new DraftRevision(f,"{}","goal","author");
        var safe=raw.deepCopy();
        revision.merge(f,safe);
        assertThat(safe.at("/source_plan/links/0/id").asText()).isEqualTo("A");
        assertThat(safe.at("/source_plan/clauses/0/link").asText()).isEqualTo("A");
        var protectedPlan=raw.deepCopy();
        protectedPlan.withObject("/source_plan").putObject("disclosure");
        revision.merge(f,protectedPlan);
        assertThat(protectedPlan.at("/source_plan/links/0/id").asText()).isEqualTo("src");
        var classification=protectedPlan.withObject("/source_plan/disclosure").putArray("inputs");
        classification.addObject().put("ref","LINK:src").put("classification","CONFIDENTIAL").put("use","EXCLUDED");
        var collision=protectedPlan.deepCopy();
        collision.withArray("/source_plan/disclosure/inputs").addObject().put("ref","LINK:A");
        revision.merge(f,collision);
        assertThat(collision.at("/source_plan/links/0/id").asText()).isEqualTo("src");
        revision.merge(f,protectedPlan);
        assertThat(protectedPlan.at("/source_plan/disclosure/inputs/0/ref").asText()).isEqualTo("LINK:A");
        assertThat(protectedPlan.at("/source_plan/disclosure/inputs/0/use").asText()).isEqualTo("EXCLUDED");
        assertThat(protectedPlan.at("/source_plan/disclosure/inputs/0/classification").asText()).isEqualTo("CONFIDENTIAL");
        raw.withArray("requirements").addObject().put("id","B").putArray("acceptance_items").addObject().put("id","ac2");
        p.withArray("clauses").addObject().put("link","src").put("acceptance","ac2");
        revision.merge(f,raw);
        assertThat(raw.at("/source_plan/links/0/id").asText()).isEqualTo("src");
    }

    @Test void originalRefNeedsAnExactUniqueDigestAndPreservesLocator() throws Exception {
        scopedReport();
        var hash="a".repeat(64);
        var files=java.util.List.of(new com.zipe.aiteam.slack.InboundFiles.Attachment("m","file.pdf",1,hash,false),
                new com.zipe.aiteam.slack.InboundFiles.Attachment("m","other.pdf",1,hash,false));
        f.attachments=new com.zipe.aiteam.slack.InboundFiles.Index("51","t",files,0);
        var draft=new DraftRevision(f,"{}","task","owner");
        var r=json.createObjectNode();
        var links=r.putObject("source_plan").putArray("links");
        String ref="m/file.pdf#"+hash;
        for(var value:java.util.List.of(ref+" §4",ref+"f","m/file.pdf#bad",ref+" m/other.pdf#"+hash))
            links.addObject().put("id","R"+links.size()).put("source","ATTACHMENT").put("ref",value).put("reason","required");
        draft.merge(f,r);
        assertThat(r.at("/source_plan/links/0/ref").asText()).isEqualTo(ref);
        assertThat(r.at("/source_plan/links/0/reason").asText()).contains("required","§4");
        for(int i=1;i<4;i++) assertThat(r.at("/source_plan/links/"+i)).isEqualTo(links.path(i));
    }

    @Test void preflightIsNotAnInspectorVerdictAndCannotLoop() throws Exception {
        scopedReport();
        var broken=report.withObject("/source_plan/clauses/0");
        broken.put("link","wrong");
        var other=broken.deepCopy().put("id","C2");
        report.withArray("/source_plan/clauses").add(other);
        RequirementReview.Reviewer reviewer=input->{throw new AssertionError("not reviewed");};
        assertThat(evaluate(reviewer)).isEqualTo(RequirementReview.Outcome.REVISE);
        var first=f.requirementReviews.getLast();
        assertThat(first.result()).isEqualTo("PREFLIGHT");
        assertThat(first.reviewer()).isEqualTo("system");
        assertThat(first.reason()).contains("C2","wrong","R1");
        assertThat(first.verdicts()).isEmpty();
        assertThat(evaluate(reviewer)).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
    }

    private ObjectNode scopedReport() throws Exception {
        var ok=adjudication();
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/collaboration").putObject("inquiry").put("enabled",true).put("purposeReview",true);
        var team=json.treeToValue(d,TeamDefinition.class);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        AgentInquiry.pin(team,assets);
        assets.put(RequirementReview.SCHEMA,Files.readString(Path.of("teams",RequirementReview.SCHEMA)));
        f.snapshot=new TeamDefinition.Snapshot("purpose",team,repo.toString(),assets);
        dispatch=ProjectKnowledge.prepare(f,team.nodes().get("intake"),git,repo);
        assertThat(check()).isNull();
        return ok;
    }

    private ObjectNode wire(ObjectNode reply) {
        var out=reply.deepCopy();
        var rows=out.remove("findings");
        var issues=out.putArray("issues");
        var unknowns=out.putArray("unknowns");
        for(var r:rows) {
            var row=(ObjectNode)r;
            ("VERIFIED".equals(row.remove("status").asText()) ? issues : unknowns).add(row);
        }
        var inventory=out.putArray("inventory");
        for (var req:report.path("requirements")) for (var ac:req.path("acceptance_items"))
            inventory.addObject().put("locator","guide.md:2").put("condition","public")
                    .put("target",ac.path("id").asText()).put("status","COVERED").put("finding","-").put("reason","checked");
        return out;
    }

    @Test void repeatedPositiveFactNeedsExplicitWithdrawalBeforePass() throws Exception {
        var ok=scopedReport();
        var inconsistent=ok.deepCopy();
        finding(inconsistent,"F5","Q3").put("claim","existing route available");
        inconsistent.withObject("/Q3").put("verdict","PASS");
        ok.withArray("rulings").addObject().put("finding","CHECK/F5").put("decision","WITHDRAWN")
                .put("source","SNAPSHOT").put("proof","route capability confirmed").put("replacement","-");
        assertThat(evaluate(input->{
            if (f.requirementReviews.size()==1) return wire(inconsistent);
            assertThat(input).contains("Q3","F5","正面事實","CHECK/F5");
            return wire(ok);
        })).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ERROR","PASS");
    }

    @Test void commandScopeIsVisibleToReviewerWithoutLeakingCredentials() throws Exception {
        scopedReport();
        var d=f.snapshot.definition();
        var role=d.nodes().values().stream().filter(n->n.gate()==TeamDefinition.Gate.IMPLEMENTATION)
                .findFirst().orElseThrow().role();
        ObjectNode tree=json.valueToTree(d);
        tree.withObject("/roles/"+role).putArray("tools").add("Read").add("Command(build *)").add("Command(password=sensitiveExample )");
        f.snapshot=new TeamDefinition.Snapshot("scoped",json.treeToValue(tree,TeamDefinition.class),repo.toString(),f.snapshot.assets());
        var author=DecisionReview.planning(f,"");
        var reviewer=DecisionReview.context(f,java.util.Map.of());
        for (var text:java.util.List.of(author,reviewer))
            assertThat(text).contains("Command(build *)","[REDACTED]").doesNotContain("sensitiveExample");
    }

    @Test void authorAndInspectorSharePinnedRulesAndAvailableOperations() throws Exception {
        scopedReport();
        var definition=f.snapshot.definition();
        var node=definition.nodes().get("intake");
        var caps=AgentInquiry.capabilities(f,node,mock(com.zipe.aiteam.runtime.AgentRuntime.class));
        assertThat(caps).contains(VerificationPlan.routes(definition).toString());
        assertThat(DecisionReview.rules(f)).containsOnlyOnce("【返工與審查契約】");
    }

    @Test void repairMissingRegressionLinkWithEvidenceOnly() throws Exception {
        enableQ0(true);
        var ok=scopedReport();
        var first=ok.deepCopy();
        finding(first,"F1","Q1");
        assertThat(evaluate(input->wire(first))).isEqualTo(RequirementReview.Outcome.REVISE);
        String key=f.requirementReviews.getLast().draft()+"/F1";
        report.putArray("repairs").addObject().put("finding",key).put("response","REVISE").put("acceptance_id","A")
                .put("source",f.snapshot.revision()).put("method","verify public web route").put("recheck","browser");
        var second=ok.deepCopy();
        finding(second,"U1","Q3").put("status","UNCERTAIN");
        second.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        second.withArray("rulings").addObject().put("finding",key).put("decision","FIXED")
                .put("source","K1").put("proof","web route checked").put("replacement","-");
        assertThat(evaluate(input->wire(second))).isEqualTo(RequirementReview.Outcome.REVISE);
        String pending="RECHECK/"+f.requirementReviews.getLast().draft()+"/U1";
        report.putArray("repairs");
        report.put("iteration",3);
        var third=ok.deepCopy();
        third.withArray("rulings").addObject().put("finding",pending).put("decision","WITHDRAWN")
                .put("source","K1").put("proof","hosting verified").put("replacement","-");
        var gap=finding(third,"F9","Q1");
        third.putArray("regressions");
        assertThat(EvidencePlan.progress(f)).contains("verify public web route",key,"web route checked");
        gap.put("origin","FROM_RECHECK").put("change","removed browser check");
        third.withArray("regressions").addObject().put("finding",key).put("issue","-").put("proof","unconfirmed");
        assertThat(evaluate(input->{
            if (f.requirementReviews.size()==3) return wire(third);
            assertThat(input).contains("fix0","fix1","fix2","重驗歷史修正");
            var patch=json.createObjectNode().put("fix0","FROM_RECHECK").put("fix1","removed browser check in third draft");
            patch.putObject("fix2").put("issue","F9").put("proof","route no longer tested");
            return patch;
        })).as("%s",f.requirementReviews.stream().map(RequirementReview.Entry::reason).toList()).isEqualTo(RequirementReview.Outcome.REVISE);
        var last=f.requirementReviews.getLast();
        assertThat(last.adjudication().at("/regressions/0/issue").asText()).isEqualTo("F9");
        assertThat(last.adjudication().at("/findings/0/origin").asText()).isEqualTo("REGRESSION");
        assertThat(last.verdicts().get("Q1")).isEqualTo("REJECT");
        assertThat(f.requirementReviews).hasSize(4);
    }

    @Test void recheckFixedWebAcceptanceAcrossDraftsAndRequireNewFindingOrigin() throws Exception {
        var ok=scopedReport();
        var first=ok.deepCopy();
        finding(first,"F1","Q1");
        assertThat(evaluate(input->wire(first))).isEqualTo(RequirementReview.Outcome.REVISE);
        String key=f.requirementReviews.getLast().draft()+"/F1";
        report.putArray("repairs").addObject().put("finding",key).put("response","REVISE").put("acceptance_id","A")
                .put("source",f.snapshot.revision()).put("method","verify public web route").put("recheck","browser");
        var second=ok.deepCopy();
        finding(second,"U1","Q3").put("status","UNCERTAIN");
        second.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        second.withArray("rulings").addObject().put("finding",key).put("decision","FIXED")
                .put("source","K1").put("proof","web route checked").put("replacement","-");
        assertThat(evaluate(input->wire(second))).isEqualTo(RequirementReview.Outcome.REVISE);
        String pending="RECHECK/"+f.requirementReviews.getLast().draft()+"/U1";
        report.putArray("repairs");
        report.put("iteration",3);
        var third=ok.deepCopy();
        third.withArray("rulings").addObject().put("finding",pending).put("decision","WITHDRAWN")
                .put("source","K1").put("proof","hosting verified").put("replacement","-");
        var gap=finding(third,"F9","Q1");
        third.putArray("regressions");
        assertThat(EvidencePlan.progress(f)).contains("verify public web route",key,"web route checked");
        assertThat(evaluate(input->{
            if (f.requirementReviews.size()==4) {
                third.withArray("rulings").addObject().put("finding","CHECK/F9").put("decision","UPHELD")
                        .put("source","K1").put("proof","confirmed missing browser check").put("replacement","F9");
                third.withArray("regressions").addObject().put("finding",key).put("proof","route no longer tested").put("issue","F9");
                gap.put("origin","REGRESSION").put("change","removed browser check in third draft");
            }
            return wire(third);
        })).as("%s",f.requirementReviews.stream().map(RequirementReview.Entry::reason).toList()).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews.get(2).reason()).contains("缺少已修正項目重驗");
        assertThat(f.requirementReviews.getLast().adjudication().at("/regressions/0/issue").asText()).isEqualTo("F9");
    }

    @Test void upheldWebRepairNeedsChangedEvidenceEvenWhenRenumbered() throws Exception {
        var ok=scopedReport();
        var first=ok.deepCopy();
        finding(first,"F1","Q1");
        assertThat(evaluate(input->wire(first))).isEqualTo(RequirementReview.Outcome.REVISE);
        String key=f.requirementReviews.getLast().draft()+"/F1";
        var method=report.putArray("repairs").addObject().put("finding",key).put("response","REVISE").put("acceptance_id","A")
                .put("source",f.snapshot.revision()).put("method","build site").put("recheck","browser");
        var next=ok.deepCopy();
        finding(next,"F8","Q1").put("origin","CONTINUED").put("change","build does not verify route");
        next.withArray("rulings").addObject().put("finding",key).put("decision","UPHELD")
                .put("source","K1").put("proof","route not checked").put("replacement","F8");
        assertThat(evaluate(input->wire(next))).isEqualTo(RequirementReview.Outcome.REVISE);
        method.put("finding",f.requirementReviews.getLast().draft()+"/F8").put("method"," build  site ");
        assertThat(evaluate(input->{throw new AssertionError("duplicate sent");})).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews.getLast().reason()).contains("沿用已維持退件");
        method.put("method","test published route using browser");
        ok.withArray("rulings").addObject().put("finding",method.path("finding").asText()).put("decision","FIXED")
                .put("source","K1").put("proof","browser check verified").put("replacement","-");
        assertThat(evaluate(input->wire(ok))).isEqualTo(RequirementReview.Outcome.ACCEPT);
    }

    @Test void onlySpareReviewerSlotCanResolveFinalUncertainty() throws Exception {
        var ok=scopedReport();
        var uncertain=ok.deepCopy();
        finding(uncertain,"U1","Q3").put("status","UNCERTAIN");
        uncertain.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        for (int i=0;i<3;i++) {
            report.put("iteration",i);
            var review=wire(uncertain);
            if (i>0) review.withArray("rulings").addObject().put("finding","RECHECK/"+f.requirementReviews.getLast().draft()+"/U1")
                    .put("decision","UNRESOLVED").put("source","K1").put("proof","missing evidence").put("replacement","U1");
            assertThat(evaluate(input->review)).isEqualTo(RequirementReview.Outcome.REVISE);
        }
        report.put("iteration",3);
        assertThat(evaluate(input->{
            boolean lookup=f.requirementReviews.size()==5;
            var prior=f.requirementReviews.get(f.requirementReviews.size()-2);
            var result=wire(lookup ? ok : uncertain);
            if (lookup) assertThat(input).contains("此輪沒有作者改稿","RECHECK/","歷次獨立結論","missing evidence");
            result.withArray("rulings").addObject().put("finding","RECHECK/"+prior.draft()+"/U1")
                    .put("decision",lookup ? "WITHDRAWN" : "UNRESOLVED").put("source","K1")
                    .put("proof","independent recheck").put("replacement",lookup ? "-" : "U1");
            return result;
        })).as("%s",f.requirementReviews.stream().map(RequirementReview.Entry::reason).toList()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(f.requirementReviews).hasSize(5);
        assertThat(f.requirementReviews.getLast().adjudication().path("independentLookup").asBoolean()).isTrue();
    }

    @Test void unverifiedConcernIsNotAConfirmedDefectOrPass() throws Exception {
        var ok=scopedReport();
        finding(ok,"F2","Q3").put("status","UNCERTAIN");
        ok.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        assertThat(evaluate(input->wire(ok))).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews.getLast().result()).isEqualTo("NEEDS_EVIDENCE");
        assertThat(AgentInquiry.context(f)).contains("RECHECK/");
    }

    @Test void sameSourcePreservesCheckedLocatorOnlyWithinBoundDraft() throws Exception {
        scopedReport();
        var raw="{\"properties\":{\"requirements\":{\"type\":\"array\"},\"source_plan\":{\"type\":\"object\"}}}";
        knowledge.remove("checks");
        new DraftRevision(f,raw,"request","agent").merge(f,report);
        dispatch.record(report);
        var next=report.deepCopy();
        next.putNull("requirements");
        next.withObject("/source_plan/knowledge").remove("checks");
        next.withObject("/source_plan/knowledge/sources/0").put("anchor","published-articles");
        new DraftRevision(f,raw,"request","agent").merge(f,next);
        dispatch.record(next);
        assertThat(next.path("requirements")).isEqualTo(report.path("requirements"));
        assertThat(next.at("/source_plan/knowledge/checks/proofs/0/reused").asBoolean()).isTrue();
        assertThat(SourcePlan.problem(f,next)).isNull();
        next.withObject("/source_plan/knowledge/sources/0").put("anchor","published-articles").put("finding","different");
        new DraftRevision(f,raw,"request","agent").merge(f,next);
        dispatch.record(next);
        assertThat(SourcePlan.problem(f,next)).isNotNull();
        assertThat(next.at("/source_plan/knowledge/checks/proofs/0/candidateLines/0").asInt()).isEqualTo(2);
        assertThat(new DraftRevision(f,raw,"request","new-role").prompt()).isEmpty();
    }

    @Test void retiringAnExtraCheckRequiresIndependentClauseReview() throws Exception {
        var ok=scopedReport();
        report.withObject("/requirements/0").withArray("acceptance_items").addObject().put("id","B");
        report.withArray("delivery_checks").addObject().put("acceptance_id","B");
        var clause=report.at("/source_plan/clauses/0").deepCopy();
        ((ObjectNode)clause).put("id","C2").put("acceptance","B");
        report.withArray("/source_plan/clauses").add(clause);
        var reject=ok.deepCopy();
        finding(reject,"F1","Q1").putArray("acceptances").add("B");
        assertThat(evaluate(input->wire(reject))).isEqualTo(RequirementReview.Outcome.REVISE);
        String key=f.requirementReviews.getLast().draft()+"/F1";
        report.withArray("/requirements/0/acceptance_items").remove(1);
        report.withArray("delivery_checks").remove(1);
        report.withArray("/source_plan/links").addObject().put("id","X").put("source","PROJECT_RULE")
                .put("ref","guide.md:2").put("necessity","OUT_OF_SCOPE").put("reason","not applicable");
        report.withObject("/source_plan/clauses/1").put("kind","EXCLUDED").put("link","X").put("acceptance","-");
        report.putArray("repairs").addObject().put("finding",key).put("response","REVISE").put("acceptance_id","B")
                .put("source",f.snapshot.revision()).put("method","retire extra check").put("recheck","confirm scope");
        ok.withArray("rulings").addObject().put("finding",key).put("decision","FIXED")
                .put("source","X").put("proof","checked original and remaining coverage").put("replacement","-");
        assertThat(evaluate(input->{
            var wire=wire(ok);
            if(f.requirementReviews.size()>2) wire.withArray("inventory").addObject().put("locator","C2")
                    .put("condition","scope").put("target","-").put("status","EXCLUDED").put("finding","-").put("reason","independent");
            return wire;
        })).as("%s",f.requirementReviews.stream().map(RequirementReview.Entry::reason).toList()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("REJECT","ERROR","PASS");
        assertThat(f.requirementReviews.getLast().adjudication().at("/reviewedExclusions/0").asText()).isEqualTo("C2");
    }

    @Test void limitedRepairRetainsOriginalCoverageAndRevalidates() throws Exception {
        var ok=scopedReport();
        ok.putArray("inventory").addObject().put("locator","guide.md:2").put("condition","public")
                .put("target","LINK:A").put("status","COVERED").put("finding","-").put("reason","published only");
        assertThat(evaluate(RequirementReview.structured(input->{throw new AssertionError();},(input,schema)->{
            var fields=json.readTree(schema).path("properties");
            if (fields.has("inventory")) {
                assertThat(fields.at("/inventory/items/properties/target/enum").toString()).contains("\"A\"");
                assertThat(fields.has("issues") && fields.has("unknowns") && !fields.has("findings")).isTrue();
                var wire=ok.deepCopy();
                wire.remove("findings");
                wire.putArray("issues");
                wire.putArray("unknowns");
                return wire;
            }
            assertThat(fields.size()).isEqualTo(1);
            assertThat(fields.has("fix0")).isTrue();
            return json.createObjectNode().put("fix0","A");
        }))).as("%s",f.requirementReviews.stream().map(RequirementReview.Entry::reason).toList()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ERROR","PASS");
        var receipt=f.requirementReviews.getLast().adjudication();
        assertThat(receipt.at("/inventory/0/target").asText()).isEqualTo("A");
        assertThat(receipt.at("/repairedFields/0").asText()).isEqualTo("/inventory/0/target");
        assertThat(ok.at("/inventory/0/target").asText()).isEqualTo("LINK:A");
    }

    @Test void independentInventoryCannotPassByExcludingEverything() throws Exception {
        var ok=adjudication();
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/collaboration").putObject("inquiry").put("enabled",true);
        var team=json.treeToValue(d,TeamDefinition.class);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        AgentInquiry.pin(team,assets);
        f.snapshot=new TeamDefinition.Snapshot("inquiry",team,repo.toString(),assets);
        dispatch=ProjectKnowledge.prepare(f,team.nodes().get("intake"),git,repo);
        assertThat(check()).isNull();
        var row=ok.putArray("inventory").addObject().put("locator","guide.md:2").put("condition","public")
                .put("target","A").put("status","COVERED").put("finding","-").put("reason","published only");
        var omitted=ok.deepCopy();
        omitted.withObject("/inventory/0").put("target","-").put("status","EXCLUDED");
        assertThat(evaluate(input->f.requirementReviews.size()==1 ? omitted : ok))
                .isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ERROR","PASS");
        assertThat(f.requirementReviews.getLast().adjudication().at("/inventory/0")).isEqualTo(row);
    }

    @Test void webReviewRechecksConflictWithoutLosingRealGap() throws Exception {
        var ok=adjudication();
        var wrong=ok.deepCopy();
        finding(wrong,"F1","Q3").put("fact","eligible/build/author").put("value","false");
        var next=ok.deepCopy();
        finding(next,"F2","Q3","Q4");
        next.withArray("rulings").addObject().put("finding","CHECK/F1").put("decision","WITHDRAWN")
                .put("source","SNAPSHOT").put("proof","scoped operation allowed").put("replacement","-");
        assertThat(evaluate(input->{
            if (f.requirementReviews.size()==1) return wrong;
            assertThat(input).contains("CHECK/F1","eligible/build/author=true");
            return next;
        })).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews).extracting(RequirementReview.Entry::result).containsExactly("ERROR","REJECT");
        var key=f.requirementReviews.getLast().draft()+"/F2";
        assertThat(EvidencePlan.open(f)).containsOnlyKeys(key);
        report.putArray("repairs").addObject().put("finding",key).put("response","DISPUTE")
                .put("acceptance_id","A").put("method","see browser check").put("source","new").put("recheck","inspect A");
        ok.withArray("rulings").addObject().put("finding",key).put("decision","WITHDRAWN")
                .put("source","C").put("proof","browser negative case verified").put("replacement","-");
        assertThat(evaluate(input->ok)).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(EvidencePlan.open(f)).isEmpty();
        assertThat(evaluate(input->{throw new AssertionError();})).isEqualTo(RequirementReview.Outcome.ACCEPT);
    }

    @Test void missingEvidenceNeverBecomesDraftRejectionOrSilentPass() throws Exception {
        var ok=adjudication();
        var incomplete=ok.deepCopy();
        finding(incomplete,"F1","Q4").put("status","UNCERTAIN");
        assertThat(evaluate(input->f.requirementReviews.size()==1 ? incomplete : ok)).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
        assertThat(f.requirementReviews).hasSize(2).allMatch(e->e.result().equals("ERROR"));
        assertThat(EvidencePlan.open(f)).isEmpty();
        assertThat(evaluate(input->{throw new AssertionError();})).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
    }

    private boolean needsCompletion() {
        f.systemRetries.clear();
        return RequirementReview.beforeSubmission(f,f.snapshot.definition().nodes().get(f.node),report,null,
                x->java.util.Optional.empty(),s->{});
    }

    @Test void oneFindingMayCoverTwoChecksButNeitherCanBeSkippedOrDuplicated() throws Exception {
        var ok=adjudication();
        var reject=ok.deepCopy();
        var ac=(ArrayNode)report.at("/requirements/0/acceptance_items");
        ac.addObject().put("id","B");
        report.withArray("delivery_checks").addObject().put("acceptance_id","B");
        var clauses=(ArrayNode)report.at("/source_plan/clauses");
        clauses.add(((ObjectNode)clauses.get(0)).deepCopy().put("id","C2").put("acceptance","B"));
        finding(reject,"gap","Q1").withArray("acceptances").add("B");
        assertThat(evaluate(input->reject)).isEqualTo(RequirementReview.Outcome.REVISE);
        String key=f.requirementReviews.getLast().draft()+"/gap";
        var repairs=report.putArray("repairs");
        var a=repairs.addObject().put("finding",key).put("response","REVISE")
                .put("acceptance_id","A").put("method","merge").put("source","new").put("recheck","inspect");
        assertThat(needsCompletion()).isTrue();
        repairs.add(a.deepCopy());
        assertThat(needsCompletion()).isTrue();
        ((ObjectNode)repairs.get(1)).put("acceptance_id","B");
        assertThat(needsCompletion()).isFalse();
        ac.remove(1);
        report.withArray("delivery_checks").remove(1);
        assertThat(needsCompletion()).isTrue();
        ((ObjectNode)clauses.get(1)).put("acceptance","A");
        assertThat(needsCompletion()).isFalse();
        ok.withArray("rulings").addObject().put("finding",key).put("decision","FIXED")
                .put("source","C2").put("proof","old and new tests compared").put("replacement","-");
        assertThat(evaluate(input->{ assertThat(input).contains("前版受影響條款","C2"); return ok; }))
                .isEqualTo(RequirementReview.Outcome.ACCEPT);
    }

    @Test void confirmedGapsReturnOnceWhileReviewerRetainsUncertainty() throws Exception {
        var ok=adjudication();
        var mixed=ok.deepCopy();
        finding(mixed,"F1","Q1","Q4");
        finding(mixed,"F2","Q3").put("status","UNCERTAIN");
        mixed.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        assertThat(evaluate(input->mixed)).isEqualTo(RequirementReview.Outcome.REVISE);
        String draft=f.requirementReviews.getLast().draft();
        assertThat(EvidencePlan.open(f)).containsOnlyKeys(draft+"/F1");
        report.putArray("repairs").addObject().put("finding",draft+"/F1").put("response","REVISE")
                .put("acceptance_id","A").put("method","add negative test").put("source","new").put("recheck","read");
        ok.withArray("rulings").addObject().put("finding",draft+"/F1").put("decision","FIXED")
                .put("source","C").put("proof","negative test").put("replacement","-");
        assertThat(evaluate(input->{
            assertThat(input).contains("RECHECK/"+draft+"/F2");
            return ok;
        })).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
        assertThat(f.requirementReviews.getLast().reason()).contains("RECHECK/");
    }

    @Test void maskedInputRemainsPrivateAndTentativeRulingCannotPass() throws Exception {
        var reply=adjudication();
        ((ObjectNode)report.at("/requirements/0/acceptance_items/0")).put("criterion","Authorization: fictitious-private");
        finding(reply,"F","Q3").put("status","UNCERTAIN");
        reply.withObject("/Q3").put("verdict","NEEDS_EVIDENCE");
        assertThat(evaluate(input->{
            assertThat(input).contains("主機遮罩影響的驗收或條款 ID [A]").doesNotContain("fictitious-private");
            if (f.requirementReviews.size()==2) reply.withArray("rulings").addObject().put("finding","CHECK/F")
                    .put("decision","UNRESOLVED").put("source","A").put("proof","masked").put("replacement","F");
            return reply;
        })).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
        assertThat(f.requirementReviews.getLast().reason()).contains("查證受限");
        assertThat(EvidencePlan.open(f)).isEmpty();
    }

    @Test void unboundTemplateIsNotAnIneligibleRole() throws Exception {
        adjudication();
        var dynamic=TeamCatalog.load(Path.of("teams/node-web-dynamic.json"),k->repo.toString());
        ObjectNode d=json.valueToTree(dynamic.definition());
        d.withObject("/project").set("autonomy",json.valueToTree(f.snapshot.definition().project().autonomy()));
        f.snapshot=new TeamDefinition.Snapshot("dynamic",json.treeToValue(d,TeamDefinition.class),repo.toString(),dynamic.assets());
        var facts=DecisionReview.facts(f,report,repo,(id,n)->{throw new AssertionError("template");});
        assertThat(facts).containsKey("unbound/template:impl-tmpl");
        assertThat(facts.keySet()).noneMatch(k->k.startsWith("eligible/"));
    }

    @Test void noCrossRequirementCoverageOrBlankCounterexample() throws Exception {
        adjudication();
        var c=(ObjectNode) report.at("/source_plan/clauses/0");
        c.put("acceptance","B");
        assertThat(check()).contains("同一需求");
        c.put("acceptance","A").put("counterexample","");
        assertThat(check()).contains("欄位");
    }
}
