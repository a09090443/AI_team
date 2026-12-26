package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ServiceDeliveryTest {
    final ObjectMapper mapper = new ObjectMapper();

    @Test void sharedServiceOnlyRequiresPinsForTheActiveGoal(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var f = flow(true);
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        d.withObject("/nodes/intake/routes").put("stop", "service");
        d.withObject("/project").withArray("requiredTools").add("python3");
        for (String action : java.util.List.of("stop", "stopped")) {
            var op = d.withObject("/project/operations").putObject("service-" + action);
            op.put("directory", ".").put("scriptSha256", ScriptPinChange.sha256(action)).putArray("nodes").add("service");
            op.putArray("writes");
            op.putArray("argv").add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add("ops/" + action + ".sh");
        }
        var team = mapper.treeToValue(d, TeamDefinition.class);
        TeamCatalog.validate(team);
        f.snapshot = new TeamDefinition.Snapshot("old", team, "/repo", java.util.Map.of());
        f = mapper.readValue(mapper.writeValueAsBytes(f), FlowRun.class);
        final var run = f;
        var intake = (ObjectNode) f.receipts.get("intake");
        intake.put("route", "service");
        assertThat(OperationContract.sandboxPins(f, dir)).isEmpty();
        assertThat(ConfiguredExecutor.availableOperations(f, f.snapshot.definition().nodes().get("service")))
                .containsKeys("service-start", "service-health").doesNotContainKeys("service-stop", "service-stopped");
        var stop = Files.createDirectories(dir.resolve("ops")).resolve("stop.sh");
        Files.writeString(stop, "changed");
        assertThat(OperationContract.sandboxPins(f, dir)).containsExactly(stop.toRealPath());
        intake.put("route", "stop");
        assertThat(OperationContract.forExecution(f)).containsOnlyKeys("service-stop", "service-stopped");
        assertThatThrownBy(() -> OperationContract.sandboxPins(run, dir)).hasMessageContaining("核准版本不符");
        Files.writeString(stop, "stop");
        assertThatThrownBy(() -> OperationContract.sandboxPins(run, dir)).hasMessageContaining("stopped.sh");
        Files.writeString(dir.resolve("ops/stopped.sh"), "stopped");
        assertThat(OperationContract.sandboxPins(f, dir)).hasSize(2);
    }

    @Test void registeredStopOnRunningRouteRequiresPreparationBeforeRedispatch() throws Exception {
        FlowRun f = flow(true);
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy").put("autonomousResolution", true).put("capabilityPlanning", true);
        var ops = d.withObject("/project/operations");
        ops.set("service-stop", ops.get("service-start").deepCopy());
        var team = mapper.treeToValue(d, TeamDefinition.class);
        TeamCatalog.validate(team);
        f.snapshot = new TeamDefinition.Snapshot("sample", team, "/repo", java.util.Map.of());
        var intake = (ObjectNode) f.receipts.get("intake");
        intake.put("route", "implementation").putArray("delivery_checks").addObject()
                .put("acceptance_id", "A1").put("owner", "infrastructure").put("essential", true)
                .putArray("operations").addObject().put("node", "deploy").put("operation", "service-stop");
        f.node = "triage";
        var pm = team.nodes().get(f.node);
        var draft = mapper.createObjectNode().put("route", "implementation");
        assertThat(AutonomousResolution.repairConsultation(f, pm, draft)).isSameAs(draft);
        f.blockedFindings.put("plan", mapper.createObjectNode().put("status", "READY"));
        assertThat(AutonomousResolution.preparation(f)).contains("服務終態不符", "deploy/service-stop");
        assertThatIllegalArgumentException().isThrownBy(() -> AutonomousResolution.requireDelivery(
                f, mapper.createObjectNode(), java.util.Set.of(), java.util.Set.of())).withMessageContaining("服務終態");
        var ask = AutonomousResolution.repairConsultation(f, pm, draft);
        assertThat(Consultation.parse(f, pm, ask)).hasSize(1);
        assertThat(ask.at("/consult/0/role").asText()).isEqualTo("infrastructure");
        assertThat(draft.has("consult")).isFalse();
        f.consultUsed = team.collaboration().consultPerTask();
        assertThat(AutonomousResolution.repairConsultation(f, pm, draft)).isSameAs(draft);
    }

    @Test void sandboxQaRequiresARealNonemptyRunForTheCurrentDeployment(@org.junit.jupiter.api.io.TempDir Path home) throws Exception {
        String runnerText = "#!/bin/bash\nexit 0\n";
        FlowRun flow = sandboxFlow(home, runnerText, null);
        TeamDefinition team = flow.snapshot.definition();
        Path runner = home.resolve("qa/sandbox-e2e.sh");
        var workspace = mock(com.zipe.aiteam.workspace.WorkspaceManager.class);
        String deploymentHead = "a".repeat(40);
        when(workspace.pathFor("42")).thenReturn(home);
        when(workspace.headSha("42")).thenReturn(deploymentHead);
        when(workspace.readCommittedText("42", deploymentHead, "qa/sandbox-e2e.sh", 1_048_576))
                .thenReturn("old committed runner\n", runnerText, runnerText);
        // 已提交的 Runner 內容不同：交負責人核准（#1071），不是一般系統錯誤。
        String changedHash = ScriptPinChange.sha256("old committed runner\n"), pinnedHash = IndependentVerifier.hash(runner);
        assertThatThrownBy(() -> SandboxE2e.requireDeploymentPin(flow, team.nodes().get("deploy"), workspace, "42"))
                .isInstanceOfSatisfying(ScriptPinChange.Changed.class, e -> assertThat(e.pending()).isEqualTo(new ScriptPinChange.Pending(
                        "sandbox-e2e", "qa/sandbox-e2e.sh", pinnedHash, changedHash, deploymentHead)));
        SandboxE2e.requireDeploymentPin(flow, team.nodes().get("deploy"), workspace, "42");
        Files.writeString(runner, "uncommitted change\n");
        assertThatThrownBy(() -> SandboxE2e.requireDeploymentPin(flow, team.nodes().get("deploy"), workspace, "42"))
                .hasMessageContaining("尚未執行部署");
        flow.acceptanceOwner = "qa-owner";
        flow.baselineRevision = "baseline";
        var plan = mapper.readTree("""
                {"scenarios":[{"id":"browser","requirement_ids":["R1"],"operation_ids":["sandbox-e2e"]}]}
                """);
        flow.receipts.put("plan", plan);
        assertThat(SandboxE2e.planReason(flow, plan)).isNull();
        assertThat(SandboxE2e.planReason(flow, mapper.readTree("""
                {"scenarios":[{"operation_ids":["sandbox-e2e"]},{"operation_ids":["e2e"]}]}
                """))).contains("不能以本機 e2e 代替");
        var issue = (ObjectNode) mapper.readTree("{\"scope\":\"REPAIR\",\"requirement_ids\":[\"R1\"]}");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse();
        flow.planApprovals.put("plan", PlanApproval.approve(flow, "plan", Traceability.digest(plan), "qa-owner"));
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isTrue();
        issue.withArray("requirement_ids").add("not-covered");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse();
        // 同一問題的功能由沙箱驗證、文件由獨立情境驗證，不能要求文件也假掛到瀏覽器情境。
        var mixedPlan = mapper.readTree("""
                {"scenarios":[
                 {"id":"browser","requirement_ids":["R1"],"operation_ids":["sandbox-e2e"]},
                 {"id":"docs","requirement_ids":["R2"],"operation_ids":["inspect-content"]}]}
                """);
        flow.receipts.put("plan", mixedPlan);
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse(); // 舊核准不能沿用
        flow.planApprovals.put("plan", PlanApproval.approve(flow, "plan", Traceability.digest(mixedPlan), "qa-owner"));
        issue.putArray("requirement_ids").add("R1").add("R2");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isTrue();
        issue.withArray("requirement_ids").add("R3");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse();
        issue.putArray("requirement_ids").add("R2");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse(); // 無關沙箱情境不放行
        var legacy = flow.snapshot;
        flow.snapshot = new TeamDefinition.Snapshot(legacy.revision(),team,legacy.repository(),
                java.util.Map.of(SandboxE2e.QA_HANDOFF,"v1", IssueTracker.CONTRACT,"v1"));
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isTrue();
        issue.withArray("requirement_ids").add("not-covered");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse();
        issue.putArray("requirement_ids").add("R1").add("R2");
        issue.put("scope", "DECISION");
        assertThat(SandboxE2e.verifiesAfterDeploy(flow, "deploy", issue)).isFalse();
        issue.put("scope", "REPAIR").put("id", "I1");
        flow.snapshot = new TeamDefinition.Snapshot("sandbox", team, "/repo", java.util.Map.of(IssueTracker.CONTRACT, "v1"));
        flow.receipts.put("intake", mapper.readTree("""
                {"requirements":[{"id":"R1","acceptance_items":[{"id":"A1"}]},
                                 {"id":"R2","acceptance_items":[{"id":"A2"}]}]}
                """));
        flow.issueInventory.put("I1", issue);
        var openDeployment = report();
        openDeployment.putArray("issue_updates");
        openDeployment.put("issue_revision", IssueTracker.revision(flow)).putArray("issue_checks")
                .addObject().put("id", "I1").put("status", "OPEN").put("evidence", "部署成功，交已核准計畫的 QA 實測");
        flow.node = "deploy";
        assertThat(IssueTracker.reportReason(team.nodes().get("deploy"), openDeployment, flow)).isNull();
        assertThat(ServiceDelivery.blockingReason(openDeployment, flow)).isNull();
        var unhealthy = openDeployment.deepCopy();
        ((ObjectNode) unhealthy.path("checks").get(1)).put("status", "FAIL").put("exit_code", 1);
        assertThat(ServiceDelivery.blockingReason(unhealthy, flow)).contains("服務檢查失敗");
        var uncertain = openDeployment.deepCopy();
        uncertain.withArray("uncertainties").add("部署健康狀態尚未核實");
        assertThat(ServiceDelivery.blockingReason(uncertain, flow)).contains("未核實事項");
        assertThat(SandboxE2e.notice(flow, team.nodes().get("deploy"))).contains("交配置的 QA 節點", "回 COMPLETED", "仍須 BLOCKED");
        assertThat(IssueTracker.reportReason(team.nodes().get("verification"), openDeployment, flow)).contains("問題尚未解決");
        assertThat(IssueTracker.reportReason(team.nodes().get("review"), openDeployment, flow)).contains("問題尚未解決");
        flow.node = "deploy";
        String head = "a".repeat(40), id = "b".repeat(32);
        var deployment = report();
        String startId = "d".repeat(32);
        ((ObjectNode) deployment.path("checks").get(0)).put("evidence", "job " + startId);
        var start = mapper.createObjectNode().put("version", 1).put("task", "42").put("node", "deploy")
                .put("id", startId).put("target", "sit-host").put("action", "exec").put("script", "sit/start.sh")
                .put("state", "SUCCEEDED").put("verified", true).put("source_head", "e".repeat(40))
                .put("source_sha256", "f".repeat(64));
        start.putObject("result").put("id", startId).put("target", "sit-host").put("action", "exec")
                .put("source_sha256", "f".repeat(64)).put("exit_code", 0);
        Path startJournal = Files.createDirectories(home.resolve("operation-jobs/42")).resolve(startId + ".json");
        mapper.writeValue(startJournal.toFile(), start);
        assertThat(SandboxE2e.deploymentReason(flow, "deploy", deployment, home, "42", head)).contains("目前提交");
        start.put("source_head", head).put("script", "sit/health.sh");
        mapper.writeValue(startJournal.toFile(), start);
        assertThat(SandboxE2e.deploymentReason(flow, "deploy", deployment, home, "42", head)).contains("目前提交");
        start.put("script", "sit/start.sh");
        mapper.writeValue(startJournal.toFile(), start);
        assertThat(SandboxE2e.deploymentReason(flow, "deploy", deployment, home, "42", head)).isNull();
        // 別的任務之後部署到同一沙箱：原收據仍在，但不能拿來驗收。
        Path otherJob = Files.createDirectories(home.resolve("operation-jobs/43")).resolve("a".repeat(32) + ".json");
        Files.writeString(otherJob, "{\"target\":\"sit-host\",\"action\":\"exec\",\"script\":\"sit/start.sh\",\"updated\":9999999999}");
        assertThat(SandboxE2e.deploymentReason(flow, "deploy", deployment, home, "42", head)).contains("任務 #43", "重新執行 start");
        Files.delete(otherJob);
        SandboxE2e.stampDeployment(flow, deployment);
        flow.receipts.put("deploy", deployment);
        flow.heads.put("deploy", head);
        flow.node = "verification";
        var qa = mapper.createObjectNode();
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).contains("收據");
        var job = mapper.createObjectNode().put("version", 1).put("id", id).put("task", "42")
                .put("action", "exec").put("state", "SUCCEEDED").put("verified", true).put("node", "verification")
                .put("source_head", head).put("target", "sit-host").put("script", "qa/sandbox-e2e.sh")
                .put("source_sha256", "c".repeat(64))
                .put("deployment_generation", deployment.path("_sandbox_e2e_deployment").asText());
        var evidence = job.putObject("result").put("id", id).put("action", "exec").put("target", "sit-host")
                .put("source_sha256", "c".repeat(64)).put("exit_code", 0).putArray("evidence");
        Path journal = Files.createDirectories(home.resolve("operation-jobs/42")).resolve(id + ".json");
        evidence.add("EXEC_OUTPUT: AI_TEAM_SANDBOX_E2E_PASS " + head + " 0");
        mapper.writeValue(journal.toFile(), job);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).contains("為零");
        evidence.removeAll().add("EXEC_OUTPUT: AI_TEAM_SANDBOX_E2E_PASS " + head + " 3");
        mapper.writeValue(journal.toFile(), job);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).isNull();
        // 沙箱 E2E 的截圖與影片由執行器取回到 operation-artifacts；收據記張數，PR 說明與討論串說明據此產生。
        assertThat(qa.path("_sandbox_e2e_receipt").path("screenshots").asInt(-1)).isZero();
        assertThat(PrReport.sandboxMedia(qa)).contains("沒有取回");
        assertThat(SandboxE2e.mediaNote("42", head, 0, 0)).contains("AI_TEAM_E2E_ARTIFACTS");
        Path media = Files.createDirectories(home.resolve("operation-artifacts/42/" + id + "/list-chromium"));
        Files.writeString(media.resolve("video.webm"), "webm");
        Files.writeString(media.resolve("test-finished-1.png"), "png");
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).isNull();
        assertThat(qa.path("_sandbox_e2e_receipt").path("screenshots").asInt()).isEqualTo(1);
        assertThat(qa.path("_sandbox_e2e_receipt").path("videos").asInt()).isEqualTo(1);
        assertThat(SandboxE2e.media(home, "42", SandboxE2e.receiptJob(qa))).extracting(Attachments.Candidate::name)
                .containsExactly("list-chromium.png", "list-chromium.webm");
        assertThat(SandboxE2e.media(home, "42", "../x")).isEmpty();
        assertThat(PrReport.sandboxMedia(qa)).contains("1 張截圖、1 支影片");
        assertThat(PrReport.sandboxMedia(mapper.readTree("{\"_sandbox_e2e_receipt\":{\"job\":\"x\"}}"))).isEmpty();
        assertThat(SandboxE2e.mediaNote("42", head, 1, 1)).contains("沙箱 E2E 已通過").contains("1 張截圖、1 支影片");
        flow.receipts.put("plan", mapper.readTree("""
                {"scenarios":[{"id":"deploy-receipts","operation_ids":["inspect-deployment-receipts"]}]}
                """));
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).contains("完整固定執行器收據");
        start.withObjectProperty("result").put("completed", 20);
        mapper.writeValue(startJournal.toFile(), start);
        String healthId = "e".repeat(32);
        var health = start.deepCopy().put("id", healthId).put("script", "sit/health.sh");
        health.withObjectProperty("result").put("id", healthId).put("completed", 19);
        Path healthJournal = startJournal.resolveSibling(healthId + ".json");
        mapper.writeValue(healthJournal.toFile(), health);
        ((ObjectNode) deployment.path("checks").get(1)).put("evidence", "job " + healthId);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).contains("完整固定執行器收據");
        health.withObjectProperty("result").put("completed", 21);
        mapper.writeValue(healthJournal.toFile(), health);
        var receiptScenario = qa.putArray("scenario_results").addObject().put("scenario_id", "deploy-receipts")
                .put("evidence", startId);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).contains("各筆作業 ID");
        receiptScenario.put("evidence", startId + " " + healthId);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).isNull();
        assertThat(qa.path("_deployment_receipts").path("checks").size()).isEqualTo(2);
        flow.receipts.put("verification", qa);
        assertThat(SandboxE2e.publicationReason(flow, head)).isNull();
        flow.node = "deploy";
        SandboxE2e.stampDeployment(flow, deployment);
        assertThat(SandboxE2e.publicationReason(flow, head)).contains("沙箱 E2E");
    }
    @Test void unaffectedPathsCannotCoverTheDeploymentScripts(@org.junit.jupiter.api.io.TempDir Path home) {
        assertThatThrownBy(() -> sandboxFlow(home, "x\n", java.util.List.of("sit/**"))).hasMessageContaining("部署檢查腳本");
        assertThatThrownBy(() -> sandboxFlow(home, "x\n", java.util.List.of("**"))).hasMessageContaining("過寬");
        assertThatThrownBy(() -> sandboxFlow(home, "x\n", java.util.List.of())).hasMessageContaining("1～20");
    }

    /** #1073：新 commit 只改 qa/ 時沿用前次沙箱部署與部署代號；任何疑慮（範圍外變更、他人動過目標、工作區不乾淨）都照常重新部署。 */
    @Test void commitThatOnlyTouchesUnaffectedPathsCarriesTheSandboxDeployment(@org.junit.jupiter.api.io.TempDir Path home) throws Exception {
        FlowRun flow = sandboxFlow(home, "#!/bin/bash\nexit 0\n", java.util.List.of("qa/**", "backend/src/test/java/**", "tests/**"));
        TeamDefinition team = flow.snapshot.definition();
        TeamDefinition.Node deploy = team.nodes().get("deploy");
        flow.baselineRevision = "baseline";
        String deployed = "a".repeat(40), head = "b".repeat(40), startId = "d".repeat(32);
        var deployment = report();
        ((ObjectNode) deployment.path("checks").get(0)).put("evidence", "job " + startId);
        var start = mapper.createObjectNode().put("version", 1).put("task", "42").put("node", "deploy")
                .put("id", startId).put("target", "sit-host").put("action", "exec").put("script", "sit/start.sh")
                .put("state", "SUCCEEDED").put("verified", true).put("source_head", deployed).put("updated", 100)
                .put("source_sha256", "f".repeat(64));
        start.putObject("result").put("id", startId).put("target", "sit-host").put("action", "exec")
                .put("source_sha256", "f".repeat(64)).put("exit_code", 0);
        mapper.writeValue(Files.createDirectories(home.resolve("operation-jobs/42")).resolve(startId + ".json").toFile(), start);
        flow.node = "deploy";
        SandboxE2e.stampDeployment(flow, deployment);
        String generation = deployment.path("_sandbox_e2e_deployment").asText();
        flow.receipts.put("deploy", deployment);
        flow.heads.put("deploy", deployed);
        // 實作產生新 commit：部署收據失效並保存為前次結果。
        Traceability.invalidate(flow, "implementation");
        assertThat(flow.receipts).doesNotContainKey("deploy");
        var workspace = mock(com.zipe.aiteam.workspace.WorkspaceManager.class);
        when(workspace.changedPathsBetween("42", deployed, head)).thenReturn(java.util.List.of("qa/sandbox-e2e.sh", "qa/check.cjs"));

        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, head, false, workspace, home, "42")).isNull();
        // 其他任務在前次啟動之後動過同一目標：不能確定沙箱上還是這次的服務。
        var other = start.deepCopy().put("task", "43").put("id", "e".repeat(32)).put("updated", 200);
        Path otherJob = Files.createDirectories(home.resolve("operation-jobs/43")).resolve("e".repeat(32) + ".json");
        mapper.writeValue(otherJob.toFile(), other);
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, head, true, workspace, home, "42")).isNull();
        Files.delete(otherJob);

        var carry = SandboxE2e.carryDeployment(flow, "deploy", deploy, head, true, workspace, home, "42");
        assertThat(carry).isNotNull();
        assertThat(carry.deployedHead()).isEqualTo(deployed);
        assertThat(carry.report().path("_sandbox_e2e_deployment").asText()).isEqualTo(generation);
        ReceiptReuse.restore(flow, "deploy", deploy, carry.report(), head);
        // 啟動收據在實際部署的 commit 底下：QA 前的部署檢查與 QA 都以目前 HEAD 核對。
        assertThat(SandboxE2e.deploymentReason(flow, "deploy", flow.receipts.get("deploy"), home, "42", head)).isNull();
        flow.node = "verification";
        var qa = mapper.createObjectNode();
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).isEqualTo(SandboxE2e.MISSING_RUN);
        String jobId = "c".repeat(32);
        var job = mapper.createObjectNode().put("version", 1).put("id", jobId).put("task", "42")
                .put("action", "exec").put("state", "SUCCEEDED").put("verified", true).put("node", "verification")
                .put("source_head", head).put("target", "sit-host").put("script", "qa/sandbox-e2e.sh")
                .put("source_sha256", "c".repeat(64)).put("deployment_generation", generation);
        job.putObject("result").put("id", jobId).put("action", "exec").put("target", "sit-host")
                .put("source_sha256", "c".repeat(64)).put("exit_code", 0).putArray("evidence")
                .add("EXEC_OUTPUT: AI_TEAM_SANDBOX_E2E_PASS " + head + " 2");
        mapper.writeValue(home.resolve("operation-jobs/42/" + jobId + ".json").toFile(), job);
        assertThat(SandboxE2e.attest(flow, qa, home, "42", head)).isNull();
        flow.receipts.put("verification", qa);
        assertThat(SandboxE2e.publicationReason(flow, head)).isNull();

        // 連續兩次只改 qa/：以服務實際部署的 commit 比對，而不是上一次沿用時的 commit。
        flow.node = "implementation";
        Traceability.invalidate(flow, "implementation");
        String next = "9".repeat(40);
        when(workspace.changedPathsBetween("42", deployed, next)).thenReturn(java.util.List.of("qa/sandbox-e2e.sh"));
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42").deployedHead()).isEqualTo(deployed);
        // 碰到範圍外的檔案就重新部署；agent 自己寫的沿用標記在部署完成時會被清掉。
        when(workspace.changedPathsBetween("42", deployed, next)).thenReturn(java.util.List.of("qa/sandbox-e2e.sh", "src/App.java"));
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
        assertQaRepairCarry(flow, team, deploy, workspace, home, deployed, next, generation);
        var forged = report().put("_sandbox_e2e_carried", "x");
        flow.node = "deploy";
        SandboxE2e.stampDeployment(flow, forged);
        assertThat(forged.has("_sandbox_e2e_carried")).isFalse();
        // 未設定 deployUnaffectedPaths：一律照常部署。
        FlowRun off = sandboxFlow(home, "#!/bin/bash\nexit 0\n", null);
        off.priorReceipts.putAll(flow.priorReceipts);
        off.baselineRevision = "baseline";
        assertThat(SandboxE2e.carryDeployment(off, "deploy", deploy, next, true, workspace, home, "42")).isNull();
    }

    private void assertQaRepairCarry(FlowRun flow, TeamDefinition team, TeamDefinition.Node deploy,
                                     com.zipe.aiteam.workspace.WorkspaceManager workspace, Path home,
                                     String deployed, String next, String generation) throws Exception {
        // 原部署完成後才發現缺口。退役時清單可能已包含新問題，原收據不能被直接改成通過。
        flow.node = "deploy";
        flow.acceptanceOwner = "qa-owner";
        flow.receipts.put("intake", mapper.readTree("""
                {"requirements":[{"id":"R1","acceptance_items":[{"id":"A1"}]}]}
                """));
        ObjectNode old = (ObjectNode) flow.priorReceipts.get("deploy").path("report");
        old.put("issue_revision", IssueTracker.revision(flow)).putArray("issue_checks");
        old.putArray("issue_updates");
        var plan = mapper.readTree("""
                {"scenarios":[{"id":"header","requirement_ids":["R1"],"operation_ids":["project-verification:1"]},
                              {"id":"browser","requirement_ids":["R2"],"operation_ids":["sandbox-e2e"]}]}
                """);
        flow.receipts.put("plan", plan);
        var issue = mapper.readTree("""
                {"id":"gap","scope":"REPAIR","requirement_ids":["R1"],"description":"缺少錯誤出口的斷言"}
                """);
        flow.issueInventory.put("gap", issue);
        var finding = mapper.createObjectNode().put("baseline_revision", flow.baselineRevision)
                .put("plan_revision", Traceability.digest(plan)).put("issue_revision", IssueTracker.revision(flow));
        finding.putArray("issue_updates").add(issue);
        flow.blockedFindings.put("verification", finding);
        flow.snapshot = new TeamDefinition.Snapshot("sandbox", team, "/repo",
                java.util.Map.of(IssueTracker.CONTRACT, "v1", SandboxE2e.QA_HANDOFF, "v1"));
        var approval = PlanApproval.approve(flow, "plan", Traceability.digest(plan), "qa-owner");
        flow.planApprovals.put("plan", approval);
        when(workspace.changedPathsBetween("42", deployed, next)).thenReturn(java.util.List.of("backend/src/test/java/ApiTest.java"));
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
        flow.snapshot = new TeamDefinition.Snapshot("sandbox", team, "/repo",
                java.util.Map.of(IssueTracker.CONTRACT, "v1", SandboxE2e.QA_HANDOFF, SandboxE2e.CARRY_QA));
        for (String path : java.util.List.of("backend/src/test/java/ApiTest.java", "tests/checkout.spec.ts")) {
            when(workspace.changedPathsBetween("42", deployed, next)).thenReturn(java.util.List.of(path));
            var repaired = SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42");
            assertThat(repaired).isNotNull();
            assertThat(repaired.report().at("/issue_checks/0/status").asText()).isEqualTo("OPEN");
            assertThat(repaired.report().path("_sandbox_e2e_deployment").asText()).isEqualTo(generation);
            assertThat(IssueTracker.checksReason(repaired.report(), flow)).contains("問題尚未解決");
            assertThat(old.path("issue_checks").size()).isZero();
        }
        ((ObjectNode)flow.priorReceipts.get("deploy")).withArray("actionable_issues").add("gap");
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNotNull();
        flow.incomingHandoff = new FlowRun.HandoffEdge(team.nodes().get("verification").blocked(), "deploy");
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
        flow.incomingHandoff = null;
        flow.planApprovals.clear();
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
        flow.planApprovals.put("plan", approval);
        finding.put("plan_revision", "stale");
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
        finding.put("plan_revision", Traceability.digest(plan));
        flow.issueInventory.put("gap", ((ObjectNode)issue).deepCopy().put("scope", "DECISION"));
        finding.put("issue_revision", IssueTracker.revision(flow));
        assertThat(SandboxE2e.carryDeployment(flow, "deploy", deploy, next, true, workspace, home, "42")).isNull();
    }

    @Test void documentRouteRequiresOptInAndIndependentEvidence(@org.junit.jupiter.api.io.TempDir Path home) throws Exception {
        var f = sandboxFlow(home, "exit 0", null);
        var plan = mapper.readTree("""
                {"scenarios":[{"id":"read","operation_ids":["inspect-content"]}]}
                """);
        f.receipts.put("intake", mapper.readTree("""
                {"route":"light","delivery_checks":[{"operations":[]}]}
                """));
        f.receipts.put("plan",plan);
        assertThat(SandboxE2e.planReason(f,plan)).isNotNull();
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/verification").put("allowDocumentPlan",true).putArray("docOnlyPaths").add("docs/**");
        d.withObject("/nodes/verification").remove("candidateRoles");
        d.withObject("/nodes/implementation").put("next","deploy");
        var team = mapper.treeToValue(d, TeamDefinition.class);
        f.snapshot = new TeamDefinition.Snapshot("docs",team,"/repo",java.util.Map.of());
        assertThat(StagedDelivery.approvalPlan(f,team.nodes().get("implementation"))).isEqualTo("plan");
        assertThat(StagedDelivery.approvalPlan(f,team.nodes().get("deploy"))).isEqualTo("plan");
        assertThat(SandboxE2e.planReason(f,plan)).isNull();
        assertThat(WorkScheduler.route(f,team.nodes().get("implementation"),mapper.createObjectNode()).destination())
                .isEqualTo("verification");
        assertThat(SandboxE2e.publicationReason(f,"head")).isNotNull();
        f.baselineRevision = "baseline";
        f.independentEvidence = new IndependentVerifier.Receipt("head","baseline","docs","","",java.util.List.of(),java.util.List.of("docs/setup.md"));
        assertThat(SandboxE2e.publicationReason(f,"head")).isNull();
        assertThat(FlowGates.exemptDependency(f,"head")).isEmpty();
        f.acceptanceOwner="owner";
        f.planApprovals.put("plan",PlanApproval.approve(f,"plan",Traceability.digest(plan),"owner"));
        assertThat(FlowGates.exemptDependency(f,"head")).contains("deploy");
        assertThat(FlowGates.exemptDependency(f,"other")).isEmpty();
        assertThat(FlowGates.exemptDependency(f,null)).isEmpty();
        ((ObjectNode)plan).put("summary","changed");
        assertThat(FlowGates.exemptDependency(f,"head")).isEmpty();
        ((ObjectNode)plan).remove("summary");
        f.baselineRevision="other";
        assertThat(FlowGates.exemptDependency(f,"head")).isEmpty();
        f.baselineRevision="baseline";
        assertThat(SandboxE2e.publicationReason(f,"other")).isNotNull();
        assertThat(FlowGates.blockingReason(team.nodes().get("verification"),mapper.createObjectNode(),f)).isNotNull();
        f.independentEvidence = new IndependentVerifier.Receipt("head","baseline","docs","","",java.util.List.of(),java.util.List.of("docs/run.sh"));
        assertThat(SandboxE2e.publicationReason(f,"head")).isNotNull();
        ((ObjectNode)f.receipts.get("intake").at("/delivery_checks/0")).withArray("operations").addObject();
        assertThat(SandboxE2e.planReason(f,plan)).isNotNull();
    }

    @Test void repeatedGateRejectsUnchangedRedispatchButNotNewEvidence() throws Exception {
        var f = flow(true);
        var node = f.snapshot.definition().nodes().get("deploy");
        f.node = node.blocked();
        f.attemptHeads.put("deploy","head");
        var blocked = mapper.createObjectNode().put("execution_status","BLOCKED");
        f.blockedFindings.put("deploy", blocked);
        f.systemRetries.put("deploy" + ContractRecovery.GATE_ONLY,1);
        String reason = FlowGates.blockingReason(node,blocked,f);
        assertThat(reason).isNotNull();
        String key = ContractRecovery.failureKey(f,"deploy",reason);
        f.systemRetries.put(key,1);
        assertThat(ContractRecovery.repeatedFailure(f,"deploy","head")).isNull();
        f.systemRetries.put(key,2);
        assertThat(ContractRecovery.repeatedFailure(f,"deploy","head")).contains("派工監督");
        assertThat(ContractRecovery.repeatedFailure(f,"deploy","changed")).isNull();
        f.receipts.put("plan", mapper.createObjectNode().put("revision","next"));
        assertThat(ContractRecovery.repeatedFailure(f,"deploy","head")).isNull();
        f.receipts.remove("plan");
        f.supplements++;
        assertThat(ContractRecovery.repeatedFailure(f,"deploy","head")).isNull();
    }

    FlowRun sandboxFlow(Path home, String runnerText, java.util.List<String> unaffected) throws Exception {
        FlowRun flow = flow(true);
        Path runner = Files.createDirectories(home.resolve("qa")).resolve("sandbox-e2e.sh");
        Files.writeString(runner, runnerText);
        ObjectNode definition = mapper.valueToTree(flow.snapshot.definition());
        ObjectNode project = (ObjectNode) definition.path("project");
        project.put("requirePlanApproval", true);
        if (java.util.stream.StreamSupport.stream(project.path("requiredTools").spliterator(), false)
                .noneMatch(tool -> "python3".equals(tool.asText()))) project.withArray("requiredTools").add("python3");
        ObjectNode operations = (ObjectNode) project.path("operations");
        ((ObjectNode) operations.path("service-start")).putArray("writes").add("ai-team-sandbox");
        ((ObjectNode) operations.path("service-start")).putArray("argv")
                .add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add("sit/start.sh");
        ((ObjectNode) operations.path("service-health")).putArray("argv")
                .add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add("sit/health.sh");
        operations.set("sandbox-e2e", mapper.readTree("""
                {"nodes":["verification"],"directory":".","argv":["python3","/opt/skills/service-build/scripts/client.py","exec","qa/sandbox-e2e.sh"],
                 "writes":["ai-team-sandbox"],"scriptSha256":"%s"}
                """.formatted(IndependentVerifier.hash(runner))));
        ObjectNode nodes = (ObjectNode) definition.path("nodes");
        for (String id : java.util.List.of("service", "deploy")) {
            var paths = ((ObjectNode) nodes.path(id)).withArray("writablePaths");
            paths.add("ai-team-sandbox/**");
        }
        ((ObjectNode) nodes.path("deploy")).put("next", "verification").putArray("requires").add("intake").add("implementation");
        ((ObjectNode) nodes.path("verification")).put("localTestNetwork", false).withArray("requires").add("deploy");
        ((ObjectNode) nodes.path("verification")).withArray("writablePaths").add("ai-team-sandbox/**");
        ((ObjectNode) nodes.path("approval")).withArray("requires").add("deploy");
        if (unaffected != null) ((ObjectNode) project.path("serviceTarget")).set("deployUnaffectedPaths", mapper.valueToTree(unaffected));
        TeamDefinition team = mapper.treeToValue(definition, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot("sandbox", team, "/repo", java.util.Map.of());
        return flow;
    }
    FlowRun flow(boolean target) throws Exception {
        ObjectNode d = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/gradle-fullstack.json")));
        if (target) {
            ((ObjectNode)d.path("project")).set("serviceTarget", mapper.readTree("""
                {"name":"sit-host","checks":{"start":"service-start","health":"service-health"}}
                """));
            var operations = (ObjectNode)d.path("project").path("operations");
            for (String id : new String[]{"service-start", "service-health"}) operations.set(id, mapper.readTree("""
                {"nodes":["service","deploy"],"directory":".","argv":["git","status"],"writes":[]}
                """));
        } else ((ObjectNode)d.path("project")).putNull("serviceTarget");
        TeamDefinition definition = mapper.treeToValue(d, TeamDefinition.class);
        TeamCatalog.validate(definition);
        FlowRun f = new FlowRun();
        f.snapshot = new TeamDefinition.Snapshot("revision", definition, "/repo", java.util.Map.of());
        f.node = "service";
        f.receipts.put("intake", mapper.readTree("{\"requirements\":[{\"acceptance_items\":[{\"id\":\"A1\"}]}]}"));
        return f;
    }
    ObjectNode report() throws Exception {
        return (ObjectNode)mapper.readTree("""
            {"execution_status":"COMPLETED","failure_report":null,"service_status":"RUNNING",
             "target":"sit-host","product_code_changed":false,"uncertainties":[],
             "checks":[{"name":"start","operation_id":"service-start","status":"PASS","exit_code":0,"evidence":"log 1","acceptance_ids":["A1"]},
                       {"name":"health","operation_id":"service-health","status":"PASS","exit_code":0,"evidence":"log 2","acceptance_ids":["A1"]}]}
            """);
    }
    @Test void serviceRouteHasNoQaPlanButKeepsDevelopmentGate() throws Exception {
        var f = flow(true);
        assertThat(f.snapshot.definition().nodes().get("service").requires()).containsExactly("intake");
        assertThat(f.snapshot.definition().nodes().get("implementation").requires()).contains("plan");
        assertThat(FlowGates.blockingReason(f.snapshot.definition().nodes().get("service"), report(), f)).isNull();
    }
    @Test void absentTargetCannotBeClaimedAsRunning() throws Exception {
        assertThat(ServiceDelivery.blockingReason(report(), flow(false))).contains("尚未配置", "主機");
    }
    @Test void intakeIsToldServiceRouteIsOffUntilTargetConfigured() throws Exception {
        var off = flow(false);
        var intake = off.snapshot.definition().nodes().get("intake");
        assertThat(ServiceDelivery.notice(off, intake)).contains("尚未由管理者設定部署目標", "不要選 service 路線");
        var on = flow(true);
        assertThat(ServiceDelivery.notice(on, intake)).contains("服務建置與開發分流", "sit-host").doesNotContain("不要選 service 路線");
    }
    @Test void wrongHostOrFilesOnlyCannotComplete() throws Exception {
        assertThat(ServiceDelivery.blockingReason(report().put("target", "other-host"), flow(true))).contains("目標");
        assertThat(ServiceDelivery.blockingReason(report().put("service_status", "NOT_RUNNING"), flow(true))).contains("尚未");
    }
    @Test void failedOrMissingHealthCheckCannotComplete() throws Exception {
        var r = report(); ((ObjectNode)r.path("checks").get(1)).put("exit_code", 1);
        assertThat(ServiceDelivery.blockingReason(r, flow(true))).contains("失敗");
        r = report(); ((com.fasterxml.jackson.databind.node.ArrayNode)r.path("checks")).remove(1);
        assertThat(ServiceDelivery.blockingReason(r, flow(true))).contains("全部");
    }
    @Test void unknownOperationAndMissingEvidenceCannotComplete() throws Exception {
        var r = report(); ((ObjectNode)r.path("checks").get(1)).put("operation_id", "invented");
        assertThat(ServiceDelivery.blockingReason(r, flow(true))).contains("未對應");
        r = report(); ((ObjectNode)r.path("checks").get(1)).put("evidence", "");
        assertThat(ServiceDelivery.blockingReason(r, flow(true))).contains("證據");
    }
    @Test void codeChangesAndUncertaintyMustNotBypassDevelopment() throws Exception {
        assertThat(ServiceDelivery.blockingReason(report().put("product_code_changed", true), flow(true))).contains("開發流程");
        var r = report(); r.withArray("uncertainties").add("login not tested");
        assertThat(ServiceDelivery.blockingReason(r, flow(true))).contains("未核實");
    }
    @Test void everyAcceptanceItemMustBeCovered() throws Exception {
        var f = flow(true);
        ((ObjectNode)f.receipts.get("intake").path("requirements").get(0)).withArray("acceptance_items")
                .addObject().put("id", "A2");
        assertThat(ServiceDelivery.blockingReason(report(), f)).contains("全部需求");
    }
    @Test void deploymentAfterDevelopmentReturnsToReviewAndCoversOnlyDeploymentItems() throws Exception {
        // #1006：開發完成後審查發現部署未做，分流沒有能進 SERVICE 的路線，任務只能停下等真人。
        var f = flow(true);
        var nodes = f.snapshot.definition().nodes();
        assertThat(nodes.get("triage").routes()).containsEntry("service", "deploy");
        assertThat(ServiceDelivery.postDevelopment(nodes.get("deploy"))).isTrue();
        assertThat(ServiceDelivery.postDevelopment(nodes.get("service"))).isFalse();
        assertThat(ServiceDelivery.notice(f, nodes.get("triage"))).contains("選 service 路線交部署階段");
        assertThat(ServiceDelivery.notice(f, nodes.get("deploy"))).contains("開發後部署", "不提交");
        assertThat(ServiceDelivery.notice(f, nodes.get("service"))).doesNotContain("開發後部署").contains("代為提交");
        // 其他驗收項目已由驗證涵蓋，部署只需對應部署相關的項目；只部署的 service 仍要全部涵蓋。
        ((ObjectNode)f.receipts.get("intake").path("requirements").get(0)).withArray("acceptance_items").addObject().put("id", "A2");
        assertThat(ServiceDelivery.blockingReason(report(), f)).contains("全部需求");
        f.node = "deploy";
        assertThat(ServiceDelivery.blockingReason(report(), f)).isNull();
        var unknown = report(); ((ObjectNode)unknown.path("checks").get(0)).putArray("acceptance_ids").add("A9");
        assertThat(ServiceDelivery.blockingReason(unknown, f)).contains("未知驗收項目");
    }
    @Test void deploymentAfterDevelopmentWithoutDeferredItemsAcceptsEmptyAcceptanceIds() throws Exception {
        // #1071：開發後部署且沒有延後驗收項目時，schema 舊版要求至少一項，程式又拒絕不屬於部署的編號，報告注定被退回。
        var f = flow(true);
        f.node = "deploy";
        var empty = report();
        for (JsonNode check : empty.path("checks")) ((ObjectNode) check).putArray("acceptance_ids");
        assertThat(ServiceDelivery.blockingReason(empty, f)).isNull();
        var blank = report();
        for (JsonNode check : blank.path("checks")) ((ObjectNode) check).putArray("acceptance_ids").add("");
        assertThat(ServiceDelivery.blockingReason(blank, f)).isNull();
        f.node = "service";
        assertThat(ServiceDelivery.blockingReason(empty, f)).contains("缺少驗收項目對應");
    }
    @Test void pendingCommitsAndProductDefectsLeadBackToDevelopment() throws Exception {
        // #1007：承接任務帶著未交付的開發 commit，intake 選了只部署路線；部署查出產品 bug 後分流也回不了開發。
        var f = flow(true);
        var nodes = f.snapshot.definition().nodes();
        assertThat(ServiceDelivery.standaloneRoute(f, nodes.get("intake"))).isEqualTo("service");
        assertThat(ServiceDelivery.standaloneRoute(f, nodes.get("triage"))).isNull();
        assertThat(ServiceDelivery.notice(f, nodes.get("intake"), java.util.List.of("9b3e4fe 新增範例", "eb97fef 受保護檔案")))
                .contains("2 個尚未合併到基準的 commit", "9b3e4fe 新增範例", "不開 PR", "部署階段（deploy）");
        assertThat(ServiceDelivery.notice(f, nodes.get("intake"))).doesNotContain("未交付的修改");
        assertThat(nodes.get("service_triage").routes()).containsEntry("implementation", "plan");
        assertThat(ServiceDelivery.notice(f, nodes.get("service_triage"))).contains("選 implementation 路線改走開發流程");
        assertThat(ServiceDelivery.notice(f, nodes.get("intake"))).doesNotContain("選 implementation 路線改走開發流程");
    }
    @Test void deploymentAfterDevelopmentMustReturnToReview() throws Exception {
        ObjectNode d = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/gradle-fullstack.json")));
        ((ObjectNode)d.path("nodes").path("deploy")).put("next", "approval");
        assertThatThrownBy(() -> TeamCatalog.validate(mapper.treeToValue(d, TeamDefinition.class))).hasMessageContaining("回到審查節點");
        ((ObjectNode)d.path("nodes").path("deploy")).put("next", "review").putObject("routes").put("human", "human");
        assertThatThrownBy(() -> TeamCatalog.validate(mapper.treeToValue(d, TeamDefinition.class))).hasMessageContaining("不自行分流");
    }
    @Test void preparationDeploysBeforeQaAndNeverTakesOverTheIndependentGoal(@org.junit.jupiter.api.io.TempDir Path home) throws Exception {
        var f = sandboxFlow(home, "#!/bin/bash\nexit 0\n", null);
        ObjectNode d = mapper.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy").put("autonomousResolution",true).put("capabilityPlanning",true);
        d.withObject("/nodes/implementation").put("next","deploy");
        d.withObject("/nodes/intake/routes").put("stop","service");
        for (String action : java.util.List.of("stop","stopped")) {
            var op = d.withObject("/project/operations").putObject("service-"+action);
            op.put("directory",".").put("scriptSha256","a".repeat(64)).putArray("nodes").add("service");
            op.putArray("writes");
            op.putArray("argv").add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add("ops/"+action+".sh");
        }
        var team = mapper.treeToValue(d,TeamDefinition.class);
        TeamCatalog.validate(team);
        f.snapshot = new TeamDefinition.Snapshot("sandbox",team,"/repo",java.util.Map.of());
        var intake = (ObjectNode)f.receipts.get("intake");
        intake.put("route","implementation");
        ((ObjectNode)intake.at("/requirements/0")).withArray("acceptance_items").addObject().put("id","A2");
        var checks = intake.putArray("delivery_checks");
        checks.addObject().put("acceptance_id","A1").put("essential",true).putArray("operations")
                .addObject().put("node","verification").put("operation","sandbox-e2e");
        var ops = checks.addObject().put("acceptance_id","A2").put("owner","infrastructure")
                .put("essential",true).putArray("operations");
        for (var action : java.util.List.of("stop","stopped"))
            ops.addObject().put("node","service").put("operation","service-"+action);
        f.receipts.put("plan",mapper.readTree("{\"remaining_delivery\":[\"A2\"]}"));
        var nodes = team.nodes();
        assertThat(StagedDelivery.plan(f)).contains("plan");
        f.node = nodes.get("implementation").next();
        var deploy = nodes.get(f.node);
        assertThat(SandboxE2e.isQa(team,deploy.next())).isTrue();
        assertThat(ServiceDelivery.notice(f,deploy)).contains("verification","service-start")
                .doesNotContain("已驗證、已審查","service-stop");
        assertThat(AutonomousResolution.instructions(f,deploy)).contains("A2","獨立節點")
                .doesNotContain("服務終態不符","delivery_checks","service-stop");
        assertThat(ServiceDelivery.blockingReason(report(),f)).isNull();
        var wrong = report();
        ((ObjectNode)wrong.at("/checks/1")).putArray("acceptance_ids").add("A2");
        assertThat(ServiceDelivery.blockingReason(wrong,f)).contains("未知驗收項目");
        f.node = "triage";
        var pm = nodes.get(f.node);
        assertThat(ServiceDelivery.notice(f,pm)).contains("service → deploy → verification","service-health").doesNotContain("service-stop");
        assertThat(AutonomousResolution.instructions(f,pm)).contains("service-stopped","ops/stopped.sh");
        assertThat(AutonomousResolution.supervisionContext(f)).doesNotContain("服務終態不符");
        f.blockedFindings.put("plan",mapper.createObjectNode());
        var draft = mapper.createObjectNode().put("route","service");
        assertThat(AutonomousResolution.repairConsultation(f,pm,draft)).isSameAs(draft);
        assertThat(StagedDelivery.missing(f,"head")).isNotNull();
        ((ObjectNode)ops.get(0)).put("node","deploy");
        assertThat(AutonomousResolution.preparation(f)).contains("未登錄","deploy/service-stop");
        assertThat(StagedDelivery.missing(f,"head")).isNotNull();
        assertThatIllegalArgumentException().isThrownBy(() ->
                StagedDelivery.validate(f,f.receipts.get("plan"),java.util.Set.of("A1"))).withMessageContaining("同屬節點 service");
        ((ObjectNode)ops.get(1)).put("node","deploy");
        assertThatIllegalArgumentException().isThrownBy(() ->
                StagedDelivery.validate(f,f.receipts.get("plan"),java.util.Set.of("A1"))).withMessageContaining("同屬節點 service");
    }

    @Test void stoppingNeedsSeparateOrderedPinnedReceipts() throws Exception {
        var run = flow(true);
        var def = (ObjectNode) mapper.valueToTree(run.snapshot.definition());
        var ops = (ObjectNode)def.at("/project/operations");
        ((ObjectNode)def.at("/nodes/intake/routes")).put("stop", "service");
        var tools = (com.fasterxml.jackson.databind.node.ArrayNode)def.at("/project/requiredTools");
        if (!tools.toString().contains("python3")) tools.add("python3");
        var report = report().put("service_status", "STOPPED");
        var jobs = new java.util.ArrayList<OperationJobs.Job>();
        int i = 0;
        for (String action : java.util.List.of("stop", "stopped")) {
            var op = ops.putObject("service-" + action);
            String script = "ops/" + action + ".sh";
            String pin = "a".repeat(64);
            op.put("directory", ".").put("scriptSha256", pin).putArray("nodes").add("service");
            op.putArray("writes");
            op.putArray("argv").add("python3").add("/opt/skills/service-build/scripts/client.py").add("exec").add(script);
            ((ObjectNode)report.path("checks").get(i)).put("name", action)
                    .put("operation_id", "service-" + action).put("evidence", action);
            jobs.add(new OperationJobs.Job(action,"exec","sit-host","SUCCEEDED","head",++i,0,null,
                    mapper.createObjectNode().put("runner_sha256",pin),script,null));
        }
        var definition = mapper.treeToValue(def, TeamDefinition.class);
        TeamCatalog.validate(definition);
        run.snapshot = new TeamDefinition.Snapshot("rev",definition,"/repo",java.util.Map.of());
        assertThat(ServiceDelivery.blockingReason(report, run)).isNotNull();
        ((ObjectNode)run.receipts.get("intake")).put("route","stop");
        assertThat(ServiceDelivery.blockingReason(report, run)).isNull();
        assertThat(ServiceDelivery.blockingReason(report(), run)).isNotNull();
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs), j -> false)).isNull();
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs.subList(0,1)), j -> false)).isNotNull();
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs), j -> true)).isNotNull();
        jobs.add(new OperationJobs.Job("retry","exec","sit-host","SUCCEEDED","head",3,0,null,
                jobs.getLast().result(), "ops/stopped.sh", null));
        ((ObjectNode)report.path("checks").get(1)).put("evidence","retry");
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs), j -> false)).isNull();
        var earlier = new OperationJobs.Job("first","exec","sit-host","SUCCEEDED","head",0,0,null,
                jobs.getFirst().result(), "ops/stop.sh", null);
        jobs.addFirst(earlier);
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs), j -> false))
                .contains("多筆成功停止收據");
        jobs.removeFirst();
        ((ObjectNode)jobs.getLast().result()).remove("runner_sha256");
        assertThat(ServiceDelivery.stopEvidence(run,report,new OperationJobs.Batch(jobs), j -> false)).isNotNull();
    }

    @Test void realSecretsCannotBeCommittedButTemplatesCan() {
        for (String p : java.util.List.of("docs/docker/sit/.env.sit", "docs/docker/sit/.secrets/db-password", "docs/server.key"))
            assertThat(ServiceDelivery.sensitivePath(p)).isTrue();
        assertThat(ServiceDelivery.sensitivePath("docs/docker/sit/.env.sit.example")).isFalse();
    }
    @Test void scopedExecutionAndExplicitConsultationAreIndependentOfOwner() throws Exception {
        var f=flow(true);
        f.node="intake";
        ObjectNode d=mapper.valueToTree(f.snapshot.definition());
        var report=mapper.createObjectNode().put("route","implementation");
        var ops=report.putArray("delivery_checks").addObject().put("acceptance_id","A").put("essential",true)
                .put("owner","infrastructure").putArray("operations");
        ops.addObject().put("node","implementation").put("operation","backend-compile");
        assertThat(OperationContract.scoped(f,"implementation",report)).containsKey("ui-build");
        d.withObject("/collaboration").put("agentDecisions",true).put("decisionRole","architect");
        var def=mapper.treeToValue(d,TeamDefinition.class);
        TeamCatalog.validate(def);
        f.snapshot=new TeamDefinition.Snapshot("new",def,"/repo",java.util.Map.of());
        var node=def.nodes().get("intake");
        assertThat(Consultation.notice(f,node)).contains("協調者為architect");
        assertThat(OperationContract.scoped(f,"implementation",report)).containsOnlyKeys("backend-compile");
        assertThat(OperationContract.scoped(f,"implementation",null)).containsKey("ui-build");
        f.receipts.put("intake",report);
        f.node="implementation";
        assertThat(OperationContract.forExecution(f)).containsOnlyKeys("backend-compile");
        f.node="intake";
        ops.addObject().put("node","implementation").put("operation","undeclared");
        assertThat(OperationContract.scoped(f,"implementation",report)).containsKey("ui-build").doesNotContainKey("undeclared");
        assertThat(AutonomousResolution.repairConsultation(f,node,report)).isSameAs(report);
        report.putArray("consult").addObject().put("role","tester").put("question","驗收入口？").put("why","需獨立證據");
        assertThat(Consultation.parse(f,node,report).getFirst().role()).isEqualTo("tester");
        d.withObject("/collaboration").put("decisionRole","missing");
        assertThatIllegalArgumentException().isThrownBy(() -> TeamCatalog.validate(mapper.treeToValue(d,TeamDefinition.class)));
    }

    @Test void nodeWebWithoutPmUsesCurrentRoleAndDoesNotRequireAConsultant() throws Exception {
        var d=(ObjectNode)mapper.readTree(Files.readString(Path.of("teams/node-web.json")));
        d.putObject("collaboration").put("agentDecisions",true).put("consultPerVisit",1)
            .put("consultPerTask",2).put("questionsPerRound",1).put("boardMaxEntries",10);
        var roles=d.withObject("/roles");
        roles.remove("coordinator");
        d.withObject("/nodes/triage").put("role","builder");
        d.withObject("/nodes/service_triage").put("role","builder");
        d.withObject("/nodes/intake").put("role","builder").putArray("consultRoles").add("tester");
        roles.withObject("/tester").put("capabilities","獨立驗收");
        var f=new FlowRun(new TeamDefinition.Snapshot("web",mapper.treeToValue(d,TeamDefinition.class),"/repo",java.util.Map.of()));
        TeamCatalog.validate(f.snapshot.definition());
        var node=f.snapshot.definition().nodes().get(f.node);
        assertThat(Consultation.notice(f,node)).contains("協調者為當前角色");
        var checks=mapper.readTree("""
                {"delivery_checks":[{"acceptance_id":"web","operations":[{"node":"template:code","operation":"build"}]}]}
                """);
        f.workPlan=mapper.readTree("""
                {"items":[{"id":"implementation","template":"code","acceptance_ids":["web"]}]}
                """);
        assertThat(OperationContract.scoped(f,"implementation",checks)).containsOnlyKeys("build");
        assertThat(Consultation.parse(f,node,mapper.readTree("""
                {"consult":[{"role":"tester","question":"如何重驗？","why":"需要驗收依據"}]}
                """)).getFirst().role()).isEqualTo("tester");
        d.withObject("/nodes/intake").remove("consultRoles");
        f.snapshot=new TeamDefinition.Snapshot("solo",mapper.treeToValue(d,TeamDefinition.class),"/repo",java.util.Map.of());
        assertThat(Consultation.offers(f,f.snapshot.definition().nodes().get(f.node))).isFalse();
    }
}
