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

/**
 * 負責人核准新版釘選腳本後，把同一個 scriptSha256 寫回服務配置，讓之後的新任務也使用新版。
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

    static Result update(Path definition, Path overlayDir, Path home, ScriptPinChange.Pending pending) {
        String where = "project.operations." + pending.operation() + ".scriptSha256";
        String manual = "請管理者把服務配置的 " + where + " 改成 " + pending.actual() + "（team-overlay 與線上 teams 都要改），否則之後的新任務仍會停在這裡。";
        if (definition == null) return new Result(false, "服務未啟用配置檔，未更新服務配置。" + manual);
        Path overlay = overlayDir == null ? null : overlayDir.resolve(definition.getFileName().toString());
        if (overlay == null || !Files.isRegularFile(overlay))
            return new Result(false, "啟用中的配置不在 team-overlay（只改線上 teams 會在下次部署被覆蓋），未更新服務配置。" + manual);
        List<Path> targets = List.of(overlay, definition);
        List<String> updated = new ArrayList<>();
        try {
            for (Path target : targets) {
                String problem = problem(target, pending);
                if (problem != null) return new Result(false, target.getFileName() + "：" + problem + "，未更新服務配置。" + manual);
                updated.add(Files.readString(target, StandardCharsets.UTF_8).replace(pending.expected(), pending.actual()));
            }
        } catch (Exception e) {
            return new Result(false, "讀取服務配置失敗，未更新：" + e.getMessage() + "。" + manual);
        }
        Path backup = home.resolve("config-backups").resolve("pin-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        List<Path> written = new ArrayList<>();
        try {
            Files.createDirectories(backup.resolve("overlay"));
            Files.createDirectories(backup.resolve("teams"));
            Files.copy(overlay, backup.resolve("overlay").resolve(overlay.getFileName()), StandardCopyOption.COPY_ATTRIBUTES);
            Files.copy(definition, backup.resolve("teams").resolve(definition.getFileName()), StandardCopyOption.COPY_ATTRIBUTES);
            for (int i = 0; i < targets.size(); i++) {
                replace(targets.get(i), updated.get(i));
                written.add(targets.get(i));
            }
        } catch (Exception e) {
            restore(backup, overlay, definition, written);
            return new Result(false, "寫入服務配置失敗，已還原：" + e.getMessage() + "。" + manual);
        }
        return new Result(true, "已更新服務配置的 " + where + "（team-overlay 與線上 teams），原檔備份在 " + backup + "。", backup, overlay, definition);
    }

    /** 寫入條件不符的原因；可以寫入時回 null。 */
    static String problem(Path file, ScriptPinChange.Pending pending) throws Exception {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        JsonNode tree = MAPPER.readTree(text);
        JsonNode op = tree.path("project").path("operations").path(pending.operation());
        if (!(op instanceof ObjectNode opNode)) return "沒有操作 " + pending.operation();
        if (!pending.expected().equals(opNode.path("scriptSha256").asText(null))) return "記錄的版本已不是任務核准前的版本";
        TeamDefinition.Operation operation = MAPPER.treeToValue(opNode, TeamDefinition.Operation.class);
        if (!pending.script().equals(ScriptPinChange.script(pending.operation(), operation))) return "操作的腳本路徑不同";
        int count = 0;
        for (int at = text.indexOf(pending.expected()); at >= 0; at = text.indexOf(pending.expected(), at + 1)) count++;
        if (count != 1) return "舊版本值出現 " + count + " 次，無法安全替換";
        JsonNode after = MAPPER.readTree(text.replace(pending.expected(), pending.actual()));
        opNode.put("scriptSha256", pending.actual());
        if (!tree.equals(after)) return "替換後不只改到這個欄位";
        return null;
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
