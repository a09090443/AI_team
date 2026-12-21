package com.zipe.aiteam.experience;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.AgentRuntime;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** 工具事件只證明讀取，不推定採用。只收本次呼叫可歸屬的成功事件。 */
final class SkillReads {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path cwd;
    private final Map<Path,String> paths = new HashMap<>();
    private final Map<String,String> pending = new HashMap<>();
    private final Map<String,String> bodies;
    private final Instant started;
    final Set<String> read = new LinkedHashSet<>();

    SkillReads(Path cwd, String directory, Map<String,String> offered, Instant started) {
        this.cwd = cwd.toAbsolutePath().normalize();
        this.bodies = offered;
        this.started = started;
        offered.keySet().forEach(name -> paths.put(this.cwd.resolve(directory).resolve(name).resolve("SKILL.md"), name));
    }

    SkillReads(Path cwd, Map<String,String> sources, Instant started) {
        this.cwd = cwd.toAbsolutePath().normalize();
        this.bodies = sources;
        this.started = started;
        sources.keySet().forEach(path -> paths.put(this.cwd.resolve(path),path));
    }

    void collect(AgentRuntime runtime, RuntimeRequest request, String session, AiTeamProperties props) throws Exception {
        String id = runtime.id();
        Path log = switch (id) {
            case "claude-code" -> runtime.sessionTranscript(props.userHome(), session).orElse(null);
            case "codex", "opencode", "antigravity" -> props.logsPath().resolve(request.taskId())
                    .resolve(request.role() + "." + id + ".jsonl");
            default -> null;
        };
        if (log == null || !Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)
                || Files.getLastModifiedTime(log).toMillis() < started.toEpochMilli()
                || Files.size(log) > 16 * 1024 * 1024) return;
        try (var lines = Files.lines(log)) {
            lines.forEach(line -> event(id, line));
        }
    }

    private void record(String path) {
        String name = paths.get(cwd.resolve(path).normalize());
        if (name != null) read.add(name);
    }

    void event(String id, String line) {
        try {
            var e = JSON.readTree(line);
            switch (id) {
                case "claude-code" -> {
                    if (Instant.parse(e.path("timestamp").asText()).isBefore(started)) return;
                    for (var block : e.path("message").path("content")) {
                        String type = block.path("type").asText();
                        if (type.equals("tool_use") && block.path("name").asText().equals("Read")
                                && !block.path("id").asText().isBlank())
                            pending.put(block.path("id").asText(),block.at("/input/file_path").asText());
                        if (type.equals("tool_result")) {
                            String path = pending.remove(block.path("tool_use_id").asText());
                            if (path != null && !block.path("is_error").asBoolean() && block.hasNonNull("content")) record(path);
                        }
                    }
                }
                case "antigravity" -> {
                    var step = e.path("step_update");
                    if ("step_update".equals(e.path("event").asText()) && "DONE".equals(step.path("state").asText())
                            && "read_file".equals(step.path("tool_name").asText()) && !step.path("tool_info").hasNonNull("error"))
                        record(step.at("/tool_info/parameters/Path").asText());
                }
                case "opencode" -> {
                    if ("tool_use".equals(e.path("type").asText()) && "read".equals(e.at("/part/tool").asText())
                            && "completed".equals(e.at("/part/state/status").asText()))
                        record(e.at("/part/state/input/filePath").asText());
                }
                case "codex" -> {
                    JsonNode item = e.path("item");
                    if (!"item.completed".equals(e.path("type").asText())
                            || !"command_execution".equals(item.path("type").asText())
                            || !"completed".equals(item.path("status").asText()) || item.path("exit_code").asInt(-1)!=0) return;
                    String command = item.path("command").asText(), output = item.path("aggregated_output").asText();
                    paths.forEach((path,name) -> {
                        String text = bodies.get(name);
                        if (text.isBlank() || !output.contains(text)) return;
                        String file = "(?:" + Pattern.quote(path.toString()) + "|(?:[.]/)?"
                                + Pattern.quote(cwd.relativize(path).toString().replace(java.io.File.separatorChar, '/')) + ")";
                        if (Pattern.compile("(?:^|[\\s'\"])" + file + "(?=$|[\\s'\";|&])")
                                .matcher(command).find()) read.add(name);
                    });
                }
            }
        } catch (Exception ignored) {
            // 格式不明或缺少本輪時間戳記不算證據。
        }
    }
}
