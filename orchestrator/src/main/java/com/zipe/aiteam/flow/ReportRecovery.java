package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.task.FailureReport;
import java.util.Set;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 僅處理可驗證的輸出契約缺漏。其他問題留給受阻路由，不依技術錯誤猜測修復方法。 */
record ReportRecovery(String correction, String retryKey, String problem, boolean keepPrevious) {
    /** 有 problem 的契約補件歸還本輪計數，需求草稿仍計入交接上限。 */
    boolean refund() { return problem != null; }

    static ReportRecovery claim(String taskId, FlowRun flow, Node node, JsonNode report, String block,
                                String issueBlock, String consultBlock, String coverage, String handoffCorrection) {
        var fix = correction(taskId, flow, node, report, block, issueBlock, consultBlock, coverage, handoffCorrection);
        if (fix != null && fix.retryKey != null && flow.systemRetries.putIfAbsent(flow.node + fix.retryKey, 1) != null)
            return null;
        return fix;
    }

    private static ReportRecovery correction(String taskId, FlowRun flow, Node node, JsonNode report, String block,
                                             String issueBlock, String consultBlock, String coverage, String handoffCorrection) {
        boolean needsOwner = IssueTracker.needsOwnerReply(issueBlock);
        boolean repairDraft = node.gate() == Gate.REQUIREMENTS && flow.baselineRevision == null
                && FailureReport.blockingReason("generic", report) == null
                && report.path("open_questions").isArray() && report.path("open_questions").isEmpty()
                && ((!Set.of("question", "human").contains(report.path("route").asText())
                      && Traceability.requirementsReason(report, flow) != null)
                    || (IssueTracker.enabled(flow) && (issueBlock != null || IssueTracker.reportReason(node, report, flow) != null)));
        if (repairDraft) {
            if (needsOwner) return new ReportRecovery(IssueTracker.ownerReplyCorrection(flow, taskId, issueBlock),
                    IssueTracker.OWNER_REPLY_RETRY, null, false);
            return new ReportRecovery("需求草稿的結構不合格，尚未建立基準；請自行修正上方指出的 ID／欄位／對應錯誤，"
                    + "保留原使用者要求，不要請使用者核准你的編寫錯誤。", null, null, false);
        }
        String issue = IssueTracker.formatCorrection(flow, node, issueBlock);
        if (issue != null) return new ReportRecovery(issue, IssueTracker.FORMAT_RETRY, "問題清單格式不對", false);
        if (handoffCorrection != null)
            return new ReportRecovery(handoffCorrection, AgentDispatch.FORMAT_RETRY, "交接（handoff）未通過檢查", false);
        if (node.gate() == Gate.TEST_PLAN && issueBlock == null && consultBlock == null
                && FailureReport.blockingReason("generic", report) == null
                && block.equals(DeferredAcceptance.conflict(report, flow)))
            return new ReportRecovery("測試計畫內部矛盾：" + block
                    + "。請由原節點核對可用操作，將該項保留於可執行情境或延後清單其中一處，"
                    + "保留所有原驗收要求、門檻與其他內容；不得自行刪除驗收項目或變更需求。修正後重送完整計畫。",
                    "#plan-format", "測試計畫格式不對", false);
        if (block.equals(coverage))
            return new ReportRecovery(ReviewCoverage.correction(block), ReviewCoverage.RETRY, "逐項審查不完整", true);
        if (SandboxE2e.MISSING_RUN.equals(block))
            return new ReportRecovery("沙箱 QA 補跑：" + block + "。請在本節點以已配置的 sandbox-e2e 操作對目前的部署執行已核准計畫，"
                    + "依這次的執行器收據重送完整報告；先前部署的 E2E 作業不能沿用。",
                    SandboxE2e.MISSING_RUN_RETRY, "尚未對目前部署執行沙箱 E2E", false);
        return null;
    }
}
