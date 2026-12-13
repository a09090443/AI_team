package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.task.FailureReport;
import java.util.Set;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 舊報告契約的補件優先順序與重送鍵。不得在此依技術錯誤增加修復路線。 */
record ReportRecovery(boolean needsOwner, String ownerKey, boolean repairDraft, String correction,
                      String formatKey, String formatLabel, boolean missingCoverage, boolean missingE2e) {
    static ReportRecovery classify(FlowRun flow, Node node, JsonNode report, String block, String issueBlock,
                                   String consultBlock, String coverage, String handoffCorrection) {
        // 待決問題要等負責人回覆：重寫草稿過不了這道檢查。只說明一次該怎麼提問，仍不改就直接交真人，
        // 不讓需求節點原樣重送到上限（#1035 兩輪各重送三次）。
        boolean needsOwner = IssueTracker.needsOwnerReply(issueBlock);
        String ownerKey = flow.node + IssueTracker.OWNER_REPLY_RETRY;
        boolean repairDraft = node.gate() == Gate.REQUIREMENTS && flow.baselineRevision == null
                && (!needsOwner || !flow.systemRetries.containsKey(ownerKey))
                && FailureReport.blockingReason("generic", report) == null
                && report.path("open_questions").isArray() && report.path("open_questions").isEmpty()
                && (( !Set.of("question", "human").contains(report.path("route").asText())
                      && Traceability.requirementsReason(report) != null)
                    || (IssueTracker.enabled(flow) && (issueBlock != null || IssueTracker.reportReason(node, report, flow) != null)));
        // 只是問題清單記帳格式寫錯：附上系統原文請同一個 agent 重送一次，不計次、不交給人（#1040／#1042）。
        String correction = repairDraft ? null : IssueTracker.formatCorrection(flow, node, issueBlock);
        String formatKey = flow.node + IssueTracker.FORMAT_RETRY;
        String formatLabel = "問題清單";
        // handoff 角色或欄位寫錯（#1044）同樣只是輸出格式：附上可填的角色 ID 請同節點重送一次。
        if (correction == null && !repairDraft && handoffCorrection != null) {
            correction = handoffCorrection; formatKey = flow.node + AgentDispatch.FORMAT_RETRY; formatLabel = "交接（handoff）";
        }
        if (correction == null && node.gate() == Gate.TEST_PLAN && issueBlock == null && consultBlock == null
                && FailureReport.blockingReason("generic", report) == null
                && block.equals(DeferredAcceptance.conflict(report, flow))) {
            correction = "測試計畫內部矛盾：" + block
                    + "。請由原節點核對可用操作，將該項保留於可執行情境或延後清單其中一處，"
                    + "保留所有原驗收要求、門檻與其他內容；不得自行刪除驗收項目或變更需求。修正後重送完整計畫。";
            formatKey = flow.node + "#plan-format"; formatLabel = "測試計畫";
        }
        // 部署換代後 QA 沒跑 sandbox-e2e（#1073：被擋下後還繞一趟分流才回來補跑）：系統規則就能判定，直接請同節點補跑一次。
        boolean missingCoverage = correction == null && coverage != null && coverage.equals(block);
        if (missingCoverage) {
            correction = ReviewCoverage.correction(block);
            formatKey = flow.node + ReviewCoverage.RETRY; formatLabel = "逐項審查（acceptance_checks）";
        }
        boolean missingE2e = correction == null && SandboxE2e.MISSING_RUN.equals(block);
        if (missingE2e) {
            correction = "沙箱 QA 補跑：" + block + "。請在本節點以已配置的 sandbox-e2e 操作對目前的部署執行已核准計畫，"
                    + "依這次的執行器收據重送完整報告；先前部署的 E2E 作業不能沿用。";
            formatKey = flow.node + SandboxE2e.MISSING_RUN_RETRY; formatLabel = "沙箱 E2E";
        }
        return new ReportRecovery(needsOwner, ownerKey, repairDraft, correction, formatKey, formatLabel,
                missingCoverage, missingE2e);
    }

    String auditMessage(String node, String block) {
        return (missingE2e()
                    ? "節點 " + node + " 未對目前部署執行 sandbox-e2e，請同節點補跑重送一次（不經分流）"
                    : missingCoverage() ? "節點 " + node + " 的逐項審查不完整，請同節點補齊重送一次（不經分流）"
                    : formatLabel() + "格式不合格，請節點 " + node + " 自動修正重送一次") + "；已還原本輪計數：" + block;
    }

    String notice(String taskId, String node) {
        return missingE2e()
                    ? "任務 #" + taskId + "：「" + node + "」還沒對這次部署執行沙箱 E2E，系統已請它補跑後重送（不計次）。這一步不需要你處理。"
                    : missingCoverage() ? "任務 #" + taskId + "：「" + node + "」的審查沒有逐項交代全部驗收項目，系統已請它補齊後重送（不計次）。這一步不需要你處理。"
                    : "上一份回報的" + formatLabel() + "格式不對，系統已請它自動修正重送（不計次）。";
    }
}
