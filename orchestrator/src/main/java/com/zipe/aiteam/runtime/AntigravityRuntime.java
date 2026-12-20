package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.sandbox.ArgumentListTooLong;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.sandbox.SandboxPolicy;
import com.zipe.aiteam.sandbox.SandboxUnitCleanup;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Antigravity 的本機唯讀 headless 呼叫。權限由 CLI 政策和外層 systemd 同時限制。 */
@Component
public class AntigravityRuntime implements AgentRuntime {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> READ_TOOLS = Set.of("Read", "Grep", "Glob");
    private final AiTeamProperties props;
    private final ExecutionSandbox sandbox;

    public AntigravityRuntime(AiTeamProperties props, ExecutionSandbox sandbox) {
        this.props = props;
        this.sandbox = sandbox;
    }

    @Override public String id() { return "antigravity"; }

    @Override public Set<Capability> capabilities() {
        return Set.of(Capability.STRUCTURED_OUTPUT, Capability.MODEL_SELECTION, Capability.SESSION_RESUME);
    }

    @Override public List<Path> statePaths(Path home) {
        return List.of(home.resolve(".gemini/antigravity-cli"), home.resolve(".gemini/config/projects"));
    }

    @Override public List<Path> escalationPins(Path home) {
        Path state = statePaths(home).getFirst();
        return List.of(state.resolve("settings.json"), state.resolve("mcp_config.json"),
                state.resolve("plugins"), state.resolve("agents"), state.resolve("skills"),
                state.resolve("hooks"), state.resolve("extensions"));
    }

    @Override public RuntimeResult execute(RuntimeRequest request) throws RuntimeExecutionException {
        return execute(request, ignored -> {});
    }

    @Override public RuntimeResult execute(RuntimeRequest request, Consumer<String> sessionStarted)
            throws RuntimeExecutionException {
        Path home = props.userHome();
        SandboxPolicy policy = checkedPolicy(request, home);
        Path directory = props.logsPath().resolve(request.taskId());
        Path stdout = directory.resolve(request.role() + ".antigravity.jsonl");
        Path stderr = directory.resolve(request.role() + ".antigravity.stderr.log");
        String unit = props.unitPrefix() + request.taskId() + "-" + request.role() + "-agy-" + UUID.randomUUID();
        Process process = null;
        try {
            Files.createDirectories(directory);
            SessionCapture.preserve(stdout);
            SessionCapture.preserve(stderr);
            List<String> command = new ArrayList<>(sandbox.wrap(unit, policy, request.workingDirectory(), buildCommand(request, home)));
            // 保留提示與 JSON Schema 中的 $ref 等字面內容，交給 agy 而非 systemd 展開。
            command.add(command.indexOf("--"), "--expand-environment=no");
            process = ArgumentListTooLong.start(new ProcessBuilder(command)
                    .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()));
            // systemd-run --pipe 轉送完整輸入。背景寫入讓未讀取 stdin 的 CLI 也受原逾時限制。
            var stdin = process.getOutputStream();
            var input = new java.util.concurrent.FutureTask<Void>(() -> {
                try (stdin) {
                    stdin.write(promptBytes(request));
                }
                return null;
            });
            Thread.startVirtualThread(input);
            if (!SessionCapture.await(process, request.timeout(), stdout, sessionStarted, AntigravityRuntime::sessionOf)) {
                throw new RuntimeTimedOut(id(), request.timeout(), stdout, stderr,
                        SandboxUnitCleanup.terminate(unit, process));
            }
            var result = parse(Files.readString(stdout), process.exitValue(), request, stdout, stderr);
            input.get(5, java.util.concurrent.TimeUnit.SECONDS);
            return result;
        } catch (RuntimeExecutionException e) {
            throw e;
        } catch (InterruptedException e) {
            var cleanup = SandboxUnitCleanup.terminate(unit, process);
            Thread.currentThread().interrupt();
            throw new RuntimeExecutionException("Antigravity 執行被中斷；sandbox 清理=" + cleanup.status(), e);
        } catch (Exception e) {
            var cleanup = SandboxUnitCleanup.terminate(unit, process);
            throw new RuntimeExecutionException("無法執行 Antigravity；stdout=" + stdout + "；stderr=" + stderr
                    + "；sandbox 清理=" + cleanup.status(), e);
        }
    }

    /** 舊快照、候選角色或直接呼叫同樣不能放寬為可寫政策。 */
    SandboxPolicy checkedPolicy(RuntimeRequest request, Path home) throws RuntimeExecutionException {
        SandboxPolicy requested = request.sandboxPolicy();
        List<Path> states = statePaths(home.toAbsolutePath().normalize());
        if (!READ_TOOLS.containsAll(request.allowedTools()) || request.allowedTools().isEmpty()
                || requested.localTestNetwork()
                || requested.writablePaths().stream().map(p -> p.toAbsolutePath().normalize()).anyMatch(p -> !states.contains(p))) {
            throw new RuntimeExecutionException("antigravity 只允許唯讀工具和專屬 CLI 狀態目錄");
        }
        try {
            Path workspace = request.workingDirectory().toRealPath();
            for (Path state : states) {
                if (!state.toRealPath().equals(state)) {
                    throw new RuntimeExecutionException("Antigravity 狀態目錄不可指向其他位置");
                }
                if (workspace.startsWith(state) || state.startsWith(workspace)) {
                    throw new RuntimeExecutionException("Antigravity 工作目錄不可與 CLI 狀態目錄重疊");
                }
            }
        } catch (IOException e) {
            throw new RuntimeExecutionException("Antigravity 狀態目錄尚未就緒，請先完成 agy 登入並依安裝文件備妥專案索引目錄", e);
        }
        var pins = new HashSet<>(requested.readOnlyPins());
        pins.addAll(escalationPins(home));
        return new SandboxPolicy(requested.writablePaths(), List.copyOf(pins),
                requested.memoryMaxMb(), requested.cpuQuotaPct(), requested.tasksMax());
    }

    List<String> buildCommand(RuntimeRequest request, Path home) throws IOException {
        String settings = JSON.writeValueAsString(java.util.Map.of("permissions", java.util.Map.of(
                "deny", List.of("write_file(*)", "command(*)", "unsandboxed(*)", "mcp(*)",
                        "read_url(*)", "execute_url(*)", "download_url(*)",
                        "read_file(" + home.resolve(".gemini") + ")", "read_file(" + home.resolve(".ssh") + ")",
                        "read_file(" + home.resolve(".aws") + ")", "read_file(" + home.resolve(".claude") + ")",
                        "read_file(" + home.resolve(".codex") + ")", "read_file(" + home.resolve(".local/share/opencode") + ")",
                        "read_file(" + props.homePath().resolve("env.sh") + ")",
                        "read_file(" + props.homePath().resolve("team.env") + ")",
                        "read_file(" + props.homePath().resolve("ai-team.db") + ")"))));
        var args = new ArrayList<>(List.of(props.antigravityBin().toString(),
                "--mode", "plan", "--disable-slash-commands", "--settings", settings,
                "--output-format", "stream-json"));
        if (request.model() != null && !request.model().isBlank()) args.addAll(List.of("--model", request.model()));
        if (request.jsonSchema() != null && !request.jsonSchema().isBlank()) {
            args.addAll(List.of("--json-schema", request.jsonSchema()));
        }
        if (request.resumeSessionId() != null && !request.resumeSessionId().isBlank()) {
            args.addAll(List.of("--conversation", request.resumeSessionId()));
        }
        args.addAll(List.of("--input-format","stream-json","--print="));
        return args;
    }

    static byte[] promptBytes(RuntimeRequest request) throws IOException {
        String content=Files.readString(request.systemPromptFile()) + "\n\n" + request.prompt();
        var message=java.util.Map.of("event","user","message",java.util.Map.of("role","user","content",content));
        return (JSON.writeValueAsString(message)+"\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Only schema-owned paths from failed steps. Never return model data, infer success or repair a draft. */
    public static List<String> contractIssues(Path log,String schema) {
        if (log==null || schema==null || !log.getFileName().toString().endsWith(".antigravity.jsonl")
                || !Files.isRegularFile(log,java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
        var missing=new ArrayList<String>();
        try {
            if (Files.size(log)>16*1024*1024) return List.of();
            var contract=JSON.readTree(schema);
            String candidate=null;
            try (var lines=Files.newBufferedReader(log)) {
                String line;
                while ((line=lines.readLine())!=null && missing.size()<48) {
                    var step=JSON.readTree(line).path("step_update");
                    var type=step.path("step_type").asText();
                    if ("agent_response".equals(type) && "DONE".equals(step.path("state").asText()))
                        candidate=step.path("text_delta").asText();
                    if ("finish".equals(type)) {
                        if ("ERROR".equals(step.path("state").asText()) && candidate!=null) {
                            var fields=new java.util.TreeSet<String>();
                            try { locateIssues(contract,JSON.readTree(candidate),"$",fields,0); }
                            catch (IOException ignored) { /* Partial or non-JSON response. */ }
                            missing.addAll(fields);
                        }
                        candidate=null;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) { /* Diagnostics cannot override the original result. */ }
        return List.copyOf(missing);
    }

    private static void locateIssues(JsonNode spec,JsonNode value,String path,Set<String> out,int depth) {
        if (depth>24 || out.size()>=16 || value==null) return;
        if (value.isTextual()) {
            String text=value.textValue();
            int length=text.codePointCount(0,text.length());
            int max=spec.path("maxLength").asInt(Integer.MAX_VALUE);
            int min=spec.path("minLength").asInt(0);
            if (length>max) out.add(path+" maxLength:"+max);
            if (length<min) out.add(path+" minLength:"+min);
            return;
        }
        if (!value.isContainerNode()) return;
        // DraftRevision wraps one full shape with scalar KEEP / null alternatives.
        if (spec.has("anyOf")) {
            var shapes=new ArrayList<JsonNode>();
            for (var choice:spec.path("anyOf"))
                if (choice.has("properties") || choice.has("items") || choice.has("anyOf")) shapes.add(choice);
            if (shapes.size()==1) {
                locateIssues(shapes.getFirst(),value,path,out,depth+1);
                return;
            }
            // Only diagnose disjoint single-key objects. Never echo a key supplied by the model.
            if (!value.isObject() || shapes.isEmpty() || shapes.size()>8) return;
            var keys=new java.util.TreeSet<String>();
            for (var shape:shapes) {
                String key=shape.at("/required/0").asText("");
                if (shape.path("required").size()!=1 || shape.path("properties").size()!=1
                        || !key.matches("[A-Za-z_][A-Za-z_0-9]{0,63}") || !shape.path("properties").has(key)
                        || shape.path("additionalProperties").asBoolean(true) || !keys.add(key)) return;
            }
            if (value.size()!=1 || !keys.contains(value.fieldNames().next())) {
                out.add(path+" anyOf:"+String.join("|",keys));
                return;
            }
            for (var shape:shapes)
                if (value.has(shape.at("/required/0").asText())) locateIssues(shape,value,path,out,depth+1);
            return;
        }
        if (value.isArray()) {
            for (var item:value) locateIssues(spec.path("items"),item,path+"[]",out,depth+1);
            return;
        }
        for (var key:spec.path("required"))
            if (out.size()<16 && !value.has(key.asText()) && key.asText().matches("[A-Za-z_][A-Za-z_0-9]{0,63}"))
                out.add(path+"."+key.asText());
        for (var field:spec.path("properties").properties())
            if (value.has(field.getKey()) && field.getKey().matches("[A-Za-z_][A-Za-z_0-9]{0,63}"))
                locateIssues(field.getValue(),value.get(field.getKey()),path+"."+field.getKey(),out,depth+1);
    }

    static String sessionOf(JsonNode event) {
        return "init".equals(event.path("event").asText()) ? event.path("conversation_id").asText("") : "";
    }

    static RuntimeResult parse(String output, int exit, RuntimeRequest request, Path stdout, Path stderr)
            throws RuntimeExecutionException, IOException {
        JsonNode result = null;
        String session = "";
        for (String line : output.lines().filter(s -> !s.isBlank()).toList()) {
            JsonNode event = JSON.readTree(line);
            if (event == null || !event.isObject()) throw new IOException("Antigravity 事件不是 JSON 物件");
            if ("init".equals(event.path("event").asText())) session = sessionOf(event);
            if ("result".equals(event.path("event").asText())) {
                if (result != null) throw new IOException("Antigravity 回傳重複的終止事件");
                result = event.path("result");
            }
        }
        if (exit != 0 || result == null || !"SUCCESS".equals(result.path("status").asText())) {
            if (result != null && QuotaExceeded.explicit(result.path("error").asText(""))) {
                throw new QuotaExceeded("Antigravity 回報額度耗盡；stdout=" + stdout);
            }
            throw new RuntimeExecutionException("Antigravity 未完成（結束碼 " + exit + "）；stdout=" + stdout
                    + "；stderr=" + stderr + "。若提示認證失敗，請先執行 agy login --status。");
        }
        String resultId = result.path("conversation_id").asText("");
        if (resultId.isBlank() || (!session.isBlank() && !session.equals(resultId))
                || (request.resumeSessionId() != null && !request.resumeSessionId().isBlank()
                    && !request.resumeSessionId().equals(resultId))) {
            throw new RuntimeExecutionException("Antigravity 對話 ID 缺漏或不一致；stdout=" + stdout);
        }
        JsonNode structured = result.get("structured_output");
        if (request.jsonSchema() != null && !request.jsonSchema().isBlank()
                && (structured == null || !structured.isObject())) {
            throw new RuntimeExecutionException("Antigravity 未回傳結構化物件；stdout=" + stdout);
        }
        return new RuntimeResult(resultId, result.path("response").asText(""), structured, null,
                false, stdout, null, null);
    }
}
