package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Codex 模型串流停滯的偵測（2026-12-05，dynamic-api deploy 節點）。
 *
 * 現象：session 紀錄最後一筆是 reasoning，之後沒有 function call、訊息或錯誤事件，CLI 閒置到 30 分鐘逾時；
 * 接回同一 session 也可能再停一次。內建 openai provider 的串流閒置逾時 300 秒、串流重試 5 次寫死
 * （model_providers.openai 只接受 model_catalog_url），停住時 CLI 自己要約 6×5＝30 分鐘才放棄，
 * 剛好等於節點時限。VM 上 296 份 session、約 2 萬個模型思考間隔中，正常間隔最長約 6 分鐘。
 *
 * 判定只看 CLI 自己寫的檔案：事件流沒有未完成的 item（長指令執行中不算停滯），
 * 且事件流與 session 紀錄都超過門檻沒有變化。
 */
public final class CodexStall {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path stdout;
    private final Path codexHome;
    private final long thresholdNanos;
    private long lastActivity;
    private long stdoutSize = -1, rolloutSize = -1;
    private Path rollout;
    private long lastLookup = Long.MIN_VALUE;
    private static final long LOOKUP_INTERVAL = Duration.ofSeconds(30).toNanos();

    CodexStall(Path stdout, Path codexHome, Duration threshold, long now) {
        this.stdout = stdout;
        this.codexHome = codexHome;
        this.thresholdNanos = threshold.toNanos();
        this.lastActivity = now;
    }

    /** 每次輪詢呼叫；now 為 System.nanoTime()。門檻 0 或負數視為停用。 */
    boolean stalled(long now) {
        if (thresholdNanos <= 0) return false;
        long out = size(stdout);
        if (rollout == null && codexHome != null && (lastLookup == Long.MIN_VALUE || now - lastLookup >= LOOKUP_INTERVAL)) {
            lastLookup = now;
            rollout = threadId(stdout).flatMap(id -> CommandRuns.codexTranscript(codexHome, id)).orElse(null);
        }
        long roll = rollout == null ? -1 : size(rollout);
        if (out != stdoutSize || roll != rolloutSize) {
            stdoutSize = out; rolloutSize = roll; lastActivity = now;
            return false;
        }
        if (now - lastActivity < thresholdNanos) return false;
        // 長指令執行中：事件流不會有新事件，這不是停滯；重新計時，指令結束後再等一個門檻。
        if (hasOpenItem(read(stdout))) { lastActivity = now; return false; }
        return true;
    }

    /** codex exec --json：有 item.started 卻還沒有對應 item.completed 的 item。 */
    static boolean hasOpenItem(String jsonl) {
        Set<String> open = new HashSet<>();
        for (String line : jsonl.split("\n")) {
            JsonNode event = parse(line);
            if (event == null) continue;
            String type = event.path("type").asText(), id = event.path("item").path("id").asText("");
            if ("item.started".equals(type)) open.add(id);
            else if ("item.completed".equals(type)) open.remove(id);
        }
        return !open.isEmpty();
    }

    /**
     * 這個 session 是否停在「模型輸出後就沒有下文」：最後一個 turn 沒有結束（無 task_complete／turn_aborted），
     * 最後一筆紀錄不是等待結果的工具呼叫，且紀錄閒置已達門檻（扣 1 分鐘容差）。
     * 被時限中止在長指令或剛輸出的 session 不符合，照常接回。
     */
    public static boolean stalledSession(Optional<Path> transcript, Duration threshold, Instant now) {
        if (transcript == null || transcript.isEmpty() || threshold.isZero() || threshold.isNegative()) return false;
        try {
            Instant modified = Files.getLastModifiedTime(transcript.get(), LinkOption.NOFOLLOW_LINKS).toInstant();
            if (Duration.between(modified, now).compareTo(threshold.minusMinutes(1)) < 0) return false;
            return endsInStalledTurn(Files.readAllLines(transcript.get(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean endsInStalledTurn(List<String> rollout) {
        boolean open = false;
        String last = null;
        for (String line : rollout) {
            JsonNode entry = parse(line);
            if (entry == null) continue;
            String type = entry.path("type").asText(), payload = entry.path("payload").path("type").asText();
            if ("event_msg".equals(type)) {
                if ("task_started".equals(payload)) open = true;
                else if ("task_complete".equals(payload) || "turn_aborted".equals(payload)) open = false;
            } else if ("response_item".equals(type)) last = payload;
        }
        if (!open || last == null) return false;
        // 工具呼叫還沒有輸出＝被中止在執行中的指令，不是串流停滯。
        return !last.endsWith("_call");
    }

    private static Optional<String> threadId(Path stdout) {
        try (var in = Files.newInputStream(stdout)) {
            for (String line : new String(in.readNBytes(8192), StandardCharsets.UTF_8).split("\n")) {
                JsonNode event = parse(line);
                if (event != null && "thread.started".equals(event.path("type").asText()))
                    return Optional.of(event.path("thread_id").asText("")).filter(s -> !s.isBlank());
            }
        } catch (IOException ignored) {
            // 尚未建立或讀不到：下一次輪詢再找。
        }
        return Optional.empty();
    }

    private static long size(Path file) {
        try { return Files.size(file); } catch (IOException e) { return -1; }
    }

    private static String read(Path file) {
        try { return Files.readString(file, StandardCharsets.UTF_8); } catch (IOException e) { return ""; }
    }

    private static JsonNode parse(String line) {
        String value = line == null ? "" : line.strip();
        if (!value.startsWith("{")) return null;
        try { return MAPPER.readTree(value); } catch (Exception e) { return null; }
    }
}
