package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import com.zipe.aiteam.workspace.WorkspaceManager;
import com.zipe.aiteam.publish.PullRequestPublisher.PullRequestState;

/**
 * 系統確認 PR 合併且基準分支包含經核准的內容後，才批次更新共用釘選。
 *
 * 實例配置的來源是 team-overlay（部署時疊到 teams/，兩邊不一致時 stage-teams.sh 會擋下部署），
 * 所以 overlay 與線上 teams 兩份一起改。為了不越權：
 * 只改這一個欄位（文字替換保留排版，替換後確認整份 JSON 只有這個值不同）、舊值要與任務快照相同、
 * 腳本路徑要相同、舊值在檔案中只出現一次；任何一項不符就整個不寫，交管理者處理。改前先備份。
 */
public final class PinnedConfigUpdater {
    public record Result(boolean written, String message, Path backup, Path overlay, Path definition) {
        Result(boolean written, String message) { this(written, message, null, null, null); }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private PinnedConfigUpdater() {}

    static String promote(TeamCatalog catalog, WorkspaceManager workspaces, Path home, FlowRun flow,
                          PullRequestState pr, String taskId) throws Exception {
        var base = catalog.snapshot();
        var project = base.definition().project();
        TeamCatalog.require(pr.merged() && pr.headSha() != null && pr.headSha().equals(flow.publishedHead)
                && pr.headSha().equals(flow.approvalHead) && flow.branch != null && flow.branch.equals(pr.headRef())
                && pr.baseRef() != null && pr.baseRef().equals(project.baseBranch()), "合併版本或目標與已核准發布版本不符");
        Path repo = Path.of(base.repository());
        TeamCatalog.require(workspaces.repositoryOrigin(repo).equals(flow.origin), "Git 來源已變更");
        String head = workspaces.fetchBaseHead(repo, project.baseBranch());
        var patched = base.definition();
        var pins = List.copyOf(flow.taskPins.values());
        for (var pin : pins) {
            ScriptPinChange.requireScope(flow, base, pin);
            workspaces.requireAncestor(taskId, pin.head(), pr.headSha());
            TeamCatalog.require(pin.actual().equals(ScriptPinChange.sha256(
                    workspaces.readCommittedText(taskId, pr.headSha(), pin.script(), 1_048_576)))
                    && pin.actual().equals(ScriptPinChange.sha256(
                    workspaces.readCommittedText(repo, head, pin.script(), 1_048_576))),
                    "發布或基準腳本不符 " + pin.operation() + "，基準 " + head);
            patched = TeamCatalog.withScriptPin(patched, pin.operation(), pin.actual());
        }
        String revision = TeamCatalog.revision(patched, base.repository(), base.assets());
        synchronized (catalog) {
            TeamCatalog.require(catalog.snapshot().revision().equals(base.revision()), "配置已變更");
            var result = update(catalog.definitionFile(), catalog.overlayDirectory(), home, pins);
            TeamCatalog.require(result.written(), result.message());
            try {
                catalog.reload(revision);
            } catch (Exception e) {
                rollback(result);
                throw e;
            }
            return result.message() + "基準 " + head + "，配置 " + revision;
        }
    }

    static Result update(Path definition, Path overlayDir, Path home, ScriptPinChange.Pending pending) {
        return update(definition, overlayDir, home, List.of(pending));
    }

    static Result update(Path definition, Path overlayDir, Path home, List<ScriptPinChange.Pending> pins) {
        if (definition == null || overlayDir == null || !Files.isRegularFile(overlayDir.resolve(definition.getFileName())))
            return new Result(false, "找不到已啟用的配置或 team-overlay，未更新共用配置。");
        Path overlay = overlayDir.resolve(definition.getFileName());
        List<Path> targets = List.of(overlay, definition);
        List<String> updated = new ArrayList<>();
        List<String> originals = new ArrayList<>();
        try {
            for (Path target : targets) {
                TeamCatalog.require(Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS), "配置必須是一般檔案");
                String content = Files.readString(target, StandardCharsets.UTF_8);
                originals.add(content);
                for (var pin : pins) content = replacePin(content, pin);
                updated.add(content);
            }
            TeamCatalog.require(originals.getFirst().equals(originals.getLast()), "兩份配置不一致");
        } catch (Exception e) {
            return new Result(false, "核對服務配置失敗，未更新。" + e.getMessage());
        }
        Path backup = home.resolve("config-backups").resolve("pin-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSSSSSSSS")));
        List<Path> written = new ArrayList<>();
        try {
            Files.createDirectories(backup.resolve("overlay"));
            Files.createDirectories(backup.resolve("teams"));
            Files.copy(overlay, backup.resolve("overlay").resolve(overlay.getFileName()), StandardCopyOption.COPY_ATTRIBUTES);
            Files.copy(definition, backup.resolve("teams").resolve(definition.getFileName()), StandardCopyOption.COPY_ATTRIBUTES);
            for (int i = 0; i < targets.size(); i++) {
                TeamCatalog.require(originals.get(i).equals(Files.readString(targets.get(i))), "配置檔在核對後已變動");
                replace(targets.get(i), updated.get(i));
                written.add(targets.get(i));
            }
        } catch (Exception e) {
            restore(backup, overlay, definition, written);
            return new Result(false, "寫入共用配置失敗，已嘗試還原。備份在 " + backup + "。" + e.getMessage());
        }
        return new Result(true, "已更新共用腳本 " + pins.stream().map(ScriptPinChange.Pending::operation).toList()
                + "，原檔備份在 " + backup + "。", backup, overlay, definition);
    }

    private static String replacePin(String text, ScriptPinChange.Pending pending) throws Exception {
        JsonNode tree = MAPPER.readTree(text);
        JsonNode op = tree.path("project").path("operations").path(pending.operation());
        TeamCatalog.require(op instanceof ObjectNode && pending.expected().equals(op.path("scriptSha256").asText(null)),
                "操作或舊版本不符，未套用 " + pending.operation() + " " + pending.actual());
        ObjectNode opNode = (ObjectNode) op;
        TeamDefinition.Operation operation = MAPPER.treeToValue(opNode, TeamDefinition.Operation.class);
        TeamCatalog.require(pending.script().equals(ScriptPinChange.script(pending.operation(), operation))
                && text.indexOf(pending.expected()) == text.lastIndexOf(pending.expected()), "腳本路徑不同或版本值不唯一");
        String replacement = text.replace(pending.expected(), pending.actual());
        JsonNode after = MAPPER.readTree(replacement);
        opNode.put("scriptSha256", pending.actual());
        TeamCatalog.require(tree.equals(after), "替換後不只改到這個欄位");
        return replacement;
    }

    private static void replace(Path target, String content) throws Exception {
        Path temp = target.resolveSibling("." + target.getFileName() + ".tmp-pin");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target)); }
        catch (UnsupportedOperationException windows) { /* 非 POSIX 檔案系統沿用預設權限 */ }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 還原已寫入的檔案；用於寫入或重新載入失敗。 */
    static void restore(Path backup, Path overlay, Path definition, List<Path> written) {
        for (Path target : written) {
            Path source = backup.resolve(target.equals(overlay) ? "overlay" : "teams").resolve(target.getFileName());
            try { Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES); }
            catch (Exception ignored) { /* 備份仍在，訊息會指出位置 */ }
        }
    }

    /** 重新載入失敗時把兩份檔案都還原。 */
    static void rollback(Result result) {
        if (result.written()) restore(result.backup(), result.overlay(), result.definition(), List.of(result.overlay(), result.definition()));
    }
}
