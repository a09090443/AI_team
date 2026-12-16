package com.zipe.aiteam.flow;

import com.zipe.aiteam.workspace.WorkspaceManager;
import com.zipe.aiteam.runtime.Diagnostics;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 任務提交的內容改到了配置釘選雜湊（scriptSha256）的腳本。
 *
 * 釘選是為了不讓 agent 改掉判定自己過不過關的驗收工具；需求本身要改這支腳本時，新版只能由任務負責人審閱後核准。
 * 以前這裡丟一般例外，停止訊息交給說明模型猜原因，按鈕也是通用的（「繼續執行」必定再失敗），使用者看不懂也找不到核准方式（#1071）。
 * 現在改成型別化停止：固定白話說明＋「核准新版驗收腳本」按鈕，核准綁定操作、腳本雜湊與 commit。
 */
public final class ScriptPinChange {
    /** 待負責人核准的腳本變更；存在 FlowRun.pendingScriptPin。 */
    public record Pending(String operation, String script, String expected, String actual, String head) {}

    /** 核准指令前綴：「核准驗收腳本 <操作> <新雜湊> <commit>」。 */
    public static final String APPROVE = "核准驗收腳本";
    public static final String DIFF = "檢視驗收腳本差異";

    /** 已提交的釘選腳本與快照雜湊不符。只用於「內容確定不同」；讀不到檔、越界等仍走原本的錯誤路徑。 */
    public static final class Changed extends RuntimeException {
        private final Pending pending;
        public Changed(Pending pending) {
            super("已提交的釘選腳本與核准版本不符：" + pending.script() + "（" + pending.operation() + "）");
            this.pending = pending;
        }
        public Pending pending() { return pending; }
        public static Changed find(Throwable error) {
            for (Throwable e = error; e != null; e = e.getCause()) if (e instanceof Changed changed) return changed;
            return null;
        }
    }

    private ScriptPinChange() {}

    /** 操作在 repo 內的腳本路徑；不是可釘選的腳本操作時回 null。 */
    static String script(String id, Operation op) {
        if (op == null || op.scriptSha256() == null) return null;
        String relative;
        if (SandboxE2e.OPERATION.equals(id)) relative = op.argv() != null && op.argv().size() == 4 ? op.argv().get(3) : null;
        else relative = OperationContract.pinnedScript(op) ? op.argv().get(1) : null;
        if (relative == null) return null;
        String directory = op.directory() == null || op.directory().equals(".") ? "" : op.directory() + "/";
        return directory + relative;
    }

    static String sha256(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 比對節點會執行的釘選腳本在 commit 中的內容；第一個不符的回傳待核准變更。讀不到的檔案略過，
     * 由執行時的 {@link OperationContract#scriptPin} 照原本方式擋下並回報。
     */
    static Pending committedMismatch(TeamDefinition definition, String node, WorkspaceManager workspaces, String task, String head) {
        for (var entry : OperationContract.forNode(definition, node).entrySet()) {
            String script = script(entry.getKey(), entry.getValue());
            if (script == null) continue;
            String hash;
            try { hash = sha256(workspaces.readCommittedText(task, head, script, 1_048_576)); }
            catch (Exception unreadable) { continue; }
            if (!hash.equals(entry.getValue().scriptSha256()))
                return new Pending(entry.getKey(), script, entry.getValue().scriptSha256(), hash, head);
        }
        return null;
    }

    /** 驗收節點開始前：本節點的釘選腳本已在 commit 中改版時，停下請負責人核准。 */
    static void requireCommitted(FlowRun flow, String node, WorkspaceManager workspaces, String task) throws Exception {
        Pending pending = committedMismatch(flow.snapshot.definition(), node, workspaces, task, workspaces.headSha(task));
        if (pending != null) throw new Changed(pending);
    }

    /** 新增／刪除行數（不含 diff 標頭）。 */
    static int[] diffStat(String diff) {
        int added = 0, removed = 0;
        for (String line : diff.split("\n")) {
            if (line.startsWith("+++") || line.startsWith("---")) continue;
            if (line.startsWith("+")) added++;
            else if (line.startsWith("-")) removed++;
        }
        return new int[] {added, removed};
    }

    /** 停止訊息：系統確定的事實，不交說明模型推測。 */
    static String notice(Pending pending, String diff) { return notice(pending, diff, null, ""); }

    /**
     * @param approvedFrom 上次負責人核准這支腳本時的 commit；有值時差異從這裡算起，不重看已核准過的內容
     * @param review       agent 預審摘要（{@link ScriptPinReview#notice}），沒有時為空字串
     */
    static String notice(Pending pending, String diff, String approvedFrom, String review) {
        String change = "";
        if (diff != null && !diff.isBlank()) {
            int[] stat = diffStat(diff);
            change = "變更：+" + stat[0] + "／−" + stat[1] + " 行（" + origin(approvedFrom) + "到 commit "
                    + pending.head().substring(0, Math.min(7, pending.head().length())) + "）。\n";
        }
        change += review == null ? "" : review;
        return "*需要你確認新版驗收腳本*\n"
                + "這次的修改改到了驗收腳本 `" + pending.script() + "`，系統用它判定測試是否通過。"
                + "為了避免 agent 改掉驗收標準讓自己過關，新版要由你確認後才會使用。\n"
                + change
                + "可以先按「看差異」檢查內容。按「核准新版驗收腳本」後，系統只更新任務版本並接著部署與驗收。"
                + "承接時會重查腳本，其他任務要等 PR 合併並核對基準後才共用新版。核准驗收腳本不等於核准 PR。\n"
                + "如果新版不對，按「告訴它還缺什麼」說明要怎麼改，或中止任務。";
    }

    /** 給測試計畫與實作節點的提示：哪些腳本被釘選、改了會怎樣，避免 agent 把核准寫成「由部署流程處理」（#1071 的 plan）。 */
    static String agentNotice(TeamDefinition definition, Node node) {
        if (node == null || (node.gate() != Gate.TEST_PLAN && node.gate() != Gate.IMPLEMENTATION)
                || definition.project().operations() == null) return "";
        var scripts = new java.util.TreeSet<String>();
        definition.project().operations().forEach((id, op) -> { String s = script(id, op); if (s != null) scripts.add(s); });
        if (scripts.isEmpty()) return "";
        return "\n釘選的驗收腳本（系統查得）：" + String.join("、", scripts)
                + "。這些腳本由負責人核准的雜湊鎖定；需求要求修改時照常修改並提交，提交後在部署或驗收前，系統會停下請任務負責人核准新版，"
                + "核准後才使用。請在報告寫明腳本改了什麼與理由；不要寫成「雜湊由部署流程更新」，也不要自行修改配置中的雜湊。"
                + "每改一版都要再核准一次，所以修改時一次涵蓋計畫要求的所有斷言、反例與證據輸出（驗收與審查要讀的逐案證據以 "
                + "`AI_TEAM_EVIDENCE: <內容>` 印出）；腳本會核對輔助檔雜湊時，改輔助檔也會改到腳本本身。";
    }

    static String approveCommand(Pending pending) {
        return APPROVE + " " + pending.operation() + " " + pending.actual() + " " + pending.head();
    }

    /** 差異的起點說明。 */
    static String origin(String approvedFrom) {
        return approvedFrom == null ? "從任務起點" : "從上次核准的 commit " + approvedFrom.substring(0, Math.min(7, approvedFrom.length()));
    }

    /** Slack 程式碼區塊可安全呈現的長度內貼出 diff；超過就截斷並說明。 */
    static String diffMessage(Pending pending, String diff) { return diffMessage(pending, diff, null); }
    static String diffMessage(Pending pending, String diff, String approvedFrom) {
        int limit = 3500;
        String body = diff == null || diff.isBlank() ? "（沒有差異內容）" : diff.replace("```", "ˋˋˋ");
        boolean clipped = body.length() > limit;
        if (clipped) body = body.substring(0, limit);
        return "`" + pending.script() + "` " + origin(approvedFrom) + "到 commit " + pending.head().substring(0, Math.min(7, pending.head().length()))
                + " 的差異：\n```\n" + body + "\n```" + (clipped ? "\n（內容過長，只顯示前 " + limit + " 字；完整差異請在 PR 或工作區查看。）" : "");
    }

    /**
     * 套用核准到任務快照：只改這一個操作的 scriptSha256，其他設定沿用原快照（不夾帶服務配置的其他變更）。
     * 舊快照保留在 migrationHistory；綁舊版本的測試計畫核准改綁新版本（同一份計畫、同一位核准人）；
     * 驗收與審查證據因 Runner 改變而失效。
     */
    static TeamDefinition.Snapshot apply(FlowRun flow, Pending pending) throws Exception {
        TeamDefinition.Snapshot before = flow.snapshot;
        TeamDefinition definition = before.definition();
        Operation op = definition.project().operations() == null ? null : definition.project().operations().get(pending.operation());
        if (op == null || !Objects.equals(op.scriptSha256(), pending.expected()))
            throw new IllegalArgumentException("任務配置中的驗收腳本版本已改變，請重新整理選項");
        TeamDefinition patched = TeamCatalog.withScriptPin(definition, pending.operation(), pending.actual());
        TeamCatalog.validate(patched);
        String revision = TeamCatalog.revision(patched, before.repository(), before.assets());
        TeamDefinition.Snapshot after = new TeamDefinition.Snapshot(revision, patched, before.repository(), before.assets());
        flow.migrationHistory.add(before);
        flow.snapshot = after;
        Map<String, PlanApproval> rebound = new LinkedHashMap<>();
        flow.planApprovals.forEach((plan, approval) -> rebound.put(plan, before.revision().equals(approval.configuration())
                ? new PlanApproval(approval.plan(), approval.planRevision(), approval.baseline(), revision, approval.user(), approval.at())
                : approval));
        flow.planApprovals.clear(); flow.planApprovals.putAll(rebound);
        flow.independentEvidence = null; flow.approvalHead = null;
        flow.executionContexts.clear();
        TeamMigration.invalidateVerification(flow);
        flow.pendingScriptPin = null;
        flow.pinReviewOutcome = null;
        flow.approvedPinHeads.put(pending.operation(), pending.head());
        var first = flow.taskPins.getOrDefault(pending.operation(), pending);
        flow.taskPins.put(pending.operation(), new Pending(pending.operation(), pending.script(),
                first.expected(), pending.actual(), pending.head()));
        flow.taskPins.values().removeIf(pin -> pin.expected().equals(pin.actual()));
        flow.activeNode = null;
        flow.context = FlowContext.append(flow.context, "系統：負責人已核准新版釘選腳本 " + pending.script()
                + "（" + pending.operation() + "）" + pending.expected() + " → " + pending.actual() + "，commit=" + pending.head()
                + "；驗收與審查須以新版重新執行。");
        return after;
    }

    /** 核准只適用於同專案、同操作、同腳本。不可將舊任務釘選覆蓋到已變更的共用配置。 */
    static void requireScope(FlowRun source, Snapshot target, Pending pin) {
        var original = source.snapshot;
        var team = target.definition();
        TeamCatalog.require(original.repository().equals(target.repository()) && original.definition().id().equals(team.id())
                && Objects.equals(original.definition().project().baseBranch(), team.project().baseBranch()),
                "專案或基準已改變");
        TeamCatalog.require(team.project().operations() != null, "已移除操作配置");
        var op = team.project().operations().get(pin.operation());
        var approved = original.definition().project().operations().get(pin.operation());
        TeamCatalog.require(pin.head().equals(source.approvedPinHeads.get(pin.operation()))
                && pin.script().equals(script(pin.operation(), op)) && pin.expected().equals(op.scriptSha256())
                && pin.script().equals(script(pin.operation(), approved)) && pin.actual().equals(approved.scriptSha256())
                && op.argv().equals(approved.argv()) && op.writes().equals(approved.writes())
                && (op.nodes().equals(approved.nodes()) || source.workGraphInstantiated
                && approved.nodes().stream().allMatch(id -> op.nodes().contains(java.util.Optional
                        .ofNullable(WorkBrief.item(source, id))
                        .map(item -> OperationContract.TEMPLATE_PREFIX + item.path("template").asText()).orElse(id)))),
                "操作、核准紀錄或共用版本已改變");
    }

    static String inherit(FlowRun parent, FlowRun child, WorkspaceManager workspaces, String id, Pending pin) {
        try {
            requireScope(parent, child.snapshot, pin);
            TeamCatalog.require(parent.origin != null && parent.origin.equals(child.origin), "儲存庫來源已改變");
            String head = workspaces.headSha(id);
            workspaces.requireAncestor(id, pin.head(), head);
            TeamCatalog.require(workspaces.clean(id) && pin.actual().equals(sha256(
                    workspaces.readCommittedText(id, head, pin.script(), 1_048_576))), "承接後的腳本或工作區已改變");
            apply(child, pin);
            return "沿用已核對的任務腳本 " + pin.operation() + "，核准提交 " + pin.head() + "，承接提交 " + head;
        } catch (Exception e) {
            return "未沿用任務腳本 " + pin.operation() + "，維持現行配置並依流程重驗。" + Diagnostics.safe(Diagnostics.describe(e));
        }
    }
}
