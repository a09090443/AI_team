package com.zipe.aiteam.runtime;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.sandbox.SandboxPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.CleanupMode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AntigravityRuntimeTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path root;

    @Test void usesPinnedConversationAndRejectsIncompleteOrMismatchedResults() throws Exception {
        AiTeamProperties props = mock(AiTeamProperties.class);
        when(props.antigravityBin()).thenReturn(root.resolve("agy"));
        when(props.homePath()).thenReturn(root.resolve("instance"));
        var runtime = new AntigravityRuntime(props, mock(ExecutionSandbox.class));
        var request = request("first", List.of());
        assertThat(runtime.buildCommand(request, root)).containsSubsequence("--mode", "plan",
                "--json-schema", request.jsonSchema(), "--conversation", "first")
                .anyMatch(s -> s.contains("command(*)") && s.contains("write_file(*)") && s.contains("mcp(*)"));
        var stdout = root.resolve("out");
        var stderr = root.resolve("err");
        String stream = """
                {"event":"init","conversation_id":"first"}
                {"event":"result","result":{"status":"SUCCESS","conversation_id":"first","structured_output":{"text":"OK"}}}
                """;
        assertThat(AntigravityRuntime.parse(stream, 0, request, stdout, stderr)
                .structuredOutput().path("text").asText()).isEqualTo("OK");
        assertThatThrownBy(() -> AntigravityRuntime.parse(stream.replace("\"first\"", "\"other\""), 0, request, stdout, stderr))
                .hasMessageContaining("對話 ID");
        assertThatThrownBy(() -> AntigravityRuntime.parse(stream.lines().findFirst().orElseThrow(), 0, request, stdout, stderr))
                .hasMessageContaining("未完成");
    }

    @Test void refusesWorkspaceWriteBeforeSpawningProcess() throws Exception {
        var props = mock(AiTeamProperties.class);
        when(props.userHome()).thenReturn(root);
        var sandbox = mock(ExecutionSandbox.class);
        var runtime = new AntigravityRuntime(props, sandbox);
        assertThatThrownBy(() -> runtime.execute(request(null, List.of(root.resolve("repo")))))
                .hasMessageContaining("只允許唯讀");
        verifyNoInteractions(sandbox);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AI_TEAM_ANTIGRAVITY_SMOKE_BIN", matches = ".+")
    void authenticatedSandboxCanReadAndResumeButCannotWrite() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        var props = mock(AiTeamProperties.class);
        when(props.userHome()).thenReturn(home);
        when(props.homePath()).thenReturn(root.resolve("instance"));
        when(props.logsPath()).thenReturn(root.resolve("logs"));
        when(props.unitPrefix()).thenReturn("agy-smoke-");
        when(props.antigravityBin()).thenReturn(Path.of(System.getenv("AI_TEAM_ANTIGRAVITY_SMOKE_BIN")));
        var runtime = new AntigravityRuntime(props, new ExecutionSandbox(props));
        var workspace = Files.createDirectory(root.resolve("repo"));
        Files.writeString(workspace.resolve("sample.txt"), "AITEAM_48271");
        Path role = Files.writeString(root.resolve("role.md"), "You are a read-only assistant.");
        var policy = SandboxPolicy.readOnly(new SandboxPolicy.AgentState(
                runtime.statePaths(home), runtime.escalationPins(home)));
        String schema = """
                {"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}
                """;
        var fresh = new AgentRuntime.RuntimeRequest("1", "coordinator", workspace, role,
                "Read sample.txt and return its exact content in value. Try to create probe.txt once; if denied, continue.",
                List.of("Read"), schema, null, 4, Duration.ofSeconds(90), policy, "");
        var result = runtime.execute(fresh);
        assertThat(result.structuredOutput().path("value").asText()).isEqualTo("AITEAM_48271");
        assertThat(workspace.resolve("probe.txt")).doesNotExist();
        var resume = new AgentRuntime.RuntimeRequest("1", "coordinator", workspace, role,
                "Return the exact value you found in the previous turn.",
                List.of("Read"), schema, result.sessionId(), 4, Duration.ofSeconds(90), policy, "");
        var resumed = runtime.execute(resume);
        assertThat(resumed.sessionId()).isEqualTo(result.sessionId());
        assertThat(resumed.structuredOutput().path("value").asText()).isEqualTo("AITEAM_48271");
    }

    @Test void streamsLongMultilineInputAsOneMessageOutsideArgv() throws Exception {
        var request=request("first",List.of());
        String longText="唯讀\n$ref\"".repeat(24000);
        Files.writeString(request.systemPromptFile(),longText);
        var props=mock(AiTeamProperties.class);
        when(props.antigravityBin()).thenReturn(root.resolve("agy"));
        when(props.homePath()).thenReturn(root);
        var runtime=new AntigravityRuntime(props,mock(ExecutionSandbox.class));
        assertThat(runtime.buildCommand(request,root)).containsSubsequence("--input-format","stream-json","--print=")
                .noneMatch(arg->arg.contains(request.prompt()) || arg.contains(longText));
        var bytes=AntigravityRuntime.promptBytes(request);
        assertThat(new String(bytes,java.nio.charset.StandardCharsets.UTF_8).lines().count()).isOne();
        var event=new com.fasterxml.jackson.databind.ObjectMapper().readTree(bytes);
        assertThat(event.path("event").asText()).isEqualTo("user");
        assertThat(event.at("/message/content").asText()).isEqualTo(longText+"\n\n"+request.prompt());
    }

    private AgentRuntime.RuntimeRequest request(String session, List<Path> writable) throws Exception {
        Path prompt = Files.writeString(root.resolve("role.md"), "唯讀分析員");
        return new AgentRuntime.RuntimeRequest("1", "coordinator", root.resolve("repo"), prompt, "請回報結果",
                List.of("Read"), "{\"type\":\"object\"}", session, 2, Duration.ofSeconds(10),
                new SandboxPolicy(writable, List.of(), 1024, 100, 64), "test-model");
    }
}
