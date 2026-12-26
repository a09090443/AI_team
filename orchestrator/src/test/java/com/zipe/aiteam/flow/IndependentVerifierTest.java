package com.zipe.aiteam.flow;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.sandbox.*;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndependentVerifierTest {
    @TempDir Path tmp;
    AiTeamProperties props = mock(AiTeamProperties.class);
    WorkspaceManager workspace = mock(WorkspaceManager.class);
    ExecutionSandbox sandbox = mock(ExecutionSandbox.class);
    IndependentVerifier verifier;
    FlowRun flow;
    List<List<String>> calls = new ArrayList<>();
    List<SandboxPolicy> policies = new ArrayList<>();
    boolean fail;
    String timeoutOnceAt;
    List<Path> commandDirs = new ArrayList<>();
    String exitLog;
    String testXml;
    String head = "a".repeat(40);
    @BeforeEach void setup() throws Exception {
        Files.createDirectories(tmp.resolve("source/.git"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("source").toString()));
        flow.baselineRevision = "baseline";
        when(props.homePath()).thenReturn(tmp.resolve("app"));
        when(workspace.headSha("42")).thenReturn(head); when(workspace.clean("42")).thenReturn(true);
        when(workspace.pathFor("42")).thenReturn(tmp.resolve("source"));
        // 此層只模擬子行程；測收據與權限組裝，不冒充 Linux/systemd 實測。
        verifier = new IndependentVerifier(props, sandbox, workspace) {
            @Override void execute(String taskId, List<String> argv, Path cwd, Path home, SandboxPolicy policy,
                                   Path log, long deadline, boolean offline, List<String> environment) throws Exception {
                assertThat(offline).isTrue();
                execute(taskId, argv, cwd, home, policy, log, deadline);
            }

            @Override void execute(String taskId, List<String> argv, Path cwd, Path home, SandboxPolicy policy, Path log, long deadline) throws Exception {
                assertThat(taskId).isEqualTo("42");
                calls.add(argv); policies.add(policy);
                if (argv.contains("clone")) Files.createDirectories(Path.of(argv.getLast()).resolve(".git"));
                if (argv.contains("checkout")) Files.writeString(cwd.resolve("package.json"), "{}");
                Files.writeString(log, "observed execution");
                if (testXml!=null && argv.equals(List.of("npm","test")))
                    Files.writeString(Files.createDirectories(cwd.resolve("reports")).resolve("TEST-n.xml"),testXml);
                if (!argv.getFirst().equals("git")) commandDirs.add(cwd);
                if (timeoutOnceAt != null && String.join(" ", argv).equals(timeoutOnceAt)) {
                    timeoutOnceAt = null; throw new VerificationTimeout(argv, log);
                }
                if (fail && argv.getFirst().equals("npm")) throw new IllegalStateException("exit=1; log=" + log);
                if (exitLog != null && argv.getFirst().equals("npm")) {
                    Files.writeString(log, exitLog);
                    throw new CommandExit(argv, 1, log);
                }
            }
        };
    }
    @Test void multipleVerificationOwnersRequireCurrentScopeOrUniqueRecordedPredecessor() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(flow.snapshot.definition());
        var nodes=tree.withObject("/nodes");
        var first=nodes.withObject("/verification").put("next","review");
        nodes.set("second",first.deepCopy());
        flow.snapshot=new TeamDefinition.Snapshot("v",mapper.treeToValue(tree,TeamDefinition.class),"repo",Map.of());
        flow.node="second";
        var paths=List.of("tests/new.js");
        assertThat(FlowWorkspace.verificationOwners(flow,paths)).containsExactly("second");
        assertThat(FlowWorkspace.verificationOwners(flow,List.of("package.json"))).isEmpty();
        assertThat(FlowWorkspace.verificationOwners(flow,List.of(".git/config"))).isEmpty();
        flow.node="review";
        assertThat(FlowWorkspace.verificationOwners(flow,paths)).isEmpty();
        flow.receipts.put("verification",mapper.createObjectNode());
        assertThat(FlowWorkspace.verificationOwners(flow,paths)).containsExactly("verification");
        flow.receipts.put("second",mapper.createObjectNode());
        assertThat(FlowWorkspace.verificationOwners(flow,paths)).hasSize(2);
    }

    @Test void qaRehearsalRunsDeclaredOrderAndCachesOnlySuccessForMatchingConfiguration() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        var project = tree.withObject("/project");
        project.putArray("cachePaths");
        var operations = project.withObject("/operations");
        var install = operations.withObject("/install");
        install.put("qaRehearsalOrder", 2).putArray("nodes").add("verification");
        install.putArray("argv").add("npm").add("ci").add("--offline");
        var build = operations.withObject("/build");
        build.put("qaRehearsalOrder", 5).putArray("nodes").add("verification");
        var task = new Task("42", "c", "t", "u", "mail");

        Path success = rehearse(task, mapper, tree);
        assertThat(calls.subList(2, calls.size())).containsExactly(List.of("npm", "ci", "--offline"), List.of("npm", "run", "build"));
        assertThat(commandDirs).hasSize(2).doesNotContain(tmp.resolve("source"));
        assertThat(commandDirs.getFirst()).isEqualTo(commandDirs.getLast()).doesNotExist();
        assertThat(Files.readString(success)).contains("\"operation\":\"install\"", "\"exitCode\":0", "\"sha256\"");
        calls.clear();
        assertThat(rehearse(task, mapper, tree)).isNull();
        assertThat(calls).isEmpty();

        Files.writeString(success,"{}");
        assertThat(rehearse(task,mapper,tree)).isEqualTo(success);
        var log=Path.of(mapper.readTree(success.toFile()).at("/results/0/log").asText());
        Files.writeString(log,"changed");
        assertThat(rehearse(task,mapper,tree)).isEqualTo(success);
        when(workspace.headSha("42")).thenReturn("b".repeat(40));
        assertThat(rehearse(task,mapper,tree)).exists().isNotEqualTo(success);

        build.putArray("argv").add("npm").add("run").add("build:qa");
        fail = true;
        assertThatThrownBy(() -> rehearse(task, mapper, tree)).hasMessageContaining("QA 配置試跑失敗：install");
        fail = false;
        assertThat(rehearse(task, mapper, tree)).exists().isNotEqualTo(success);

        build.put("qaRehearsalOrder", 2);
        assertThatThrownBy(() -> rehearse(task, mapper, tree)).hasMessageContaining("試跑順序不可重複");
    }

    private Path rehearse(Task task, com.fasterxml.jackson.databind.ObjectMapper mapper, com.fasterxml.jackson.databind.JsonNode tree) throws Exception {
        TeamDefinition team = mapper.treeToValue(tree, TeamDefinition.class);
        TeamCatalog.validate(team);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), team, flow.snapshot.repository(), flow.snapshot.assets());
        return verifier.rehearseQa(task, flow, "verification", team.nodes().get("verification"), OperationContract.rehearsal(team, "verification"));
    }
    void verifyNow() throws Exception { flow.independentEvidence = verifier.verify(new Task("42", "c", "t", "u", "mail"), flow); }
    @Test void independentCasesSurviveCleanupAndOnlyBoundOperationsUseThem() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode tree=mapper.valueToTree(flow.snapshot.definition());
        var project=tree.withObject("/project");
        project.putObject("serviceTarget").put("name","sandbox");
        project.putObject("browserE2e").put("directory",".");
        var policy=project.withObject("/verification");
        policy.putArray("commandGroups").add("web").add("unit").add("web");
        policy.putArray("junitDirectories").add("").add("reports").add("");
        var team=mapper.treeToValue(tree,TeamDefinition.class);
        flow.snapshot=new TeamDefinition.Snapshot("rev",team,flow.snapshot.repository(),flow.snapshot.assets());
        flow.node="verification";
        var qa=team.nodes().get(flow.node);
        var plan=mapper.createObjectNode();
        var ids=plan.putArray("scenarios").addObject().putArray("operation_ids").add("project-verification:2");
        flow.receipts.put(qa.plan(),plan);
        testXml="<testsuite><testcase classname='C' name='private-data'/><testcase name='omit'><skipped/></testcase></testsuite>";
        verifyNow();
        assertThat(verifier.blockingReason(flow,head)).isNull();
        var test=flow.independentEvidence.decisions().get(1);
        assertThat(Path.of(test.log()).getParent().resolve("work")).doesNotExist();
        var call=Files.createDirectory(tmp.resolve("call"));
        assertThat(com.zipe.aiteam.review.CaseEvidence.handoff(flow,qa,props.homePath(),"42",head,call)).contains("verification-evidence.json");
        var index=Files.readString(call.resolve("verification-evidence.json"));
        var cases=mapper.readTree(index).at("/checks/1/index/reports/0/cases");
        assertThat(cases.get(0).get(1).asText()).isEqualTo(VerificationPlan.sha256("C#private-data"));
        assertThat(cases.get(0).get(2).booleanValue()).isFalse();
        assertThat(cases.get(1).get(2).booleanValue()).isTrue();
        assertThat(index).contains("project-verification:2")
                .doesNotContain("private-data","observed execution");
        assertThatThrownBy(()->com.zipe.aiteam.review.CaseEvidence.handoff(flow,qa,props.homePath(),"43",head,tmp))
                .hasMessageContaining("任務");
        assertThat(OperationContract.forExecution(flow)).doesNotContainKey("test");
        ids.add("test");
        assertThat(OperationContract.forExecution(flow)).containsKey("test");
        Files.writeString(Path.of(flow.independentEvidence.decisions().get(2).log()),"invalid");
        verifyNow();
        assertThat(flow.independentEvidence.decisions().get(1).action()).isEqualTo(VerificationPlan.Action.REUSE);
        Files.writeString(Path.of(test.log()),"no cases");
        assertThat(verifier.blockingReason(flow,head)).isNotNull();
        testXml=null;
        assertThatThrownBy(this::verifyNow).isInstanceOfSatisfying(IndependentVerifier.CheckFailed.class,
                e -> assertThat(e.summary()).contains("逐案證據"));
    }
    void comparisonPlan() throws Exception {
        String planId = flow.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == TeamDefinition.Gate.TEST_PLAN).findFirst().orElseThrow().getKey();
        flow.receipts.put(planId, new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                "{\"scenarios\":[{\"operation_ids\":[\"compare-unchanged-files\"],\"unchanged_paths\":[\"README.md\"]}]}"));
        flow.comparisonBase = "b".repeat(40);
        when(workspace.compareFiles("42", flow.comparisonBase, head, List.of("README.md")))
                .thenReturn(List.of(new WorkspaceManager.FileIdentity("README.md", "100644 blob abc", "100644 blob abc")));
    }
    @Test void deploymentTargetDoesNotRunLocalE2eOrOfferItAsDeploymentEvidence() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = mapper.valueToTree(flow.snapshot.definition());
        var project = (com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project");
        project.putObject("browserE2e").put("directory", ".");
        project.putObject("serviceTarget").put("name", "authorized-test-target");
        BrowserE2e.expand(tree);
        flow.snapshot = new TeamDefinition.Snapshot("sandbox-priority", mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        verifyNow();
        assertThat(calls).contains(List.of("npm", "test"));
        assertThat(calls).doesNotContain(List.of("npm", "run", "test:e2e"),
                List.of("npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"));
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(SandboxE2e.publicationReason(flow, head)).contains("缺少 sandbox-e2e");
        // 舊本機收據無法冒充新配置下的部署驗收。
        verify(workspace, never()).readCommittedText(eq("42"), eq(head), anyString(), anyInt());
    }

    /** project.browserE2e：專案未就緒時不追加；HEAD 有 playwright.config 與 test:e2e 時追加，發布前核對用同一個判定。 */
    @Test void browserE2eCommandsRunOnlyOnceTheProjectIsReady() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project")).putObject("browserE2e").put("directory", ".");
        BrowserE2e.expand(tree);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        when(workspace.readCommittedText(eq("42"), eq(head), anyString(), anyInt())).thenThrow(new WorkspaceManager.WorkspaceException("missing"));
        verifyNow();
        assertThat(calls).doesNotContain(List.of("npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"));
        int configured = flow.snapshot.definition().project().verification().commands().size();
        assertThat(flow.independentEvidence.commands()).hasSize(configured);
        assertThat(verifier.blockingReason(flow, head)).isNull();

        reset(workspace);
        when(workspace.headSha("42")).thenReturn(head); when(workspace.clean("42")).thenReturn(true);
        when(workspace.pathFor("42")).thenReturn(tmp.resolve("source"));
        when(workspace.readCommittedText(eq("42"), eq(head), anyString(), anyInt())).thenAnswer(inv -> switch ((String) inv.getArgument(2)) {
            case "playwright.config.ts" -> "export default {}";
            case "package.json" -> "{\"scripts\":{\"test:e2e\":\"playwright test\"}}";
            default -> throw new WorkspaceManager.WorkspaceException("missing");
        });
        calls.clear();
        verifyNow();
        assertThat(calls).contains(List.of("npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"));
        assertThat(flow.independentEvidence.commands().stream().map(IndependentVerifier.CommandResult::argv))
                .contains(List.of("npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"));
        assertThat(verifier.blockingReason(flow, head)).isNull();

        // 就緒後的收據若改用未就緒的判定核對，指令數不符而擋下。
        reset(workspace);
        when(workspace.readCommittedText(eq("42"), eq(head), anyString(), anyInt())).thenThrow(new WorkspaceManager.WorkspaceException("missing"));
        assertThat(verifier.blockingReason(flow, head)).isNotNull();
    }
    @Test void comparisonIsSystemEvidenceBoundToPlanBaseAndPersistedLog() throws Exception {
        comparisonPlan(); verifyNow();
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(flow.independentEvidence.fileComparison().files()).hasSize(1);
        flow.comparisonBase = "c".repeat(40);
        assertThat(verifier.blockingReason(flow, head)).contains("檔案比對收據");
        flow.comparisonBase = "b".repeat(40);
        Files.writeString(Path.of(flow.independentEvidence.fileComparison().log()), "[]");
        assertThat(verifier.blockingReason(flow, head)).contains("紀錄遺失或內容不符");
    }
    @Test void changedOldFileFailsBeforeBuildAndCannotUseOldReceipt() throws Exception {
        verifyNow(); comparisonPlan();
        assertThat(verifier.blockingReason(flow, head)).contains("檔案比對收據");
        calls.clear();
        when(workspace.compareFiles("42", flow.comparisonBase, head, List.of("README.md")))
                .thenReturn(List.of(new WorkspaceManager.FileIdentity("README.md", "100644 blob abc", "")));
        assertThatThrownBy(this::verifyNow).isInstanceOf(IndependentVerifier.CheckFailed.class);
        assertThat(calls).isEmpty();
    }
    @Test void e2eVideosAreCountedKeptOnlyForTheLatestCommitAndReportedInThePr() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.path("project")).putObject("browserE2e").put("directory", ".");
        BrowserE2e.expand(tree);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(tree, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        Path repo = Files.createDirectories(tmp.resolve("clone/test-results/list-chromium"));
        Files.writeString(repo.resolve("test-finished-1.png"), "png");
        Files.writeString(repo.resolve("video.webm"), "webm");
        var run = new VerificationPlan.Decision(0, List.of("npm", "run", "test:e2e"), VerificationPlan.Action.RUN, "r", List.of(), "f", null, null, null);
        String older = "b".repeat(40);
        Files.createDirectories(verifier.screenshotDirectory("42", older));

        var media = verifier.saveScreenshots("42", flow, head, tmp.resolve("clone"), List.of(run));
        assertThat(media).isEqualTo(new IndependentVerifier.Media(1, 1));
        // 返工後只保留最新 commit 的畫面，影片才不會累積。
        assertThat(verifier.screenshotDirectory("42", older)).doesNotExist();
        assertThat(verifier.e2eScreenshots("42", head)).extracting(Attachments.Candidate::name)
                .containsExactly("list-chromium.png", "list-chromium.webm");

        var receipt = new IndependentVerifier.Receipt(head, "base", "rev", "s", "e", List.of(), null, null, null, null, "42", null, 1, 2);
        assertThat(PrReport.independent(receipt)).contains("瀏覽器 E2E 截圖：1 張").contains("瀏覽器 E2E 影片：2 支");
        assertThat(PrReport.independent(new IndependentVerifier.Receipt(head, "base", "rev", "s", "e", List.of(), null, null, null, null, "42", null, 1, 0)))
                .contains("video: 'on'");
        // 2026-12-04 之前的收據沒有 e2eVideos：照常讀取，PR 說明也不多寫影片這一行。
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(receipt);
        old.remove("e2eVideos");
        var restored = mapper.treeToValue(old, IndependentVerifier.Receipt.class);
        assertThat(restored.e2eVideos()).isNull();
        assertThat(restored.e2eScreenshots()).isEqualTo(1);
        assertThat(PrReport.independent(restored)).doesNotContain("影片");
    }
    @Test void comparisonReceiptCannotSurviveChangedPlanAndRoundTripsWithOldReceipts() throws Exception {
        comparisonPlan(); verifyNow();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var receipt = flow.independentEvidence;
        assertThat(mapper.readValue(mapper.writeValueAsString(receipt), IndependentVerifier.Receipt.class)).isEqualTo(receipt);
        var old = mapper.valueToTree(receipt);
        ((com.fasterxml.jackson.databind.node.ObjectNode) old).remove("fileComparison");
        assertThat(mapper.treeToValue(old, IndependentVerifier.Receipt.class).fileComparison()).isNull();
        flow.receipts.values().forEach(p -> ((com.fasterxml.jackson.databind.node.ObjectNode)p).put("summary", "changed plan"));
        assertThat(verifier.blockingReason(flow, head)).contains("檔案比對收據");
    }
    @Test void documentOnlyShortcutStillRequiresSystemFileComparison() throws Exception {
        enableDocOnly("*.md"); comparisonPlan();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("other.md"));
        verifyNow();
        assertThat(flow.independentEvidence.docOnly()).isTrue();
        assertThat(flow.independentEvidence.fileComparison()).isNotNull();
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(calls).isEmpty();
        when(workspace.compareFiles("42", flow.comparisonBase, head, List.of("README.md")))
                .thenReturn(List.of(new WorkspaceManager.FileIdentity("README.md", "100644 blob abc", "100644 blob def")));
        assertThatThrownBy(this::verifyNow).isInstanceOf(IndependentVerifier.CheckFailed.class);
    }

    @Test void jsonComparisonUsesOriginalTaskAndBindsReceiptToItsPlanAndLog() throws Exception {
        enableDocOnly("*.md");
        var original = new FlowRun(flow.snapshot);
        original.comparisonBase = "b".repeat(40);
        original.successor = "42";
        flow.continuationOf = "41";
        flow.comparisonBase = head;
        verifier.taskStore = mock(com.zipe.aiteam.store.TaskStore.class);
        when(verifier.taskStore.flow("41")).thenReturn(Optional.of(original));

        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var definition = mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("project")).put("jsonAdditionsComparison", true);
        var snapshot = new TeamDefinition.Snapshot("json", mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        assertThat(TeamMigration.preview(flow.snapshot, snapshot).changes()).singleElement()
                .asString().contains("project.jsonAdditionsComparison");
        flow.snapshot = snapshot;

        String planId = flow.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == TeamDefinition.Gate.TEST_PLAN).findFirst().orElseThrow().getKey();
        var plan = mapper.readTree("""
                {"scenarios":[{"operation_ids":["compare-json-additions"],"json_additions":[
                  {"path":"config.json","array_pointer":"/entries","identity_key":"id","additions":["new"]}
                ]}]}
                """);
        assertThat(JsonAdditionsComparison.planReason(plan, original.snapshot.definition())).contains("已啟用");
        assertThat(JsonAdditionsComparison.planReason(plan, snapshot.definition())).isNull();
        flow.receipts.put(planId, plan);
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("other.md"));
        int limit = JsonAdditionsComparison.MAX_BYTES;
        when(workspace.readCommittedText("42", original.comparisonBase, "config.json", limit))
                .thenReturn("{\"entries\":[{\"id\":\"old\",\"value\":1},{\"value\":2}],\"mode\":\"fixed\"}");
        when(workspace.readCommittedText("42", head, "config.json", limit))
                .thenReturn("{\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"value\":1,\"id\":\"old\"},{\"value\":2}]}");

        verifyNow();
        assertThat(calls).isEmpty();
        verify(workspace).requireAncestor("42", original.comparisonBase, head);
        var receipt = flow.independentEvidence;
        assertThat(receipt.jsonAdditionsComparison().base().taskId()).isEqualTo("41");
        assertThat(mapper.readValue(mapper.writeValueAsString(receipt), IndependentVerifier.Receipt.class)).isEqualTo(receipt);
        assertThat(verifier.blockingReason(flow, head)).isNull();
        original.successor = "43";
        assertThat(verifier.blockingReason(flow, head)).contains("無法核實 JSON 比對");
        original.successor = "42";
        Files.writeString(Path.of(receipt.jsonAdditionsComparison().log()), "{}");
        assertThat(verifier.blockingReason(flow, head)).contains("紀錄遺失或雜湊不符");

        for (String bad : List.of(
                "{\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"id\":\"old\",\"value\":3},{\"value\":2}]}",
                "{\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"id\":\"old\",\"value\":1},{\"id\":\"new\"},{\"value\":2}]}",
                "{\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"value\":2},{\"id\":\"old\",\"value\":1}]}",
                "{\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"id\":\"old\",\"value\":1},{\"id\":\"extra\"},{\"value\":2}]}",
                "{\"mode\":\"fixed\",\"entries\":[{\"id\":\"old\",\"value\":1},{\"value\":2}]}",
                "{\"mode\":\"fixed\",\"mode\":\"fixed\",\"entries\":[{\"id\":\"new\"},{\"id\":\"old\",\"value\":1},{\"value\":2}]}")) {
            when(workspace.readCommittedText("42", head, "config.json", limit)).thenReturn(bad);
            assertThatThrownBy(this::verifyNow).isInstanceOf(IndependentVerifier.CheckFailed.class);
        }
        assertThat(calls).isEmpty();
    }
    void enableAutonomy() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var definition = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("project")).set("autonomy", mapper.readTree(
                "{\"modelTimeoutRecoveries\":0,\"maxTimeoutSeconds\":0,\"verificationContinuations\":2,"
                        + "\"requirementChangeOptions\":false,\"channelCommandRouting\":false}"));
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
    }
    @Test void autonomyContinuesInTheSameCloneSoEarlierInstallsStillExist() throws Exception {
        // #1054：續驗第二輪開了新 clone、重用 npm ci，build 找不到 vue-tsc。續驗必須留在同一個目錄、從被中止的那條重跑。
        enableAutonomy();
        var commands = flow.snapshot.definition().project().verification().commands();
        timeoutOnceAt = String.join(" ", commands.get(1));
        verifyNow();
        assertThat(calls.stream().filter(c -> c.contains("clone"))).hasSize(1);
        assertThat(calls.subList(2, calls.size())).containsExactly(commands.get(0), commands.get(1), commands.get(1), commands.get(2));
        assertThat(commandDirs).allMatch(commandDirs.getFirst()::equals);
        assertThat(flow.independentEvidence.commands()).hasSize(3).allMatch(c -> c.exitCode() == 0);
        assertThat(AutonomousRecovery.verificationRounds(flow, head)).isEqualTo(1);
    }
    @Test void autonomyDoesNotContinueWhenNothingPassedThisRound() throws Exception {
        enableAutonomy();
        timeoutOnceAt = String.join(" ", flow.snapshot.definition().project().verification().commands().get(0));
        assertThatThrownBy(this::verifyNow).isInstanceOf(IndependentVerifier.VerificationTimeout.class);
        assertThat(AutonomousRecovery.verificationRounds(flow, head)).isZero();
    }
    @Test void usesFreshCloneAndConfiguredCommandsNotModelCommands() throws Exception {
        verifyNow();
        assertThat(calls).hasSize(5);
        assertThat(calls.get(0)).contains("--no-local", "--no-checkout", tmp.resolve("source").toString());
        assertThat(calls.get(1)).contains("--detach", head);
        assertThat(calls.subList(2, 5)).isEqualTo(flow.snapshot.definition().project().verification().commands());
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(flow.independentEvidence.commands()).allMatch(c -> c.exitCode() == 0 && c.sha256().length() == 64);
    }
    @Test void pinsVersionedSourcesAndGitOutsideOutputLogs() throws Exception {
        verifyNow();
        SandboxPolicy policy = policies.get(2);
        Path root = policy.writablePaths().getFirst();
        assertThat(policy.readOnlyPins()).contains(root.resolve("repo/.git"), root.resolve("repo/package.json"));
        assertThat(Path.of(flow.independentEvidence.commands().getFirst().log()).startsWith(root)).isFalse();
        assertThat(policy.writablePaths()).doesNotContain(tmp.resolve("source"));
    }
    @Test void configuredCommandsShareTheDedicatedDependencyCacheButCloneDoesNot() throws Exception {
        // #1044：空的 HOME 讓 Gradle 每輪重下載，四次驗證都貼著 1800 秒上限。
        verifyNow();
        Path cache = tmp.resolve("app/verification-cache").toAbsolutePath().normalize();
        assertThat(cache).isDirectory();
        assertThat(policies.get(0).writablePaths()).doesNotContain(cache);
        assertThat(policies.subList(2, 5)).allMatch(p -> p.writablePaths().contains(cache));
        assertThat(IndependentVerifier.cacheEnvironment(cache, policies.get(0))).isEmpty();
        // 反斜線不進環境變數（Windows 路徑只出現在本機測試；驗證只在 Linux 執行）。
        Assumptions.assumeFalse(cache.toString().contains("\\"));
        assertThat(IndependentVerifier.cacheEnvironment(cache, policies.get(2)))
                .containsExactly("GRADLE_USER_HOME=" + cache.resolve("gradle"), "npm_config_cache=" + cache.resolve("npm"),
                        "MAVEN_OPTS=-Dmaven.repo.local=" + cache.resolve("m2/repository"),
                        "PLAYWRIGHT_BROWSERS_PATH=" + cache.resolve("ms-playwright"));
        assertThat(IndependentVerifier.cacheEnvironment(Path.of("/a b/cache"),
                new SandboxPolicy(List.of(Path.of("/a b/cache")), List.of(), 1, 1, 1))).isEmpty();
    }
    @Test void exitAtTheDeadlineIsATimeoutNotATestFailure() {
        long deadline = 100_000_000_000L;
        assertThat(IndependentVerifier.timedOut(deadline, deadline - IndependentVerifier.TIMEOUT_MARGIN_NANOS + 1)).isTrue();
        assertThat(IndependentVerifier.timedOut(deadline, deadline + 5)).isTrue();
        assertThat(IndependentVerifier.timedOut(deadline, deadline - IndependentVerifier.TIMEOUT_MARGIN_NANOS - 1)).isFalse();
        var timeout = new IndependentVerifier.VerificationTimeout(List.of("npm", "test"), tmp.resolve("check-4.log"));
        assertThat(timeout).isNotInstanceOf(IndependentVerifier.CheckFailed.class);
        assertThat(timeout.getMessage()).contains("時間上限", "不是測試失敗", "[npm, test]");
    }
    @Test void failedCommandNeverCreatesSuccessReceipt() {
        fail = true;
        assertThatThrownBy(this::verifyNow).hasMessageContaining("exit=1");
        assertThat(flow.independentEvidence).isNull();
        assertThat(calls).hasSize(3);
    }
    List<Path> scenes() throws Exception {
        try (var dirs = Files.list(tmp.resolve("app/verification-runs/42"))) {
            return dirs.filter(d -> d.getFileName().toString().startsWith("run-")).toList();
        }
    }
    @Test void successfulRunKeepsLogsButNotTheCloneAndAFailureSceneLastsOnlyUntilTheNextRun() throws Exception {
        fail = true;
        assertThatThrownBy(this::verifyNow).hasMessageContaining("exit=1");
        Path failed = scenes().getFirst();
        assertThat(failed.resolve("work/repo")).isDirectory(); // 失敗現場留給人查

        fail = false;
        verifyNow();
        assertThat(failed.resolve("work")).doesNotExist();
        assertThat(scenes()).hasSize(2).allSatisfy(run -> assertThat(run.resolve("work")).doesNotExist());
        assertThat(verifier.blockingReason(flow, head)).isNull(); // 收據只依 log 雜湊
    }
    @Test void verifiedIndexRejectsWrongTaskOldFormatAndRehashedMalformedData() throws Exception {
        Path root=Files.createDirectories(tmp.resolve("runs/42"));
        Path log=Files.createFile(Files.createDirectory(root.resolve("run")).resolve("check.log"));
        var capture=com.zipe.aiteam.review.CaseEvidence.prepare(tmp,"reports");
        Files.writeString(Files.createDirectories(tmp.resolve("reports")).resolve("test.xml"),
                "<testsuite><testcase name='a'/><testcase name='a'/></testsuite>");
        String summary=capture.capture(log);
        String sha=IndependentVerifier.hash(log);
        assertThat(com.zipe.aiteam.review.CaseEvidence.verify(root,log.toString(),sha,"reports",summary)
                .orElseThrow().reports().getFirst().cases()).hasSize(2);
        assertThatThrownBy(() -> com.zipe.aiteam.review.CaseEvidence.verify(root.resolveSibling("43"),log.toString(),sha,"",summary))
                .hasMessageContaining("本任務");
        assertThatThrownBy(() -> com.zipe.aiteam.review.CaseEvidence.verify(root,log.toString(),sha,"reports","wrong"))
                .hasMessageContaining("不符");
        String valid=Files.readString(log);
        for (String bad:List.of(valid.replace("index-v3","index-v2"),valid+"{}",valid.replace("false","null"),valid.substring(0,valid.length()-1))) {
            Files.writeString(log,bad);
            assertThatThrownBy(() -> com.zipe.aiteam.review.CaseEvidence.verify(root,log.toString(),
                    IndependentVerifier.hash(log),"reports",summary)).isInstanceOf(Exception.class);
        }
    }
    @Test void maxCaseCountAndCommandOutputFitOriginalEvidenceBudget() throws Exception {
        var root=Files.createDirectories(tmp.resolve("runs/42"));
        var log=Files.write(Files.createDirectory(root.resolve("run")).resolve("check.log"),new byte[8_000_000]);
        var capture=com.zipe.aiteam.review.CaseEvidence.prepare(tmp,"reports");
        var dir=Files.createDirectories(tmp.resolve("reports"));
        String one="<testcase classname='test' name='case'/>";
        for (int i=0;i<511;i++) Files.writeString(dir.resolve(i+".xml"),"<testsuite>"+one+"</testsuite>");
        var last=dir.resolve("last.xml");
        Files.writeString(last,"<testsuite>"+one.repeat(9489)+"</testsuite>");
        var summary=capture.capture(log);
        assertThat(Files.size(log)).isLessThanOrEqualTo(9_500_000L);
        assertThat(com.zipe.aiteam.review.CaseEvidence.verify(root,log.toString(),IndependentVerifier.hash(log),"reports",summary)
                .orElseThrow().reports()).hasSize(512);
        Files.writeString(last,"<testsuite>"+one.repeat(9490)+"</testsuite>");
        assertThatThrownBy(() -> capture.capture(log)).hasMessageContaining("案例過多");
    }

    @Test void changedLogIsRejectedEvenIfAgentClaimsPass() throws Exception {
        verifyNow(); Files.writeString(Path.of(flow.independentEvidence.commands().getFirst().log()), "forged");
        assertThat(verifier.blockingReason(flow, head)).contains("雜湊不符");
    }
    @Test void deletedLogIsNotTreatedAsEmptySuccessfulOutput() throws Exception {
        verifyNow(); Files.delete(Path.of(flow.independentEvidence.commands().getFirst().log()));
        assertThat(verifier.blockingReason(flow, head)).contains("紀錄遺失");
    }
    @Test void staleCommitOrRequirementsInvalidatesReceipt() throws Exception {
        verifyNow(); assertThat(verifier.blockingReason(flow, "b".repeat(40))).contains("失效");
        flow.baselineRevision = "new"; assertThat(verifier.blockingReason(flow, head)).contains("失效");
    }
    @Test void absentReceiptAndMissingCommandAreRejected() throws Exception {
        assertThat(verifier.blockingReason(flow, head)).contains("缺少");
        verifyNow(); var r = flow.independentEvidence;
        flow.independentEvidence = new IndependentVerifier.Receipt(r.head(), r.baseline(), r.configuration(), r.startedAt(), r.completedAt(), List.of());
        assertThat(verifier.blockingReason(flow, head)).contains("必要指令");
    }
    @Test void sandboxNotReadyCannotRunAnyCommand() throws Exception {
        doThrow(new IllegalStateException("sandbox not ready")).when(sandbox).requireReadyForCodeChanges();
        assertThatThrownBy(this::verifyNow).hasMessageContaining("sandbox not ready");
        assertThat(calls).isEmpty();
    }

    // ---- 純文件變更：依系統查得的變更略過建置測試（#1012） ----

    void enableDocOnly(String... patterns) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        var array = ((com.fasterxml.jackson.databind.node.ObjectNode) json.path("project").path("verification")).putArray("docOnlyPaths");
        for (String p : patterns) array.add(p);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(json, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
    }

    @Test void documentationOnlyChangeSkipsBuildCommandsWithAVerifiableReceipt() throws Exception {
        enableDocOnly("*.md", "docs/**", ".agents/**");
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of(".agents/skills/test-confirmation/SKILL.md", "docs/rag/General rule.md"));
        verifyNow();
        assertThat(calls).isEmpty();
        assertThat(flow.independentEvidence.docOnly()).isTrue();
        assertThat(flow.independentEvidence.commands()).isEmpty();
        assertThat(flow.independentEvidence.docOnlyChanges()).contains(".agents/skills/test-confirmation/SKILL.md");
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(PrReport.independent(flow.independentEvidence)).contains("純文件變更");
    }

    @Test void anyNonDocumentOrBuildFileRunsEverything() throws Exception {
        enableDocOnly("*.md", "docs/**", "**/*.md");
        for (var changed : List.of(
                List.of("README.md", "src/main/java/App.java"),          // 混有程式檔
                List.of("docs/guide.md", "pom.xml"),                       // 建置檔
                List.of("docs/init.sql"),                                 // docs 路徑不是純文字證明
                List.of("docs/install.sh"),
                List.of("service/src/main/resources/prompt.md"),           // 符合 **/*.md 但在 src 底下：強制全跑
                List.of("docs/App.java", "src/main/java/App.java"),        // 程式檔改名搬進 docs（--no-renames 列出兩端）
                List.of(".github/workflows/ci.md"),                        // CI 目錄
                List.<String>of())) {                                      // 沒有變更
            calls.clear(); flow.verificationHistory.clear(); // 同一個 commit 會重用上一輪結果；這裡要驗的是「需要跑」的判定
            when(workspace.changedPathsSinceBase("42")).thenReturn(changed);
            verifyNow();
            assertThat(flow.independentEvidence.docOnly()).as(changed.toString()).isFalse();
            assertThat(calls).as(changed.toString()).hasSize(5);
        }
    }

    @Test void withoutDocOnlyPathsEveryChangeRunsEverything() throws Exception {
        enableDocOnly();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("README.md"));
        verifyNow();
        assertThat(flow.independentEvidence.docOnly()).isFalse();
        assertThat(calls).hasSize(5);
    }

    @Test void forgedDocumentReceiptIsRejected() throws Exception {
        enableDocOnly("*.md", "docs/**");
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("README.md"));
        verifyNow();
        var r = flow.independentEvidence;
        flow.independentEvidence = new IndependentVerifier.Receipt(r.head(), r.baseline(), r.configuration(), r.startedAt(),
                r.completedAt(), List.of(), List.of("README.md", "src/main/java/App.java"));
        assertThat(verifier.blockingReason(flow, head)).contains("純文件收據");
        flow.independentEvidence = new IndependentVerifier.Receipt(r.head(), r.baseline(), r.configuration(), r.startedAt(),
                r.completedAt(), List.of(), List.of());
        assertThat(verifier.blockingReason(flow, head)).contains("純文件收據");
    }

    // ---- 依變更檔案只跑相關指令、重用相同輸入的結果（#1044：只改文件也每輪跑 23～30 分鐘） ----

    /** node-web 的三個指令：npm ci、npm test 屬 web/**，npm run build 屬 api/**；site/**、.env.example 由 QA 驗證。 */
    void enableScopes() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        var v = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("project").path("verification");
        v.putArray("docOnlyPaths").add("*.md");
        var scopes = v.putArray("commandScopes");
        scopes.addArray().add("web/**"); scopes.addArray().add("web/**"); scopes.addArray().add("api/**");
        v.putArray("qaOnlyPaths").add("site/**").add(".env.example");
        var definition = mapper.treeToValue(json, TeamDefinition.class); TeamCatalog.validate(definition);
        flow.snapshot = new TeamDefinition.Snapshot(flow.snapshot.revision(), definition, flow.snapshot.repository(), flow.snapshot.assets());
        tree(List.of("100644 a1\tweb/src/a.ts", "100644 b1\tapi/App.java", "100644 c1\tsite/sidebars.ts", "100644 d1\tREADME.md"));
    }
    void tree(List<String> entries) throws Exception { when(workspace.treeEntries("42", head)).thenReturn(entries); }
    long commandCalls() { return calls.stream().filter(c -> !c.contains("clone") && !c.contains("checkout")).count(); }

    @Test void projectEntryInPlanRunsDespiteScopeAndReusesOnlyIntactEvidence() throws Exception {
        enableScopes();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("README.md"));
        verifyNow();
        var docReceipt = flow.independentEvidence;
        assertThat(docReceipt.docOnly()).isTrue();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("site/sidebars.ts"));
        verifyNow();
        flow.receipts.put("plan", new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"scenarios":[{"operation_ids":["project-verification:1","project-verification:2"]}]}
                """));
        assertThat(verifier.blockingReason(flow, head)).contains("略過的指令重算後需要執行");
        flow.independentEvidence = docReceipt;
        assertThat(verifier.blockingReason(flow, head)).contains("純文件收據");
        verifyNow();
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsExactly(VerificationPlan.Action.RUN, VerificationPlan.Action.RUN, VerificationPlan.Action.SKIP);
        assertThat(calls.subList(2, calls.size())).containsExactly(List.of("npm", "ci"), List.of("npm", "test"));
        assertThat(verifier.blockingReason(flow, head)).isNull();
        calls.clear();
        verifyNow();
        assertThat(calls).isEmpty();
        assertThat(flow.independentEvidence.decisions().get(1).action()).isEqualTo(VerificationPlan.Action.REUSE);
        Files.writeString(Path.of(flow.independentEvidence.decisions().get(1).log()), "modified");
        assertThat(verifier.blockingReason(flow, head)).contains("雜湊不符");
    }

    @Test void documentationSiteAndTemplateChangesSkipEveryCommandWithoutCloning() throws Exception {
        enableScopes();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of(".env.example", "site/sidebars.ts", "site/package.json", "README.md"));
        verifyNow();
        assertThat(calls).isEmpty();
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsOnly(VerificationPlan.Action.SKIP);
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(PrReport.independent(flow.independentEvidence)).contains("略過 3", "⏭️ 略過");
        // 之後才出現 web 變更：略過的指令重算後需要跑，收據作廢。
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of(".env.example", "web/src/a.ts"));
        assertThat(verifier.blockingReason(flow, head)).contains("略過的指令重算後需要執行");
    }
    @Test void onlyCommandsWhoseScopeChangedRun() throws Exception {
        enableScopes();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("web/src/a.ts", "site/docs/x.md"));
        verifyNow();
        assertThat(commandCalls()).isEqualTo(2);
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsExactly(VerificationPlan.Action.RUN, VerificationPlan.Action.RUN, VerificationPlan.Action.SKIP);
        assertThat(flow.independentEvidence.commands()).hasSize(2);
        assertThat(verifier.blockingReason(flow, head)).isNull();
        // 範圍內容改變（指紋不同）：收據失效。
        tree(List.of("100644 a2\tweb/src/a.ts", "100644 b1\tapi/App.java", "100644 c1\tsite/sidebars.ts", "100644 d1\tREADME.md"));
        assertThat(verifier.blockingReason(flow, head)).contains("輸入指紋已失效");
    }
    @Test void separateBuildDoesNotReinstallUnchangedDependencies() throws Exception {
        enableScopes();
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var json=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode)json.at("/project/verification"))
                .putArray("commandGroups").add("web").add("web").add("api");
        var def=mapper.treeToValue(json,TeamDefinition.class);
        TeamCatalog.validate(def);
        flow.snapshot=new TeamDefinition.Snapshot(flow.snapshot.revision(),def,flow.snapshot.repository(),flow.snapshot.assets());
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("web/src/a.ts","api/App.java"));
        verifyNow();
        calls.clear();
        tree(List.of("100644 a1\tweb/src/a.ts","100644 b2\tapi/App.java"));
        verifyNow();
        assertThat(commandCalls()).isEqualTo(1);
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsExactly(VerificationPlan.Action.REUSE,VerificationPlan.Action.REUSE,VerificationPlan.Action.RUN);
        calls.clear();
        Files.writeString(Path.of(flow.independentEvidence.decisions().get(1).log()), "changed");
        verifyNow();
        assertThat(commandCalls()).isEqualTo(2);
    }

    @Test void retainsCaseDigestsWithoutReportTextAndRejectsInvalidReports() throws Exception {
        Path dir=Files.createDirectories(tmp.resolve("suite")), log=Files.createFile(tmp.resolve("test.log"));
        var evidence=com.zipe.aiteam.review.CaseEvidence.prepare(tmp,"suite");
        Path xml=dir.resolve("TEST-example.xml");
        Files.writeString(xml,"<testsuite><testcase name='private-data'/><testcase name='other'><skipped/></testcase></testsuite>");
        assertThat(evidence.capture(log)).contains("通過 1","略過 1");
        assertThat(Files.readString(log)).contains("[case-index-v3]","false","true").doesNotContain("private-data","other");
        assertThatThrownBy(()->com.zipe.aiteam.review.CaseEvidence.prepare(tmp,"suite")).hasMessageContaining("已有");
        assertThatThrownBy(()->com.zipe.aiteam.review.CaseEvidence.prepare(tmp,"../escape")).hasMessageContaining("無效");
        Files.writeString(xml,"<!DOCTYPE testsuite SYSTEM 'file:///no'><testsuite/>");
        assertThatThrownBy(()->evidence.capture(log)).isInstanceOf(org.xml.sax.SAXException.class);
        Files.writeString(xml,"<testsuite><testcase name='bad'><failure/></testcase></testsuite>");
        assertThatThrownBy(()->evidence.capture(log)).hasMessageContaining("失敗");
    }

    @Test void fileOutsideEveryScopeRunsEverything() throws Exception {
        enableScopes();
        for (var changed : List.of(List.of("scripts/deploy.sh"), List.of("package.json"), List.<String>of())) {
            calls.clear(); flow.verificationHistory.clear();
            when(workspace.changedPathsSinceBase("42")).thenReturn(changed);
            verifyNow();
            assertThat(commandCalls()).as(changed.toString()).isEqualTo(3);
        }
        calls.clear(); flow.verificationHistory.clear();
        when(workspace.changedPathsSinceBase("42")).thenThrow(new WorkspaceManager.WorkspaceException("no base"));
        verifyNow();
        assertThat(commandCalls()).isEqualTo(3);
        assertThat(flow.independentEvidence.decisions().getFirst().reason()).contains("查不到");
    }
    @Test void sameInputsReusePassedResultsUntilConfigurationOrLogsChange() throws Exception {
        verifyNow();
        assertThat(commandCalls()).isEqualTo(3);
        calls.clear(); flow.independentEvidence = null;
        verifyNow(); // 同一個 commit 再驗一次（例如回到驗收階段）：全部重用，不 clone。
        assertThat(calls).isEmpty();
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsOnly(VerificationPlan.Action.REUSE);
        assertThat(verifier.blockingReason(flow, head)).isNull();
        assertThat(PrReport.independent(flow.independentEvidence)).contains("♻️ 重用");
        Files.writeString(Path.of(flow.independentEvidence.decisions().getFirst().log()), "forged");
        assertThat(verifier.blockingReason(flow, head)).contains("紀錄遺失或雜湊不符");
        // 紀錄被改過或配置版本不同，都不能重用。
        calls.clear(); verifyNow();
        assertThat(flow.independentEvidence.decisions().getFirst().action()).isEqualTo(VerificationPlan.Action.RUN);
        flow.snapshot = new TeamDefinition.Snapshot("other-revision", flow.snapshot.definition(), flow.snapshot.repository(), flow.snapshot.assets());
        calls.clear(); verifyNow();
        assertThat(commandCalls()).isEqualTo(3);
        assertThat(flow.verificationHistory).hasSizeLessThanOrEqualTo(VerificationPlan.HISTORY_LIMIT);
    }

    @Test void decisionsAndHistorySurvivePersistenceAndOldFlowsStillParse() throws Exception {
        enableScopes();
        when(workspace.changedPathsSinceBase("42")).thenReturn(List.of("web/src/a.ts"));
        verifyNow();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        FlowRun restored = mapper.readValue(mapper.writeValueAsString(flow), FlowRun.class);
        assertThat(restored.independentEvidence.decisions()).isEqualTo(flow.independentEvidence.decisions());
        assertThat(restored.verificationHistory).hasSize(2);
        assertThat(verifier.blockingReason(restored, head)).isNull();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(mapper.writeValueAsString(flow));
        json.remove("verificationHistory");
        assertThat(mapper.treeToValue(json, FlowRun.class).verificationHistory).isEmpty();
    }

    @Test void aFreshCloneReplaysPassedCommandsBeforeAnUnfinishedCheck() throws Exception {
        verifyNow();
        var commands = flow.independentEvidence.commands();
        Path firstRun = commandDirs.getFirst();
        flow.independentEvidence = null;
        flow.verificationHistory.removeLast();
        calls.clear();
        commandDirs.clear();

        verifyNow();

        assertThat(calls.subList(2, calls.size()))
                .containsExactlyElementsOf(commands.stream().map(IndependentVerifier.CommandResult::argv).toList());
        assertThat(commandDirs).containsOnly(commandDirs.getFirst()).doesNotContain(firstRun);
        assertThat(flow.independentEvidence.decisions()).extracting(VerificationPlan.Decision::action)
                .containsOnly(VerificationPlan.Action.RUN);
        assertThat(verifier.blockingReason(flow, head)).isNull();
    }

    // ---- 程式失敗與環境失敗要分開：前者交回實作，後者才需要人 ----

    @Test void summaryPicksTheFailingTestsOutOfALongBuildLog() {
        String log = "[INFO] noise\n".repeat(2000)
                + "[ERROR] Tests run: 6, Failures: 1, Errors: 0, Skipped: 0 <<< FAILURE! -- in MailTimeoutTest\n"
                + "[ERROR] MailTimeoutTest.boundsElapsed -- Time elapsed: 2.6 s <<< FAILURE!\n"
                + "[ERROR] Failures: \n[ERROR]   MailTimeoutTest.boundsElapsed:142 \n"
                + "[INFO] BUILD FAILURE\n";
        String summary = IndependentVerifier.summarize(log);
        assertThat(summary).contains("MailTimeoutTest.boundsElapsed:142").contains("<<< FAILURE!")
                .doesNotContain("[INFO] noise");
    }

    @Test void summaryFallsBackToTheTailWhenNothingIsRecognised() {
        String log = "line\n".repeat(100) + "last words";
        assertThat(IndependentVerifier.summarize(log)).endsWith("last words").hasLineCount(40);
    }

    @Test void missingDependenciesAreAnEnvironmentProblemNotACodeFailure() {
        assertThat(IndependentVerifier.environmental("[ERROR] Failed to execute goal on project x: "
                + "Could not resolve dependencies for project com.zipe:x")).isTrue();
        assertThat(IndependentVerifier.environmental("[ERROR]   MailTimeoutTest.boundsElapsed:142")).isFalse();
    }

    @Test void aFailingTestBecomesACheckFailureTheImplementerCanFix() {
        exitLog = "[ERROR] Failures: \n[ERROR]   MailTimeoutTest.boundsElapsed:142 \n[INFO] BUILD FAILURE\n";
        assertThatThrownBy(this::verifyNow).isInstanceOf(IndependentVerifier.CheckFailed.class)
                .satisfies(e -> assertThat(((IndependentVerifier.CheckFailed) e).summary()).contains("MailTimeoutTest.boundsElapsed:142"));
        assertThat(flow.independentEvidence).isNull();
    }

    @Test void aBuildThatCannotFetchDependenciesStaysAnEnvironmentFailure() {
        exitLog = "[ERROR] Failed to execute goal: Could not resolve dependencies for project x\n";
        assertThatThrownBy(this::verifyNow).isNotInstanceOf(IndependentVerifier.CheckFailed.class).hasMessageContaining("exit=1");
    }
}
