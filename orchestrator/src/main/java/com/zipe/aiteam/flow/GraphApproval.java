package com.zipe.aiteam.flow;

import java.time.Instant;
import java.util.Objects;

/**
 * 工作圖核准：任務導向動態拆解（{@link DynamicPlan}）的真人閘門，仿 {@link PlanApproval}。
 * 只由已授權真人指令建立，綁定 planner 產出的計畫 digest、需求基準與配置版本；
 * 任一改變都使核准失效，不接受 agent 報告中的任何「已核准」欄位。核准後系統才會把計畫實例化、重生快照並驅動。
 */
public record GraphApproval(String planner, String planRevision, String baseline, String configuration, String user, String at) {
    public static GraphApproval approve(FlowRun flow, String planner, String digest, String user) {
        var policy = flow.snapshot.definition().project().dynamicPlan();
        if (policy == null || !Objects.equals(planner, policy.planner()) || !Objects.equals(user, flow.acceptanceOwner)
                || flow.receipts.get(planner) == null || !Traceability.digest(flow.receipts.get(planner)).equals(digest)
                || flow.baselineRevision == null)
            throw new IllegalArgumentException("工作圖核准者或版本不符，未建立核准收據");
        return new GraphApproval(planner, digest, flow.baselineRevision, flow.snapshot.revision(), user, Instant.now().toString());
    }

    /** 工作計畫是否仍需真人核准（尚無計畫、或基準／配置／計畫版本已變）。回原因字串或 null（已核准）。 */
    public static String blockingReason(FlowRun flow, String planner) {
        var report = flow.receipts.get(planner);
        if (report == null) return "尚無可核准的工作計畫：" + planner;
        var approval = flow.workGraphApproval;
        String digest = Traceability.digest(report);
        if (approval != null && digest.equals(approval.planRevision())
                && Objects.equals(flow.baselineRevision, approval.baseline())
                && Objects.equals(flow.snapshot.revision(), approval.configuration())
                && Objects.equals(flow.acceptanceOwner, approval.user())) return null;
        return "工作圖尚未取得真人核准；請需求負責人審閱後補充「核准工作圖 " + planner + " " + digest + "」。";
    }
}
