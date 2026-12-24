package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.sandbox.SandboxPolicy;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.Assumptions.assumeThat;

/** 系統代跑固定操作：模型只送 ID，指令與寫入範圍取自配置；收據在模型寫不到的位置。 */
class SystemOperationRunnerTest {
    @TempDir Path tmp;
    Path workspace, home;
    final ObjectMapper json = new ObjectMapper();
    final List<List<String>> launched = new ArrayList<>();
    final List<Path> directories = new ArrayList<>();
    final List<SandboxPolicy> policies = new ArrayList<>();
    int exitCode = 0;
    final SandboxPolicy policy = new SandboxPolicy(List.of(), List.of(), 1, 1, 1);
    final Map<String, TeamDefinition.Operation> operations = Map.of(
            "backend-compile", new TeamDefinition.Operation(List.of("implementation"), "backend",
                    List.of("gradle", "compileJava"), List.of("backend/build")));

    @BeforeEach void setup() throws Exception {
        workspace = Files.createDirectories(tmp.resolve("workspaces/task-42"));
        Files.createDirectories(workspace.resolve("backend"));
        home = Files.createDirectories(tmp.resolve("home"));
    }

    SystemOperationRunner runner(String task) throws Exception {
        SystemOperationRunner.Launcher launcher = (unit, p, directory, argv, log, timeout) -> {
            assertThat(unit).startsWith("ai-team-x-" + task + "-op-");
            launched.add(argv); directories.add(directory); policies.add(p);
            Files.writeString(log, "BUILD OUTPUT\n");
            return exitCode;
        };
        return new SystemOperationRunner(task, "implementation", "ai-team-x-", workspace, home, operations,
                op -> policy, launcher, 60, false);
    }

    Path request(String id, String operation, String task, long created) throws Exception {
        Path file = workspace.resolve(SystemOperationRunner.QUEUE).resolve(id + ".request.json");
        Files.writeString(file, json.createObjectNode().put("id", id).put("operation", operation)
                .put("task", task).put("created", created).toString());
        return file;
    }

    @Test void evidenceRecheckUsesOnlyIsolatedPinnedCommandAndRecordsExit() throws Exception {
        var proof=com.zipe.aiteam.review.OperationProof.disabled();
        var op=new TeamDefinition.Operation(List.of("implementation"),"backend",List.of("tool","--rerun"),List.of("backend/build"),null,null,true);
        SystemOperationRunner.Launcher launcher=(unit,p,directory,argv,log,timeout)->{
            assertThat(argv).endsWith("tool","--rerun");
            assertThat(p.writablePaths()).isEmpty();
            Files.writeString(log,"result");
            return 3;
        };
        assertThatThrownBy(()->SystemOperationRunner.recheck("42","implementation","test-",workspace,home,"test",
                operations.get("backend-compile"),policy,launcher,60,proof)).isInstanceOf(IllegalArgumentException.class);
        var receipt=SystemOperationRunner.recheck("42","implementation","test-",workspace,home,"test",op,policy,launcher,60,proof);
        assertThat(receipt.exitCode()).isEqualTo(3);
        assertThat(receipt.argv()).containsExactly("tool","--rerun");
        assertThat(json.readTree(Path.of(receipt.receiptPath()).toFile()).path("log_sha256").asText()).hasSize(64);
    }

    @Test void staleReceiptsAreRefreshedOnlyWhenSucceededWithoutChangingSource() throws Exception {
        var snapshot=org.mockito.Mockito.mock(TeamDefinition.Snapshot.class);
        var team=org.mockito.Mockito.mock(TeamDefinition.class);
        var agents=org.mockito.Mockito.mock(com.zipe.aiteam.agents.AgentPolicy.class);
        org.mockito.Mockito.when(snapshot.definition()).thenReturn(team);
        org.mockito.Mockito.when(snapshot.revision()).thenReturn("cfg");
        org.mockito.Mockito.when(team.systemAgents()).thenReturn(agents);
        org.mockito.Mockito.when(agents.evidenceOutputs()).thenReturn(Map.of());
        var flow=new FlowRun(snapshot);
        flow.node="implementation"; flow.evidenceRecovery=true;
        var ws=org.mockito.Mockito.mock(com.zipe.aiteam.workspace.WorkspaceManager.class);
        var source=new java.util.concurrent.atomic.AtomicReference<>("1".repeat(64));
        org.mockito.Mockito.when(ws.headSha("42")).thenReturn("a".repeat(40));
        org.mockito.Mockito.when(ws.sourceDigest("42")).thenAnswer(i->source.get());
        var start=new com.zipe.aiteam.review.CompletionReview.Start("base","{}","");
        Files.createDirectories(workspace.resolve("web"));
        var web=Map.of(
                "web-build",new TeamDefinition.Operation(List.of("implementation"),"web",List.of("npm","run","build"),List.of("web/dist")),
                "web-lint",new TeamDefinition.Operation(List.of("implementation"),"web",List.of("npm","run","lint"),List.of()),
                "web-format",new TeamDefinition.Operation(List.of("implementation"),"web",List.of("npm","run","format"),List.of()));
        SystemOperationRunner.Launcher launcher=(unit,p,directory,argv,log,timeout)->{
            launched.add(argv);
            Files.writeString(log,"ok");
            if (argv.contains("format")) source.set("3".repeat(64));
            return argv.contains("lint") ? 1 : 0;
        };
        Path realHome=home.toRealPath();
        var proof=com.zipe.aiteam.review.OperationProof.create(flow,"42",ws,start);
        var first=SystemOperationRunner.refresh("42","implementation","t-",workspace,realHome,web,
                List.of("web-build","web-lint","web-format"),op->policy,launcher,60,Map.of(),proof);
        source.set("2".repeat(64));
        var reader=com.zipe.aiteam.review.OperationProof.create(flow,"42",ws,start);
        assertThat(reader.stale(realHome,flow,start,first)).containsExactly("web-build");
        var again=SystemOperationRunner.refresh("42","implementation","t-",workspace,realHome,web,
                List.of("web-build"),op->policy,launcher,60,Map.of(),reader);
        var all=new ArrayList<>(first); all.addAll(again);
        assertThat(com.zipe.aiteam.review.OperationProof.create(flow,"42",ws,start).stale(realHome,flow,start,all)).isEmpty();
        assertThat(com.zipe.aiteam.review.OperationProof.disabled().stale(realHome,flow,start,all)).isEmpty();
        assertThatThrownBy(()->SystemOperationRunner.refresh("42","implementation","t-",workspace,realHome,web,
                List.of("deploy"),op->policy,launcher,60,Map.of(),reader)).isInstanceOf(IllegalArgumentException.class);
        assertThat(launched).hasSize(4);
    }

    @Test void runsTheConfiguredArgvAndWritesATrustedReceiptOutsideTheWorkspace() throws Exception {
        var runner = runner("42");
        String id = "a".repeat(32);
        request(id, "backend-compile", "42", 1);
        runner.pollOnce();

        assertThat(launched).containsExactly(List.of("gradle", "compileJava"));
        assertThat(directories.getFirst()).isEqualTo(workspace.resolve("backend").toAbsolutePath().normalize());
        assertThat(policies).containsExactly(policy);
        assertThat(workspace.resolve("backend/build")).isDirectory();
        var receipt = json.readTree(home.resolve("system-operations/42/" + id + ".json").toFile());
        assertThat(receipt.path("verified").asBoolean()).isTrue();
        assertThat(receipt.path("exit_code").asInt()).isZero();
        assertThat(receipt.path("operation").asText()).isEqualTo("backend-compile");
        assertThat(receipt.path("log_sha256").asText()).hasSize(64);
        var view = json.readTree(workspace.resolve(SystemOperationRunner.QUEUE).resolve(id + ".result.json").toFile());
        assertThat(view.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(Files.readString(workspace.resolve(SystemOperationRunner.QUEUE).resolve(id + ".log"))).contains("BUILD OUTPUT");
        assertThat(runner.receipts()).singleElement().satisfies(r -> {
            assertThat(r.asRun().command()).isEqualTo("gradle compileJava");
            assertThat(r.asRun().exitCode()).isZero();
            assertThat(r.auditLine("implementation")).contains("backend-compile").contains("exit=0");
        });
    }

    @Test void failingOperationKeepsItsExitCode() throws Exception {
        exitCode = 1;
        var runner = runner("42");
        request("b".repeat(32), "backend-compile", "42", 1);
        runner.pollOnce();
        assertThat(runner.receipts()).singleElement().satisfies(r -> assertThat(r.exitCode()).isEqualTo(1));
        var view = json.readTree(workspace.resolve(SystemOperationRunner.QUEUE).resolve("b".repeat(32) + ".result.json").toFile());
        assertThat(view.path("status").asText()).isEqualTo("FAILED");
    }

    @Test void unknownOperationIsRejectedWithoutRunningAnything() throws Exception {
        var runner = runner("42");
        String id = "c".repeat(32);
        request(id, "rm-everything", "42", 1);
        runner.pollOnce();
        assertThat(launched).isEmpty();
        var receipt = json.readTree(home.resolve("system-operations/42/" + id + ".json").toFile());
        assertThat(receipt.path("verified").asBoolean()).isFalse();
        assertThat(receipt.path("exit_code").asInt()).isEqualTo(SystemOperationRunner.REJECTED_EXIT);
        assertThat(receipt.path("reason").asText()).contains("rm-everything");
        assertThat(runner.receipts()).singleElement().satisfies(r -> assertThat(r.auditLine("implementation")).contains("拒絕"));
    }

    @Test void requestForAnotherTaskIsRejected() throws Exception {
        var runner = runner("42");
        request("d".repeat(32), "backend-compile", "43", 1);
        runner.pollOnce();
        assertThat(launched).isEmpty();
        assertThat(runner.receipts()).singleElement().satisfies(r -> assertThat(r.reason()).contains("任務不符"));
    }

    @Test void oversizedRequestIsRejected() throws Exception {
        var runner = runner("42");
        Path file = workspace.resolve(SystemOperationRunner.QUEUE).resolve("e".repeat(32) + ".request.json");
        Files.writeString(file, "{\"pad\":\"" + "x".repeat(4000) + "\"}");
        runner.pollOnce();
        assertThat(launched).isEmpty();
        assertThat(runner.receipts()).singleElement().satisfies(r -> assertThat(r.reason()).contains("一般小檔案"));
    }

    @Test void symlinkedRequestIsRejected() throws Exception {
        var runner = runner("42");
        Path outside = Files.writeString(tmp.resolve("outside.json"), "{}");
        Path link = workspace.resolve(SystemOperationRunner.QUEUE).resolve("f".repeat(32) + ".request.json");
        try { Files.createSymbolicLink(link, outside); }
        catch (UnsupportedOperationException | java.io.IOException e) { assumeThat(false).as("此平台無法建立 symlink").isTrue(); }
        runner.pollOnce();
        assertThat(launched).isEmpty();
    }

    @Test void eachRequestRunsOnceInCreationOrder() throws Exception {
        var runner = runner("42");
        request("2".repeat(32), "backend-compile", "42", 2);
        request("9".repeat(32), "backend-compile", "42", 1);
        runner.pollOnce();
        runner.pollOnce();
        assertThat(launched).hasSize(2);
        assertThat(runner.receipts()).extracting(SystemOperationRunner.Receipt::id).containsExactly("9".repeat(32), "2".repeat(32));
    }

    @Test void closeCleansTheQueueButKeepsReceipts() throws Exception {
        var runner = runner("42");
        String id = "1".repeat(32);
        request(id, "backend-compile", "42", 1);
        runner.pollOnce();
        runner.close();
        assertThat(workspace.resolve(SystemOperationRunner.QUEUE)).doesNotExist();
        assertThat(home.resolve("system-operations/42/" + id + ".json")).exists();
    }

    @Test void heartbeatAdvancesWhileLauncherIsBlockedAndStopsOnClose() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Path queue = workspace.resolve(SystemOperationRunner.QUEUE);
        Path beat = queue.resolve("runner-heartbeat");
        try (var runner = SystemOperationRunner.start("42", "implementation", "ai-team-test-", workspace,
                home, operations, op -> policy, (unit, p, dir, argv, log, timeout) -> {
                    entered.countDown();
                    return release.await(15, TimeUnit.SECONDS) ? 0 : 1;
                }, 60)) {
            request("6".repeat(32), "backend-compile", "42", 1);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(runner.progress()).contains("進行中（UTC 起始）backend-compile","6".repeat(32));
                var initial = Files.getLastModifiedTime(beat);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (Files.getLastModifiedTime(beat).equals(initial) && System.nanoTime() < until) Thread.sleep(50);
                assertThat(Files.getLastModifiedTime(beat)).isGreaterThan(initial);
                assertThat(runner.receipts()).isEmpty();
            } finally { release.countDown(); }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (runner.receipts().isEmpty() && System.nanoTime() < until) Thread.sleep(50);
            assertThat(runner.progress()).contains("進行中（UTC 起始）無","exit=0");
            assertThat(runner.receipts()).extracting(SystemOperationRunner.Receipt::exitCode).containsExactly(0);
        }
        assertThat(queue).doesNotExist();
    }

    @Test void startClearsStaleQueueFromAnEarlierRound() throws Exception {
        Path stale = Files.createDirectories(workspace.resolve(SystemOperationRunner.QUEUE));
        Files.writeString(stale.resolve("3".repeat(32) + ".result.json"), "{\"forged\":true}");
        runner("42");
        assertThat(stale.resolve("3".repeat(32) + ".result.json")).doesNotExist();
        assertThat(stale.resolve("runner-heartbeat")).exists();
    }

    @Test void clientIsInstalledFromTheJarAndAddressedByAbsolutePath() throws Exception {
        SystemOperationRunner.installClient(home);
        Path client = SystemOperationRunner.clientPath(home);
        assertThat(Files.readString(client)).contains("OPERATION_PENDING").contains("call_again");
        assertThat(SystemOperationRunner.clientCommand(home, "backend-compile"))
                .containsExactly("python3", client.toString(), "run", "backend-compile");
        assertThat(SystemOperationRunner.clientToolPattern(home)).isEqualTo("Bash(python3 " + client + " run *)");
    }

    @Test void invalidTaskIdIsRefused() {
        assertThatThrownBy(() -> runner("../1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void installsOnceOnlyForExplicitMissingExitThenProbesAgain() throws Exception {
        var ops=new HashMap<String,TeamDefinition.Operation>();
        for (String name:List.of("probe","setup","verify"))
            ops.put(name,new TeamDefinition.Operation(List.of("implementation"),".",List.of(name),List.of()));
        var rules=Map.of("verify",new com.zipe.aiteam.review.ResourcePolicy.Preparation("probe",17,"setup"));
        var codes=new ArrayDeque<>(List.of(17,0,0,0,0,0,2,17));
        try (var runner=new SystemOperationRunner("42","implementation","test-",workspace,home,ops,
                op->policy,(unit,p,dir,argv,log,seconds)->{launched.add(argv);return codes.remove();},30,false,rules)) {
            for (String key:List.of("1","2","3","4")) {
                request(key.repeat(32),"verify","42",1);
                runner.pollOnce();
            }
            assertThat(launched.stream().map(List::getFirst)).containsExactly("probe","setup","probe","verify","probe","verify","probe","probe");
            assertThat(runner.receipts().getLast().reason()).contains("已嘗試補裝");
            assertThat(runner.receipts().stream().filter(r->r.reason()!=null)).hasSize(2);
        }
    }

    @Test void coldNodeWorkspaceAndIndependentCompilerWorkspace() throws Exception {
        assumeThat(System.getProperty("os.name").equals("Linux"));
        assumeThat(new java.io.File("/usr/bin/node").canExecute() || System.getenv("PATH").contains("node"));
        Path dep=Files.createDirectories(workspace.resolve("dep"));
        Files.writeString(dep.resolve("package.json"),"{\"name\":\"fixture\",\"version\":\"1.0.0\",\"main\":\"index.js\"}");
        Files.writeString(dep.resolve("index.js"),"module.exports=42");
        Files.writeString(workspace.resolve("package.json"),"{\"name\":\"web\",\"version\":\"1.0.0\",\"dependencies\":{\"fixture\":\"file:./dep\"}}");
        var env=new ProcessBuilder("npm","install","--offline","--package-lock-only","--ignore-scripts","--no-audit","--cache",".cache")
                .directory(workspace.toFile()).redirectErrorStream(true).redirectOutput(tmp.resolve("lock.log").toFile());
        assertThat(env.start().waitFor()).isZero();
        assertThat(workspace.resolve("node_modules/fixture")).doesNotExist();
        Files.writeString(workspace.resolve("Probe.java"),"public class Probe { public static void main(String[] a){System.out.println(42);} }");
        var commands=Map.of("check",List.of("node","-e","process.exit(require('fs').existsSync('node_modules/fixture')?0:17)"),
                "fetch",List.of("npm","ci","--offline","--ignore-scripts","--no-audit","--cache",".cache"),
                "test",List.of("node","-e","if(require('fixture')!==42)process.exit(1)"),
                "compiler",List.of("javac","-version"),"compile",List.of("javac","Probe.java"));
        var ops=new HashMap<String,TeamDefinition.Operation>();
        commands.forEach((name,args)->ops.put(name,new TeamDefinition.Operation(List.of("implementation"),".",args,List.of())));
        var rules=Map.of("test",new com.zipe.aiteam.review.ResourcePolicy.Preparation("check",17,"fetch"),
                "compile",new com.zipe.aiteam.review.ResourcePolicy.Preparation("compiler",17,"fetch"));
        try (var runner=new SystemOperationRunner("42","implementation","test-",workspace,home,ops,
                op->policy,(unit,p,dir,argv,log,seconds)->new ProcessBuilder(argv).directory(dir.toFile()).redirectErrorStream(true)
                    .redirectOutput(log.toFile()).start().waitFor(),30,false,rules)) {
            int count=0;
            for (String name:List.of("test","test","compile")) {
                request(Integer.toString(++count).repeat(32),name,"42",1);
                runner.pollOnce();
                assertThat(runner.receipts().getLast().exitCode()).isZero();
            }
            assertThat(workspace.resolve("Probe.class")).isRegularFile();
            assertThat(runner.receipts().stream().map(SystemOperationRunner.Receipt::operation))
                    .containsExactly("check","fetch","check","test","check","test","compiler","compile");
        }
    }
}
