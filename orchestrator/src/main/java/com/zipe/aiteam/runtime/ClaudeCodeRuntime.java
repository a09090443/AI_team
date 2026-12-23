package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Claude Code 的 AgentRuntime 實作。
 *
 * 所有旗標用法皆已於 Phase 0 實機驗證（13 項通過）：
 *   --append-system-prompt-file  附加而非取代系統提示
 *   --permission-mode dontAsk    headless 下不會卡在權限提示
 *   --json-schema                回傳已驗證的 structured_output
 *   --resume                     保有前一輪 context
 *   --output-format json         stdout 為乾淨 JSON（stderr 另外導向檔案）
 */
@Component
public class ClaudeCodeRuntime implements AgentRuntime {
    @Override public boolean permitsCommand(List<String> tools, List<String> argv) {
        if (tools == null || argv == null || argv.isEmpty()) return false;
        String command = String.join(" ", argv);
        return tools.stream().anyMatch(rule -> {
            if (rule.equals("Bash(" + command + ")")) return true;
            if (!rule.startsWith("Bash(") || !rule.endsWith(" *)")) return false;
            String prefix = rule.substring(5, rule.length() - 3);
            return command.startsWith(prefix + " ");
        });
    }

    private static final Logger log = LoggerFactory.getLogger(ClaudeCodeRuntime.class);

    private final AiTeamProperties props;
    private final ExecutionSandbox sandbox;
    private final ObjectMapper mapper = new ObjectMapper();

    public ClaudeCodeRuntime(AiTeamProperties props, ExecutionSandbox sandbox) {
        this.props = props;
        this.sandbox = sandbox;
    }

    @Override
    public String id() {
        return "claude-code";
    }

    /** --output-format json 只給最終結果；指令與結束碼要讀 Claude Code 寫在 ~/.claude/projects 的 session 紀錄。 */
    @Override
    public List<CommandRuns.CommandRun> commandRuns(RuntimeRequest req, RuntimeResult result, java.time.Instant startedAt) {
        if (result == null) return List.of();
        return CommandRuns.fromClaudeSession(Path.of(System.getProperty("user.home"), ".claude"), result.sessionId(), startedAt);
    }

    @Override
    public java.util.Optional<Path> sessionTranscript(Path home, String sessionId) {
        return CommandRuns.claudeTranscript(home.resolve(".claude"), sessionId);
    }

    /** claude 的 session 記錄、憑證更新與外掛快取都在這裡。 */
    @Override
    public List<Path> statePaths(Path home) {
        return List.of(home.resolve(".claude"), home.resolve(".claude.json"));
    }

    /** settings.json 可定義 hook、plugins 可塞進會被載入的程式碼，兩者釘回唯讀。 */
    @Override
    public List<Path> escalationPins(Path home) {
        return List.of(
                home.resolve(".claude/settings.json"),
                home.resolve(".claude/plugins"));
    }

    /**
     * 官方 permission-modes 文件「Protected paths」（依 2.1.282 核對、2.1.317 重新核對，換版要重新核對）：
     * dontAsk 下寫入這些路徑一律拒絕，allow 規則在安全檢查之後才評估，所以 --allowedTools 開放不了。
     * 只有 bypassPermissions 放行，但那會讓 --allowedTools 失效，不採用。
     */
    static final List<String> PROTECTED_WRITE_PATHS = List.of(
            ".git/", ".config/git/", ".vscode/", ".idea/", ".husky/", ".cargo/", ".devcontainer/", ".yarn/", ".mvn/",
            ".claude/",
            ".gitconfig", ".gitmodules",
            ".bashrc", ".bash_profile", ".bash_login", ".bash_aliases", ".bash_logout",
            ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zlogout", ".profile", ".envrc",
            ".npmrc", ".yarnrc", ".yarnrc.yml", ".pnp.cjs", ".pnp.loader.mjs", ".pnpmfile.cjs", "bunfig.toml", ".bunfig.toml",
            ".bazelrc", ".bazelversion", ".bazeliskrc",
            ".pre-commit-config.yaml", "lefthook.yml", "lefthook.yaml", ".lefthook.yml", ".lefthook.yaml",
            "gradle-wrapper.properties", "maven-wrapper.properties",
            ".devcontainer.json", ".ripgreprc", "pyrightconfig.json", ".mcp.json", ".claude.json");

    @Override
    public List<String> protectedWritePaths() {
        return PROTECTED_WRITE_PATHS;
    }

    /**
     * Claude Code 的 permission_denials 不帶拒絕理由，稽核只能寫「不可據此判定是哪層權限」，
     * 分流因此提議開放權限（#1021）。能確定是受保護路徑時補上 reason，
     * Diagnostics.toolFailures 與 ToolTrust 等所有讀者就會看到真正原因。
     */
    JsonNode annotateDenials(JsonNode denials) {
        if (denials == null || !denials.isArray()) return denials;
        for (JsonNode denial : denials) {
            if (!(denial instanceof com.fasterxml.jackson.databind.node.ObjectNode obj) || denial.hasNonNull("reason")) continue;
            String tool = denial.path("tool_name").asText("");
            String path = denial.path("tool_input").path("file_path").asText("");
            if (!Set.of("Edit", "Write", "MultiEdit", "NotebookEdit").contains(tool) || !isProtectedWrite(path)) continue;
            obj.put("reason", "寫入 Claude Code 受保護路徑（" + path + "）：自動模式（dontAsk）下一律拒絕，"
                    + "在角色工具清單加 allow 規則也開放不了；需真人在任務分支修改並提交，或把該檔移出需求");
        }
        return denials;
    }

    @Override
    public Set<Capability> capabilities() {
        return EnumSet.of(
                Capability.APPEND_SYSTEM_PROMPT,
                Capability.STRUCTURED_OUTPUT,
                Capability.SESSION_RESUME,
                Capability.MAX_TURNS,
                Capability.TOOL_PERMISSIONS,
                Capability.COST_REPORTING,
                Capability.MODEL_SELECTION);
    }

    @Override
    public RuntimeResult execute(RuntimeRequest req) throws RuntimeExecutionException {
        return execute(req, session -> {});
    }

    @Override
    public RuntimeResult execute(RuntimeRequest req, java.util.function.Consumer<String> sessionStarted)
            throws RuntimeExecutionException {
        // 安全邊界在 runtime 之外：這裡交出指令，由 ExecutionSandbox 決定它能碰什麼。
        // 加上時間戳避免與殘留的同名 unit 相撞（重做時 task+role 會重複）。
        String unit = props.unitPrefix() + req.taskId() + "-" + req.role()
                + "-" + java.util.UUID.randomUUID();
        List<String> cli = buildCommand(req);
        String session = req.resumeSessionId();
        if (session == null || session.isBlank()) {
            session = java.util.UUID.randomUUID().toString();
            cli.add("--session-id");
            cli.add(session);
        }
        List<String> cmd = sandbox.wrap(unit, req.sandboxPolicy(), req.workingDirectory(), cli);
        Path logDir = props.logsPath().resolve(req.taskId());
        Path stderrLog = logDir.resolve(req.role() + ".stderr.log");
        // stdout 也要落檔。失敗時把它塞進例外訊息會被截斷，
        // 而被截掉的往往正是 subtype 與 num_turns 這些說明「為什麼失敗」的欄位。
        Path stdoutLog = logDir.resolve(req.role() + ".stdout.json");

        Process process = null;
        try {
            Files.createDirectories(stderrLog.getParent());
            SessionCapture.preserve(stdoutLog);
            SessionCapture.preserve(stderrLog);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            // 不設 pb.directory()：那只會設到 systemd-run 自己身上。
            // 受限行程的 cwd 由 ExecutionSandbox 的 --working-directory 帶入。

            // stdout、stderr 分開落檔，完成或逾時都保留證據。
            pb.redirectError(ProcessBuilder.Redirect.appendTo(stderrLog.toFile()));
            // 即時保留 stdout，逾時也有部分事件可追查，且不會卡住 pipe。
            pb.redirectOutput(stdoutLog.toFile());

            // 訂閱帳號認證：不可設 ANTHROPIC_API_KEY，讓 claude 讀既有 OAuth 憑證。
            pb.environment().remove("ANTHROPIC_API_KEY");

            log.info("[{}] 執行 {} ：模型 {}，{} 個參數，逾時 {}",
                    req.taskId(), req.role(),
                    req.model() == null || req.model().isBlank() ? "(CLI 預設)" : req.model(),
                    cmd.size(), req.timeout());

            process = com.zipe.aiteam.sandbox.ArgumentListTooLong.start(pb);
            // 行程真的啟動後才回報 session。先回報的話，啟動前就失敗（例如參數過長）時，
            // checkpoint 會記下一個從未建立的 session，之後每次續跑都 --resume 到不存在的對話而失敗。
            sessionStarted.accept(session);

            // 提示從 stdin 送入，寫完即關閉讓 claude 開始處理。
            // 放在 argv 會受 Linux 單一參數 131072 位元組上限限制：#1016 分流節點的提示 131772 位元組，
            // systemd-run 直接以 Argument list too long 拒絕，任何重試都一樣失敗。
            // 已實測 Claude Code 2.1.252：441KB 提示經 systemd-run --pipe 由 stdin 送入可正常讀取。
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(req.prompt().getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }

            if (!process.waitFor(req.timeout().toSeconds(), TimeUnit.SECONDS)) {
                var cleanup = com.zipe.aiteam.sandbox.SandboxUnitCleanup.terminate(unit, process);
                throw new RuntimeTimedOut(id(), req.timeout(), stdoutLog, stderrLog, cleanup);
            }

            String stdout = Files.readString(stdoutLog, StandardCharsets.UTF_8);
            int exit = process.exitValue();
            QuotaExceeded.check(id(), stdout, stdoutLog.toString());
            ProviderAccessDenied.check(id(), stdout, stdoutLog.toString());
            ProviderRefusal.check(id(), stdout, stdoutLog.toString());

            if (exit != 0) {
                if (missingResumeSession(req, stdout, stderrLog)) {
                    // 要接續的對話不存在（從未建立或已被清除）。每一輪的提示都包含完整交接內容，
                    // 改開新對話不會遺失流程資訊；不處理的話，任務會永遠卡在同一個錯誤。
                    log.warn("[{}] 要接續的 Claude session {} 不存在，改以新對話重新執行", req.taskId(), req.resumeSessionId());
                    return execute(withoutResume(req), sessionStarted);
                }
                throw new RuntimeExecutionException(describeFailure(exit, stdout, stdoutLog));
            }
            return parse(stdout, stderrLog);

        } catch (RuntimeExecutionException e) {
            throw e;
        } catch (InterruptedException e) {
            var cleanup = com.zipe.aiteam.sandbox.SandboxUnitCleanup.terminate(unit, process);
            Thread.currentThread().interrupt();
            throw new RuntimeExecutionException("執行被中斷；sandbox 清理=" + cleanup.status() + "；unit=" + unit, e);
        } catch (Exception e) {
            var cleanup = com.zipe.aiteam.sandbox.SandboxUnitCleanup.terminate(unit, process);
            throw new RuntimeExecutionException("無法執行 Claude Code；stdout=" + stdoutLog
                    + "；stderr=" + stderrLog + "；sandbox 清理=" + cleanup.status(), e);
        }
    }

    static final String MISSING_SESSION = "No conversation found with session ID";

    /** 續跑時 CLI 明確回報找不到該對話；只認這個訊息，其他失敗照常回報。 */
    static boolean missingResumeSession(RuntimeRequest req, String stdout, Path stderrLog) {
        if (req.resumeSessionId() == null || req.resumeSessionId().isBlank()) return false;
        try {
            String stderr = Files.exists(stderrLog) ? Files.readString(stderrLog, StandardCharsets.UTF_8) : "";
            return (stderr + "\n" + stdout).contains(MISSING_SESSION);
        } catch (IOException e) {
            return false;
        }
    }

    static RuntimeRequest withoutResume(RuntimeRequest req) {
        return new RuntimeRequest(req.taskId(), req.role(), req.workingDirectory(), req.systemPromptFile(),
                req.prompt(), req.allowedTools(), req.jsonSchema(), null, req.maxTurns(), req.timeout(),
                req.sandboxPolicy(), req.model(), req.reasoningEffort());
    }

    /**
     * 以參數陣列建構指令，完全不經 shell。
     * 這消除的是 shell 注入；prompt 注入由權限模式與觸發者白名單處理。
     */
    private List<String> buildCommand(RuntimeRequest req) {
        List<String> cmd = new ArrayList<>();
        cmd.add(props.claudeBin().toString());
        // 提示不放 argv，由 execute 經 stdin 送入（見該處說明）。
        cmd.add("-p");

        cmd.add("--append-system-prompt-file");
        cmd.add(req.systemPromptFile().toString());

        cmd.add("--output-format");
        cmd.add("json");

        cmd.add("--permission-mode");
        cmd.add("dontAsk");

        if (req.allowedTools() != null && !req.allowedTools().isEmpty()) {
            if (java.util.Set.of("Read","Grep","Glob").containsAll(req.allowedTools())) {
                cmd.add("--tools");
                cmd.add(String.join(",",req.allowedTools()));
            }
            cmd.add("--allowedTools");
            cmd.add(String.join(",", req.allowedTools()));
        }

        cmd.add("--max-turns");
        cmd.add(String.valueOf(req.maxTurns()));

        // 空字串一定要整個略過旗標，不能傳空值 —— 實測傳無效模型名會直接結束碼 1。
        // 這是好事：打錯名稱會大聲失敗，不會安靜退回預設。
        if (req.model() != null && !req.model().isBlank()) {
            cmd.add("--model");
            cmd.add(req.model());
        }

        if (req.jsonSchema() != null && !req.jsonSchema().isBlank()) {
            cmd.add("--json-schema");
            cmd.add(req.jsonSchema());
        }
        if (req.resumeSessionId() != null && !req.resumeSessionId().isBlank()) {
            cmd.add("--resume");
            cmd.add(req.resumeSessionId());
        }
        return cmd;
    }

    /**
     * 把非零結束碼翻成人看得懂的原因。
     *
     * Claude Code 在回合數用盡時也是結束碼 1（`subtype: error_max_turns`），
     * 與真正的錯誤無法從結束碼區分。這兩者的處置完全不同：
     * 前者要調高上限或縮小任務，後者要看診斷紀錄。
     */
    String describeFailure(int exit, String stdout, Path stdoutLog) {
        String subtype = "";
        int turns = -1;
        String observed = "";
        try {
            JsonNode root = mapper.readTree(stdout);
            subtype = root.path("subtype").asText("");
            turns = root.path("num_turns").asInt(-1);
            observed = "供應商結果：" + Diagnostics.clip(root.path("result").asText(), 1200)
                    + "\n" + Diagnostics.clip(root.path("errors").toString(), 700)
                    + Diagnostics.toolFailures(annotateDenials(root.get("permission_denials")));
        } catch (Exception ignored) {
            // 連 JSON 都解不出來，退回原始輸出
        }

        if ("error_max_turns".equals(subtype)) {
            return "已確認：Claude Code 回報 error_max_turns，結束碼 " + exit
                 + "，已用回合數=" + (turns < 0 ? "未提供" : turns) + "。"
                 + "為何耗盡回合尚未確認；是否已 commit 必須另查 Git。"
                 + "\n完整輸出：" + stdoutLog + "\n原始錯誤／工具紀錄：" + observed;
        }
        if (!subtype.isBlank()) {
            return "Claude Code 結束碼 " + exit + "（subtype=" + subtype + "）。完整輸出：" + stdoutLog
                    + "\n原始錯誤／工具紀錄：" + observed;
        }
        return "Claude Code 結束碼 " + exit + "。完整輸出：" + stdoutLog
             + "；開頭：" + truncate(stdout, 500);
    }

    private RuntimeResult parse(String stdout, Path stderrLog) throws RuntimeExecutionException {
        try {
            JsonNode root = mapper.readTree(stdout);
            JsonNode structured = root.get("structured_output");
            Double cost = root.hasNonNull("total_cost_usd")
                    ? root.get("total_cost_usd").asDouble() : null;
            return new RuntimeResult(
                    root.path("session_id").asText(null),
                    root.path("result").asText(""),
                    structured,
                    cost,
                    root.path("is_error").asBoolean(false),
                    stderrLog,
                    modelsOf(root),
                    annotateDenials(root.get("permission_denials")), ModelUsage.claude(root));
        } catch (Exception e) {
            throw new RuntimeExecutionException(
                    "無法解析 Claude Code 的 JSON 輸出：" + truncate(stdout, 1500), e);
        }
    }

    /** 從 modelUsage 取出實際用過的模型名稱。 */
    private static String modelsOf(JsonNode root) {
        JsonNode usage = root.get("modelUsage");
        if (usage == null || !usage.isObject()) return "";
        List<String> names = new ArrayList<>();
        usage.fieldNames().forEachRemaining(names::add);
        return String.join(", ", names);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
