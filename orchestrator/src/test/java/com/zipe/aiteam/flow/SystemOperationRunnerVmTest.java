package com.zipe.aiteam.flow;

import com.zipe.aiteam.sandbox.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** Linux 實測：系統代跑用的 systemd 包裝只開操作 writes，且能綁 localhost（Codex 內層沙箱做不到的部分）。 */
@EnabledIfEnvironmentVariable(named = "AI_TEAM_SYSTEM_OP_SMOKE", matches = "true")
class SystemOperationRunnerVmTest {
    Path tmp;
    final SystemOperationRunner.Launcher launcher = SystemOperationRunner.systemd(new ExecutionSandbox(null));

    @BeforeEach void init() throws Exception {
        Path root = Path.of("target/system-op-smoke").toAbsolutePath();
        Files.createDirectories(root);
        tmp = Files.createTempDirectory(root, "run-");
        Files.createDirectories(tmp.resolve("out"));
    }
    SandboxPolicy onlyOut() { return new SandboxPolicy(List.of(tmp.resolve("out")), List.of(), 256, 100, 64); }
    int run(String script) throws Exception {
        return launcher.run("ai-team-smoke-0-op-" + UUID.randomUUID(), onlyOut(), tmp, List.of("sh", "-c", script),
                tmp.resolve("log-" + UUID.randomUUID() + ".txt"), 30);
    }

    @Test void realClientWaitsPastOfflineThresholdForOneSystemdReceipt() throws Exception {
        Path workspace = Files.createDirectory(tmp.resolve("task-42"));
        assertThat(new ProcessBuilder("git", "init", "-q").directory(workspace.toFile()).start().waitFor()).isZero();
        var operation = new TeamDefinition.Operation(List.of("implementation"), ".",
                List.of("sh", "-c", "sleep 34; echo finished"), List.of());
        try (var runner = SystemOperationRunner.start("42", "implementation", "ai-team-smoke-", workspace, tmp,
                Map.of("slow", operation), op -> onlyOut(), launcher, 60)) {
            Process client = new ProcessBuilder(SystemOperationRunner.clientCommand(tmp, "slow"))
                    .directory(workspace.toFile()).redirectErrorStream(true).start();
            try {
                assertThat(client.waitFor(80, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                String output = new String(client.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertThat(client.exitValue()).as(output).isZero();
                assertThat(output).contains("finished", "SUCCEEDED").doesNotContain("RUNNER_OFFLINE");
                assertThat(runner.receipts()).extracting(SystemOperationRunner.Receipt::exitCode).containsExactly(0);
            } finally { client.destroyForcibly(); }
        }
    }

    @Test void isolatedBuildAllowsTransientOutputsButRejectsSourceDrift() throws Exception {
        Path repo = Files.createDirectory(tmp.resolve("task-43"));
        assertThat(new ProcessBuilder("git", "init", "-q").directory(repo.toFile()).start().waitFor()).isZero();
        Path module = Files.createDirectory(repo.resolve("module"));
        Files.writeString(repo.resolve(".gitignore"), "generated.tmp\n");
        Files.writeString(module.resolve("source"), "original");
        assertThat(new ProcessBuilder("git", "add", "module/source").directory(repo.toFile()).start().waitFor()).isZero();
        Files.writeString(module.resolve("source"), "dirty");
        Files.writeString(module.resolve("untracked"), "new");
        Files.writeString(module.resolve(".env"), "fixture");
        Path output = Files.createDirectory(module.resolve("out"));
        var policy = new SandboxPolicy(List.of(output, tmp.resolve("out")), List.of(repo.resolve(".git")), 256, 100, 64);
        List<String> scripts = List.of(
                "grep -q dirty source && grep -q new untracked && test ! -e ../.git && test ! -e .env && rmdir out && mkdir out && touch out/result generated.tmp"
                        + " && touch " + tmp.resolve("out/cache") + " && ! touch " + output.resolve("escaped"),
                "echo changed > source", "rm source", "touch new-source", "exit 7", "echo changed > untracked", "chmod +x source");
        int i = 0;
        for (String script : scripts) {
            var op = new TeamDefinition.Operation(List.of("implementation"), "module",
                    List.of("sh", "-c", script), List.of("module/out"), null, null, true);
            String id = String.format("%032d", ++i);
            try (var runner = new SystemOperationRunner("43", "implementation", "ai-team-smoke-", repo, tmp,
                    Map.of("build", op), ignored -> policy, launcher, 30, false)) {
                Files.writeString(repo.resolve(SystemOperationRunner.QUEUE).resolve(id + ".request.json"),
                        "{\"id\":\"" + id + "\",\"task\":\"43\",\"operation\":\"build\"}");
                runner.pollOnce();
                String log = Files.readString(tmp.resolve("system-operations/43/" + id + ".log"));
                assertThat(runner.receipts().getFirst().exitCode()).as(log).isEqualTo(List.of(0, 125, 125, 125, 7, 125, 125).get(i - 1));
                assertThat(log).contains("preflight passed");
            }
        }
        assertThat(tmp.resolve("out/cache")).exists();
        assertThat(output).isEmptyDirectory();
        assertThat(module.resolve("generated.tmp")).doesNotExist();
        assertThat(Files.readString(module.resolve("source"))).isEqualTo("dirty");
    }

    @Test void isolatedPreflightRefusesAWritableOriginalBeforeStartingTheTool() throws Exception {
        Path log = tmp.resolve("preflight.log");
        int exit = launcher.run("ai-team-smoke-0-op-" + UUID.randomUUID(), onlyOut(), tmp.resolve("out"),
                List.of("python3", "-I", "-B", Path.of("target/classes/system-operations/isolated-build.py")
                        .toAbsolutePath().toString(), tmp.resolve("out").toString(), "[]", "touch", "started"), log, 30);
        assertThat(exit).isNotZero();
        assertThat(Files.readString(log)).contains("original workspace must be mounted read-only");
        assertThat(tmp.resolve("out/started")).doesNotExist();
    }

    @Test void declaredWritesAreWritable() throws Exception {
        assertThat(run("echo hi > out/x.txt")).isZero();
        assertThat(Files.readString(tmp.resolve("out/x.txt"))).contains("hi");
    }
    @Test void writesOutsideTheOperationAreDenied() throws Exception {
        assertThat(run("echo x > other.txt")).isNotZero();
        assertThat(tmp.resolve("other.txt")).doesNotExist();
    }
    @Test void localhostSocketsWork() throws Exception {
        assertThat(run("python3 -c \"import socket;s=socket.socket();s.bind(('127.0.0.1',0));s.listen(1);print('bound')\"")).isZero();
    }
    @Test void timeoutStopsTheUnit() throws Exception {
        Path log = tmp.resolve("timeout.txt");
        int exit = launcher.run("ai-team-smoke-0-op-" + UUID.randomUUID(), onlyOut(), tmp, List.of("sleep", "60"), log, 2);
        assertThat(exit).isNotZero();
    }
}
