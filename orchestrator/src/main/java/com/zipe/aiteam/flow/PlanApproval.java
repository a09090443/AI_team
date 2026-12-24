package com.zipe.aiteam.flow;

import java.time.Instant;
import java.util.Objects;

/** 由已授權真人或配置允許的系統契約檢查建立，不能採用 agent 自陳。 */
public record PlanApproval(String plan, String planRevision, String baseline, String configuration, String user, String at) {
    public static PlanApproval approve(FlowRun flow, String plan, String digest, String user) {
        var node = flow.snapshot.definition().nodes().get(plan);
        if (!Objects.equals(user, flow.acceptanceOwner) || node == null || node.gate() != TeamDefinition.Gate.TEST_PLAN
                || flow.receipts.get(plan) == null || !Traceability.digest(flow.receipts.get(plan)).equals(digest)
                || flow.baselineRevision == null)
            throw new IllegalArgumentException("測試計畫核准者或版本不符，未建立核准收據");
        return new PlanApproval(plan, digest, flow.baselineRevision, flow.snapshot.revision(), user, Instant.now().toString());
    }
    /**
     * 收據是否仍綁定目前的計畫內容、需求基準、配置版本與驗收負責人。
     * 不看 requirePlanApproval：核准閘門關閉時，舊收據也不能被當成本版有效核准。
     * 核准閘門、決策監督與完工核對共用這個判斷，避免同一筆收據得出不同結論。
     */
    public static boolean isCurrent(FlowRun flow, String plan) {
        var approval = flow.planApprovals.get(plan);
        var report = flow.receipts.get(plan);
        return approval != null && report != null && Traceability.digest(report).equals(approval.planRevision())
                && Objects.equals(flow.baselineRevision, approval.baseline())
                && Objects.equals(flow.snapshot.revision(), approval.configuration())
                && Objects.equals(flow.acceptanceOwner, approval.user());
    }
    public static String blockingReason(FlowRun flow, String plan) {
        if (!flow.snapshot.definition().project().requirePlanApproval()) return null;
        var report = flow.receipts.get(plan);
        if (report == null) return "尚無可核准的測試計畫：" + plan;
        String digest = Traceability.digest(report);
        if (isCurrent(flow, plan)) return null;
        return "測試計畫尚未取得本版本的真人核准；請需求負責人審閱後補充「核准測試計畫 " + plan + " " + digest + "」。系統測試結果不能代替核准。";
    }
}
