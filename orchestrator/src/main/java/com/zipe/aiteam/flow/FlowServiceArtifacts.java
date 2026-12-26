package com.zipe.aiteam.flow;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 部署輔助檔的保存、還原與範圍檢查。 */
final class FlowServiceArtifacts {
    private final FlowEngine engine;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final FlowNotices flowNotices;

    FlowServiceArtifacts(FlowEngine engine,
            AiTeamProperties props,
            TaskStore store,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            FlowNotices flowNotices) {
        this.engine = engine;
        this.props = props;
        this.store = store;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.flowNotices = flowNotices;
    }

    String supportGeneration(Task task,FlowRun flow) {
        String generation=flow.transitions+":"+flow.visits.getOrDefault(flow.node,0)+":"+flow.supplements;
        if(flow.dialogue)return generation;
        try{return generation+":"+workspaces.headSha(task.id())+":"+engine.operationBatch(task,flow).fingerprint();}
        catch(com.zipe.aiteam.workspace.WorkspaceManager.WorkspaceException e) {
            throw new IllegalStateException("診斷來源無法核對，保留原作業",e);
        }
    }
    /** 交付成功的部署檔保存到實例目錄，下次同目標部署還原（ServiceArtifacts）；失敗只記稽核，不影響本次交付。 */
    void saveServiceArtifacts(Task task, FlowRun flow, Node node, List<String> changed) {
        if (props.homePath() == null) return;
        try {
            var saved = ServiceArtifacts.save(props.homePath(), flow.snapshot.definition().project().serviceTarget().name(),
                    task.id(), workspaces.headSha(task.id()), workspaces.pathFor(task.id()),
                    changed, node.writablePaths());
            if (saved != null) audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    "已保存本次部署檔供下次部署沿用：" + String.join("、", saved.files()));
        } catch (Exception e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "保存部署檔失敗（不影響本次交付）：" + e.getMessage());
        }
    }

    static void rememberServiceCommit(FlowRun flow, List<String> paths) {
        for (String p : paths) if (!flow.serviceCommittedPaths.contains(p)) flow.serviceCommittedPaths.add(p);
    }

    /**
     * 只部署的路線查出要改產品程式，分流改走開發流程：把系統為部署提交的檔案與未提交的部署修改移出工作區，
     * 部署檔不進 PR；開發後部署階段會再從 service-context 還原。承接來的開發 commit 不動。
     */
    void leaveStandaloneService(Task task, FlowRun flow, Node node, String next) throws Exception {
        if (node.gate() != Gate.REPORT || ServiceDelivery.standaloneRoute(flow, node) == null) return;
        Node target = flow.snapshot.definition().nodes().get(next);
        if (target == null || target.kind() != Kind.AGENT || target.gate() == Gate.SERVICE || !workspaces.exists(task.id())) return;
        List<String> dirty = workspaces.uncommittedPaths(task.id());
        if (!dirty.isEmpty()) workspaces.revertPaths(task.id(), dirty);
        String before = workspaces.headSha(task.id());
        String head = workspaces.resetPathsToBase(task.id(), List.copyOf(flow.serviceCommittedPaths),
                "任務 #" + task.id() + " 改走開發流程，移出部署檔");
        if (dirty.isEmpty() && head == null) { flow.serviceCommittedPaths.clear(); return; }
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "改走開發流程（" + next + "），移出部署檔："
                + String.join("、", flow.serviceCommittedPaths) + (dirty.isEmpty() ? "" : "；捨棄未提交：" + String.join("、", dirty)));
        flow.context = FlowContext.append(flow.context, "系統：只部署階段的部署檔已移出工作區，不進 PR；"
                + "開發完成後由部署階段從前次成功部署的保存還原。產品程式修改照一般開發流程進行。"
                + (head == null ? "" : ServiceDelivery.retrieval(before)));
        flow.serviceCommittedPaths.clear();
    }

    /** 前次成功部署的部署檔補進工作區並由系統提交，讓 restricted 目標的乾淨工作區要求照常成立。 */
    void restoreServiceArtifacts(Task task, FlowRun flow) {
        if (props.homePath() == null) return;
        boolean stagedPreview = false;
        try {
            Path home = props.homePath();
            String target = flow.snapshot.definition().project().serviceTarget().name();
            if (flow.systemRetries.keySet().stream().anyMatch(k -> k.startsWith("sandbox-preview:"))) {
                String head = workspaces.headSha(task.id());
                Path staged = home.resolve("sandbox-preview").resolve(task.id()).resolve(head);
                stagedPreview = flow.systemRetries.containsKey("sandbox-preview:" + head)
                        && Files.exists(ServiceArtifacts.directory(staged, target), LinkOption.NOFOLLOW_LINKS);
                if (stagedPreview) home = staged;
            }
            var restored = ServiceArtifacts.restore(home, target, workspaces.pathFor(task.id()));
            if (stagedPreview && (restored == null || !restored.differing().isEmpty()))
                throw new IllegalStateException("沙箱預覽交接檔案無法核對或與工作區衝突");
            if (restored == null || restored.added().isEmpty()) return;
            // 開發後部署不提交：HEAD 要維持在已審查的版本，sandbox exec 本來就會帶上未提交檔。
            if (!ServiceDelivery.postDevelopment(flow.snapshot.definition().nodes().get(flow.node))) {
                workspaces.commitPaths(task.id(), restored.added(),
                        "任務 #" + task.id() + " 還原前次部署檔（來源任務 #" + restored.sourceTask() + "）");
                rememberServiceCommit(flow, restored.added());
            }
            flow.context = FlowContext.append(flow.context, stagedPreview
                    ? "【管理者交接的沙箱預覽部署檔】已檢查雜湊並還原：" + String.join("、", restored.added())
                            + "。請執行這些檔案，保留既有資料並彙整本次收據。"
                    : ServiceArtifacts.notice(restored));
            store.saveFlow(task.id(), flow);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                    (stagedPreview ? "已還原管理者的預覽部署檔：" : "已還原任務 #" + restored.sourceTask() + " 的部署檔：")
                            + String.join("、", restored.added()));
        } catch (Exception e) {
            if (stagedPreview) throw new IllegalStateException("沙箱預覽部署檔驗證失敗，未交給角色執行", e);
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "還原前次部署檔失敗，改由角色自行準備：" + e.getMessage());
        }
    }

    void collectServiceSupport(Task task,FlowRun flow,Node node) {
        var target=flow.snapshot.definition().project().serviceTarget();
        if(target==null || !ServiceSupport.configured(props.homePath(),target.name()))return;
        if(node.gate()!=Gate.SERVICE && !ServiceSupport.serviceDialogue(flow))return;
        if(!flow.dialogue && engine.operationBatch(task,flow).pending())return;
        String generation=supportGeneration(task,flow);
        try(var progress=new StageProgress(slack,store,task,"檢查並修復服務",props.progressIntervalSeconds(),true)) {
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"模型前固定診斷開始，generation="+generation);
            String outcome=engine.lanes.deploying(task,() -> engine.stopping(task),
                    () -> ServiceSupport.collect(props.homePath(),task.id(),flow.dialogue?flow.parentId:task.id(),target.name(),generation,
                            () -> engine.stopping(task)));
            flow.context=FlowContext.append(flow.context,Diagnostics.clip(outcome,16000));store.saveFlow(task.id(),flow);
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,AuditLog.ACTION_RECOVERY,"固定診斷已返回，結果保存在service-support/"+task.id());
        }
    }
}
