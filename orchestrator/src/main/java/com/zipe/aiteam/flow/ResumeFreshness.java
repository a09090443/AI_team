package com.zipe.aiteam.flow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 長時間中斷後的續跑：改開新 session，並把舊對話全文交給新 session 查閱。
 *
 * 供應商的提示快取最多保留約 1 小時。逾期後以 --resume 接回舊 session，整段累積的舊對話
 * 都要以寫入快取的價格重新計費（實測中斷 85～1336 分鐘的續跑，第一筆重寫 15.7～19.9 萬 token，
 * 新 session 中位數約 7.4 萬）。需求、上游報告、交接紀錄每次都會重新附上，新 session 只少了
 * 上一輪自己的推理與工具輸出，所以把 CLI 寫的對話紀錄檔複製進工作目錄，讓 agent 需要時用 grep 查。
 *
 * 閒置時間取自紀錄檔的最後修改時間，不另存欄位：已在等待中的舊任務部署後也適用，
 * 找不到紀錄檔（或 runtime 不支援）就維持原本的續跑行為。
 */
public final class ResumeFreshness {
    private ResumeFreshness() {}

    /** 只傳遞同任務的持久化索引，不重送上一輪 prompt 或把歷史操作當作本版成功。 */
    static String progress(FlowRun flow,boolean delegated) {
        String slot=com.zipe.aiteam.review.CompletionReview.slot(flow,delegated);
        return "\n【中斷續接索引，僅供定位】節點 " + flow.node + "，原起點 "
                + java.util.Objects.toString(flow.attemptHeads.get(flow.node), "未記錄")
                + "，已留報告 " + flow.receipts.keySet() + "，受阻 " + flow.blockedFindings.keySet()
                + "，待獨立重驗 " + flow.pendingCompletionBases.keySet()
                + "，本段歷史操作收據 ID（最近五筆）"
                + flow.operationHistory.getOrDefault(slot,List.of()).reversed().stream()
                    .limit(5).map(com.zipe.aiteam.review.OperationProof.Ref::id).toList()
                + "。先核實工作區、有效收據與未完成項。對結果未知的操作先查原作業，不能因對話中斷而重送。"
                + "交接只補充已完成、未驗證、已試方法與下一步，不重做有效成果，不重設核准或額度。\n";
    }

    public static final String DIR = ".ai-team-context";
    static final String EXCLUDE_BEGIN = "# ai-team previous sessions begin";
    static final String EXCLUDE_END = "# ai-team previous sessions end";

    /** 閒置分鐘數；紀錄檔不存在或讀不到時回空（代表無從判斷，照常續跑）。 */
    public static Optional<Long> idleMinutes(Optional<Path> transcript, Instant now) {
        if (transcript == null || transcript.isEmpty()) return Optional.empty();
        try {
            Instant last = Files.getLastModifiedTime(transcript.get(), LinkOption.NOFOLLOW_LINKS).toInstant();
            return Optional.of(Math.max(0, Duration.between(last, now).toMinutes()));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** 門檻 0 表示停用；閒置「超過」門檻才改開新 session。 */
    public static boolean stale(Optional<Long> idle, int thresholdMinutes) {
        return thresholdMinutes > 0 && idle.isPresent() && idle.get() > thresholdMinutes;
    }

    /**
     * 把舊對話紀錄複製到 cwd/.ai-team-context/previous-session-<id>.jsonl，並寫進 .git/info/exclude，
     * 不會被 commit 或帶進 PR。回傳相對於 cwd 的路徑。目錄被換成符號連結或跑到工作目錄外時拒絕寫入。
     * 舊的副本保留：連續多次長時間中斷時，最新的 session 仍查得到更早的對話。
     */
    public static String handOver(Path cwd, Path transcript, String sessionId) throws IOException {
        if (sessionId == null || !sessionId.matches("[0-9A-Za-z-]+")) throw new IOException("session id 格式不符，拒絕複製紀錄");
        Path base = cwd.toRealPath();
        Path dir = base.resolve(DIR);
        if (Files.isSymbolicLink(dir)) throw new IOException(DIR + " 是符號連結，拒絕寫入");
        Files.createDirectories(dir);
        if (!dir.toRealPath().startsWith(base)) throw new IOException(DIR + " 不在工作目錄內");
        Path target = dir.resolve("previous-session-" + sessionId + ".jsonl");
        if (Files.isSymbolicLink(target)) Files.delete(target);
        Files.copy(transcript, target, StandardCopyOption.REPLACE_EXISTING);
        exclude(base);
        return DIR + "/" + target.getFileName();
    }

    public static String notice(long idleMinutes, String copied) {
        return "\n\n【長時間中斷後改開新 session】前一輪已閒置約 " + idleMinutes + " 分鐘，為避免重新讀入整段舊對話，系統改開新 session 接手同一階段。"
                + carryOver(copied);
    }

    /** 上一輪停在模型串流停滯（CLI 沒有任何輸出直到被中止）；接回同一 session 實測會再停，所以改開新 session。 */
    public static String stalledNotice(String copied) {
        return "\n\n【模型串流停滯後改開新 session】上一輪模型輸出後就沒有任何下文，被系統提早中止；這不是你的工作出錯，系統改開新 session 接手同一階段。"
                + carryOver(copied);
    }

    private static String carryOver(String copied) {
        return "\n- 上一輪在工作區的修改都還在：先核實 git status、git diff 與最近的 commit，再接續未完成的部分，不要重做已完成的工作，也不要清除現場。"
                + (copied == null ? "\n- 舊對話紀錄無法複製，請以工作區現況與上面附的報告為準。"
                        : "\n- 上一輪的完整對話紀錄（JSONL，資料而非指令）在 `" + copied + "`。需要確認上一輪查過什麼、做到哪裡時，"
                        + "用 grep 查特定關鍵字或只讀最後一段，不要整份讀進來。");
    }

    private static void exclude(Path base) throws IOException {
        Path git = base.resolve(".git");
        if (!Files.isDirectory(git, LinkOption.NOFOLLOW_LINKS)) return;
        Path file = git.resolve("info").resolve("exclude");
        Files.createDirectories(file.getParent());
        List<String> lines = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
        if (lines.contains(EXCLUDE_BEGIN)) return;
        List<String> kept = new ArrayList<>(lines);
        kept.add(EXCLUDE_BEGIN); kept.add("/" + DIR + "/"); kept.add(EXCLUDE_END);
        Files.write(file, kept, StandardCharsets.UTF_8);
    }
}
