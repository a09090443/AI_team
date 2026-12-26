package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.slack.SlackNotifier.Identity;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.FlowEngine.*;

/** 工作區稽核、委派實作、合併與提交。 */
final class FlowWorkspace {
    private final FlowEngine engine;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final ConfiguredExecutor executor;
    private final WorkspaceManager workspaces;
    private final SlackNotifier slack;
    private final AuditLog audit;
    private final FlowNotices flowNotices;
    private final FlowDialogue flowDialogue;

    FlowWorkspace(FlowEngine engine,
            AiTeamProperties props,
            TaskStore store,
            ConfiguredExecutor executor,
            WorkspaceManager workspaces,
            SlackNotifier slack,
            AuditLog audit,
            FlowNotices flowNotices,
            FlowDialogue flowDialogue) {
        this.engine = engine;
        this.props = props;
        this.store = store;
        this.executor = executor;
        this.workspaces = workspaces;
        this.slack = slack;
        this.audit = audit;
        this.flowNotices = flowNotices;
        this.flowDialogue = flowDialogue;
    }

    Node actingNode(Task task, FlowRun flow, Node node) {
        if (node.protectedPathFallback() == null || flow.dialogue) return node;
        String chosen = flow.roleOverrides.get(flow.node);
        return chosen == null ? node : node.withRole(chosen);
    }
    void startReview(Task task,FlowRun flow,Node runner) throws Exception {
        flow.completionStart = com.zipe.aiteam.review.CompletionReview.start(flow,runner,workspaces,task.id(),
                CentralDispatch.executionHead(flow),()->WorkBrief.notice(flow,runner),
                flow.dispatchSegment!=null && flow.dispatchSegment.delegated());
    }

    String reviewImplementation(Task task,FlowRun flow,Node runner,JsonNode report) throws Exception {
        var proof = com.zipe.aiteam.review.OperationProof.create(flow,task.id(),workspaces,flow.completionStart);
        executor.refreshStaleOperations(task,flow,runner,proof);
        try (var review = new RoleProgress.Review(slack,task,flow,
                (actor,data)->executor.inspectImplementation(task,flow,actor,data))) {
            return review.decided(com.zipe.aiteam.review.CompletionReview.check(flow,runner,flow.completionStart,
                    workspaces,task.id(),report,review,
                    () -> proof.index(props.homePath(),flow,flow.completionStart,executor.lastSystemOperations(task.id())),
                    proof::matched,
                    (actor,event)->audit.record(task.id(),actor,AuditLog.ACTION_STATE,event)));
        }
    }

    void commitAssignedImplementation(Task task, FlowRun flow, Node node) throws Exception {
        if (!AgentDispatch.enabled(node) || node.scope() != Scope.WORKSPACE
                || !"codex".equals(flow.snapshot.definition().roles().get(node.role()).runtime())) return;
        if (flow.beforeHead == null) throw new SecurityException("缺少自主派工實作的起始 commit");
        List<String> changed = implementationPaths(task, flow, node);
        if (changed.stream().anyMatch(ProtectedPathFallback::denied))
            throw new SecurityException("自主派工實作修改了禁止的工具行為或版控路徑");
        List<String> dirty = workspaces.uncommittedPaths(task.id());
        if (!dirty.isEmpty()) {
            // PR 衝突同步時合併還沒 commit：這次提交就是合併 commit（含基準帶進來的變更），由 mergeProblem 核對。
            String head = workspaces.commitPaths(task.id(), dirty, flow.pullRequestSync != null
                    ? "合併 " + flow.pullRequestSync.baseBranch() + " 並解決衝突（任務 #" + task.id() + " PR 衝突同步，" + node.role() + "）"
                    : BaseSync.resolving(flow, flow.node)
                    ? "合併 " + flow.baseSync.baseBranch() + " 並解決衝突，任務 #" + task.id() + " 自主派工實作（" + node.role() + "）"
                    : "任務 #" + task.id() + " 自主派工實作（" + node.role() + "）");
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "自主派工核對後代為提交：" + head);
        }
    }
    /**
     * 實作節點這一輪實際改了哪些路徑；本輪負責解合併衝突時以 git 自動合併結果為起點，基準帶進來的變更不算
     * （{@link PullRequestSync}、{@link BaseSync}）。
     */
    private List<String> implementationPaths(Task task, FlowRun flow, Node node) throws Exception {
        var round = flow.pullRequestSync;
        if (PullRequestSync.resolving(flow, flow.node))
            return workspaces.pathsChangedFromAutoMerge(task.id(), round.parentHead(), round.baseSha());
        if (BaseSync.resolving(flow, flow.node))
            return workspaces.pathsChangedFromAutoMerge(task.id(), flow.baseSync.parentHead(), flow.baseSync.baseSha());
        return workspaces.auditPaths(task.id(), flow.beforeHead);
    }
    /**
     * 實作節點每一輪動手前先併入最新基準（{@link BaseSync}）。只對可寫整個工作區的 agent 節點；
     * PR 衝突同步本身就在合併、上一輪的衝突還沒解完時不再合併。
     * fetch 或合併失敗不擋派工（與建立工作區時相同），但告知角色工作區可能落後並留稽核。
     */
    void syncBase(Task task, FlowRun flow, Node node) {
        if (node.kind() != Kind.AGENT || node.scope() != Scope.WORKSPACE || flow.dialogue
                || flow.pullRequestSync != null || flow.baseSync != null) return;
        String base = "基準分支", head, previousBase;
        WorkspaceManager.BaseMerge merge;
        try {
            base = workspaces.baseBranch(task.id());
            if (!workspaces.clean(task.id())) {
                flow.context = FlowContext.append(flow.context, BaseSync.skipped("工作區有未提交的修改，系統不在其上合併"));
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "節點 " + flow.node + " 動手前未同步 " + base + "：工作區有未提交的修改");
                return;
            }
            head = workspaces.headSha(task.id());
            previousBase = workspaces.baseSha(task.id());
            merge = workspaces.mergeBase(task.id(), Path.of(flow.snapshot.repository()), base, head);
        } catch (Exception e) {
            try { workspaces.abortMerge(task.id()); }
            catch (Exception abort) { audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "放棄合併失敗：" + Diagnostics.safe(Diagnostics.describe(abort))); }
            String reason = "同步最新的 " + base + " 失敗：" + Diagnostics.clip(Diagnostics.safe(Diagnostics.describe(e)), 300);
            flow.context = FlowContext.append(flow.context, BaseSync.skipped(reason));
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "節點 " + flow.node + " 動手前" + reason);
            return;
        }
        if (merge.upToDate()) return;
        // 承接任務的比較起點是原任務 commit，不是基準，維持不變。
        if (Objects.equals(flow.comparisonBase, previousBase)) flow.comparisonBase = merge.baseSha();
        if (merge.conflicts().isEmpty()) {
            flow.context = FlowContext.append(flow.context, BaseSync.merged(base, merge.baseSha(), head));
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "節點 " + flow.node + " 動手前合併 " + base + "@" + merge.baseSha()
                    + " 進 " + flow.branch + "@" + head + "，沒有衝突，系統已提交合併 commit");
            return;
        }
        flow.baseSync = new BaseSync.Round(flow.node, base, merge.baseSha(), head, merge.conflicts(), java.time.Instant.now().toString());
        flow.context = FlowContext.append(flow.context, BaseSync.instruction(flow.baseSync));
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "節點 " + flow.node + " 動手前合併 " + base + "@" + merge.baseSha()
                + " 進 " + flow.branch + "@" + head + "，衝突檔=" + merge.conflicts() + "，交由本輪角色先解衝突");
    }
    /**
     * 分段改派（{@link ProtectedPathFallback}）：需求要改原角色 runtime 必定寫不了、而且管理者允許改派的路徑時，
     * 先由 fallback 角色只改那些檔案，系統核對全部落在允許範圍後代為提交，其餘工作再由原角色完成。
     * #1020 整個節點交給 Codex：它寫不了 `.agents/`、跑不了 Gradle，只有 build.gradle.kts 改成。
     *
     * @return null 表示改派段不需要或已完成，接著由原角色執行；非 null 表示改派段沒完成，以它的結果作為本節點結果。
     */
    AgentRuntime.RuntimeResult runDelegatedPart(Task task, FlowRun flow, Node node) throws Exception {
        var fb = node.protectedPathFallback();
        if (fb == null || flow.dialogue) return null;
        // PR 衝突同步輪只解衝突：原計畫要改的受保護檔案已在原 PR 的 commit 裡，不重跑改派段。
        // 改派段的寫入稽核以本輪起點為準，會把合併帶進來的基準變更誤判成越權（#1055 同步第 1 輪）。
        // 舊版在同步輪留下的改派段 checkpoint 屬於另一個 runtime，原角色不能沿用，否則續跑會被跨引擎檢查擋下（#1055 08:33）。
        if (PullRequestSync.resolving(flow, flow.node)) {
            if (!sameRuntime(task.continuation(), flow.snapshot.definition().roles().get(node.role()))) task.continuation(null);
            return null;
        }
        var done = flow.delegatedParts.get(flow.node);
        if (done != null && Objects.equals(done.startHead(), flow.beforeHead)
                && (done.inputDigest() == null || (!CentralDispatch.enabled(flow) && sameRuntime(task.continuation(),
                        flow.snapshot.definition().roles().get(node.role()))))) return null;
        Role primaryRole = flow.snapshot.definition().roles().get(node.role());
        AgentRuntime primary = executor.runtimeFor(primaryRole.runtime());
        var needed = ProtectedPathFallback.needed(flow, node, task.requestText(), primary);
        if (needed.isEmpty()) return null;
        var need = needed.get();
        String inputDigest = ProtectedPathFallback.inputDigest(flow, node);
        if (done != null && (Objects.equals(done.role(), fb.role())
                || (Boolean.TRUE.equals(fb.programRules()) && Objects.equals(done.role(), node.role())))
                && inputDigest.equals(done.inputDigest())) {
            List<String> paths = need.delegated();
            boolean dirty = workspaces.uncommittedPaths(task.id()).stream().anyMatch(paths::contains);
            List<com.zipe.aiteam.workspace.WorkspaceManager.FileIdentity> identities = List.of();
            if (!dirty) {
                try { identities = workspaces.compareFiles(task.id(), done.head(), workspaces.headSha(task.id()), paths); }
                catch (com.zipe.aiteam.workspace.WorkspaceManager.WorkspaceException e) {
                    audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                            "無法核實改派目標內容，保守重新執行改派：" + Diagnostics.describe(e));
                }
            }
            if (!dirty && identities.size() == paths.size() && identities.stream()
                    .allMatch(com.zipe.aiteam.workspace.WorkspaceManager.FileIdentity::unchanged)) {
                flow.delegatedParts.put(flow.node, new FlowRun.DelegatedPart(done.role(), flow.beforeHead, done.head(),
                        done.files(), done.summary(), inputDigest));
                store.saveFlow(task.id(), flow);
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                        "沿用已完成的受保護路徑改派：相關契約與目標檔案內容未變，不重跑 " + fb.role());
                return null;
            }
        }
        if (tryProgramRules(task, flow, node, primaryRole, need, inputDigest)) return null;
        Role alternate = flow.snapshot.definition().roles().get(fb.role());
        String outside = need.outside().isEmpty() ? "" : "；需求另外提到 " + need.outside() + "，不在允許範圍內，不改派，"
                + node.role() + " 若真的要改會被拒絕並停下來問人";
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "受保護路徑分段改派：節點 " + flow.node + " 需修改 "
                + need.delegated() + "，原角色 " + node.role() + " 的 runtime 無法寫入，先由 " + fb.role() + " 只修改允許範圍 " + fb.paths()
                + " 內的檔案，其餘由 " + node.role() + " 完成" + outside);
        Node delegate = node.withRole(fb.role());
        // checkpoint 以節點為單位；兩段的 runtime 不同，只把相符的那一段交給對應角色續跑。
        Checkpoint saved = task.continuation();
        task.continuation(sameRuntime(saved, alternate) ? saved : null);
        // 上一輪留下未提交的修改不是改派段做的：記下動手前的內容，核對時只算改派段新改的檔案（dynamic-api #1002）。
        Map<String, String> leftover = workspaces.uncommittedStates(task.id());
        String segmentHead = workspaces.headSha(task.id());
        AgentRuntime.RuntimeResult result;
        try (var progress = new StageProgress(slack, store, task, FlowNotices.stepName(flow), props.progressIntervalSeconds(), true)) {
            flow.dispatchSegment = new CentralDispatch.Segment(delegate.role(), segmentHead, need.delegated());
            startReview(task,flow,delegate);
            result = executor.execute(task, flow, delegate);
        } catch (Exception e) {
            if (!(e instanceof DispatchInput.Rejected))
                auditDelegatedPart(task, flow, node, leftover, "分段改派 " + delegate.role(), segmentHead, Set.copyOf(need.delegated()));
            throw e;
        } finally {
            flow.dispatchSegment = null;
            task.continuation(sameRuntime(saved, primaryRole) ? saved : null);
        }
        List<String> files = auditDelegatedPart(task, flow, node, leftover, "分段改派 " + delegate.role(), segmentHead, Set.copyOf(need.delegated()));
        audit.record(task.id(), fb.role(), AuditLog.ACTION_RUNTIME, "節點=" + flow.node + "（分段改派）；配置=" + flow.snapshot.revision(),
                result.costEstimate(), result.sessionId());
        if (result.permissionDenials() != null && !result.permissionDenials().isEmpty())
            audit.record(task.id(), fb.role(), AuditLog.ACTION_DENIED, Diagnostics.toolFailures(result.permissionDenials()));
        JsonNode report = result.isError() ? null : result.structuredOutput();
        // 改派段本來就只做一部分：照指示不建置、如實填 PARTIAL 不是未完成。#1054 的 codex 兩次都把三份規則改好並提交，
        // 卻因 status=PARTIAL 被當成整個實作的結果，主實作段一次都沒跑，流程在分流與實作之間空轉。
        // PARTIAL 只在受保護檔案確實有改（本輪提交或本任務先前已提交）時才算完成，避免什麼都沒改就放行。
        String partStatus = report == null ? "" : report.path("status").asText();
        boolean reported = report != null && !com.zipe.aiteam.review.RequirementMemory.requested(flow,report)
                && FailureReport.blockingReason("generic", report) == null
                && !report.hasNonNull("boundary_conflict");
        boolean completed = reported && ("SUCCESS".equals(partStatus)
                || ("PARTIAL".equals(partStatus) && delegatedFilesChanged(task, flow, need.delegated(), files)));
        if (!completed || (flow.segmentDrift=reviewImplementation(task,flow,delegate,report))!=null) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "分段改派的改派段未完成，以它的報告作為節點 " + flow.node + " 的結果");
            return result;
        }
        flow.delegatedParts.put(flow.node, new FlowRun.DelegatedPart(fb.role(), flow.beforeHead, workspaces.headSha(task.id()),
                files, Diagnostics.clip(report.path("summary").asText(""), 2000), inputDigest));
        store.saveFlow(task.id(), flow);
        return null;
    }
    /** Opt-in program writer for already authorized rules; existing Codex delegation remains the fallback. */
    private boolean tryProgramRules(Task task, FlowRun flow, Node node, Role primaryRole,
                                    ProtectedPathFallback.Need need, String inputDigest) throws Exception {
        if (!"claude-code".equals(primaryRole.runtime()) || task.continuation() != null
                || !RulesProposal.eligible(node, need.delegated())) return false;
        if (need.delegated().stream().anyMatch(path -> RulesProposal.protectedBy(flow.snapshot.definition().project().protectedPaths(), path)
                || (node.scope() == Scope.LIMITED && !PathRules.allows(node.writablePaths(), path)))) return false;
        for (String id : node.requires() == null ? List.<String>of() : node.requires()) {
            Node prerequisite = flow.snapshot.definition().nodes().get(id);
            if (prerequisite == null || prerequisite.gate() != Gate.TEST_PLAN) continue;
            // 程式套用發生在實作階段，早於 VERIFICATION 的自動核准入口。
            flowNotices.autoApprovePlan(task, flow, id);
            if (PlanApproval.blockingReason(flow, id) != null) {
                audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE,
                        "rules 程式套用缺少已核准的測試計畫，使用既有改派：" + id);
                return false;
            }
        }
        if (workspaces.uncommittedPaths(task.id()).stream().anyMatch(need.delegated()::contains)) return false;
        Path cwd = workspaces.pathFor(task.id());
        List<RulesProposal.Original> originals;
        try { originals = RulesProposal.capture(cwd, need.delegated()); }
        catch (java.io.IOException e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "rules 程式套用前置不符，使用既有改派：" + Diagnostics.safe(e.getMessage()));
            return false;
        }
        String head = workspaces.headSha(task.id());
        Map<String, String> leftover = workspaces.uncommittedStates(task.id());
        // No active continuation was allowed above. Replace the previous stage's checkpoint with a
        // fresh current-node marker so quota/interrupt recovery never resumes that previous stage.
        // The proposal session itself is never resumed as an implementation session.
        store.saveCheckpoint(new Checkpoint(task.id(), flow.node, primaryRole.runtime(), Objects.toString(primaryRole.model(), ""),
                null, "\n工作目錄：" + cwd + "\nrules 唯讀提案未接續為實作 session；恢復時走既有受控改派。", head, null));
        AgentRuntime.RuntimeResult result;
        try (var inbox = flowDialogue.stageInbox(task, flow, node);
             var progress = new StageProgress(slack, store, task, FlowNotices.stepName(flow), props.progressIntervalSeconds(), true)) {
            result = executor.proposeRules(task, flow, node, originals);
        }
        if (result != null) audit.record(task.id(), node.role(), AuditLog.ACTION_RUNTIME,
                "節點=" + flow.node + "（唯讀 rules 修改提案）；配置=" + flow.snapshot.revision(), result.costEstimate(), result.sessionId());
        if (flowNotices.aborted(task) || engine.interruptRequests.containsKey(task.id())) return true;
        Map<String, byte[]> changes;
        try {
            if (result == null || result.isError() || (result.permissionDenials() != null && !result.permissionDenials().isEmpty()))
                throw new java.io.IOException("提案未成功或有工具拒絕");
            changes = RulesProposal.validate(result.structuredOutput(), originals);
            if (!Objects.equals(head, workspaces.headSha(task.id()))
                    || !inputDigest.equals(ProtectedPathFallback.inputDigest(flow, node))
                    || !originals.equals(RulesProposal.capture(cwd, need.delegated()))
                    || workspaces.uncommittedPaths(task.id()).stream().anyMatch(need.delegated()::contains))
                throw new java.io.IOException("提案產生後來源或契約已改變");
        } catch (java.io.IOException e) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "rules 提案未採用，使用既有改派：" + Diagnostics.safe(e.getMessage()));
            return false;
        }
        // No fallback after entering the writer: partial IO failure must stop downstream and publishing.
        RulesProposal.apply(cwd, originals, changes);
        List<String> files = auditDelegatedPart(task, flow, node, leftover, "rules 提案 " + node.role() + "，程式套用");
        flow.delegatedParts.put(flow.node, new FlowRun.DelegatedPart(node.role(), flow.beforeHead,
                workspaces.headSha(task.id()), files, "原實作角色提出 rules 修改，系統以原文 SHA-256 與允許清單核對後套用；不代表驗收通過", inputDigest));
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "rules 程式套用與逐檔稽核完成：" + need.delegated());
        return true;
    }
    private static boolean sameRuntime(Checkpoint checkpoint, Role role) {
        return checkpoint != null && checkpoint.runtime().equals(role.runtime())
                && Objects.equals(checkpoint.model(), Objects.toString(role.model(), ""));
    }
    /** 改派段要改的受保護檔案，這一輪有提交，或本任務先前就已提交過（重跑的改派段沒有新變更是正常的）。 */
    private boolean delegatedFilesChanged(Task task, FlowRun flow, List<String> delegated, List<String> committedNow) throws Exception {
        if (!committedNow.isEmpty()) return true;
        if (flow.comparisonBase == null) return false;
        List<String> changed = workspaces.auditPaths(task.id(), flow.comparisonBase);
        return delegated.stream().anyMatch(changed::contains);
    }
    /**
     * 改派段的變更必須全部落在允許範圍；通過後由系統代為提交（Codex 沙箱不能寫 .git）。回傳改派段變更的檔案。
     * 動手前就未提交、內容也沒變的檔案不算它的變更：在允許範圍內的（例如上一次改派段改好未提交的）照樣代為提交，
     * 範圍外的不提交，留給原角色。
     */
    private List<String> auditDelegatedPart(Task task, FlowRun flow, Node node, Map<String, String> leftover, String source) throws Exception {
        return auditDelegatedPart(task, flow, node, leftover, source, flow.beforeHead, ProtectedPathFallback.allowedFiles(flow, node));
    }
    private List<String> auditDelegatedPart(Task task, FlowRun flow, Node node, Map<String, String> leftover, String source,
                                           String startHead, Set<String> planned) throws Exception {
        if (startHead == null) throw new SecurityException("缺少改派段的起始 commit，不能核實寫入範圍");
        var fb = node.protectedPathFallback();
        List<String> all = BaseSync.resolving(flow, flow.node) ? implementationPaths(task, flow, node)
                : workspaces.auditPaths(task.id(), startHead);
        Map<String, String> now = workspaces.contentStates(task.id(), all.stream().filter(leftover::containsKey).toList());
        List<String> untouched = all.stream().filter(p -> leftover.containsKey(p) && leftover.get(p).equals(now.get(p))).toList();
        List<String> bad = ProtectedPathFallback.partViolations(all.stream().filter(p -> !untouched.contains(p)).toList(), fb, planned);
        if (!bad.isEmpty()) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_DENIED, "分段改派越權：" + bad);
            throw new SecurityException("改派段修改了允許範圍以外的路徑，禁止下游與發布：" + bad);
        }
        List<String> others = untouched.stream().filter(p -> !ProtectedPathFallback.partViolations(List.of(p), fb, planned).isEmpty()).toList();
        if (!others.isEmpty())
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "分段改派核對略過動手前就未提交且內容未變的檔案（留給原角色）：" + others);
        List<String> changed = all.stream().filter(p -> !others.contains(p)).toList();
        List<String> dirty = workspaces.uncommittedPaths(task.id()).stream().filter(changed::contains).toList();
        if (!dirty.isEmpty()) {
            String head = workspaces.commitPaths(task.id(), dirty, "任務 #" + task.id() + " 受保護檔案（" + source + "，系統核對後代為提交）");
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "分段改派核對通過，系統代為提交 "
                    + dirty.size() + " 個檔案：" + String.join(", ", dirty) + "；commit=" + head);
        }
        return changed;
    }
    /**
     * 改派的實作跑完（或失敗）後由系統核對實際變更，不採信 agent：碰到禁止清單、或原 runtime 的受保護路徑卻不在允許範圍，
     * 就停止並禁止下游與發布。通過後把未提交的修改由系統代為提交（Codex 沙箱不能寫 .git）。
     */
    void auditFallback(Task task, FlowRun flow, Node node, Node acting) throws Exception {
        if (acting == node || node.protectedPathFallback() == null) return;
        if (flow.beforeHead == null) throw new SecurityException("缺少改派實作的起始 commit，不能核實寫入範圍");
        AgentRuntime primary = executor.runtimeFor(flow.snapshot.definition().roles().get(node.role()).runtime());
        List<String> changed = implementationPaths(task, flow, node);
        List<String> bad = ProtectedPathFallback.violations(changed, node.protectedPathFallback(), primary);
        if (!bad.isEmpty()) {
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_DENIED, "改派實作越權：" + bad);
            throw new SecurityException("改派的實作修改了不允許的路徑，禁止下游與發布：" + bad);
        }
        List<String> dirty = workspaces.uncommittedPaths(task.id());
        if (!dirty.isEmpty()) {
            String head = workspaces.commitPaths(task.id(), dirty, "任務 #" + task.id() + " 實作（改派 " + acting.role() + "，系統核對後代為提交）");
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "改派實作核對通過，系統代為提交 "
                    + dirty.size() + " 個檔案：" + String.join(", ", dirty) + "；commit=" + head);
        }
    }
    /** 固定操作的輸出目錄不屬於產品變更：排除後不進寫入稽核、也不會被代為提交（見 WorkspaceManager.excludeOutputDirs）。 */
    void excludeOperationOutputs(Task task, FlowRun flow) throws Exception {
        Set<String> dirs = new java.util.TreeSet<>(OperationContract.outputDirs(flow.snapshot.definition()));
        // 系統代跑的請求佇列（SystemOperationRunner）也不是產品變更；agent 自行 commit 時不能帶進去。
        if (flow.snapshot.definition().nodes().values().stream().anyMatch(Node::runsSystemOperations))
            dirs.add(SystemOperationRunner.QUEUE);
        if (!dirs.isEmpty()) workspaces.excludeOutputDirs(task.id(), dirs);
    }
    void auditScope(Task task, FlowRun flow, Node node) throws Exception {
        var immutable = com.zipe.aiteam.agents.AgentPolicy.immutablePaths(flow);
        if (node.scope() == Scope.WORKSPACE && flow.beforeHead != null
                && (AgentDispatch.enabled(node) || !immutable.isEmpty())
                && implementationPaths(task, flow, node).stream().anyMatch(path ->
                    PathRules.allows(immutable,path) || AgentDispatch.enabled(node) && ProtectedPathFallback.denied(path)))
            throw new SecurityException("自主派工實作修改了禁止的工具行為或版控路徑");
        if (!node.workspace() || node.scope() != Scope.LIMITED) return;
        if (flow.beforeHead == null) throw new SecurityException("缺少限寫階段起始 commit，不能核實寫入範圍");
        for (String path : workspaces.auditPaths(task.id(), flow.beforeHead)) {
            if (node.gate() == Gate.SERVICE && ServiceDelivery.sensitivePath(path))
                throw new SecurityException("服務建置不得修改真實機密檔：" + path);
            if (!PathRules.allows(node.writablePaths(), path) || PathRules.allows(flow.snapshot.definition().project().protectedPaths(), path))
                throw new SecurityException("限寫階段越權，禁止下游與發布：" + path);
        }
    }
    static List<String> verificationOwners(FlowRun flow,List<String> paths) {
        var team=flow.snapshot.definition();
        var current=team.nodes().get(flow.node);
        return team.nodes().entrySet().stream()
                .filter(e -> e.getValue().gate()==Gate.VERIFICATION && e.getValue().scope()==Scope.LIMITED)
                .filter(e -> e.getKey().equals(flow.node) || current.gate()==Gate.REVIEW
                        && flow.receipts.containsKey(e.getKey()) && flow.node.equals(e.getValue().next()))
                .filter(e -> !paths.isEmpty() && paths.stream().noneMatch(path -> path.equals(".git") || path.startsWith(".git/")
                        || !PathRules.allows(e.getValue().writablePaths(),path)
                        || PathRules.allows(team.project().protectedPaths(),path)))
                .map(Map.Entry::getKey).toList();
    }

    /** 系統代為提交驗收補的測試；成功時已把流程指回驗收節點。 */
    boolean commitVerificationChanges(Task task, FlowRun flow) throws Exception {
        var nodes = flow.snapshot.definition().nodes();
        List<String> paths = workspaces.uncommittedPaths(task.id());
        var owners = verificationOwners(flow,paths);
        if (owners.size()!=1) return false;
        String verificationId=owners.getFirst();
        String head = workspaces.commitPaths(task.id(), paths, "測試: 保存驗收補充的測試（系統代為提交）");
        // Capture the previous deployment while its report and original head still agree.
        // The existing carry check revalidates paths, pin, successful job and target generation.
        nodes.forEach((id, candidate) -> {
            if (candidate.gate() == Gate.SERVICE && ServiceDelivery.postDevelopment(candidate)
                    && verificationId.equals(candidate.next())) ReceiptReuse.retire(flow,id);
        });
        flow.independentEvidence = null;
        flow.node = verificationId;
        flow.activeNode = null;
        task.continuation(null);
        store.saveFlow(task.id(), flow);
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RECOVERY,
                "驗收補充的測試在允許路徑內，系統代為提交 " + paths.size() + " 個檔案：" + String.join(", ", paths)
                        + "；commit=" + head + "；回到 " + verificationId + " 在新版本重驗，未消耗自動處理額度");
        return true;
    }
}
