package com.zipe.aiteam.monitor;

import com.zipe.aiteam.flow.TeamDefinition;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 各 agent 的提示詞：
 * <ul>
 *   <li>凍結版：任務快照 assets 裡的角色提示與共用規則（任務開始當下的內容）；</li>
 *   <li>現行版：服務目前載入的配置 assets（同一路徑），用來看配置後來是否改過；</li>
 *   <li>實際送出：{@code AI_TEAM_HOME/flow-assets/<task>/<revision>/<node>-call-*}/ 下 DispatchInput 保存的檔案。</li>
 * </ul>
 * 只讀列舉得到的檔案（名稱白名單、不跟隨符號連結、必須落在 flow-assets 內），單檔最多 256 KB，顯示前一律遮蔽。
 */
public final class PromptFiles {
    static final int MAX_BYTES = 256 * 1024;
    static final int MAX_CALLS = 500;
    /** 不可以點開頭：排除 . 與 ..，也不列隱藏檔。 */
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_#-][A-Za-z0-9._#-]{0,159}");
    private static final Pattern CALL = Pattern.compile("^(.+)-call-[A-Za-z0-9_]+$");
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9_#-][A-Za-z0-9._#-]{0,159}\\.(md|json)");

    private PromptFiles() {}

    public record Call(String revision, String call, String node, String modifiedAt, List<String> files) {}
    public record RolePrompt(String role, String name, String runtime, String model, String path,
                             String frozen, String current, boolean changed) {}
    public record Frozen(String revision, List<RolePrompt> roles, RolePrompt shared) {}
    public record Content(String revision, String call, String file, String text, long bytes, boolean truncated) {}

    public static Frozen frozen(TeamDefinition.Snapshot snapshot, Map<String, String> currentAssets, List<String> secrets) {
        TeamDefinition definition = snapshot.definition();
        List<RolePrompt> roles = new ArrayList<>();
        definition.roles().forEach((id, role) -> roles.add(prompt(id, role.name(), role.runtime(), role.model(), role.prompt(),
                snapshot.assets(), currentAssets, secrets)));
        RolePrompt shared = definition.sharedInstructions() == null ? null
                : prompt("shared", "共用規則", null, null, definition.sharedInstructions(), snapshot.assets(), currentAssets, secrets);
        return new Frozen(snapshot.revision(), roles, shared);
    }

    private static RolePrompt prompt(String id, String name, String runtime, String model, String path,
                                     Map<String, String> frozenAssets, Map<String, String> currentAssets, List<String> secrets) {
        String frozen = path == null || frozenAssets == null ? null : frozenAssets.get(path);
        String current = path == null || currentAssets == null ? null : currentAssets.get(path);
        boolean changed = current != null && !Objects.equals(frozen, current);
        return new RolePrompt(id, name, runtime, model, path, Redaction.apply(frozen, secrets), Redaction.apply(current, secrets), changed);
    }

    /** 列出任務所有實際送出的呼叫（新到舊）。目錄不存在時回空清單。 */
    public static List<Call> calls(Path home, String taskId) throws IOException {
        Path root = taskRoot(home, taskId);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Call> calls = new ArrayList<>();
        try (Stream<Path> revisions = Files.list(root)) {
            for (Path revision : revisions.toList()) {
                if (!Files.isDirectory(revision, LinkOption.NOFOLLOW_LINKS) || !SAFE.matcher(name(revision)).matches()) continue;
                try (Stream<Path> dirs = Files.list(revision)) {
                    for (Path dir : dirs.toList()) {
                        Matcher m = CALL.matcher(name(dir));
                        if (!m.matches() || !SAFE.matcher(name(dir)).matches() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                        BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        calls.add(new Call(name(revision), name(dir), m.group(1), attrs.lastModifiedTime().toInstant().toString(), files(dir)));
                    }
                }
            }
        }
        calls.sort(Comparator.comparing(Call::modifiedAt).reversed().thenComparing(Call::call));
        return calls.size() > MAX_CALLS ? List.copyOf(calls.subList(0, MAX_CALLS)) : calls;
    }

    static boolean allowed(String revision,String call,String file) {
        return SAFE.matcher(revision).matches() && SAFE.matcher(call).matches()
                && CALL.matcher(call).matches() && FILE.matcher(file).matches();
    }

    static List<String> historyNames(String call) {
        var matcher=CALL.matcher(call);
        if (!matcher.matches() || !SAFE.matcher(call).matches()) throw new IllegalArgumentException("呼叫名稱不符");
        return List.of("input.json","prompt.md","system.md","schema.json",matcher.group(1)+"-handoff-reports.json");
    }

    /** 讀一個呼叫的檔案；revision／call／file 必須是 {@link #calls} 列得出來的組合。 */
    public static Content read(Path home, String taskId, String revision, String call, String file, List<String> secrets) throws IOException {
        if (!SAFE.matcher(revision).matches() || !SAFE.matcher(call).matches() || !CALL.matcher(call).matches() || !FILE.matcher(file).matches())
            throw new IllegalArgumentException("不允許的檔案名稱");
        Path root = taskRoot(home, taskId);
        Path dir = root.resolve(revision).resolve(call);
        Path target = dir.resolve(file).normalize();
        if (!target.startsWith(root) || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(dir.getParent(),LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !files(dir).contains(file))
            throw new NoSuchFileException(file);
        if (!target.toRealPath().startsWith(root.toRealPath())) throw new NoSuchFileException(file);
        long size = Files.size(target);
        byte[] bytes;
        try (InputStream in = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) { bytes = in.readNBytes(MAX_BYTES); }
        String text = new String(bytes, StandardCharsets.UTF_8);
        return new Content(revision, call, file, Redaction.apply(text, secrets), size, size > MAX_BYTES);
    }

    private static List<String> files(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList())
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && FILE.matcher(name(file)).matches()) names.add(name(file));
        }
        Collections.sort(names);
        return names;
    }

    private static Path taskRoot(Path home, String taskId) {
        if (taskId == null || !taskId.matches("[0-9]{1,12}")) throw new IllegalArgumentException("任務編號格式錯誤");
        return home.resolve("flow-assets").resolve(taskId).toAbsolutePath().normalize();
    }

    private static String name(Path path) { return path.getFileName().toString(); }
}
