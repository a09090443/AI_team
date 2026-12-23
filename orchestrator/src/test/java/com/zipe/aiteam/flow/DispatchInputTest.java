package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest;
import com.zipe.aiteam.runtime.OutputLanguage;
import com.zipe.aiteam.sandbox.SandboxPolicy;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class DispatchInputTest {
    @Test void aWorkItemGoalCannotBeOmittedEvenWhenOtherInputsAreComplete() throws Exception {
        flow.workPlan = json.readTree("{\"final_goal\":\"user goal\",\"items\":[{\"id\":\"intake\",\"objective\":\"item goal\",\"acceptance_ids\":[\"A1\"]}]}");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("WORK_BRIEF");
        request = request(request.prompt() + WorkBrief.notice(flow, node()), request.jsonSchema());
        assertThat(inspect()).isEmpty();
    }
    @TempDir Path tmp;
    final ObjectMapper json = new ObjectMapper();
    FlowRun flow;
    Task task = new Task("42", "c", "t", "u", "ORIGINAL_REQUEST");
    Path handoff;
    String system;
    RuntimeRequest request;

    @BeforeEach void setup() throws Exception { fixture("teams/node-web.json"); }

    void fixture(String team) throws Exception {
        Path repo = tmp.resolve("repo"); Files.createDirectories(repo.resolve(".git"));
        flow = new FlowRun(TeamCatalog.load(Path.of(team), key -> repo.toString()));
        flow.node = "intake";
        handoff = tmp.resolve("handoff.json");
        assemble();
    }

    void assemble() throws Exception {
        var node = node();
        var role = flow.snapshot.definition().roles().get(node.role());
        system = flow.snapshot.assets().get(role.prompt());
        if (flow.snapshot.definition().sharedInstructions() != null)
            system += "\n" + flow.snapshot.assets().get(flow.snapshot.definition().sharedInstructions());
        system += ConfiguredExecutor.skillInstructions(flow.snapshot, node);
        if (node.instructions() != null) system += "\n" + flow.snapshot.assets().get(node.instructions());
        if (IssueTracker.enabled(flow)) system += "\n" + flow.snapshot.assets().get(IssueTracker.CONTRACT);
        system += OutputLanguage.RULE;
        var context = new StringBuilder("配置版本：" + flow.snapshot.revision() + "\n工作目錄：" + flow.snapshot.repository()
                + "\n使用者需求：\n" + task.requestText());
        HandoffContext.appendReports(context, flow, node, handoff);
        ConfiguredExecutor.appendBlockedFindings(context, flow);
        context.append(IssueTracker.notice(flow));
        request = request(context.toString(), flow.snapshot.assets().get(node.schema()));
    }

    TeamDefinition.Node node() { return flow.snapshot.definition().nodes().get(flow.node); }
    RuntimeRequest request(String prompt, String schema) {
        var role = flow.snapshot.definition().roles().get(node().role());
        return new RuntimeRequest(task.id(), flow.node, Path.of(flow.snapshot.repository()), tmp.resolve("initial.md"), prompt,
                role.tools(), schema, null, 10, Duration.ofSeconds(60),
                SandboxPolicy.readOnly(new SandboxPolicy.AgentState(List.of(), List.of())), Objects.toString(role.model(), ""), role.reasoningEffort());
    }
    List<DispatchInput.Problem> inspect() throws Exception { return DispatchInput.inspect(task, flow, node(), request, system, handoff); }
    void assets(Map<String, String> assets) {
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), flow.snapshot.definition(), flow.snapshot.repository(), assets);
    }

    @ParameterizedTest @ValueSource(strings = {"teams/node-web.json", "teams/maven-library.json"})
    void bothProjectTypesAcceptAnIntakeWithoutAnEstablishedBaseline(String team) throws Exception {
        fixture(team);
        assertThat(DispatchInput.enforced(flow)).isTrue();
        assertThat(inspect()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"teams/node-web.json","teams/maven-library.json"})
    void handoffSurvivesDispatchAndRecoveryWithMixedIntegerWidths(String team) throws Exception {
        fixture(team);
        flow=FlowRun.newTask(flow.snapshot);
        var baseline=(ObjectNode)json.readTree("""
            {"summary":"restore sessions","execution_status":"COMPLETED","failure_report":null,
             "route":"implementation","work_intent":"WORK","intent_evidence":"restore sessions",
             "issue_updates":[],"issue_checks":[],"out_of_scope":[],"open_questions":[],
             "requirements":[{"id":"R1","kind":"FUNCTIONAL","description":"restore sessions",
               "source":"user","acceptance":"keep login on reconnect",
               "acceptance_items":[{"id":"R1-A1","criterion":"still logged in","dimension":"reconnect"}]}]}
            """);
        baseline.put("issue_revision",IssueTracker.revision(flow));
        baseline.putArray("delivery_checks").addObject().put("acceptance_id","R1-A1")
                .put("owner",flow.snapshot.definition().nodes().get("verification").role())
                .put("repair","restore cookie").put("recheck","repeat reconnect").put("essential",true)
                .putArray("operations");
        baseline.putObject("task_contract").put("why","lost sessions").put("what","restore sessions")
                .put("done_when","reconnect test passes").putArray("assumptions").add("existing client");
        var proofs=baseline.putObject("source_plan").putObject("knowledge").putObject("checks").putArray("proofs");
        proofs.addObject().put("line",1);
        proofs.addObject().put("line",44L);
        proofs.addObject().put("line",Integer.MAX_VALUE + 1L);
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        String first=flow.snapshot.definition().nodes().containsKey("design") ? "design" : "plan";
        for (String stage:List.of(first,"triage")) {
            flow.node=stage;
            handoff=tmp.resolve(stage+"-handoff-reports.json");
            assemble();
            system=com.zipe.aiteam.review.TaskContract.DATA_RULE+system;
            request=request(request.prompt().replace(task.requestText(),WorkBrief.notice(flow,node())),request.jsonSchema());
            assertThat(inspect()).as(stage).isEmpty();
            var saved=json.readTree(handoff.toFile());
            var line=(ObjectNode)saved.at("/reports/intake/source_plan/knowledge/checks/proofs/1");
            assertThat(line.path("line").isInt()).isTrue();
            line.put("line",45);
            json.writeValue(handoff.toFile(),saved);
            assertThat(inspect()).extracting(DispatchInput.Problem::code).containsExactly("HANDOFF_FILE");
            HandoffContext.appendReports(new StringBuilder(),flow,node(),handoff);
            assertThat(inspect()).isEmpty();
            if (stage.equals(first))
                flow.blockedFindings.put(first,json.createObjectNode().put("summary","blocked").put("attempt",1L));
        }
    }

    @ParameterizedTest @ValueSource(strings={"teams/node-web.json","teams/maven-library.json"})
    void taskContractBindsOnlyCurrentEvidenceAndDetectsSubstitution(String team) throws Exception {
        fixture(team);
        flow=FlowRun.newTask(flow.snapshot);
        flow.node="triage";
        var baseline=json.createObjectNode().put("summary","UPSTREAM_BODY");
        baseline.putObject("source_plan").putObject("knowledge").putObject("checks")
                .putArray("proofs").addObject().put("line",44L);
        baseline.putArray("out_of_scope").add("keep public API");
        var contract=baseline.putObject("task_contract").put("why","lost sessions").put("what","restore sessions")
                .put("done_when","reconnect test passes");
        contract.putArray("assumptions").add("existing client");
        flow.receipts.put("intake",baseline);
        flow.baselineRevision=Traceability.digest(baseline);
        flow.receipts.put("unrelated",json.createObjectNode().put("summary","OTHER_HISTORY"));
        flow.issueInventory.put("I1",json.createObjectNode().put("detail","ISSUE_DETAIL_SENTINEL"));
        flow.issueEvidence.put("I1",json.createObjectNode().put("proof","HISTORY_EVIDENCE_SENTINEL"));
        assemble();
        system=com.zipe.aiteam.review.TaskContract.DATA_RULE+system;
        var brief=WorkBrief.notice(flow,node());
        request=request(request.prompt().replace(task.requestText(),brief),request.jsonSchema());
        assertThat(request.prompt()).doesNotContain("UPSTREAM_BODY","OTHER_HISTORY","ORIGINAL_REQUEST","ISSUE_DETAIL_SENTINEL","HISTORY_EVIDENCE_SENTINEL");
        assertThat(Files.readString(handoff)).contains("UPSTREAM_BODY","ISSUE_DETAIL_SENTINEL","HISTORY_EVIDENCE_SENTINEL").doesNotContain("OTHER_HISTORY");
        assertThat(inspect()).isEmpty();
        var evidence=json.readTree(handoff.toFile());
        String location="/reports/intake/source_plan/knowledge/checks/proofs/0";
        var proof=(ObjectNode)evidence.at(location);
        assertThat(proof.path("line").isInt()).isTrue();
        for (var changed:List.of("45","44.0","\"sensitive-value\"","null","true","4294967340")) {
            proof.set("line",json.readTree(changed));
            json.writeValue(handoff.toFile(),evidence);
            assertThat(inspect()).singleElement().satisfies(p -> {
                assertThat(p.code()).isEqualTo("HANDOFF_FILE");
                assertThat(p.detail()).contains(location+"/line","LongNode").doesNotContain("sensitive-value");
            });
        }
        proof.remove("line");
        json.writeValue(handoff.toFile(),evidence);
        assertThat(inspect()).singleElement().satisfies(p -> assertThat(p.detail()).contains("MissingNode"));
        HandoffContext.appendReports(new StringBuilder(),flow,node(),handoff);
        assertThat(inspect()).isEmpty();
        Files.writeString(handoff,"{}");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("HANDOFF_FILE");
        request=request(request.prompt().replace(brief,""),request.jsonSchema());
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("WORK_BRIEF");
        var verification=flow.contract(flow.snapshot.definition().nodes().get("verification"));
        assertThat(verification.check(json.createObjectNode())).contains("A1");
        assertThat(verification.check(json.readTree("{\"assumption_checks\":{\"A1\":\"unit test passed\"}}"))).isNull();
        assertThat(json.readTree(verification.schema("{\"properties\":{},\"required\":[]}"))
                .at("/properties/assumption_checks/required/0").asText()).isEqualTo("A1");
        contract.remove("why");
        assertThat(com.zipe.aiteam.review.TaskContract.problem(baseline)).contains("why");
    }

    @Test void missingAssetRejectsBeforeAssemblyAndLeavesEvidence() throws Exception {
        var assets = new TreeMap<>(flow.snapshot.assets()); assets.remove(node().instructions()); assets(assets);
        Path call = Files.createDirectory(tmp.resolve("call"));
        assertThatThrownBy(() -> DispatchInput.requireAssets(flow, node(), call)).isInstanceOf(DispatchInput.Rejected.class);
        assertThat(Files.readString(call.resolve("rejected.json"))).contains("ASSET_MISSING", node().instructions());
    }

    @Test void legacySnapshotRecordsProblemsWithoutEnforcingOrMutatingTheSnapshot() throws Exception {
        var assets = new TreeMap<>(flow.snapshot.assets()); assets.remove(DispatchInput.CONTRACT); assets(assets);
        var snapshot = json.writeValueAsString(flow.snapshot);
        request = request("missing original request", request.jsonSchema());
        var result = DispatchInput.prepare(task, flow, node(), request, system, Files.createDirectory(tmp.resolve("call")), handoff);
        assertThat(result.problems()).extracting(DispatchInput.Problem::code).contains("REQUEST_MISSING");
        assertThat(json.readTree(Files.readString(result.manifest())).path("mode").asText()).isEqualTo("COMPATIBILITY");
        assertThat(json.writeValueAsString(flow.snapshot)).isEqualTo(snapshot);
    }

    @Test void droppedOriginalRequestAndReorderedSystemPartsAreDetected() throws Exception {
        request = request(request.prompt().replace(task.requestText(), "summary only"), request.jsonSchema());
        String instructions = flow.snapshot.assets().get(node().instructions());
        system = instructions + system.replace(instructions, "");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("REQUEST_MISSING", "SYSTEM_PART");
    }

    @Test void malformedFinalSchemaRejectsAndSavesTheExactRejectedInput() throws Exception {
        request = request(request.prompt(), "{broken");
        Path call = Files.createDirectory(tmp.resolve("call"));
        assertThatThrownBy(() -> DispatchInput.prepare(task, flow, node(), request, system, call, handoff))
                .isInstanceOf(DispatchInput.Rejected.class);
        assertThat(Files.readString(call.resolve("schema.json"))).isEqualTo("{broken");
        assertThat(json.readTree(Files.readString(call.resolve("input.json"))).path("status").asText()).isEqualTo("REJECTED");
    }

    @Test void eachCallRetainsItsOwnFinalContentsAndHashes() throws Exception {
        var first = DispatchInput.prepare(task, flow, node(), request, system, Files.createDirectory(tmp.resolve("call1")), handoff);
        String oldPrompt = Files.readString(first.manifest().resolveSibling("prompt.md"));
        var next = request(request.prompt() + "\nNEW_SUPPLEMENT", request.jsonSchema());
        var second = DispatchInput.prepare(task, flow, node(), next, system, Files.createDirectory(tmp.resolve("call2")), handoff);
        assertThat(Files.readString(first.request().systemPromptFile())).isEqualTo(system);
        assertThat(Files.readString(first.manifest().resolveSibling("prompt.md"))).isEqualTo(oldPrompt);
        var saved = json.readTree(Files.readString(second.manifest()));
        assertThat(saved.path("prompt_sha256").asText()).isEqualTo(DispatchInput.hash(next.prompt()));
        assertThat(saved.path("request").path("prompt").asText()).isEqualTo(second.request().prompt());
        assertThat(saved.path("request").path("jsonSchema").asText()).isEqualTo(second.request().jsonSchema());
    }

    @Test void skippedAdvisoryDependencyDoesNotBecomeAMissingReport() throws Exception {
        flow.receipts.put("intake", json.readTree("{\"requirements\":[],\"summary\":\"baseline\"}"));
        flow.node = "plan"; assemble();
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("BASELINE").doesNotContain("REPORT_MISSING");
    }

    @Test void staleBaselineAndMissingImplementationAreRejected() throws Exception {
        flow.node = "verification";
        flow.receipts.put("intake", json.readTree("{\"requirements\":[],\"summary\":\"original\"}"));
        flow.baselineRevision = "wrong"; assemble();
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("BASELINE", "REPORT_MISSING");
    }

    @Test void truncatedContractCannotBeReplacedByAFileReference() throws Exception {
        flow.receipts.put("intake", json.readTree("{\"requirements\":[],\"summary\":\"" + "x".repeat(20000) + "\"}"));
        assemble();
        request = request(request.prompt().replace(flow.receipts.get("intake").toString(), handoff.toString()), request.jsonSchema());
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("CONTRACT_TRUNCATED");
    }

    @Test void droppedOpenFindingIsRejectedEvenWhenRollingContextIsEmpty() throws Exception {
        flow.blockedFindings.put("implementation", json.readTree("{\"summary\":\"OPEN_DEFECT\"}")); assemble();
        request = request(request.prompt().replace("OPEN_DEFECT", "hidden"), request.jsonSchema());
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("BLOCKED_MISSING");
    }

    @Test void missingOrCorruptedReferenceCanBeRebuiltFromTheSameSources() throws Exception {
        flow.receipts.put("design", json.readTree("{\"summary\":\"OPTIONAL_REPORT\"}"));
        assemble();
        assertThat(request.prompt()).contains(handoff.toAbsolutePath().toString());
        Files.delete(handoff);
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("HANDOFF_FILE");
        HandoffContext.appendReports(new StringBuilder(), flow, node(), handoff);
        assertThat(inspect()).isEmpty();
        Files.writeString(handoff, "{broken");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("HANDOFF_FILE");
    }

    @Test void substitutedReferenceReportIsDetected() throws Exception {
        flow.receipts.put("design", json.readTree("{\"summary\":\"actual\"}")); assemble();
        var saved = (ObjectNode) json.readTree(Files.readString(handoff));
        ((ObjectNode) saved.path("reports")).put("design", "another task");
        Files.writeString(handoff, saved.toString());
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("HANDOFF_FILE");
    }

    @Test void lossySourceIsBlockedWithoutRetryingTheSameWriter() throws Exception {
        flow.receipts.put("design",json.createObjectNode().put("payload",new byte[]{1,2,3}));
        assemble();
        assertThat(inspect()).singleElement().satisfies(p -> {
            assertThat(p.code()).isEqualTo("HANDOFF_SOURCE");
            assertThat(p.detail()).contains("/reports/design/payload","BinaryNode","TextNode").doesNotContain("AQID");
        });
    }

    @Test void legacyFindingsAllowOnlyEqualIntegersAndRejectExtraReports() throws Exception {
        flow.blockedFindings.put("implementation",json.createObjectNode().put("visit",1L));
        assemble();
        assertThat(inspect()).isEmpty();
        var saved=(ObjectNode)json.readTree(handoff.toFile());
        saved.withObject("/blocked_findings/implementation").put("visit",2);
        json.writeValue(handoff.toFile(),saved);
        assertThat(inspect()).singleElement().satisfies(p -> assertThat(p.detail()).contains("/blocked_findings/implementation/visit"));
        saved.withObject("/blocked_findings/implementation").put("visit",1);
        saved.withObject("/reports").put("untrusted","forged");
        json.writeValue(handoff.toFile(),saved);
        assertThat(inspect()).singleElement().satisfies(p -> assertThat(p.code()).isEqualTo("HANDOFF_FILE"));
    }

    @Test void changingRoleAndNodeNamesDoesNotChangeTheContract() throws Exception {
        ObjectNode definition = json.valueToTree(flow.snapshot.definition());
        var roles = (ObjectNode) definition.path("roles"); roles.set("coordinator2", roles.remove(node().role()));
        var nodes = (ObjectNode) definition.path("nodes");
        var intake = (ObjectNode) nodes.remove("intake"); intake.put("role", "coordinator2"); nodes.set("collect", intake);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), json.treeToValue(definition, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        flow.node = "collect"; assemble();
        assertThat(inspect()).isEmpty();
    }

    @Test void invalidIdentityToolsAndModelAreDetectedBeforeInvocation() throws Exception {
        var original = request;
        request = new RuntimeRequest("another-task", "another-node", request.workingDirectory(), request.systemPromptFile(),
                request.prompt(), List.of("Write"), request.jsonSchema(), null, 10, Duration.ofSeconds(60), request.sandboxPolicy(), "wrong-model");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("IDENTITY", "TOOLS", "MODEL");
        request = original;
    }

    @Test void staleIndependentEvidenceAndMissingPlanApprovalAreDetected() throws Exception {
        flow.node = "verification"; flow.beforeHead = "new-head"; flow.baselineRevision = "baseline";
        flow.independentEvidence = new IndependentVerifier.Receipt("old-head", "old-baseline", "old-config", "start", "end", List.of());
        ObjectNode definition = json.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).put("requirePlanApproval", true);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), json.treeToValue(definition, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        assemble();
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("EVIDENCE_HEAD", "EVIDENCE_VERSION", "PLAN_APPROVAL");
    }

    @Test void auxiliaryReadOnlyInputIsFrozenWithoutInheritingStageRequirements() throws Exception {
        Path original = tmp.resolve("readonly.md"); Files.writeString(original, "唯讀諮詢" + OutputLanguage.RULE);
        var aux = new RuntimeRequest(task.id(), "intake.consult.1", request.workingDirectory(), original,
                "question", List.of("Read", "Grep", "Glob"), "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}}}",
                null, 10, Duration.ofSeconds(60), request.sandboxPolicy(), request.model());
        var frozen = DispatchInput.readOnly(task, flow, node().role(), aux, tmp);
        assertThat(Files.readString(frozen.systemPromptFile())).isEqualTo("唯讀諮詢" + OutputLanguage.RULE);
        assertThat(frozen.allowedTools()).containsExactly("Read", "Grep", "Glob");
        flow.evidenceRecovery=true;
        var observer=DispatchInput.readOnly(task,flow,node().role(),aux,tmp,"claude-code");
        assertThat(Files.readString(observer.systemPromptFile())).contains("角色 intake.consult.1","claude-code","禁止 Bash");
        var unsafe = new RuntimeRequest(aux.taskId(), aux.role(), aux.workingDirectory(), original, aux.prompt(), List.of("Write"),
                aux.jsonSchema(), "old-session", 10, aux.timeout(), aux.sandboxPolicy(), aux.model());
        assertThatThrownBy(() -> DispatchInput.readOnly(task, flow, node().role(), unsafe, tmp)).isInstanceOf(DispatchInput.Rejected.class);
    }

    @Test void anotherStagesValidJsonSchemaIsStillRejected() throws Exception {
        request = request(request.prompt(), "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}}}");
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("SCHEMA_MODE");
    }

    @Test void unknownContractVersionCannotSilentlyDowngradeToCompatibilityMode() throws Exception {
        var assets = new TreeMap<>(flow.snapshot.assets()); assets.put(DispatchInput.CONTRACT, "unknown"); assets(assets);
        assertThat(DispatchInput.enforced(flow)).isTrue();
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("CONTRACT_VERSION");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void completeApprovedVerificationPassesWithEitherHandoffMode(boolean focused) throws Exception {
        // 此案例聚焦派工契約；問題清單的獨立契約由 IssueTrackerTest 覆蓋。
        var assets = new TreeMap<>(flow.snapshot.assets()); assets.remove(IssueTracker.CONTRACT); assets(assets);
        ObjectNode definition = json.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).put("focusedHandoffs", focused);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), json.treeToValue(definition, TeamDefinition.class), flow.snapshot.repository(), flow.snapshot.assets());
        flow.receipts.put("intake", json.readTree("""
            {"execution_status":"COMPLETED","failure_report":null,"summary":"寄送郵件","route":"implementation",
             "requirements":[{"id":"R1","kind":"FUNCTIONAL","description":"寄送郵件","acceptance":"正確送達",
             "acceptance_items":[{"id":"R1-A1","criterion":"正確送達","dimension":"郵件/成功"}],"source":"使用者需求"}],
             "out_of_scope":[],"open_questions":[]}
            """));
        flow.baselineRevision = Traceability.digest(flow.receipts.get("intake"));
        var plan = (ObjectNode) json.readTree("""
            {"execution_status":"COMPLETED","failure_report":null,"status":"READY","summary":"驗證送達",
             "scenarios":[{"id":"S1","requirement_ids":["R1"],"acceptance_ids":["R1-A1"],"operation_ids":["test"],
             "counterexample":"回傳成功但實際沒送達","criterion":"送達","preconditions":"服務啟動","test_data":"信件",
             "method":"檢查收件","steps":"寄送並檢查","expected_result":"收件成功","environment":"測試"}]}
            """);
        plan.put("baseline_revision", flow.baselineRevision); flow.receipts.put("plan", plan);
        flow.receipts.put("implementation", json.readTree("""
            {"execution_status":"COMPLETED","failure_report":null,"status":"SUCCESS","summary":"實作完成",
             "quality_gate":{"verify_passed":true},"boundary_conflict":null}
            """));
        flow.receipts.put("frontend", flow.receipts.get("implementation").deepCopy());
        flow.acceptanceOwner = "u";
        flow.planApprovals.put("plan", PlanApproval.approve(flow, "plan", Traceability.digest(plan), "u"));
        flow.node = "verification"; flow.beforeHead = "verified-head";
        flow.independentEvidence = new IndependentVerifier.Receipt(flow.beforeHead, flow.baselineRevision, flow.snapshot.revision(), "start", "end", List.of());
        assemble();
        assertThat(inspect()).isEmpty();
        plan.put("baseline_revision", "old-baseline"); assemble();
        assertThat(inspect()).extracting(DispatchInput.Problem::code).contains("REPORT_INVALID", "PLAN_APPROVAL");
    }
}
