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
