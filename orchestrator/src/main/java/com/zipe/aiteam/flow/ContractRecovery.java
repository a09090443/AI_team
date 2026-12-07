package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 把「被系統規則錯誤否決、但本身合格」的前置報告恢復成有效契約。
 *
 * 起因是 #1014：implementation 已經 SUCCESS、verify 通過、commit 乾淨，卻因為中途一個
 * `for ... mvn` 迴圈不符合白名單，被 ToolTrust 改判受阻。它的報告只進了 blockedFindings，
 * 沒進 receipts；而 verification 啟動前要求 implementation 的 receipt，於是每次續跑都在
 * 任何 agent 啟動前報錯，現有的人工指令也都排在那個檢查之後，沒有任何一條救得回來。
 *
 * 這裡不重跑、不偽造：只有同時滿足下列條件才恢復，而且一定要驗收負責人明確授權。
 * - 節點是目前節點的前置依賴，而且目前確實缺少它的 receipt
 * - blockedFindings 裡有它的原始報告，並且現在重新通過該節點真正的閘門
 * - 節點不是 READ_ONLY：唯讀節點的產出是主張，工具遭拒會直接動搖它；
 *   產物型節點的成果可以由 Git 與下游驗收獨立核實
 * - 產物型節點的工作區乾淨，且 HEAD 等於授權時指定的 commit
 *
 * 例外（#1072，2026-12-07）：報告當時「只」被節點閘門否決（{@link #GATE_ONLY}，其後的系統核對如指令紀錄、
 * 交付網址實測都還沒跑過的情況不算），而現在同一份報告重新通過同一道閘門、commit 與當時執行時相同，
 * 否決原因已由流程排除（例如待決問題已結案），系統沒有比人少的資訊，直接自動恢復並記稽核。
 */
final class ContractRecovery {
    private ContractRecovery() {}
    /** systemRetries 鍵尾碼：節點最近一次受阻只因節點閘門（FlowGates）不通過。 */
    static final String GATE_ONLY = "#gate-block";
    static final String DEPLOY_RETRY_STOP = "分流後仍無法交部署，系統已停止重跑相同的驗收。";

    static boolean resumeDeploy(FlowRun flow, String dependency, String head) {
        Node verification = flow.snapshot.definition().nodes().get(dependency);
        return verification != null && verification.gate() == Gate.VERIFICATION
                && flow.lastBlockReason != null && flow.lastBlockReason.startsWith(DEPLOY_RETRY_STOP)
                && head != null && head.equals(flow.attemptHeads.get(dependency))
                && flow.node.equals(IssueTracker.deferredDeploy(flow, verification, flow.blockedFindings.get(dependency)));
    }

    /** 回傳 null 表示可以恢復；否則說明為什麼不行。 */
    static String blockingReason(FlowRun flow, String dependency, String head, boolean clean) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null || current.requires() == null || !current.requires().contains(dependency))
            return "節點 " + dependency + " 不是目前節點 " + flow.node + " 的前置依賴";
        Node node = flow.snapshot.definition().nodes().get(dependency);
        if (node == null) return "快照中沒有節點 " + dependency;
        if (FlowGates.blockingReason(node, flow.receipts.get(dependency), flow) == null)
            return "節點 " + dependency + " 已經有有效的前置契約，不需要恢復";
        if (node.scope() == Scope.READ_ONLY)
            return "唯讀節點的產出是主張而非產物，工具遭拒會直接動搖其結論，不提供恢復；請重跑該節點";
        JsonNode report = flow.blockedFindings == null ? null : flow.blockedFindings.get(dependency);
        if (report == null) return "沒有節點 " + dependency + " 被否決的原始報告可以恢復；請重跑該節點";
        String gate = FlowGates.blockingReason(node, report, flow);
        if (gate != null) return "原始報告本身沒有通過節點閘門，不是被誤判：" + gate;
        if (node.workspace()) {
            if (!clean) return "工作區有未提交修改，不能綁定到指定 commit";
            if (head == null || head.isBlank()) return "無法取得工作區 HEAD";
        }
        return null;
    }

    /** 目前卡住、而且可以恢復的前置依賴；沒有就回傳 null。 */
    static String candidate(FlowRun flow, String head, boolean clean) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null || current.requires() == null) return null;
        for (String dependency : current.requires())
            if (blockingReason(flow, dependency, head, clean) == null) return dependency;
        return null;
    }

    /** 已通過 {@link #blockingReason} 後，判斷能否不經真人直接恢復。 */
    static boolean automatic(FlowRun flow, String dependency, Node node, String head) {
        if (node == null || !flow.systemRetries.containsKey(dependency + GATE_ONLY)) return false;
        return !node.workspace() || (head != null && head.equals(flow.attemptHeads.get(dependency)));
    }

    static void restore(FlowRun flow, String dependency, String head) {
        Node node = flow.snapshot.definition().nodes().get(dependency);
        flow.systemRetries.remove(dependency + GATE_ONLY);
        flow.receipts.put(dependency, flow.blockedFindings.remove(dependency));
        if (node.workspace()) flow.heads.put(dependency, head);
    }
}
