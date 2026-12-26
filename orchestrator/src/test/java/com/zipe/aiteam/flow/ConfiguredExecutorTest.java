package com.zipe.aiteam.flow;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.store.TaskStore;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import com.zipe.aiteam.review.RequirementMemory;

class ConfiguredExecutorTest {
    @Test void memoryRoundTripReadsSourcesOnlyForAnalystAndReusesCurrentEvidence() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        flow=FlowRun.newTask(flow.snapshot);
        flow.node="plan";
        flow.visits.put("plan",1);
        var task=new Task("42","c","t","u","RAW_SOURCE no logout");
        var baseline=json.createObjectNode().put("summary","DECISION_SENTINEL");
        baseline.putObject("task_contract").put("why","reconnect").put("what","refresh")
                .put("done_when","session preserved").putArray("assumptions").add("compatible");
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        RequirementMemory.supplement(flow,"user","USER_SUPPLEMENT");
        RequirementMemory.supplement(flow,"github_issue","EXTERNAL_REPLY");
        flow.context="unrelated chat";
        var n=flow.snapshot.definition().nodes().get("plan");
        var raw=json.readTree("""
                {"summary":"draft","requirement_question":{"question":"Should other devices log out?","why":"test design"}}
                """);
        var questions=Consultation.parse(flow,n,raw);
        assertThat(questions.getFirst().role()).isEqualTo("coordinator");
        var p=Consultation.begin(flow,n,questions,raw);
        var answer=json.readTree("""
                {"answer":"PRESERVE_DEVICES","confidence":"HIGH","evidence":"original request","source_quote":"no logout","reuse_scope":"TASK"}
                """);
        when(runtime.execute(any(),any())).thenAnswer(c->{
            AgentRuntime.RuntimeRequest r=c.getArgument(0);
            assertThat(r.prompt()).contains("RAW_SOURCE","USER_SUPPLEMENT","EXTERNAL_REPLY","DECISION_SENTINEL","compatible",
                    "Should other devices log out?").doesNotContain("unrelated chat");
            assertThat(r.jsonSchema()).contains("reuse_scope","source_quote");
            assertThat(r.allowedTools()).containsExactly("Read","Grep","Glob");
            assertThat(r.resumeSessionId()).isNull();
            return new AgentRuntime.RuntimeResult("s","",answer,null,false,null,null,null);
        });
        var q=questions.getFirst();
        var result=RequirementMemory.answer(task,flow,q,()->executor.consult(task,flow,p,0));
        var a=Consultation.record(flow,p,0,result.result().structuredOutput());
        RequirementMemory.remember(task,flow,a,result);
        assertThat(Consultation.answers(flow)).contains("PRESERVE_DEVICES");
        flow=json.readValue(json.writeValueAsBytes(flow),FlowRun.class);
        assertThat(RequirementMemory.context(task,flow,"tester")).isEmpty();
        assertThat(RequirementMemory.context(task,flow,"coordinator")).contains("PRESERVE_DEVICES");
        assertThat(RequirementMemory.stage(task,flow,n,Set.of("plan"))).contains("PRESERVE_DEVICES").doesNotContain("RAW_SOURCE","USER_SUPPLEMENT");
        flow.node="implementation";
        var hit=RequirementMemory.answer(task,flow,q,()->{throw new AssertionError();});
        assertThat(hit.source()).isZero();
        assertThat(hit.result().structuredOutput().path("answer").asText()).isEqualTo("PRESERVE_DEVICES");
        var miss=new java.util.concurrent.atomic.AtomicInteger();
        RequirementMemory.Ask ask=()->{miss.incrementAndGet();return result.result();};
        RequirementMemory.answer(new Task("43","c","t","u",task.requestText()),flow,q,ask);
        RequirementMemory.answer(task,flow,new Consultation.Question(q.role(),"new question",q.why()),ask);
        flow.baselineRevision="different";
        RequirementMemory.answer(task,flow,q,ask);
        flow.baselineRevision=Traceability.digest(baseline);
        RequirementMemory.supplement(flow,"user","changed");
        RequirementMemory.answer(task,flow,q,ask);
        assertThat(miss.get()).isEqualTo(4);
        flow.node="plan";
        assertThat(Consultation.answers(flow)).doesNotContain("PRESERVE_DEVICES");
        assertThat(RequirementMemory.context(task,flow,"coordinator")).contains("\"current\":false");
        verify(runtime).execute(any(),any());
    }

    @Test void memoryNeverReusesUncertainLocalOrUnverifiedClarifications() throws Exception {
        flow=FlowRun.newTask(flow.snapshot);
        flow.node="plan";
        var task=new Task("42","c","t","u","original requirement");
        var n=flow.snapshot.definition().nodes().get(flow.node);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var q=new Consultation.Question("coordinator","Which policy?","planning");
        for (String kind:List.of("LOW","LOCAL","forged","missing")) {
            var r=json.createObjectNode().put("answer","local").put("confidence",kind.equals("LOW")?"LOW":"HIGH")
                    .put("reuse_scope",kind.equals("LOCAL")?"LOCAL":"TASK").put("source_quote",kind.equals("forged")?"invented":"original")
                    .put("evidence",kind.equals("missing")?"":"user");
            var pending=Consultation.begin(flow,n,List.of(q),r);
            var result=new AgentRuntime.RuntimeResult("s","",r,null,false,null,null,null);
            var a=Consultation.record(flow,pending,0,r);
            RequirementMemory.remember(task,flow,a,new RequirementMemory.Reply(result,null));
            assertThat(RequirementMemory.answer(task,flow,q,()->result).source()).isNull();
        }
    }

    @Test void memoryQuestionIsSeparateFromDelegationAndHonorsLimits() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        for(String team:List.of("node-web","node-web-dynamic","maven-library","gradle-fullstack")) {
            var snapshot=TeamCatalog.load(Path.of("teams/"+team+".json"),key->repo.toString());
            flow=FlowRun.newTask(snapshot);
            flow.node=team.equals("node-web-dynamic")?"planner":"implementation";
            var n=snapshot.definition().nodes().get(flow.node);
            var q=json.readTree("""
                    {"requirement_question":{"question":"release scope?","why":"public contract"}}
                    """);
            assertThat(RequirementMemory.extend(flow,n,0,"{\"properties\":{}}",new StringBuilder())).contains("requirement_question");
            assertThat(Consultation.requested(flow,q)).isTrue();
            assertThat(CentralDispatch.controlViolation(flow,n,q)).isNull();
            assertThat(Consultation.parse(flow,n,q).getFirst().role()).isEqualTo("coordinator");
            var both=q.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)both).putArray("consult").addObject();
            assertThatThrownBy(()->Consultation.parse(flow,n,both)).isInstanceOf(Consultation.Format.class);
            flow.consultUsed=12;
            assertThatThrownBy(()->Consultation.parse(flow,n,q)).isInstanceOf(Consultation.Format.class);
            assertThat(RequirementMemory.extend(new FlowRun(snapshot),n,0,"{}",new StringBuilder())).isEqualTo("{}");
        }
    }


    @Test void completionReviewUsesReadOnlyFreshSessionWithoutLiveSupervisor() throws Exception {
        flow=FlowRun.newTask(flow.snapshot);
        flow.node="implementation";
        flow.workspaceReady=true;
        flow.beforeHead="a".repeat(40);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var baseline=json.createObjectNode();
        baseline.putObject("task_contract").put("why","restore session").put("what","change reconnect")
                .put("done_when","test reconnect").putArray("assumptions");
        baseline.putArray("out_of_scope").add("no migrations");
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        var n=flow.snapshot.definition().nodes().get(flow.node);
        var task=new Task("42","c","t","u","RAW_SENTINEL");
        var audit=mock(com.zipe.aiteam.store.AuditLog.class);
        var fw=new FlowWorkspace(null,props,store,executor,workspace,null,audit,null,null);
        when(workspace.implementationDiff("42",flow.beforeHead)).thenReturn("","diff --git a/a b/a\n+restore");
        when(runtime.execute(any(),any())).thenAnswer(c->{
            AgentRuntime.RuntimeRequest request=c.getArgument(0);
            assertThat(request.role()).endsWith(".completion");
            assertThat(request.resumeSessionId()).isNull();
            assertThat(request.allowedTools()).doesNotContain("Edit","Write","Bash");
            assertThat(request.prompt().split("【Task Contract",-1)).hasSize(2);
            assertThat(request.prompt()).contains("+restore","restore session","no migrations","五問建議").doesNotContain("RAW_SENTINEL");
            var result=json.readTree("""
                    {"verdict":"ALIGNED","contract_quote":"","diff_line":"","evidence":"checked","checks":[]}
                    """);
            return new AgentRuntime.RuntimeResult("s","",result,null,false,null,null,null);
        });
        fw.startReview(task,flow,n);
        assertThat(fw.reviewImplementation(task,flow,n,json.createObjectNode())).isNull();
        verify(runtime).execute(any(),any());
    }


    @Test void acceptanceSupervisorHasIndependentReadOnlySession() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var d=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(flow.snapshot.definition());
        d.withObject("/project/autonomy").put("capabilityPlanning",true).put("autonomousResolution",true)
                .putObject("requirementReview").put("reviewer","tester").put("maxRevisions",3)
                .putObject("changeControl").put("supervisor","infrastructure");
        var team=json.treeToValue(d,TeamDefinition.class);
        flow=new FlowRun(new TeamDefinition.Snapshot("test",team,repo.toString(),flow.snapshot.assets()));
        var decision=json.createObjectNode().put("result","REJECT");
        when(runtime.execute(any(),any())).thenAnswer(c->{
            AgentRuntime.RuntimeRequest request=c.getArgument(0);
            assertThat(request.role()).endsWith(".acceptance-change");
            assertThat(request.resumeSessionId()).isNull();
            assertThat(request.allowedTools()).contains("Read").doesNotContain("Write","Edit","Bash");
            assertThat(request.prompt()).contains("差異鍵");
            assertThat(Files.readString(request.systemPromptFile())).contains("獨立唯讀驗收變更監督者");
            return new AgentRuntime.RuntimeResult("sid","",decision,null,false,null,null,null);
        });
        assertThat(executor.reviewAcceptanceChange(new Task("42","c","t","u","需求"),flow,"差異鍵",
                "{\"type\":\"object\"}")).isEqualTo(decision);
        verify(runtime).execute(any(),any());
    }

    @Test void writerRecheckUsesFreshReadOnlySessionAndKeepsOriginalExecutionEvidence() throws Exception {
        enableStageQ0();
        flow.node="implementation";
        flow.workspaceReady=true;
        var task=new Task("42","c","t","u","更新範例");
        task.state(Task.State.STAGE_RUNNING);
        when(store.find("42")).thenReturn(Optional.of(task));
        var calls=new ArrayList<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(),any())).thenAnswer(c->{
            AgentRuntime.RuntimeRequest request=c.getArgument(0);
            calls.add(request);
            var body=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("summary","attempt "+calls.size());
            body.putObject("project_understanding").put("purpose","查證").put("scope","範例")
                    .put("recheck","重驗").putArray("sources").addObject().put("path","AGENTS.md")
                    .put("anchor",calls.size()==1?"original invalid citation":"本專案使用 TypeScript").put("finding","使用 TypeScript");
            return new AgentRuntime.RuntimeResult("sid"+calls.size(),"",body,null,false,null,null,null);
        });
        var out=executor.execute(task,flow,flow.snapshot.definition().nodes().get(flow.node));
        assertThat(calls).hasSize(2);
        var retry=calls.getLast();
        assertThat(retry.allowedTools()).containsExactly("Read","Grep","Glob");
        assertThat(retry.resumeSessionId()).isNull();
        assertThat(retry.sandboxPolicy().writablePaths()).doesNotContain(repo);
        assertThat(retry.prompt()).contains("禁止啟動或重送操作");
        assertThat(out.structuredOutput().path("summary").asText()).isEqualTo("attempt 2");
        assertThat(out.sessionId()).isEqualTo("sid1");
        assertThat(flow.understanding).extracting(row->row.path("status").asText()).containsExactly("NEEDS_EVIDENCE","CITED");
    }

    private void enableStageQ0() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var d=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(flow.snapshot.definition());
        d.withObject("/project/autonomy/knowledgeDiscovery").put("enabled",true).put("decisionReview",true)
                .putObject("projectUnderstanding").put("enabled",true);
        d.withObject("/project/autonomy").put("capabilityPlanning",true).put("autonomousResolution",true)
                .putObject("requirementReview").put("reviewer","tester").put("maxRevisions",3)
                .put("sourcePlanning",true).put("evidencePlanning",true);
        d.withObject("/collaboration/inquiry").put("enabled",true).put("purposeReview",true);
        var team=json.treeToValue(d,TeamDefinition.class);
        var assets=new TreeMap<>(flow.snapshot.assets());
        com.zipe.aiteam.review.ProjectKnowledge.pin(team,assets);
        com.zipe.aiteam.review.AgentInquiry.pin(team,assets);
        flow=new FlowRun(new TeamDefinition.Snapshot("test",team,repo.toString(),assets));
        when(workspace.knowledgeHead(any())).thenReturn("a".repeat(40));
        when(workspace.readCommittedText(eq(repo),anyString(),eq("AGENTS.md"),anyInt()))
                .thenReturn(Files.readString(repo.resolve("AGENTS.md")));
    }

    @Test void q0IsInTheActualStageRequestAndDoesNotReplaceBusinessEvidence() throws Exception {
        enableStageQ0();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var team=flow.snapshot.definition();
        when(runtime.execute(any(),any())).thenAnswer(c->{
            AgentRuntime.RuntimeRequest request=c.getArgument(0);
            assertThat(request.prompt()).contains("Q0 專案理解");
            assertThat(json.readTree(request.jsonSchema()).path("required").toString()).contains("project_understanding");
            var answer=json.createObjectNode().put("route","question");
            answer.putObject("project_understanding").put("purpose","查詢前端專案規範").put("scope","唯讀查證")
                    .put("recheck","變更規範後重查").putArray("sources").addObject()
                    .put("path","AGENTS.md").put("anchor","本專案使用 TypeScript").put("finding","確認專案語言");
            return new AgentRuntime.RuntimeResult("sid","",answer,null,false,null,null,null);
        });
        var result=executor.execute(new Task("42","c","t","u","查詢專案語言"),flow,team.nodes().get(flow.node));
        assertThat(result.structuredOutput().has("project_understanding")).isFalse();
        assertThat(result.structuredOutput().path("route").asText()).isEqualTo("question");
        assertThat(flow.understanding).singleElement().satisfies(r->assertThat(r.path("status").asText()).isEqualTo("CITED"));
        verify(runtime,times(1)).execute(any(),any());
    }

    @Test void decisionReviewUsesReadOnlySessionAndReturnsMisroutedWorkForCorrection() throws Exception {
        flow.node = "plan";
        var source = flow.snapshot.definition().nodes().get(flow.node);
        var task = new Task("42","channel","thread","user","建立測試環境");
        Files.createDirectories(props.homePath().resolve("flow-assets/42").resolve(flow.snapshot.revision()));
        when(props.logsPath()).thenReturn(tmp.resolve("logs"));
        when(runtime.permitsCommand(any(),any())).thenReturn(true);
        var monitor = new LiveSupervisor(props,mock(com.zipe.aiteam.store.AuditLog.class),true,true);
        org.springframework.test.util.ReflectionTestUtils.setField(executor,"supervisor",monitor);
        var assignment = new AgentDispatch.Assignment("plan","implementation","builder","修改頁面","token=private-value");
        var verdict = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("verdict","DRIFTING").put("concern","CONTRACT").put("evidence","不應把觀察者原文變成指令");
        when(runtime.execute(any(),any())).thenReturn(new AgentRuntime.RuntimeResult("fresh","",verdict,null,false,null,null,null));
        executor.validateAssignment(flow,assignment);
        flow.lastBlockReason = "舊版缺少驗收";
        var current = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"summary":"補齊驗收","scenarios":[{"operation_ids":["test"]}]}
                """);
        assertThatThrownBy(() -> executor.reviewAssignment(task,flow,source,assignment,current))
                .isInstanceOf(AgentDispatch.HandoffFormat.class).hasMessageContaining("監督判定").hasMessageContaining("CONTRACT").hasMessageContaining("同版計畫").hasMessageNotContaining("觀察者原文");
        var captured = org.mockito.ArgumentCaptor.forClass(AgentRuntime.RuntimeRequest.class);
        verify(runtime).execute(captured.capture(),any());
        assertThat(captured.getValue().prompt()).contains("建立測試環境","builder","修改頁面","本輪情境操作","補齊驗收","歷史阻礙","舊版缺少驗收",Traceability.digest(current)).doesNotContain("private-value");
        assertThat(captured.getValue().allowedTools()).containsExactly("Read","Grep","Glob");
        assertThat(captured.getValue().resumeSessionId()).isNull();
        assertThat(flow.assignments).isEmpty();
    }

    @Test void riskAdvisorRequestsOnlySuggestionsInReadOnlySession() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var def=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(flow.snapshot.definition());
        var role=flow.snapshot.definition().nodes().get("intake").role();
        def.withObject("/project/autonomy/requirementReview").put("reviewer","inspector")
                .put("maxRevisions",3).put("maxReviewRetries",1);
        def.withObject("/roles").set("inspector",def.at("/roles/"+role).deepCopy());
        flow=FlowRun.newTask(new TeamDefinition.Snapshot("test",json.treeToValue(def,TeamDefinition.class),repo.toString(),flow.snapshot.assets()));
        var reply=json.readTree("{\"suggestions\":[]}");
        when(runtime.execute(any(),any())).thenAnswer(call->{
            AgentRuntime.RuntimeRequest req=call.getArgument(0);
            assertThat(req.allowedTools()).doesNotContain("Write","Edit","Bash");
            assertThat(req.resumeSessionId()).isNull();
            assertThat(Files.readString(req.systemPromptFile())).contains("Risk Advisor","無否決權");
            assertThat(req.jsonSchema()).contains("suggestions","affected_roles","check_when","VERIFICATION")
                    .doesNotContain("verdict","REJECT","NEEDS_EVIDENCE","PASS");
            return new AgentRuntime.RuntimeResult("sid","",reply,null,false,null,null,null);
        });
        assertThat(executor.reviewRequirements(new Task("42","c","t","u","核對"),flow,"需求")).isEqualTo(reply);
        var failures=json.createArrayNode();
        failures.addObject().put("failure_kind","COMMAND_FAILURE");
        var suggestions=json.readTree("""
                {"suggestions":[{"id":"S-001","priority":"HIGH","source":"Q4","type":"VERIFICATION",
                "description":"待查","recommendation":"重驗","check_when":["design"],"affected_roles":["architect"]}]}
                """);
        var task=new Task("42","c","t","u","核對");
        var result=new AgentRuntime.RuntimeResult("sid","",suggestions,null,false,null,null,failures);
        doReturn(result).when(runtime).execute(any(),any());
        assertThat(executor.reviewRequirements(task,flow,"建議")).isEqualTo(suggestions);
        assertThatThrownBy(() -> com.zipe.aiteam.review.RequirementReview.checkedReply(result))
                .isInstanceOf(IllegalStateException.class);
        ((com.fasterxml.jackson.databind.node.ObjectNode)suggestions.at("/suggestions/0")).remove("source");
        assertThatThrownBy(() -> executor.reviewRequirements(task,flow,"格式")).isInstanceOf(IllegalArgumentException.class);
        ((com.fasterxml.jackson.databind.node.ArrayNode)suggestions.path("suggestions")).removeAll();
        assertThatThrownBy(() -> executor.reviewRequirements(task,flow,"空建議")).isInstanceOf(IllegalStateException.class);
        failures.addObject().put("failure_kind","DENIED");
        assertThatThrownBy(() -> executor.reviewRequirements(task,flow,"拒絕")).isInstanceOf(SecurityException.class);
    }

    @Test void reviewReadsPinnedTextAfterIntakeAndOnlyAcceptsNegativeFeedbackOnCommandFailure() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var def = (com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(flow.snapshot.definition());
        var role = flow.snapshot.definition().nodes().get("intake").role();
        def.withObject("/project/autonomy/requirementReview").put("reviewer","inspector")
                .put("maxRevisions",3).put("maxReviewRetries",1);
        def.withObject("/roles").set("inspector",def.at("/roles/"+role).deepCopy());
        var assets = new TreeMap<>(flow.snapshot.assets());
        assets.put(com.zipe.aiteam.review.RequirementReview.PROMPT,"請核對附件");
        assets.put(com.zipe.aiteam.review.RequirementReview.SCHEMA,"{}");
        flow.snapshot = new TeamDefinition.Snapshot("test",json.treeToValue(def,TeamDefinition.class),repo.toString(),assets);
        flow.node="intake";
        var file = new com.slack.api.model.File();
        file.setId("F"); file.setName("input.txt"); file.setSize(6);
        file.setUrlPrivateDownload("https://files.slack.com/files-pri/T-F/input.txt");
        when(props.slackFiles()).thenReturn(true);
        var home=props.homePath();
        com.zipe.aiteam.slack.InboundFiles.register(home,"c","t","m","SYSTEM",List.of(file),1024);
        var initial=com.zipe.aiteam.slack.InboundFiles.prepare(home,"42","c","t",repo,repo,null,
                (a,b,c,d,target)->Files.writeString(target,"sample"),1024,null);
        flow.attachments=initial.index();
        initial.lease().close();
        var task = new Task("42","c","t","u","核對");
        var reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","REJECT").put("evidence","缺少驗收");
        var failed=json.createArrayNode();
        failed.addObject().put("failure_kind","COMMAND_FAILURE");
        when(runtime.execute(any(),any())).thenAnswer(call -> {
            AgentRuntime.RuntimeRequest req=call.getArgument(0);
            assertThat(req.prompt()).contains(".ai-team-inbox/c-t/m/F-input.txt","SHA-256=");
            assertThat(Files.readString(req.workingDirectory().resolve(".ai-team-inbox/c-t/m/F-input.txt"))).isEqualTo("sample");
            return new AgentRuntime.RuntimeResult("s","",reply,null,false,null,"test",failed);
        });
        assertThat(executor.reviewRequirements(task,flow,"核對原件")).isEqualTo(reply);
        assertThat(repo.resolve(".ai-team-inbox")).doesNotExist();
        for(int i=1;i<=5;i++) reply.withObject("/Q"+i).put("verdict","PASS");
        assertThatThrownBy(() -> executor.reviewRequirements(task,flow,"重驗")).isInstanceOf(IllegalStateException.class);
        failed.addObject().put("failure_kind","DENIED");
        reply.withObject("/Q1").put("verdict","REJECT");
        assertThatThrownBy(() -> executor.reviewRequirements(task,flow,"拒絕")).isInstanceOf(SecurityException.class);
        assertThat(repo.resolve(".ai-team-inbox")).doesNotExist();
    }

    @Test void handoffFiltersIneligibleRuntimesAndRechecksForgedRole() throws Exception {
        var snapshot = TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), k -> repo.toString());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(snapshot.definition());
        var argv = tree.withArray("/project/operations/ui-build/argv");
        argv.insert(0,"DISABLE_TELEMETRY=1").insert(0,"env");
        tree.withObject("/roles").set("frontend",tree.at("/roles/builder").deepCopy());
        tree.withArray("/nodes/implementation/candidateRoles").add("frontend");
        var d = json.treeToValue(tree, TeamDefinition.class);
        flow = new FlowRun(new TeamDefinition.Snapshot("test", d, snapshot.repository(), snapshot.assets()));
        flow.node = "plan";
        var plan = d.nodes().get(flow.node);
        var target = d.nodes().get("implementation");
        var cmd = d.project().operations().get("ui-build").argv();
        when(runtime.permitsCommand(any(), any())).thenReturn(true);
        when(runtime.permitsCommand(any(), eq(cmd))).thenReturn(false);
        assertThat(executor.eligibility(flow).eligible("implementation", target)).isEmpty();
        String schema = snapshot.assets().get(plan.schema());
        assertThat(json.readTree(AgentDispatch.schema(schema,flow,plan,executor.eligibility(flow)))
                .at("/properties/handoff/type").asText()).isEqualTo("null");
        var rejected = new AgentDispatch.Assignment("plan","implementation","builder","why","what");
        assertThatThrownBy(() -> executor.validateAssignment(flow,rejected)).isExactlyInstanceOf(IllegalArgumentException.class);
        var codex = mock(AgentRuntime.class);
        when(codex.id()).thenReturn("codex");
        when(codex.permitsCommand(any(), any())).thenReturn(true);
        executor = new ConfiguredExecutor(props, new RuntimeRegistry(List.of(runtime,codex)), mock(ExecutionSandbox.class),
                workspace, store, preflight);
        var check = executor.eligibility(flow);
        assertThat(check.eligible("implementation", target)).containsExactly("infrastructure");
        assertThat(AgentDispatch.notice(flow,plan,check)).contains("[infrastructure]").doesNotContain("builder（", "frontend（");
        assertThat(json.readTree(AgentDispatch.schema(schema,flow,plan,check))
                .at("/properties/handoff/properties/role/enum")).isEqualTo(json.valueToTree(List.of("infrastructure")));
        assertThatThrownBy(() -> executor.validateAssignment(flow,rejected)).isInstanceOf(AgentDispatch.HandoffFormat.class)
                .hasMessageContaining("ui-build").hasMessageContaining("infrastructure");
        executor.validateAssignment(flow,new AgentDispatch.Assignment("plan","implementation","infrastructure","why","what"));
        assertThat(flow.assignments).isEmpty();
    }

    @Test void readOnlyNodeModelIsScopedAndOldSnapshotsKeepTheirDefault() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var team = flow.snapshot.definition();
        var original = team.nodes().get(team.entry());
        var data = json.valueToTree(original).deepCopy();
        assertThat(data.has("model")).isFalse();
        assertThat(json.treeToValue(data, TeamDefinition.Node.class).executionRole(team))
                .isSameAs(team.roles().get(original.role()));
        var object = (com.fasterxml.jackson.databind.node.ObjectNode) data;
        object.put("model", "alternate");
        var node = json.treeToValue(object, TeamDefinition.Node.class);
        assertThat(node.executionRole(team).model()).isEqualTo("alternate");
        assertThat(node.withRole("other").model()).isNull();
        flow.node = team.entry();
        var tree = json.valueToTree(team);
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("nodes").path(flow.node)).put("model", "alternate");
        var updated = json.treeToValue(tree, TeamDefinition.class);
        flow.snapshot = new TeamDefinition.Snapshot("updated", updated, flow.snapshot.repository(), flow.snapshot.assets());
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "request"), flow, node);
        assertThat(captured.get().model()).isEqualTo("alternate");
        var request = captured.get();
        var task = new Task("42", "c", "t", "u", "request");
        String system = Files.readString(request.systemPromptFile());
        assertThat(DispatchInput.inspect(task, flow, node, request, system, null))
                .extracting(DispatchInput.Problem::code).doesNotContain("MODEL");
        flow.snapshot = new TeamDefinition.Snapshot("old", team, flow.snapshot.repository(), flow.snapshot.assets());
        assertThat(DispatchInput.inspect(task, flow, node, request, system, null))
                .extracting(DispatchInput.Problem::code).contains("MODEL");
        object.put("scope", "WORKSPACE");
        assertThatThrownBy(() -> json.treeToValue(object, TeamDefinition.Node.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test void activeCallsFollowActualRequestAndClearOnFailure() throws Exception {
        var req = mock(AgentRuntime.RuntimeRequest.class);
        when(req.taskId()).thenReturn("42");
        when(req.role()).thenReturn("verify");
        when(req.model()).thenReturn("frozen-model");
        when(req.workingDirectory()).thenReturn(tmp);
        when(runtime.execute(eq(req), any())).thenAnswer(call -> {
            assertThat(executor.activeCalls()).singleElement().satisfies(a -> {
                assertThat(a.taskId()).isEqualTo("42");
                assertThat(a.stage()).isEqualTo("verify");
                assertThat(a.role()).isEqualTo("worker");
                assertThat(a.runtime()).isEqualTo(runtime.id());
                assertThat(a.model()).isEqualTo("frozen-model");
            });
            throw new AgentRuntime.RuntimeExecutionException("interrupted");
        });
        assertThatThrownBy(() -> executor.invoke("worker", runtime, req, s -> {}))
                .isInstanceOf(AgentRuntime.RuntimeExecutionException.class);
        assertThat(executor.activeCalls()).isEmpty();
    }
    @Test void antigravityTestTeamSelectsItsRuntimeForSlackDialogue() throws Exception {
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/antigravity-readonly.json"), key -> repo.toString()));
        flow.dialogue = true;
        flow.node = "intake";
        AgentRuntime antigravity = mock(AgentRuntime.class);
        when(antigravity.id()).thenReturn("antigravity");
        when(antigravity.statePaths(any())).thenReturn(List.of(tmp.resolve("user/.gemini/antigravity-cli")));
        var result = new AgentRuntime.RuntimeResult("test-conversation", "OK", null, null, false, null, null, null);
        when(antigravity.execute(any(), any())).thenAnswer(call -> {
            assertThat(executor.activeCalls()).extracting(ConfiguredExecutor.ActiveCall::runtime).containsExactly("antigravity");
            return result;
        });
        executor = new ConfiguredExecutor(props, new RuntimeRegistry(List.of(runtime, antigravity)),
                mock(ExecutionSandbox.class), workspace, store, preflight);
        assertThat(executor.execute(new Task("42", "channel", "thread", "user", "請說明這個專案"),
                flow, flow.snapshot.definition().nodes().get("intake"))).isSameAs(result);
        var request = org.mockito.ArgumentCaptor.forClass(AgentRuntime.RuntimeRequest.class);
        verify(antigravity).execute(request.capture(), any());
        assertThat(executor.activeCalls()).isEmpty();
        assertThat(request.getValue().sandboxPolicy().writablePaths()).containsExactly(tmp.resolve("user/.gemini/antigravity-cli"));
        verify(runtime, never()).execute(any(), any());
    }

    @Test void taskContractReachesRuntimeWithoutRawRequestOrHistory() throws Exception {
        flow=FlowRun.newTask(TeamCatalog.load(Path.of("teams/node-web.json"),key->repo.toString()));
        var task=new Task("42","c","t","u","RAW_REQUEST_SENTINEL");
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var captured=new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(),any())).thenAnswer(c->{captured.set(c.getArgument(0));return null;});
        executor.execute(task,flow,flow.snapshot.definition().nodes().get("intake"));
        assertThat(captured.get().prompt()).contains("RAW_REQUEST_SENTINEL","task_contract");
        assertThat(json.readTree(captured.get().jsonSchema()).path("required").toString()).contains("task_contract");
        var baseline=json.createObjectNode().put("summary","OLD_REPORT_SENTINEL");
        baseline.putArray("out_of_scope").add("禁止修改登入 API");
        baseline.putObject("task_contract").put("why","重連會登出").put("what","修正刷新").put("done_when","重連維持登入")
                .putArray("assumptions").add("舊版相容");
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        flow.context="CHAT_HISTORY_SENTINEL";
        flow.node="triage";
        var node=flow.snapshot.definition().nodes().get(flow.node);
        executor.execute(task,flow,node);
        var input=captured.get();
        assertThat(input.jsonSchema()).contains("requirement_question");
        assertThat(input.prompt()).contains("Task Contract","重連會登出","修正刷新","禁止修改登入 API","重連維持登入","舊版相容",
                "timeout_seconds","writable_paths","Artifacts").doesNotContain("RAW_REQUEST_SENTINEL","OLD_REPORT_SENTINEL","CHAT_HISTORY_SENTINEL");
        assertThat(Files.readString(input.systemPromptFile())).contains(com.zipe.aiteam.review.TaskContract.DATA_RULE);
    }

    @Test void taskContractMonitorSeesCurrentCriteriaWithoutOriginalOrOtherWorkItems() throws Exception {
        flow=FlowRun.newTask(flow.snapshot);
        flow.node="plan";
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var baseline=json.createObjectNode();
        baseline.putArray("out_of_scope").add("NO_MIGRATIONS");
        baseline.putObject("task_contract").put("why","WHY_SENTINEL").put("what","GLOBAL_ACTION")
                .put("done_when","OVERALL_CHECK").putArray("assumptions").add("VERIFY_COMPATIBILITY");
        baseline.putArray("requirements").addObject().putArray("acceptance_items").addObject()
                .put("id","AC1").put("criterion","TARGET_CHECK");
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        flow.workPlan=json.readTree("""
                {"items":[{"id":"plan","objective":"CURRENT_ACTION","acceptance_ids":["AC1"]},
                          {"id":"other","objective":"UNRELATED_ACTION"}]}
                """);
        Files.createDirectories(props.homePath().resolve("flow-assets/42").resolve(flow.snapshot.revision()));
        when(props.logsPath()).thenReturn(tmp.resolve("logs"));
        when(runtime.permitsCommand(any(),any())).thenReturn(true);
        var monitor=new LiveSupervisor(props,mock(com.zipe.aiteam.store.AuditLog.class),true,true);
        org.springframework.test.util.ReflectionTestUtils.setField(executor,"supervisor",monitor);
        var verdict=json.createObjectNode().put("verdict","ALIGNED").put("evidence","有測試計畫");
        when(runtime.execute(any(),any())).thenReturn(new AgentRuntime.RuntimeResult("fresh","",verdict,null,false,null,null,null));
        var task=new Task("42","c","t","u","RAW_REQUEST_SENTINEL");
        executor.reviewAssignment(task,flow,flow.snapshot.definition().nodes().get("plan"),
                new AgentDispatch.Assignment("plan","implementation","builder","修正","修正頁面"),json.createObjectNode());
        var captured=org.mockito.ArgumentCaptor.forClass(AgentRuntime.RuntimeRequest.class);
        verify(runtime).execute(captured.capture(),any());
        assertThat(captured.getValue().prompt()).contains("WHY_SENTINEL","CURRENT_ACTION","TARGET_CHECK","NO_MIGRATIONS","VERIFY_COMPATIBILITY")
                .doesNotContain("RAW_REQUEST_SENTINEL","UNRELATED_ACTION","GLOBAL_ACTION");
    }

    @Test void currentWorkItemObjectiveAndAcceptanceReachTheActualRuntime() throws Exception {
        flow.node = "implementation";
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        flow.workPlan = json.readTree("{\"final_goal\":\"FINAL_SENTINEL\",\"items\":[{\"id\":\"implementation\",\"objective\":\"THIS_ITEM_SENTINEL\",\"acceptance_ids\":[\"AC_ITEM\"],\"deliverables\":[\"OUTPUT_SENTINEL\"],\"completion_criteria\":[\"DONE_SENTINEL\"]}]}");
        flow.receipts.put("intake", json.readTree("{\"requirements\":[{\"acceptance_items\":[{\"id\":\"AC_ITEM\",\"criterion\":\"CRITERION_SENTINEL\"}]}]}"));
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "原始需求"), flow, flow.snapshot.definition().nodes().get(flow.node));
        assertThat(captured.get().prompt()).contains(WorkBrief.HEADER, "FINAL_SENTINEL", "THIS_ITEM_SENTINEL", "AC_ITEM", "CRITERION_SENTINEL", "OUTPUT_SENTINEL", "DONE_SENTINEL", "starting_head");
    }

    @Test void centralWorkerActuallyReceivesReportingOnlySchemaAndInstructions() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode def = json.valueToTree(flow.snapshot.definition());
        CentralDispatchTest.enable(def);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), json.treeToValue(def, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        flow.node = "implementation";
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "原始需求"), flow, flow.snapshot.definition().nodes().get(flow.node));
        var properties = json.readTree(captured.get().jsonSchema()).path("properties");
        assertThat(properties.has("handoff") || properties.has("route") || properties.has("consult")).isFalse();
        assertThat(properties.path("issue_updates").path("maxItems").asInt(-1)).isZero();
        assertThat(captured.get().prompt()).contains("【集中協調】", "一律回報總協調者");
    }
    @Test void enforcedIntakeRecordsExactlyTheRuntimeInputAndFullCheckpoint() throws Exception {
        flow.snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> repo.toString());
        flow.node = "intake";
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "原始需求"), flow, flow.snapshot.definition().nodes().get(flow.node));
        var request = captured.get();
        assertThat(Files.readString(request.systemPromptFile())).containsSubsequence(
                "遇到反證", "使用者真正要達成什麼結果", "哪些對象", "最有效率", "什麼證據才能確認完成",
                "哪些新證據會推翻", "問答直接回答");
        assertThat(Files.readString(request.systemPromptFile().resolveSibling("prompt.md"))).isEqualTo(request.prompt());
        assertThat(Files.readString(request.systemPromptFile().resolveSibling("schema.json"))).isEqualTo(request.jsonSchema());
        var checkpoint = org.mockito.ArgumentCaptor.forClass(com.zipe.aiteam.task.Checkpoint.class);
        verify(store).saveCheckpoint(checkpoint.capture());
        assertThat(checkpoint.getValue().upstream()).isEqualTo(request.prompt());
        assertThat(Files.readString(request.systemPromptFile().resolveSibling("input.json"))).contains("ENFORCED", "PASS");
    }

    @Test void enforcedMissingInstructionsNeverReachTheRuntimeOrCheckpoint() throws Exception {
        flow.snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> repo.toString());
        flow.node = "intake";
        var assets = new TreeMap<>(flow.snapshot.assets()); assets.remove(flow.snapshot.definition().nodes().get(flow.node).instructions());
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), flow.snapshot.definition(), flow.snapshot.repository(), assets);
        assertThatThrownBy(() -> executor.execute(new Task("42", "c", "t", "u", "原始需求"), flow,
                flow.snapshot.definition().nodes().get(flow.node))).isInstanceOf(DispatchInput.Rejected.class);
        verify(runtime, never()).execute(any(), any());
        verify(store, never()).saveCheckpoint(any());
    }

    private static TeamDefinition.Snapshot legacy(TeamDefinition.Snapshot snapshot) {
        var assets = new TreeMap<>(snapshot.assets()); assets.remove(DispatchInput.CONTRACT);
        return new TeamDefinition.Snapshot(snapshot.revision(), snapshot.definition(), snapshot.repository(), assets);
    }
    @Test void finalRuntimeInputKeepsInstructionOrderAndTheFailureContract() throws Exception {
        flow.node = "intake";
        var assets = new TreeMap<>(flow.snapshot.assets());
        var node = flow.snapshot.definition().nodes().get(flow.node);
        var role = flow.snapshot.definition().roles().get(node.role());
        assets.put(role.prompt(), "ROLE_SENTINEL");
        assets.put(flow.snapshot.definition().sharedInstructions(), "SHARED_SENTINEL");
        assets.put(node.instructions(), "STAGE_SENTINEL");
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), flow.snapshot.definition(), flow.snapshot.repository(), assets);
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "REQUEST_SENTINEL"), flow, node);
        var request = captured.get();
        assertThat(Files.readString(request.systemPromptFile())).containsSubsequence(
                "ROLE_SENTINEL", "SHARED_SENTINEL", "STAGE_SENTINEL", OutputLanguage.RULE);
        assertThat(request.prompt()).contains("REQUEST_SENTINEL", com.zipe.aiteam.task.FailureReport.INSTRUCTIONS);
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(request.jsonSchema()).path("properties").has("failure_report")).isTrue();
    }

    @Test void dialogueDoesNotInheritSharedOrStageInstructions() throws Exception {
        flow.dialogue = true; flow.node = "intake";
        var assets = new TreeMap<>(flow.snapshot.assets());
        var node = flow.snapshot.definition().nodes().get(flow.node);
        assets.put(flow.snapshot.definition().sharedInstructions(), "SHARED_SENTINEL");
        assets.put(node.instructions(), "STAGE_SENTINEL");
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), flow.snapshot.definition(), flow.snapshot.repository(), assets);
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, node);
        assertThat(Files.readString(captured.get().systemPromptFile())).contains("本次僅唯讀對話")
                .doesNotContain("SHARED_SENTINEL", "STAGE_SENTINEL");
        assertThat(captured.get().allowedTools()).containsExactly("Read", "Grep", "Glob");
    }

    @Test void rulesProposalUsesFreshReadOnlySessionAndDoesNotReplaceCheckpoint() throws Exception {
        flow.node = "implementation";
        var captured = org.mockito.ArgumentCaptor.forClass(AgentRuntime.RuntimeRequest.class);
        var originals = List.of(new RulesProposal.Original(".claude/rules/guide.md", "original-hash", "old rules"));
        executor.proposeRules(new Task("42", "c", "t", "u", "更新 rules"), flow,
                flow.snapshot.definition().nodes().get("implementation"), originals);
        verify(runtime).execute(captured.capture(), any());
        var request = captured.getValue();
        assertThat(request.allowedTools()).containsExactly("Read", "Grep", "Glob");
        assertThat(request.resumeSessionId()).isNull();
        assertThat(request.sandboxPolicy().writablePaths()).doesNotContain(repo);
        assertThat(request.prompt()).contains("original-hash", "old rules", ".claude/rules/guide.md");
        assertThat(request.timeout()).isLessThanOrEqualTo(java.time.Duration.ofSeconds(300));
        verify(store, never()).saveCheckpoint(any());
    }
    @Test void parentDialogueMustNotFallBackWhenOriginalWorkspaceIsMissing() throws Exception {
        var parent = new FlowRun(flow.snapshot); parent.workspaceReady = true; parent.workspacePath = repo.toString();
        when(store.flow("parent")).thenReturn(Optional.of(parent));
        when(workspace.pathFor("parent")).thenReturn(repo);
        flow.dialogue = true; flow.parentId = "parent";
        assertThatThrownBy(() -> executor.workingDirectory(new Task("42", "c", "t", "u", "查核"), flow,
                flow.snapshot.definition().nodes().get("triage"))).hasMessageContaining("禁止退回");
        when(workspace.exists("parent")).thenReturn(true);
        assertThat(executor.workingDirectory(new Task("42", "c", "t", "u", "查核"), flow,
                flow.snapshot.definition().nodes().get("triage"))).isEqualTo(repo);
    }
    @Test void completedParentCanAnswerFromEvidenceAfterSourceCleanup() throws Exception {
        var parent=new FlowRun(flow.snapshot);parent.workspaceReady=true;parent.workspacePath=repo.toString();
        when(store.flow("1048")).thenReturn(Optional.of(parent));
        var completed=new Task("1048","c","t","u","deploy");completed.state(com.zipe.aiteam.task.Task.State.COMPLETED);
        when(store.find("1048")).thenReturn(Optional.of(completed));when(props.homePath()).thenReturn(tmp);
        flow.dialogue=true;flow.parentId="1048";flow.context="saved deployment evidence";
        Path evidence=executor.workingDirectory(new Task("1049","c","t","u","網址無法打開"),flow,flow.snapshot.definition().nodes().get("triage"));
        assertThat(evidence).isEqualTo(tmp.resolve("dialogue-evidence/1049"));
        assertThat(Files.readString(evidence.resolve("deployment-evidence.txt"))).contains("不是產品repository","saved deployment evidence");
        assertThat(evidence.resolve(".git")).isDirectory();
    }
    @Test void serviceContextReachesTheRuntimePrompt() throws Exception {
        // 範本預設不啟用服務目標；這裡模擬實例配置填入 serviceTarget。
        var loaded = legacy(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> repo.toString()));
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(loaded.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project")).set("serviceTarget", new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                "{\"name\":\"example-dev\",\"checks\":{\"prepare\":\"service-prepare\",\"start\":\"service-start\",\"health\":\"service-health\"}}"));
        flow = new FlowRun(new TeamDefinition.Snapshot(loaded.revision(),
                new com.fasterxml.jackson.databind.ObjectMapper().treeToValue(tree, TeamDefinition.class), loaded.repository(), loaded.assets()));
        flow.node = "intake";
        when(store.serviceHistory("c", "example-dev", "42")).thenReturn(List.of(
                new TaskStore.ServiceHistory("1036", "2026-10-11", "{\"service_status\":\"RUNNING\",\"checks\":[]}")));
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42","c","t","u","部署"),flow,flow.snapshot.definition().nodes().get("intake"));
        assertThat(captured.get().prompt()).contains("服務部署歷史與恢復入口", "1036", "2026-10-11", "目前未核實");
    }
    /** 精簡交接下計畫階段不附完整部署歷史，改附一段沙箱現況，避免以為沒有測試環境或拿舊部署當證據。 */
    @Test void testPlanGetsTheShortSandboxNoticeInsteadOfTheFullHistory() throws Exception {
        var loaded = legacy(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> repo.toString()));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(loaded.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project")).set("serviceTarget", mapper.readTree(
                "{\"name\":\"example-dev\",\"checks\":{\"prepare\":\"service-prepare\",\"start\":\"service-start\",\"health\":\"service-health\"}}"));
        String plan = loaded.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == TeamDefinition.Gate.TEST_PLAN).findFirst().orElseThrow().getKey();
        // 測試只備有 claude-code runtime。
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("roles").path(loaded.definition().nodes().get(plan).role())).put("runtime", "claude-code");
        flow = new FlowRun(new TeamDefinition.Snapshot(loaded.revision(), mapper.treeToValue(tree, TeamDefinition.class), loaded.repository(), loaded.assets()));
        flow.node = plan;
        when(store.serviceHistory("c", "example-dev", "42")).thenReturn(List.of(
                new TaskStore.ServiceHistory("1036", "2026-10-11", "{\"service_status\":\"RUNNING\",\"checks\":[]}")));
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42","c","t","u","頁面"),flow,flow.snapshot.definition().nodes().get(plan));
        assertThat(captured.get().prompt()).contains("沙箱測試環境現況", "example-dev", "任務 #1036", "不是本任務的 commit")
                .doesNotContain("服務部署歷史與恢復入口");
    }
    @Test void preflightFailurePreventsAnyModelCall() throws Exception {
        flow.node = "triage";
        doThrow(new IllegalStateException("missing tool: unavailable")).when(preflight).check(anyString(), any(), any(), any(), any(), any());
        assertThatThrownBy(() -> executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("triage")))
                .hasMessageContaining("missing tool");
        verify(runtime, never()).execute(any(), any());
    }
    OperationPreflight preflight = mock(OperationPreflight.class);
    @Test void implementationAndLimitedVerificationReceiveDifferentCommitInstructions() throws Exception {
        when(workspace.exists("42")).thenReturn(true);
        var captured = new AtomicReference<AgentRuntime.RuntimeRequest>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        var task = new Task("42", "c", "t", "u", "修前端與測試");
        flow.node = "implementation";
        executor.execute(task, flow, flow.snapshot.definition().nodes().get(flow.node));
        assertThat(captured.get().prompt()).contains("須在本任務工作區核對並 commit")
                .doesNotContain("本節點若補了測試，不要自己 commit");

        flow.node = "verification";
        executor.execute(task, flow, flow.snapshot.definition().nodes().get(flow.node));
        assertThat(captured.get().prompt()).contains("本節點若補了測試，不要自己 commit")
                .doesNotContain("須在本任務工作區核對並 commit");
    }
    @Test void readOnlyTriageUsesExistingWorkspaceNotMainClone() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        when(workspace.pathFor("42")).thenReturn(taskRepo);
        when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = taskRepo.toString(); flow.node = "triage";
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("triage"));
        assertThat(captured.get().workingDirectory()).isEqualTo(taskRepo);
        assertThat(captured.get().sandboxPolicy().writablePaths()).doesNotContain(taskRepo, repo);
        assertThat(captured.get().prompt()).contains("不是\u771f人核准紀錄", "獨立副本");
    }
    @Test void projectSkillsAreIndexedForEveryStageAndOnlyReviewMayPropose() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        Files.createDirectories(taskRepo.resolve(".agents/skills/db-migration"));
        Files.writeString(taskRepo.resolve(".agents/skills/db-migration/SKILL.md"), "---\nname: db-migration\ndescription: 改資料表時使用\n---\n只在 skill 本文出現的句子");
        when(workspace.pathFor("42")).thenReturn(taskRepo); when(workspace.exists("42")).thenReturn(true);
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });

        // 未設定 projectSkills 的配置：目錄裡有 skill 也不列索引、審查 schema 不變。
        flow.workspacePath = taskRepo.toString(); flow.node = "review";
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("review"));
        assertThat(captured.get().prompt()).doesNotContain("專案 skill 清單", "skill_proposal");
        assertThat(captured.get().jsonSchema()).doesNotContain("skill_proposal");

        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project")).putObject("projectSkills")
                .put("directory", ".agents/skills").put("proposals", true).put("maxOpenProposals", 2);
        flow = new FlowRun(new TeamDefinition.Snapshot(flow.snapshot.revision(), json.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()));
        flow.workspacePath = taskRepo.toString();

        flow.node = "triage";
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("triage"));
        assertThat(captured.get().prompt()).contains("專案 skill 清單", "db-migration — 改資料表時使用")
                .doesNotContain("只在 skill 本文出現的句子", "skill_proposal");
        assertThat(captured.get().jsonSchema()).doesNotContain("skill_proposal");

        flow.node = "review";
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("review"));
        assertThat(captured.get().prompt()).contains("專案 skill 清單", "【專案 skill 提案：skill_proposal】");
        assertThat(captured.get().jsonSchema()).contains("skill_proposal");

        // skill 提案任務自己的審查不再提案。
        flow.skillProposal = new FlowRun.SkillProposalLink("41", "db-migration");
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("review"));
        assertThat(captured.get().jsonSchema()).doesNotContain("skill_proposal");
        assertThat(captured.get().prompt()).contains("專案 skill 清單").doesNotContain("【專案 skill 提案");
    }
    @Test void focusedPromptDoesNotRepeatRulesTheRuntimeLoadsItself() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        Files.writeString(taskRepo.resolve("AGENTS.md"), "只在規則檔出現的句子");
        when(workspace.pathFor("42")).thenReturn(taskRepo); when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = taskRepo.toString(); flow.node = "triage";
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        var triage = flow.snapshot.definition().nodes().get("triage");
        // Claude Code 只讀 CLAUDE.md：沒有匯入就照舊附上，不讓角色失去專案規則。
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, triage);
        assertThat(captured.get().prompt()).contains("只在規則檔出現的句子");
        Files.writeString(taskRepo.resolve("CLAUDE.md"), "請參考 `@AGENTS.md` 的說明\n");
        assertThat(HandoffContext.rulesFileLoadedByRuntime(flow, runtime, taskRepo)).isFalse();

        Files.writeString(taskRepo.resolve("CLAUDE.md"), "# 說明\n\n@AGENTS.md\n\n## 其他\n");
        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, triage);
        assertThat(captured.get().prompt()).doesNotContain("只在規則檔出現的句子").contains("已由執行環境自動載入");

        Files.delete(taskRepo.resolve("CLAUDE.md"));
        when(runtime.capabilities()).thenReturn(java.util.Set.of(AgentRuntime.Capability.NATIVE_AGENTS_MAP));
        assertThat(HandoffContext.rulesFileLoadedByRuntime(flow, runtime, taskRepo)).isTrue();
        flow.dialogue = true;
        assertThat(HandoffContext.rulesFileLoadedByRuntime(flow, runtime, taskRepo)).isFalse();
    }
    @Test void focusedStagesOnlyGetTheSystemNotesTheyUse() {
        var nodes = flow.snapshot.definition().nodes();
        for (String id : List.of("intake", "triage", "service", "service_triage"))
            assertThat(HandoffContext.needsServiceHistory(flow, nodes.get(id))).as(id).isTrue();
        for (String id : List.of("plan", "implementation", "verification", "review"))
            assertThat(HandoffContext.needsServiceHistory(flow, nodes.get(id))).as(id).isFalse();
        for (String id : List.of("plan", "verification", "review", "triage"))
            assertThat(HandoffContext.needsComparisonNotice(flow, nodes.get(id))).as(id).isTrue();
        for (String id : List.of("intake", "implementation", "service"))
            assertThat(HandoffContext.needsComparisonNotice(flow, nodes.get(id))).as(id).isFalse();
        // 直接對話不屬於精簡交接，維持原本的提示內容。
        flow.dialogue = true;
        assertThat(HandoffContext.needsServiceHistory(flow, nodes.get("implementation"))).isTrue();
        assertThat(HandoffContext.needsComparisonNotice(flow, nodes.get("implementation"))).isTrue();
    }
    @Test void openBlockedFindingsReachTheNextNodeRegardlessOfContextLength() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        when(workspace.pathFor("42")).thenReturn(taskRepo); when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = taskRepo.toString(); flow.node = "triage";
        flow.context = "填充".repeat(FlowContext.MAX);
        flow.blockedFindings.put("review", new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree("{\"verdict\":\"REQUEST_CHANGES\",\"findings\":[{\"severity\":\"HIGH\",\"detail\":\"DeadlineSocketFactory 破壞隱式 TLS\"}]}"));
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });

        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("triage"));

        assertThat(captured.get().prompt()).contains("尚未解除的受阻發現")
                .contains("來源節點 review").contains("DeadlineSocketFactory 破壞隱式 TLS");
    }

    @Test void focusedReassignmentKeepsContractsAndFindingsButMovesOldReportsOutOfThePrompt() throws Exception {
        var loaded = legacy(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> repo.toString()));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var definition = json.valueToTree(loaded.definition());
        // 範例的漂移檢查需由產品提供腳本與雜湊，交接測試不執行產品操作。
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("project").path("operations")).remove("drift-scan");
        flow = new FlowRun(new TeamDefinition.Snapshot(loaded.revision(), json.treeToValue(definition, TeamDefinition.class),
                loaded.repository(), loaded.assets()));
        flow.workspacePath = repo.toString();
        when(workspace.exists("42")).thenReturn(true);
        flow.receipts.put("intake", json.createObjectNode().put("summary", "requirement contract"));
        flow.receipts.put("design", json.createObjectNode().put("summary", "older design report"));
        flow.receipts.put("plan", json.createObjectNode().put("summary", "acceptance plan"));
        flow.receipts.put("triage", json.createObjectNode().put("summary", "triage report details"));
        flow.blockedFindings.put("review", json.createObjectNode().put("summary", "open review finding"));
        flow.context = FlowContext.append("", "使用者補充：保留目前的操作方式");
        flow.context = FlowContext.append(flow.context, "節點 review 受阻：\n系統核對未過\n報告：old duplicate report");
        flow.node = "triage";
        HandoffContext.recordTransition(flow, "implementation");
        flow.node = "implementation";
        flow.assignments.put("implementation", new AgentDispatch.Assignment("triage", "implementation",
                "builder", "修正審查發現", "補測試後重驗"));
        var request = org.mockito.ArgumentCaptor.forClass(AgentRuntime.RuntimeRequest.class);

        executor.execute(new Task("42", "c", "t", "u", "修正缺陷"), flow, flow.snapshot.definition().nodes().get(flow.node));

        verify(runtime).execute(request.capture(), any());
        String prompt = request.getValue().prompt();
        Path reference = request.getValue().systemPromptFile().resolveSibling("implementation-handoff-reports.json");
        assertThat(prompt).contains("補測試後重驗", "requirement contract", "acceptance plan", "open review finding",
                        "保留目前的操作方式", "系統核對未過", reference.toAbsolutePath().toString())
                .doesNotContain("older design report", "triage report details", "old duplicate report");
        assertThat(prompt.indexOf("補測試後重驗")).isLessThan(prompt.indexOf("requirement contract"));
        assertThat(Files.readString(reference)).contains("older design report", "triage report details", "open review finding");
        assertThat(reference.startsWith(repo)).isFalse();

        flow.receipts.keySet().removeAll(List.of("design", "triage"));
        flow.blockedFindings.clear();
        HandoffContext.appendReports(new StringBuilder(), flow, flow.snapshot.definition().nodes().get(flow.node), reference);
        assertThat(reference).doesNotExist();
    }

    @Test void focusedFixedRouteKeepsPreviousReportAndReviewDependencies() throws Exception {
        flow.node = "deploy";
        HandoffContext.recordTransition(flow, "review");
        flow.node = "review";
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        flow.receipts.put("implementation", json.createObjectNode().put("summary", "older backend details"));
        flow.receipts.put("frontend", json.createObjectNode().put("summary", "frontend implementation"+"x".repeat(7000)+"END_OF_REPORT"));
        flow.receipts.put("verification", json.createObjectNode().put("summary", "verification results"));
        flow.receipts.put("deploy", json.createObjectNode().put("summary", "previous stage deployment"));

        StringBuilder prompt = new StringBuilder();
        HandoffContext.appendReports(prompt, flow, flow.snapshot.definition().nodes().get(flow.node), tmp.resolve("reports.json"));

        assertThat(prompt).contains("frontend implementation", "verification results", "previous stage deployment")
                .doesNotContain("older backend details","END_OF_REPORT");
        assertThat(Files.readString(tmp.resolve("reports.json"))).contains("older backend details","END_OF_REPORT");
    }

    @Test void failedSystemCheckTellsDownstreamItIsAHardGate() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        StringBuilder review = new StringBuilder();
        flow.blockedFindings.put("review", mapper.readTree("{\"verdict\":\"REQUEST_CHANGES\"}"));
        ConfiguredExecutor.appendBlockedFindings(review, flow);
        assertThat(review).contains("尚未解除的受阻發現").doesNotContain("硬閘門");

        // #1001：分流在這種狀態下提供了「接受測試無法執行」，負責人選了流程卻無路可走。
        StringBuilder check = new StringBuilder();
        flow.blockedFindings.put("verification", mapper.createObjectNode()
                .put("source", IndependentVerifier.FINDING_SOURCE).put("exit_code", 1).put("failure_summary", "2 tests failed"));
        ConfiguredExecutor.appendBlockedFindings(check, flow);
        assertThat(check).contains("硬閘門", "close", "successor", "also_needed", "接受無法核實");
    }

    @Test void knownBaselineFailuresReachEveryNode() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        when(workspace.pathFor("42")).thenReturn(taskRepo); when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = taskRepo.toString(); flow.node = "triage";
        var baseline = mock(BaselineVerifier.class);
        when(baseline.notice(flow.snapshot.definition())).thenReturn("\n基準驗證結果（系統事實，非建議）：gradle test 程式或測試失敗");
        executor.baseline = baseline;
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });

        executor.execute(new Task("42", "c", "t", "u", "查核"), flow, flow.snapshot.definition().nodes().get("triage"));

        assertThat(captured.get().prompt()).contains("基準驗證結果（系統事實", "gradle test");
    }

    @Test void reportStageExplainsWhyThereIsNoIndependentReceipt() {
        var triage = flow.snapshot.definition().nodes().get("triage");
        assertThat(ConfiguredExecutor.receiptView(flow, triage)).contains("本節點階段不產生系統獨立驗證收據");
        assertThat(ConfiguredExecutor.receiptView(flow, triage)).doesNotContain("null");
    }

    @Test void builtInInspectionIsExplainedOnlyToPlanAndVerification() {
        var nodes = flow.snapshot.definition().nodes();
        assertThat(ConfiguredExecutor.inspectionNotice(flow, nodes.get("plan")))
                .contains(OperationContract.INSPECT_CONTENT, "不是指令", "operation_ids", "程式行為");
        assertThat(ConfiguredExecutor.inspectionNotice(flow, nodes.get("verification")))
                .contains(OperationContract.INSPECT_CONTENT, "已提交", "command");
        assertThat(ConfiguredExecutor.inspectionNotice(flow, nodes.get("implementation"))).isEmpty();
        assertThat(ConfiguredExecutor.inspectionNotice(flow, nodes.get("triage"))).isEmpty();
    }

    @Test void verificationSeesSystemComputedChangedFiles() throws Exception {
        var task = new Task("42", "c", "t", "u", "改文件");
        assertThat(executor.changedFiles(task, flow)).isEmpty();
        flow.workspaceReady = true;
        when(workspace.exists("42")).thenReturn(true);
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of(".agents/skills/test-confirmation/SKILL.md"));
        assertThat(executor.changedFiles(task, flow)).contains("系統查得", ".agents/skills/test-confirmation/SKILL.md");
        when(workspace.changedPathsSinceBase("42")).thenThrow(new WorkspaceManager.WorkspaceException("no base"));
        assertThat(executor.changedFiles(task, flow)).contains("查不到").doesNotContain("SKILL.md");
    }

    @Test void nodesThatCanChooseDeploymentOnlySeeUndeliveredCommits() throws Exception {
        // #1007：承接任務的 intake 不知道工作區帶著前任務的 commit，選了不開 PR 的只部署路線。
        var task = new Task("42", "c", "t", "u", "部署範例 API");
        var nodes = flow.snapshot.definition().nodes();
        flow.workspaceReady = true;
        when(workspace.exists("42")).thenReturn(true);
        when(workspace.commitsSinceBase("42")).thenReturn(List.of("9b3e4fe 新增範例"));
        assertThat(executor.pendingCommits(task, flow, nodes.get("intake"))).containsExactly("9b3e4fe 新增範例");
        assertThat(executor.pendingCommits(task, flow, nodes.get("implementation"))).isEmpty();
        when(workspace.commitsSinceBase("42")).thenThrow(new WorkspaceManager.WorkspaceException("no base"));
        assertThat(executor.pendingCommits(task, flow, nodes.get("intake"))).isEmpty();
    }

    @Test void intakeIsToldThatAllowedProtectedPathsAreDelegatedNotStopped() throws Exception {
        // #1014：需求整理一看到 .claude/ 就停下來問人；配置了改派時要說明那些路徑做得到。
        var definition = TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> repo.toString()).definition();
        AgentRuntime claude = mock(AgentRuntime.class);
        when(claude.protectedWritePaths()).thenReturn(List.of(".claude/", ".git/"));
        AgentRuntime codex = mock(AgentRuntime.class);
        when(codex.protectedWritePaths()).thenReturn(List.of());
        String notice = ConfiguredExecutor.protectedPathNotice(definition, "intake", id -> id.equals("codex") ? codex : claude);
        assertThat(notice).contains(".claude/").contains("例外", ".claude/rules/**", "Backend Agent（codex）", "不要因此停下來問人");
    }

    @Test void docOnlyReceiptExplainsThatSkippingBuildIsByDesign() {
        flow.independentEvidence = new IndependentVerifier.Receipt("h", "b", "c", "s", "e", List.of(), List.of("README.md"));
        assertThat(ConfiguredExecutor.receiptView(flow, flow.snapshot.definition().nodes().get("verification")))
                .contains("純文件變更", "README.md", "不是查無建置證據");
    }

    @Test void implementationIsToldNotToBuildForDocOnlyChanges() throws Exception {
        // #1018：只改 docs-site 的一行 Markdown，改派的 Codex 角色仍自行跑 Gradle、撞沙箱後回報受阻。
        var paths = TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> repo.toString()).definition()
                .project().verification().docOnlyPaths();
        assertThat(DocOnlyChanges.qualifies(paths, List.of("docs-site/docs/architecture/tech-stack.md"))).isTrue();
        assertThat(DocOnlyChanges.qualifies(paths, List.of("docs-site/blog/2026-10-04-release.md"))).isTrue();
        assertThat(DocOnlyChanges.qualifies(paths, List.of("docs-site/docusaurus.config.ts"))).isFalse();
        assertThat(DocOnlyChanges.qualifies(paths, List.of("docs-site/src/components/Home.tsx"))).isFalse();
        assertThat(DocOnlyChanges.implementationNotice(paths))
                .contains("docs-site/docs/**", "不要執行後端／前端的編譯與測試操作", "不要因為沒有建置或測試證據而回報 BLOCKED", "照建置規範完整執行")
                // #1004：照規則略過建置後填 false 被擋，分流又要求補跑完整建置。
                .contains("整個任務分支", "verify_passed", "不因沒有執行產品建置而填 false");
        assertThat(DocOnlyChanges.implementationNotice(null)).isEmpty();
        assertThat(DocOnlyChanges.implementationNotice(List.of())).isEmpty();
    }
    @Test void mavenLibraryTreatsAgentRuleMarkdownAsDocsButNotTheirSettings() throws Exception {
        // #1004：.claude/rules 的 md 不算純文件，一行版本修正也跑了整套 mvn clean verify 並撞上不穩定測試。
        var paths = TeamCatalog.load(Path.of("teams/maven-library.json"), key -> repo.toString()).definition()
                .project().verification().docOnlyPaths();
        assertThat(DocOnlyChanges.qualifies(paths, List.of("AGENTS.md", ".claude/rules/project-overview.md", ".agents/skills/x/SKILL.md"))).isTrue();
        assertThat(DocOnlyChanges.qualifies(paths, List.of(".claude/settings.json"))).isFalse();
        assertThat(DocOnlyChanges.qualifies(paths, List.of(".claude/rules/a.md", "base-spring-boot-starter/src/test/java/A.java"))).isFalse();
    }

    @Test void delegatedPartAndPrimaryImplementerGetMatchingBoundaries() {
        var fb = new TeamDefinition.Fallback("builder_codex", List.of(".claude/rules/**", ".claude/skills/**"));
        assertThat(ProtectedPathFallback.partNotice(fb, "Backend Agent"))
                .contains(".claude/rules/**", "其餘變更（包含 .agents/", "不要執行建置或測試操作", "不要 commit");
        var part = new FlowRun.DelegatedPart("builder_codex", "h0", "h1", List.of(".claude/rules/a.md"), "改了 a.md 第 3 行");
        assertThat(ProtectedPathFallback.primaryNotice(part, "Backend Agent（codex）"))
                .contains("commit h1", ".claude/rules/a.md", "改了 a.md 第 3 行", "不要修改或還原這些檔案", "建置、測試");
        assertThat(ProtectedPathFallback.partViolations(List.of(".claude/rules/a.md", ".agents/skills/x/SKILL.md", ".claude/settings.json"), fb))
                .containsExactly(".agents/skills/x/SKILL.md", ".claude/settings.json");
    }

    @Test void verificationStageSaysReceiptIsStillPending() {
        var verification = flow.snapshot.definition().nodes().get("verification");
        assertThat(ConfiguredExecutor.receiptView(flow, verification)).contains("尚未產生");
    }

    @Test void triageBeforeWorkspaceCreationUsesMainRepo() throws Exception {
        assertThat(executor.workingDirectory(new Task("42", "c", "t", "u", "查核"), flow,
                flow.snapshot.definition().nodes().get("triage"))).isEqualTo(repo);
    }
    @Test void missingOrMismatchedWorkspaceMustNotFallBack() {
        flow.workspacePath = repo.toString();
        var node = flow.snapshot.definition().nodes().get("triage");
        var task = new Task("42", "c", "t", "u", "查核");
        assertThatThrownBy(() -> executor.workingDirectory(task, flow, node)).hasMessageContaining("禁止退回");
        when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = tmp.resolve("wrong-repo").toString();
        assertThatThrownBy(() -> executor.workingDirectory(task, flow, node)).hasMessageContaining("路徑不符");
    }
    @Test void oldMainRepoSessionCannotResumeInTaskWorkspace() throws Exception {
        Path taskRepo = tmp.resolve("task-repo"); Files.createDirectories(taskRepo.resolve(".git"));
        when(workspace.pathFor("42")).thenReturn(taskRepo); when(workspace.exists("42")).thenReturn(true);
        flow.workspacePath = taskRepo.toString(); flow.node = "triage";
        var task = new Task("42", "c", "t", "u", "查核");
        task.continuation(new com.zipe.aiteam.task.Checkpoint("42", "triage", "claude-code", "opus",
                "old-session", "\n工作目錄：" + repo + "\n", null, null));
        assertThatThrownBy(() -> executor.execute(task, flow, flow.snapshot.definition().nodes().get("triage")))
                .hasMessageContaining("禁止沿用錯誤目錄");
        verify(runtime, never()).execute(any(), any());
    }
    private AgentRuntime.RuntimeRequest resumeIntakeAfterIdle(long idleMinutes) throws Exception {
        flow.node = "intake";
        var node = flow.snapshot.definition().nodes().get("intake");
        var role = flow.snapshot.definition().roles().get(node.role());
        when(workspace.refreshOrigin(any(), any()))
                .thenReturn(new WorkspaceManager.Freshness(true, java.time.Instant.parse("2026-11-07T00:00:00Z")));
        Path transcript = Files.writeString(tmp.resolve("old-session.jsonl"), "{\"type\":\"assistant\"}\n");
        Files.setLastModifiedTime(transcript, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofMinutes(idleMinutes))));
        when(runtime.sessionTranscript(any(), eq("old-session"))).thenReturn(java.util.Optional.of(transcript));
        when(props.resumeIdleMinutes()).thenReturn(60);
        var task = new Task("42", "c", "t", "u", "查核");
        Path cwd = repo.toAbsolutePath().normalize();
        task.continuation(new com.zipe.aiteam.task.Checkpoint("42", "intake", role.runtime(), java.util.Objects.toString(role.model(), ""),
                "old-session", "\n工作目錄：" + cwd + "\n\n工作目錄：" + repo + "\n", null, null));
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(task, flow, node);
        return captured.get();
    }
    @Test void longIdleSessionStartsFreshWithPreviousTranscriptAvailable() throws Exception {
        var request = resumeIntakeAfterIdle(130);
        assertThat(request.resumeSessionId()).isNull();
        assertThat(request.prompt()).contains("長時間中斷後改開新 session", ".ai-team-context/previous-session-old-session.jsonl");
        assertThat(repo.resolve(".ai-team-context/previous-session-old-session.jsonl")).exists();
        assertThat(Files.readString(repo.resolve(".git/info/exclude"))).contains("/.ai-team-context/");
    }
    @Test void stalledSessionStartsFreshEvenWhenRecent() throws Exception {
        when(runtime.sessionStalled(any(), eq("old-session"), any())).thenReturn(true);
        var request = resumeIntakeAfterIdle(20);
        // 2026-12-05：接回停在串流停滯的 codex session 會再停一次。
        assertThat(request.resumeSessionId()).isNull();
        assertThat(request.prompt()).contains("模型串流停滯後改開新 session", ".ai-team-context/previous-session-old-session.jsonl")
                .doesNotContain("長時間中斷後改開新 session");
    }
    @Test void recentSessionIsStillResumed() throws Exception {
        var request = resumeIntakeAfterIdle(20);
        assertThat(request.resumeSessionId()).isEqualTo("old-session");
        assertThat(request.prompt()).doesNotContain("長時間中斷後改開新 session");
        assertThat(repo.resolve(".ai-team-context")).doesNotExist();
    }
    @Test void qaUsesSnapshotModelAndReasoningEffort() throws Exception {
        flow = new FlowRun(legacy(TeamCatalog.load(Path.of("teams/maven-library.json"), key -> repo.toString())));
        flow.node = "plan";
        when(runtime.id()).thenReturn("codex");
        executor = new ConfiguredExecutor(props, new RuntimeRegistry(List.of(runtime)), mock(ExecutionSandbox.class), workspace, store, preflight);
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "測試"), flow, flow.snapshot.definition().nodes().get("plan"));
        assertThat(captured.get().model()).isEqualTo("gpt-5.6-sol");
        assertThat(captured.get().reasoningEffort()).isEqualTo("medium");
        assertThat(captured.get().prompt()).contains("qa-java", "qa-reactor", "主要證據", "不得要求放寬 .git 權限");
    }
    @TempDir Path tmp;
    AiTeamProperties props = mock(AiTeamProperties.class);
    WorkspaceManager workspace = mock(WorkspaceManager.class);
    AgentRuntime runtime = mock(AgentRuntime.class);
    TaskStore store = mock(TaskStore.class);
    ConfiguredExecutor executor;
    FlowRun flow;
    Path repo;
    @BeforeEach void setup() throws Exception {
        repo = tmp.resolve("repo"); Files.createDirectories(repo.resolve(".git"));
        Files.createDirectories(repo.resolve("tests")); Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/main.ts"), "source");
        Files.writeString(repo.resolve("AGENTS.md"), "本專案使用 TypeScript，不可修改正式憑證");
        Files.createDirectories(tmp.resolve("user"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), key -> repo.toString()));
        // 既有測試刻意只準備單一節點；用舊快照驗證原有組裝行為，新契約另以完整輸入測試。
        var legacyAssets = new TreeMap<>(flow.snapshot.assets());
        legacyAssets.remove(DispatchInput.CONTRACT);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), flow.snapshot.definition(), flow.snapshot.repository(), legacyAssets);
        when(props.homePath()).thenReturn(tmp.resolve("app")); when(props.userHome()).thenReturn(tmp.resolve("user"));
        when(workspace.pathFor("42")).thenReturn(repo);
        when(runtime.id()).thenReturn("claude-code"); when(runtime.statePaths(any())).thenReturn(List.of(tmp.resolve("state")));
        when(runtime.escalationPins(any())).thenReturn(List.of());
        executor = new ConfiguredExecutor(props, new RuntimeRegistry(List.of(runtime)), mock(ExecutionSandbox.class), workspace, store, preflight);
    }
    @Test void readOnlyNodeInTheMainRepositoryFetchesFirstAndToldHowFreshTheRemoteIs() throws Exception {
        // #1056：intake／design 讀到舊的 origin/dev，猜錯衝突檔。主 repo 執行前先更新，並告訴 agent 記錄的時間。
        flow.node = "intake";
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        String base = flow.snapshot.definition().project().baseBranch();
        when(workspace.refreshOrigin(repo.toAbsolutePath().normalize(), base))
                .thenReturn(new WorkspaceManager.Freshness(true, java.time.Instant.parse("2026-10-23T14:06:00Z")));
        executor.execute(new Task("42", "c", "t", "u", "修正 PR 衝突"), flow, flow.snapshot.definition().nodes().get("intake"));
        assertThat(captured.get().prompt()).contains("主 repo 遠端記錄（origin/*）已於 2026-10-23 22:06:00（台北時間） 更新")
                // #1003：本機 HEAD 落後時，agent 不得把它當成目前版本。
                .contains("以 origin/" + base + " 為準，不要用 HEAD");

        // 主 repo 已快轉到基準：工作樹就是最新版本，可直接讀檔。
        when(workspace.refreshOrigin(repo.toAbsolutePath().normalize(), base))
                .thenReturn(new WorkspaceManager.Freshness(true, java.time.Instant.parse("2026-10-23T14:06:00Z"), "4e2d0764d1aa0000000000000000000000000000"));
        executor.execute(new Task("42", "c", "t", "u", "做 API"), flow, flow.snapshot.definition().nodes().get("intake"));
        assertThat(captured.get().prompt()).contains("主 repo 工作樹已同步到 origin/" + base + "（4e2d0764d1aa）")
                .doesNotContain("不要用 HEAD");

        when(workspace.refreshOrigin(any(), any())).thenReturn(new WorkspaceManager.Freshness(false, null));
        executor.execute(new Task("42", "c", "t", "u", "修正 PR 衝突"), flow, flow.snapshot.definition().nodes().get("intake"));
        assertThat(captured.get().prompt()).contains("更新失敗").contains("無法確認最新狀態");
    }
    /** 帶附件與不帶附件的任務同時分析：各用各的目錄，都能執行，而且互相看不到附件。 */
    @Test void parallelAttachmentTaskReadsItsOwnCopyWhileAnotherTaskReadsTheMainRepository() throws Exception {
        Path copy = tmp.resolve("read-42"); Files.createDirectories(copy.resolve(".git"));
        String base = flow.snapshot.definition().project().baseBranch();
        when(props.slackFiles()).thenReturn(true);
        when(workspace.readCopyPath("42")).thenReturn(copy);
        when(workspace.readCopy(eq("42"), any(), eq(base))).thenReturn(copy);
        when(workspace.syncReadCopy(eq("42"), any(), eq(base))).thenReturn("4e2d0764d1aa0000000000000000000000000000");
        when(workspace.refreshOrigin(any(), any())).thenReturn(new WorkspaceManager.Freshness(true, java.time.Instant.now()));
        var file = new com.slack.api.model.File(); file.setId("F"); file.setName("input.txt"); file.setSize(6);
        com.zipe.aiteam.slack.InboundFiles.register(props.homePath(), "c", "t", "m", "SYSTEM", List.of(file), 1024);
        var intake = flow.snapshot.definition().nodes().get("intake");
        var attached = new Task("42", "c", "t", "u", "依規格書實作");
        var plain = new Task("43", "c", "t2", "u", "服務在哪裡");

        assertThat(executor.workingDirectory(attached, flow, intake)).as("依序執行時沿用主 repo").isEqualTo(repo);
        when(props.parallel()).thenReturn(true);
        assertThat(executor.workingDirectory(attached, flow, intake)).isEqualTo(copy);
        assertThat(executor.workingDirectory(plain, flow, intake)).isEqualTo(repo);

        try (var held = com.zipe.aiteam.slack.InboundFiles.prepare(props.homePath(), "42", "c", "t",
                executor.workingDirectory(attached, flow, intake), repo, null,
                (a, b, c, d, target) -> Files.writeString(target, "sample"), 1024, null).lease()) {
            AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
            when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
            executor.execute(plain, flow, intake);
            assertThat(captured.get().workingDirectory()).isEqualTo(repo);
            assertThat(repo.resolve(".ai-team-inbox")).doesNotExist();
            executor.execute(attached, flow, intake);
            assertThat(captured.get().workingDirectory()).isEqualTo(copy);
            assertThat(captured.get().prompt()).contains("本任務專用的唯讀副本", "origin/" + base + "（4e2d0764d1aa）");
        }
    }
    @Test void workspaceNodesDoNotFetchTheMainRepository() throws Exception {
        Path ws = tmp.resolve("ws"); Files.createDirectories(ws.resolve(".git"));
        flow.node = "implementation"; flow.workspaceReady = true;
        when(workspace.pathFor("42")).thenReturn(ws);
        when(runtime.execute(any(), any())).thenReturn(null);
        executor.execute(new Task("42", "c", "t", "u", "做登入"), flow, flow.snapshot.definition().nodes().get("implementation"));
        verify(workspace, never()).refreshOrigin(any(), any());
    }
    @Test void consultAnswersReadOnlyWithoutTouchingTheAskersCheckpoint() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var team = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) team.path("project")).putObject("projectSkills")
                .put("directory","docs/skills");
        flow.snapshot = new TeamDefinition.Snapshot("skills",json.treeToValue(team,TeamDefinition.class),
                flow.snapshot.repository(),flow.snapshot.assets());
        Files.writeString(Files.createDirectories(repo.resolve("docs/skills/web-test")).resolve("SKILL.md"),
                "---\nname: web-test\ndescription: test suite\n---\nprivate body");
        flow.snapshot = ConsultationTest.collaborative(flow.snapshot, 1, 4);
        flow.node = "plan"; flow.visits.put("plan", 1);
        var plan = flow.snapshot.definition().nodes().get("plan");
        var request = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("summary", "計畫草稿：登入情境");
        request.putArray("consult").addObject().put("role", "builder").put("question", "登入 API 回傳哪些錯誤碼？").put("why", "反例要用");
        var pending = Consultation.begin(flow, plan, Consultation.parse(flow, plan, request), request);
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });

        executor.consult(new Task("42", "c", "t", "u", "做登入"), flow, pending, 0);

        var sent = captured.get();
        assertThat(sent.role()).isEqualTo("plan-consult-1-1");
        assertThat(sent.prompt()).contains("docs/skills/web-test/SKILL.md").doesNotContain("private body");
        assertThat(sent.allowedTools()).containsExactly("Read", "Grep", "Glob");
        assertThat(sent.sandboxPolicy().writablePaths()).doesNotContain(repo);
        assertThat(sent.resumeSessionId()).isNull();
        assertThat(sent.jsonSchema()).contains("\"answer\"", "\"confidence\"");
        assertThat(sent.prompt()).contains("登入 API 回傳哪些錯誤碼？", "計畫草稿：登入情境", "團隊共享看板");
        assertThat(Files.readString(sent.systemPromptFile())).contains("唯讀", "另一位團隊角色", "台灣口語的繁體中文", "不得出現任何簡體字");
        verify(store, never()).saveCheckpoint(any());
    }
    @Test void collaborativeSnapshotAddsBoardConsultAndAnswersToTheStage() throws Exception {
        flow.snapshot = ConsultationTest.collaborative(flow.snapshot, 1, 4);
        flow.node = "plan"; flow.visits.put("plan", 1);
        var plan = flow.snapshot.definition().nodes().get("plan");
        var request = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("summary", "d");
        request.putArray("consult").addObject().put("role", "builder").put("question", "分頁大小？").put("why", "w");
        var pending = Consultation.begin(flow, plan, Consultation.parse(flow, plan, request), request);
        Consultation.record(flow, pending, 0, new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("answer", "預設 20 筆").put("confidence", "MEDIUM").put("evidence", ""));
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });

        executor.execute(new Task("42", "c", "t", "u", "做登入"), flow, plan);

        assertThat(captured.get().prompt()).contains("團隊共享看板", "諮詢問答", "預設 20 筆");
        assertThat(captured.get().jsonSchema()).contains("\"board_updates\"");
        // 本次執行的一輪已用完（consultPerVisit=1）：不再開放 consult 欄位。
        assertThat(captured.get().jsonSchema()).doesNotContain("\"consult\"");
    }
    @Test void legacySnapshotStageHasNoCollaborationText() throws Exception {
        flow.node = "plan";
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "做登入"), flow, flow.snapshot.definition().nodes().get("plan"));
        assertThat(captured.get().prompt()).doesNotContain("團隊共享看板", "角色諮詢", "諮詢問答");
        assertThat(captured.get().jsonSchema()).doesNotContain("board_updates", "\"consult\"");
    }
    @Test void dialogueSeesTheParentWorkspaceStateIncludingUncommittedFiles() throws Exception {
        // #1017：QA 對話只看到最新 commit，就答「不是沒有 commit」，漏掉它上一輪留下的 3 個未提交測試檔。
        FlowRun parent = new FlowRun(flow.snapshot); parent.workspaceReady = true;
        when(store.flow("41")).thenReturn(java.util.Optional.of(parent));
        when(workspace.exists("41")).thenReturn(true);
        when(workspace.headSha("41")).thenReturn("f2a7d9b");
        when(workspace.uncommittedPaths("41")).thenReturn(List.of("tests/a.test.js", "tests/b.test.js"));
        flow.dialogue = true; flow.parentId = "41";

        assertThat(executor.parentWorkspaceState(flow)).contains("系統查得").contains("最新 commit=f2a7d9b")
                .contains("有 2 個檔案改了但尚未 commit：tests/a.test.js、tests/b.test.js");

        when(workspace.uncommittedPaths("41")).thenReturn(List.of());
        assertThat(executor.parentWorkspaceState(flow)).contains("沒有未提交的修改");
    }
    @Test void closedAndUnknownParentNeverReceiveExecutionCommand() {
        for(var state:List.of(Task.State.COMPLETED,Task.State.PR_CREATED,Task.State.STAGE_RUNNING,Task.State.AWAIT_HUMAN))
            assertThat(ConfiguredExecutor.dialogueInstructions("QA",state)).doesNotContain("執行 <要做的事>","@QA 執行");
        assertThat(ConfiguredExecutor.dialogueInstructions("QA",Task.State.PR_CREATED)).contains("原任務已結案");
        assertThat(ConfiguredExecutor.dialogueInstructions("QA",null)).contains("沒有原任務");
    }
    @Test void dialogueFactsDescribeStateWithoutGrantingProductOperations() {
        var parent=new Task("41","c","t","u","done");parent.state(Task.State.COMPLETED);
        when(store.find("41")).thenReturn(Optional.of(parent));
        flow.dialogue=true;flow.parentId="41";
        var facts=executor.executionFacts(new Task("42","c","t","u","status"),flow,flow.snapshot.definition().nodes().get("triage"));
        assertThat(facts).contains("COMPLETED","ANSWER_FROM_EVIDENCE","\"can_resume_parent\":false","\"can_modify_product\":false")
                .doesNotContain("\"operations\"");
    }
    @Test void dialogueRepliesMustBePlainAndEndWithWhatTheUserCanDo() {
        assertThat(ConfiguredExecutor.DIALOGUE_REPLY_RULES).contains("第一句直接回答問題").contains("用白話")
                .contains("不可只看最新 commit").contains("你可以怎麼做").contains("不確定就說不確定")
                .contains("Slack").contains("```");
    }
    @Test void arbitraryRoleRuntimePromptAndToolsComeFromSnapshot() throws Exception {
        flow.node = "frontend"; Task task = new Task("42", "c", "t", "u", "新增畫面");
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(task, flow, flow.snapshot.definition().nodes().get("frontend"));
        var request = captured.get();
        assertThat(request.role()).isEqualTo("frontend"); assertThat(request.model()).isEqualTo("sonnet");
        assertThat(request.allowedTools()).contains("Bash(npm *)").doesNotContain("Bash(mvn *)");
        assertThat(request.prompt()).contains("Node Web", "TypeScript", "新增畫面");
        // 角色背景是 UI/UX prompt，實作規則由節點 instructions 帶入（2026-11-08）。
        assertThat(Files.readString(request.systemPromptFile())).isEqualTo(flow.snapshot.assets().get("prompts/frontend-uiux.md")
                + "\n\n【團隊共用工作規則】\n" + flow.snapshot.assets().get("prompts/shared.md")
                + "\n\n【本次階段指示，優先於角色的一般工作說明】\n" + flow.snapshot.assets().get("prompts/implement.md")
                + flow.snapshot.assets().get(com.zipe.aiteam.agents.AgentPolicy.INSTRUCTIONS_POLICY)
                + "\n\n" + flow.snapshot.assets().get(IssueTracker.CONTRACT) + com.zipe.aiteam.runtime.OutputLanguage.RULE);
        verify(store).saveCheckpoint(argThat(cp -> cp.role().equals("frontend") && cp.runtime().equals("claude-code")));
    }
    @Test void instructionsArePinnedEvenForWorkspaceWritersAcrossTeams() throws Exception {
        var nested=Files.writeString(repo.resolve("src/AGENTS.md"),"nested");
        for (String team : List.of("node-web","gradle-fullstack","maven-library")) {
            var run=new FlowRun(TeamCatalog.load(Path.of("teams/"+team+".json"),key->repo.toString()));
            run.node="implementation";
            if (team.equals("gradle-fullstack")) {
                var script=Files.writeString(Files.createDirectories(repo.resolve("scripts")).resolve("drift-scan.sh"),"exit 0\n");
                var pinned=TeamCatalog.withScriptPin(run.snapshot.definition(),"drift-scan",IndependentVerifier.hash(script));
                run.snapshot=new TeamDefinition.Snapshot("pinned",pinned,repo.toString(),run.snapshot.assets());
            }
            var node=run.snapshot.definition().nodes().get(run.node);
            assertThat(node.scope()).isEqualTo(TeamDefinition.Scope.WORKSPACE);
            var paths=run.snapshot.definition().project().protectedPaths();
            assertThat(PathRules.allows(paths,"AGENTS.md")).isTrue();
            assertThat(PathRules.allows(paths,"new/deep/AGENTS.md")).isTrue();
            var policy=executor.policy(run,node,runtime,repo);
            assertThat(policy.readOnlyPins()).contains(nested,repo.resolve("AGENTS.md")).doesNotContain(repo.resolve("src/main.ts"));
            var audit=new FlowWorkspace(null,props,store,executor,workspace,null,null,null,null);
            run.beforeHead="base";
            var task=new Task("42","c","t","u","新增範例");
            for(String path:List.of("AGENTS.md","new/deep/AGENTS.md")) {
                when(workspace.auditPaths("42","base")).thenReturn(List.of(path));
                assertThatThrownBy(()->audit.auditScope(task,run,node)).isInstanceOf(SecurityException.class);
            }
            when(workspace.auditPaths("42","base")).thenReturn(List.of("src/main.ts"));
            audit.auditScope(task,run,node);
        }
    }

    @Test void limitedNodeCannotWriteProductOrWholeWorkspace() throws Exception {
        var policy = executor.policy(flow, flow.snapshot.definition().nodes().get("verification"), runtime, repo);
        assertThat(policy.writablePaths()).contains(repo.resolve("tests"), repo.resolve(".git"))
                .doesNotContain(repo, repo.resolve("src"));
        assertThat(policy.readOnlyPins()).contains(repo.resolve("src/main.ts"), repo.resolve(".git/config"));
    }
    @Test void dependencyTreesAreNotPinnedAsProductFiles() throws Exception {
        // #1029：node_modules 裡上千個 package.json 被釘選，Codex 參數超過 Linux 單一參數上限而 E2BIG。
        Path ws = tmp.resolve("ws");
        Files.createDirectories(ws.resolve("ui/node_modules/lodash/node_modules/x"));
        Files.writeString(ws.resolve("ui/package.json"), "{}");
        Files.writeString(ws.resolve("ui/node_modules/lodash/package.json"), "{}");
        Files.writeString(ws.resolve("ui/node_modules/lodash/node_modules/x/package.json"), "{}");
        assertThat(ConfiguredExecutor.protectedPins(ws, List.of("**/package.json"))).containsExactly(ws.resolve("ui/package.json"));
    }
    @Test void untrackedOperationOutputsAreNotPinned() throws Exception {
        // #1044：QA 副本 target/qa-docs 裡的 package.json 被釘成唯讀，下一輪清理得到 Device or resource busy。
        Path ws = tmp.resolve("ws-out");
        Files.createDirectories(ws.resolve("target/qa-docs/docs-site"));
        Files.createDirectories(ws.resolve("docs-site"));
        Files.writeString(ws.resolve("docs-site/package.json"), "{}");
        Files.writeString(ws.resolve("target/qa-docs/docs-site/package.json"), "{}");
        assertThat(ConfiguredExecutor.protectedPins(ws, List.of("**/package.json"), Set.of("target/qa-docs")))
                .containsExactly(ws.resolve("docs-site/package.json"));
        // 只略過完全相同的輸出目錄，不擴及父目錄或名稱相近的目錄。
        assertThat(ConfiguredExecutor.protectedPins(ws, List.of("**/package.json"), Set.of("target/qa")))
                .contains(ws.resolve("target/qa-docs/docs-site/package.json"));
    }
    @Test void limitedPolicySkipsOnlyOutputsTheWorkspaceReportsAsUntracked() throws Exception {
        var verification = flow.snapshot.definition().nodes().get("verification");
        when(workspace.untrackedOutputDirs(eq(repo), anyCollection())).thenReturn(List.of("src"));
        // 系統只略過工作區回報為「沒有追蹤檔」的目錄；這裡故意回報 src 以確認略過確實生效。
        assertThat(executor.policy(flow, verification, runtime, repo).readOnlyPins()).doesNotContain(repo.resolve("src/main.ts"));
        verify(workspace).untrackedOutputDirs(repo, Set.of("node_modules", "dist", "coverage", "ai-team-sandbox/.agent-service"));
        when(workspace.untrackedOutputDirs(eq(repo), anyCollection())).thenReturn(List.of());
        assertThat(executor.policy(flow, verification, runtime, repo).readOnlyPins()).contains(repo.resolve("src/main.ts"));
    }
    @Test void reviewerIsReadOnlyRegardlessOfRoleName() throws Exception {
        var policy = executor.policy(flow, flow.snapshot.definition().nodes().get("review"), runtime, repo);
        assertThat(policy.writablePaths()).containsExactly(tmp.resolve("state"));
    }
    @Test void missingExplicitLimitedDirectoriesArePreparedNotRejected() throws Exception {
        // #1015：只改文件的實作沒跑建置，build/ 不存在，驗收的操作預檢就判定「寫入超出沙箱政策」。
        Path empty = tmp.resolve("empty"); Files.createDirectories(empty.resolve(".git"));
        var policy = executor.policy(flow, flow.snapshot.definition().nodes().get("verification"), runtime, empty);
        assertThat(policy.writablePaths()).contains(empty.resolve("tests"), empty.resolve("dist")).doesNotContain(empty);
        assertThat(empty.resolve("dist")).isDirectory();
    }
    @Test void wildcardPolicyWithNoExistingDirectoryStillFailsClosed() throws Exception {
        Path empty = tmp.resolve("empty"); Files.createDirectory(empty);
        assertThatThrownBy(() -> PathRules.writableRoots(empty, List.of("**/src/test/**")))
                .hasMessageContaining("找不到任何");
        assertThat(empty.resolve("src")).doesNotExist();
    }
    @Test void acceptanceContractIsNotSilentlyTruncatedAtOldReportLimit() throws Exception {
        var baseline = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("acceptance", "x".repeat(15000) + "驗收末端");
        flow.receipts.put("intake", baseline); flow.node = "frontend";
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> { captured.set(c.getArgument(0)); return null; });
        executor.execute(new Task("42", "c", "t", "u", "mail"), flow, flow.snapshot.definition().nodes().get("frontend"));
        assertThat(captured.get().prompt()).contains("驗收末端");
    }
    @Test void oversizedContractStopsExplicitlyInsteadOfDroppingRequirements() {
        var baseline = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("acceptance", "x".repeat(128001));
        flow.receipts.put("intake", baseline); flow.node = "frontend";
        assertThatThrownBy(() -> executor.execute(new Task("42", "c", "t", "u", "mail"), flow, flow.snapshot.definition().nodes().get("frontend")))
                .hasMessageContaining("禁止截斷驗收契約");
    }

    // ---- 提示中的指令權限說明必須和實際授予的一致 ----

    private TeamDefinition springDefinition() throws Exception {
        Path repo = tmp.resolve("spring-repo");
        Files.createDirectories(repo.resolve(".git"));
        return TeamCatalog.load(Path.of("teams/maven-library.json"), key -> repo.toString()).definition();
    }

    @Test void grantedOperationsAreListedSoTheAgentDoesNotRefuseThem() throws Exception {
        var definition = springDefinition();
        AgentRuntime codex = mock(AgentRuntime.class);
        when(codex.permitsCommand(any(), any())).thenReturn(true);

        String text = ConfiguredExecutor.commandPatterns(definition.roles().get("tester"), codex,
                OperationContract.forNode(definition, "verification"));

        // #1016：只看到「只能 mvn／git／ls」，驗收 agent 就沒去執行已授予的文件隔離操作。
        assertThat(text).contains("qa-docs-dir").contains("mkdir -p target/qa-docs").contains("qa-docs-snapshot")
                .contains("不以樣式白名單限制").doesNotContain("只能執行下列樣式");
    }

    /** #1055：Codex 的 network proxy 會擋 localhost 的 HTTP；本機測試網路節點的固定操作要帶 NO_PROXY 前綴。 */
    @Test void localTestNetworkOperationsCarryTheLoopbackNoProxyPrefix() throws Exception {
        var definition = springDefinition();
        AgentRuntime codex = mock(AgentRuntime.class);
        when(codex.permitsCommand(any(), any())).thenReturn(true);
        var operations = OperationContract.forNode(definition, "verification");
        String local = ConfiguredExecutor.commandPatterns(definition.roles().get("tester"), codex, operations, true);
        assertThat(local).contains("env NO_PROXY=localhost,127.0.0.1,::1 no_proxy=localhost,127.0.0.1,::1 mkdir -p target/qa-docs")
                .contains("不要拿掉");
        assertThat(ConfiguredExecutor.commandPatterns(definition.roles().get("tester"), codex, operations, false)).doesNotContain("NO_PROXY");
    }

    /** #1072：systemOperations 節點列的是 client 指令，原始 argv 只作說明；授權仍看原 argv。 */
    @Test void systemOperationNodesShowTheClientCommandInsteadOfTheRawArgv() throws Exception {
        var definition = springDefinition();
        AgentRuntime codex = mock(AgentRuntime.class);
        when(codex.permitsCommand(any(), any())).thenReturn(true);
        Path home = tmp.resolve("home");
        String text = ConfiguredExecutor.commandPatterns(definition.roles().get("tester"), codex,
                OperationContract.forNode(definition, "verification"), false, home);
        assertThat(text).contains("由系統代跑")
                .contains("python3 " + SystemOperationRunner.clientPath(home) + " run qa-docs-dir")
                .contains("代跑 `mkdir -p target/qa-docs`").contains("call_again").contains("不要直接執行原始指令");

        var claude = new ClaudeCodeRuntime(null, null);
        String denied = ConfiguredExecutor.commandPatterns(definition.roles().get("builder"), claude, Map.of(
                "publish", new TeamDefinition.Operation(List.of("implementation"), ".", List.of("npm", "publish"), List.of())), false, home);
        assertThat(denied).contains("執行不了").contains("publish").doesNotContain("由系統代跑");
    }

    @Test void systemOperationsAddOnlyTheClientPatternToRoleTools() throws Exception {
        var role = springDefinition().roles().get("builder");
        Path home = tmp.resolve("home");
        assertThat(ConfiguredExecutor.tools(role, false, home)).isEqualTo(role.tools());
        assertThat(ConfiguredExecutor.tools(role, true, home)).containsAll(role.tools())
                .contains(SystemOperationRunner.clientToolPattern(home)).hasSize(role.tools().size() + 1);
    }

    /** 模型回合期間代跑器在線：送出的請求由系統執行，回合結束後收據與指令紀錄可供核對，佇列被清掉。 */
    @Test void systemOperationsRunDuringTheModelTurnAndLeaveReceipts() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("nodes").path("implementation")).put("systemOperations", true);
        flow = new FlowRun(new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()));
        flow.node = "implementation"; flow.workspaceReady = true;
        var node = flow.snapshot.definition().nodes().get("implementation");
        var ops = OperationContract.forNode(flow.snapshot.definition(), "implementation");
        String op = ops.keySet().iterator().next();
        for (var o : ops.values()) Files.createDirectories(OperationContract.resolve(repo, o.directory()));
        List<List<String>> launched = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(runtime.permitsCommand(any(), any())).thenReturn(true);
        var spied = spy(executor);
        doReturn((SystemOperationRunner.Launcher) (unit, policy, dir, argv, log, timeout) -> {
            launched.add(argv); Files.writeString(log, "ok\n"); return 0;
        }).when(spied).launcher();
        AtomicReference<AgentRuntime.RuntimeRequest> captured = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> {
            captured.set(c.getArgument(0));
            Path queue = repo.resolve(SystemOperationRunner.QUEUE);
            String id = "a".repeat(32);
            Files.writeString(queue.resolve(id + ".request.json"), mapper.createObjectNode().put("id", id)
                    .put("operation", op).put("task", "42").put("created", 1).toString());
            long until = System.currentTimeMillis() + 15000;
            while (!Files.exists(queue.resolve(id + ".result.json")) && System.currentTimeMillis() < until) Thread.sleep(100);
            assertThat(queue.resolve(id + ".result.json")).exists();
            return null;
        });
        spied.execute(new Task("42", "c", "t", "u", "做功能"), flow, node);
        assertThat(launched).containsExactly(ops.get(op).argv());
        assertThat(captured.get().prompt()).contains("由系統代跑").contains(SystemOperationRunner.clientPath(tmp.resolve("app")).toString());
        assertThat(spied.lastSystemOperations("42")).singleElement().satisfies(r -> assertThat(r.exitCode()).isZero());
        assertThat(repo.resolve(SystemOperationRunner.QUEUE)).doesNotExist();
        assertThat(tmp.resolve("app/system-operations/42/" + "a".repeat(32) + ".json")).exists();
    }

    /** 只缺同版收據時由系統依最終版本補跑：同一版本只補一次，來源再變才再補，未授權的操作不補。 */
    @Test void staleReceiptsAreRefreshedOncePerSourceVersionWithinGrantedOperations() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("nodes").path("implementation")).put("systemOperations", true);
        flow = new FlowRun(new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()));
        flow.node = "implementation"; flow.workspaceReady = true;
        flow.evidenceRecovery = true; flow.taskContract = true;
        flow.completionStart = new com.zipe.aiteam.review.CompletionReview.Start("base", "{}", "");
        var node = flow.snapshot.definition().nodes().get("implementation");
        assertThat(com.zipe.aiteam.review.CompletionReview.required(flow, node)).isTrue();
        var ops = OperationContract.forNode(flow.snapshot.definition(), "implementation");
        String op = ops.keySet().iterator().next();
        for (var o : ops.values()) Files.createDirectories(OperationContract.resolve(repo, o.directory()));
        List<List<String>> launched = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(runtime.permitsCommand(any(), any())).thenReturn(true);
        var spied = spy(executor);
        doReturn((SystemOperationRunner.Launcher) (unit, policy, dir, argv, log, timeout) -> {
            launched.add(argv); Files.writeString(log, "ok\n"); return 0;
        }).when(spied).launcher();
        var proof = mock(com.zipe.aiteam.review.OperationProof.class);
        when(proof.stale(any(), any(), any(), any())).thenReturn(Set.of(op));
        var task = new Task("42", "c", "t", "u", "做功能");
        when(workspace.sourceDigest("42")).thenReturn("1".repeat(64));
        spied.refreshStaleOperations(task, flow, node, proof);
        spied.refreshStaleOperations(task, flow, node, proof);
        assertThat(launched).containsExactly(ops.get(op).argv());
        assertThat(spied.lastSystemOperations("42")).singleElement().satisfies(r -> assertThat(r.exitCode()).isZero());
        verify(proof).remember(eq(flow), eq(flow.completionStart), any());
        when(workspace.sourceDigest("42")).thenReturn("2".repeat(64));
        spied.refreshStaleOperations(task, flow, node, proof);
        assertThat(launched).hasSize(2);
        when(workspace.sourceDigest("42")).thenReturn("3".repeat(64));
        when(runtime.permitsCommand(any(), any())).thenReturn(false);
        spied.refreshStaleOperations(task, flow, node, proof);
        assertThat(launched).hasSize(2);
        assertThat(repo.resolve(SystemOperationRunner.QUEUE)).doesNotExist();
    }

    @Test void systemOperationsOnlyAcceptOperationsTheRoleWasGranted() {
        AgentRuntime claude = mock(AgentRuntime.class);
        var compile = new TeamDefinition.Operation(List.of("implementation"), ".", List.of("gradle", "compileJava"), List.of());
        var publish = new TeamDefinition.Operation(List.of("implementation"), ".", List.of("npm", "publish"), List.of());
        when(claude.permitsCommand(any(), eq(compile.argv()))).thenReturn(true);
        var role = new TeamDefinition.Role("b", "claude-code", null, "p", null, null, List.of("Bash(gradle *)"));
        assertThat(ConfiguredExecutor.grantedOperations(role, claude, Map.of("compile", compile, "publish", publish)))
                .containsOnlyKeys("compile");
    }

    /** 有代跑收據的操作以收據為準；模型在自己沙箱直接跑同一 argv 的失敗紀錄不再拿來核對。 */
    @Test void systemReceiptsReplaceRuntimeRunsOfTheSameOperation() {
        var ops = Map.of(
                "compile", new TeamDefinition.Operation(List.of("implementation"), ".", List.of("gradle", "compileJava"), List.of()),
                "lint", new TeamDefinition.Operation(List.of("implementation"), ".", List.of("npm", "run", "lint"), List.of()));
        var runtimeRuns = List.of(new CommandRuns.CommandRun("gradle compileJava", 1), new CommandRuns.CommandRun("npm run lint", 2));
        var receipt = new SystemOperationRunner.Receipt("a".repeat(32), "compile", List.of("gradle", "compileJava"), ".", 0,
                "s", "f", "r", null);
        var rejected = new SystemOperationRunner.Receipt("b".repeat(32), "lint", List.of(), ".", 126, "s", "f", "r", "拒絕");
        var merged = ConfiguredExecutor.mergeRuns(runtimeRuns, List.of(receipt, rejected), ops);
        assertThat(merged).containsExactly(new CommandRuns.CommandRun("npm run lint", 2), new CommandRuns.CommandRun("gradle compileJava", 0));
    }

    /** #1055：系統已在全新 clone 通過的指令列給 QA，請它引用收據、不要在沙箱重跑。 */
    @Test void verificationIsToldWhichCommandsTheSystemAlreadyPassed() throws Exception {
        var flow = new FlowRun(TeamCatalog.load(Path.of("teams/maven-library.json"), key -> repo.toString()));
        var decisions = List.of(
                new VerificationPlan.Decision(0, List.of("npm", "ci"), VerificationPlan.Action.RUN, "", List.of(), "f0", "l0", "s0", null),
                new VerificationPlan.Decision(1, List.of("npm", "test"), VerificationPlan.Action.REUSE, "", List.of(), "f1", "l1", "s1", "h0"),
                new VerificationPlan.Decision(2, List.of("gradle", "test"), VerificationPlan.Action.SKIP, "未涉及", List.of(), "f2", null, null, null));
        flow.independentEvidence = new IndependentVerifier.Receipt("h1", "b", "c", "s", "e", List.of(), null, null, decisions, List.of(), "42");
        var verification = flow.snapshot.definition().nodes().values().stream()
                .filter(n -> n.gate() == TeamDefinition.Gate.VERIFICATION).findFirst().orElseThrow();
        String notice = ConfiguredExecutor.receiptReuseNotice(flow, verification);
        assertThat(notice).contains("commit h1").contains("・npm ci").contains("・npm test").doesNotContain("gradle test").contains("不要在沙箱重跑");
        var review = flow.snapshot.definition().nodes().values().stream()
                .filter(n -> n.gate() == TeamDefinition.Gate.REVIEW).findFirst().orElseThrow();
        assertThat(ConfiguredExecutor.receiptReuseNotice(flow, review)).isEmpty();
    }

    @Test void claudeRolesStillSeeTheirPatternsAndAnyOperationTheyCannotRun() throws Exception {
        var definition = springDefinition();
        var claude = new ClaudeCodeRuntime(null, null);
        var builder = definition.roles().get("builder");

        String text = ConfiguredExecutor.commandPatterns(builder, claude, Map.of(
                "docs-install", new TeamDefinition.Operation(List.of("implementation"), "doc-site", List.of("npm", "ci"), List.of()),
                "publish", new TeamDefinition.Operation(List.of("implementation"), ".", List.of("npm", "publish"), List.of())));

        assertThat(text).contains("只能執行下列樣式").contains("Bash(npm ci)");
        assertThat(text.substring(0, text.indexOf("執行不了"))).contains("docs-install").doesNotContain("publish");
        assertThat(text.substring(text.indexOf("執行不了"))).contains("publish");
    }

    @Test void claudeRolesAreToldTheAllowedWayToRepeatCommandsAndReadLongOutput() throws Exception {
        var definition = springDefinition();
        var claude = new ClaudeCodeRuntime(null, null);

        String text = ConfiguredExecutor.commandPatterns(definition.roles().get("builder"), claude, Map.of());

        // #1017：為了重跑不穩定測試用迴圈、> /tmp、Bash grep 讀長輸出檔，全部被拒到回合耗盡。
        assertThat(text).contains("分成多次工具呼叫").contains("工作目錄外的路徑")
                .contains("用 Read 或 Grep 工具讀那個檔案").contains("用 Read／Grep／Glob 工具");
    }

    @Test void alternativesOnlyMentionToolsTheRoleActuallyHas() {
        var role = new TeamDefinition.Role("Runner", "claude-code", "", "p.md", null, null,
                List.of("Bash(npm test)"), null);

        String text = ConfiguredExecutor.allowedAlternatives(role);

        assertThat(text).contains("分成多次工具呼叫").doesNotContain("Read").doesNotContain("Grep").doesNotContain("Glob");
    }

    /** maven-library：builder 是 Claude Code，tester（計畫、驗收）是 Codex。 */
    private static AgentRuntime runtimeOf(String id) {
        return id.equals("claude-code") ? new ClaudeCodeRuntime(null, null) : new CodexRuntime(null, null);
    }

    @Test void claudeImplementationIsToldUpFrontWhichPathsItCanNeverWrite() throws Exception {
        String text = ConfiguredExecutor.protectedPathNotice(springDefinition(), "implementation", ConfiguredExecutorTest::runtimeOf);

        // #1021：試過才被拒，還填了 boundary_conflict，讓整份實作有被否決的風險。
        assertThat(text).contains(".claude/").contains(".mvn/").contains("maven-wrapper.properties")
                .contains("不要嘗試").contains("human_decision").contains("這不是 boundary_conflict");
    }

    @Test void delegatedCodexPartIsNotToldTheOriginalRolesLimits() throws Exception {
        // #1021：分段改派的 Codex 拿到 Claude 的「.claude/ 一律拒寫、不要嘗試」，只做唯讀就回報受阻。
        assertThat(ConfiguredExecutor.protectedPathNotice(springDefinition(), "implementation", "tester",
                ConfiguredExecutorTest::runtimeOf)).isEmpty();
        assertThat(ConfiguredExecutor.protectedPathNotice(springDefinition(), "implementation", "builder",
                ConfiguredExecutorTest::runtimeOf)).contains("不要嘗試");
    }

    @Test void requirementPlanningAndTriageNodesLearnTheImplementersLimits() throws Exception {
        var definition = springDefinition();
        for (String node : List.of("intake", "design", "plan", "triage", "review")) {
            String text = ConfiguredExecutor.protectedPathNotice(definition, node, ConfiguredExecutorTest::runtimeOf);
            // #1021：驗收條件點名 .claude/rules，分流又提議開放權限後重派。
            assertThat(text).as(node).contains(".claude/").contains("不要把修改這些檔案列為實作的驗收")
                    .contains("不得提出「開放權限後重派」");
        }
    }

    @Test void codexWritersGetNoProtectedPathNotice() throws Exception {
        var definition = springDefinition();
        // 驗收節點會寫測試檔，但 runtime 是 Codex，沒有這類限制。
        assertThat(ConfiguredExecutor.protectedPathNotice(definition, "verification", ConfiguredExecutorTest::runtimeOf)).isEmpty();
        // 整個團隊都不用 Claude Code 時，唯讀節點也不該看到。
        assertThat(ConfiguredExecutor.protectedPathNotice(definition, "intake", id -> new CodexRuntime(null, null))).isEmpty();
        assertThat(ConfiguredExecutor.protectedPathNotice(definition, "approval", ConfiguredExecutorTest::runtimeOf)).isEmpty();
    }

    @Test void codexRolesDoNotGetPatternAdvice() throws Exception {
        var definition = springDefinition();
        AgentRuntime codex = mock(AgentRuntime.class);
        when(codex.permitsCommand(any(), any())).thenReturn(true);

        String text = ConfiguredExecutor.commandPatterns(definition.roles().get("tester"), codex, Map.of());

        assertThat(text).doesNotContain("分成多次工具呼叫");
    }

    @Test void enforcedSupportChecksEveryRoleAndResumesWithoutDuplicatingCalls() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        flow=new FlowRun(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), k->repo.toString()));
        var task=new Task("42","c","t","u","製作工具");
        var pending=Consultation.begin(flow,flow.snapshot.definition().nodes().get(flow.node),
                List.of(new Consultation.Question("toolsmith","使用說明","how-to")),json.createObjectNode());
        var codex=mock(AgentRuntime.class);
        when(codex.id()).thenReturn("codex");
        when(codex.statePaths(any())).thenReturn(List.of(tmp.resolve("state")));
        executor=new ConfiguredExecutor(props,new RuntimeRegistry(List.of(runtime,codex)),mock(ExecutionSandbox.class),
                workspace,store,preflight);
        var calls=new java.util.ArrayList<String>();
        org.mockito.stubbing.Answer<AgentRuntime.RuntimeResult> fake=c->{
            AgentRuntime.RuntimeRequest req=c.getArgument(0);
            assertThat(Files.readString(req.systemPromptFile())).contains("支援委託為唯讀").endsWith(com.zipe.aiteam.runtime.OutputLanguage.RULE);
            assertThat(req.allowedTools()).containsExactly("Read","Grep","Glob");
            calls.add(req.role());
            var r=json.createObjectNode();
            int pos=req.prompt().indexOf("審查版本 version=");
            if(pos<0) r.put("kind","SKILL").put("skill","使用說明");
            else {
                int i=pos+"審查版本 version=".length();
                r.put("version",req.prompt().substring(i,i+64)).put("verdict","PASS").put("evidence","ok");
            }
            return new AgentRuntime.RuntimeResult("session","",r,0d,false,null,"",null);
        };
        when(runtime.execute(any(),any())).thenAnswer(fake);
        when(codex.execute(any(),any())).thenAnswer(fake);
        var response=executor.consult(task,flow,pending,0);
        assertThat(response.structuredOutput().path("answer").asText()).contains("工具庫");
        assertThat(executor.consult(task,flow,pending,0).structuredOutput()).isEqualTo(response.structuredOutput());
        assertThat(calls).hasSize(3);
        assertThat(flow.consultUsed).isEqualTo(3);
    }
}
