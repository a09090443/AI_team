package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.task.Task;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 只追蹤明列的相容路由。低使用率不能自行變更任何執行或核准規則。 */
@Component
final class BranchRetirement {
    static final String POLICY = "verification-owner-v1";
    static final String DOCUMENT = "document-routing-v1";
    static final String MARK = "[branch-retirement:" + POLICY + "]";
    static final String LEGACY = "BRANCH_LEGACY", AGENT = "BRANCH_AGENT", UNAVAILABLE = "BRANCH_UNAVAILABLE";
    static final String DECIDED = "BRANCH_DECIDED", VERIFIED = "BRANCH_VERIFIED", REVIEW = "BRANCH_REVIEW";
    private static final String TRACE = "_branch_trace";
    private static final int MIN_TASKS = 10;
    private static final Duration WINDOW = Duration.ofDays(30);
    private final JdbcTemplate db;
    private final String repository;

    BranchRetirement(JdbcTemplate db, @Value("${AI_TEAM_RETIREMENT_REPOSITORY:}") String repository) {
        this.db = db;
        this.repository = repository;
    }

    static String scope(String repository) {
        return scope(POLICY,repository);
    }

    private static String scope(String policy, String repository) {
        return policy + ":" + Traceability.digest(TextNode.valueOf(repository)) + ":";
    }

    /** 觀察 light 純內容計畫的選路。保留 Git、文件內容、真人核准與獨立驗證等所有安全檢查。 */
    static void observeDocument(AuditLog audit, Task task, FlowRun flow) {
        flow.documentReviewTrace=null;
        SandboxE2e.documentDeployment(flow).ifPresent(ignored -> {
            String trace=scope(DOCUMENT,flow.snapshot.repository())+UUID.randomUUID();
            boolean reviewed=flow.requirementSeal!=null;
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,reviewed ? AGENT : LEGACY,trace);
            if (reviewed) {
                flow.documentReviewTrace=trace;
                audit.record(task.id(),AuditLog.ACTOR_SYSTEM,DECIDED,trace);
            }
        });
    }

    static String observe(AuditLog audit, Task task, FlowRun flow, WorkScheduler.FailureRoute route) {
        String trace = scope(flow.snapshot.repository()) + UUID.randomUUID();
        audit.record(task.id(), AuditLog.ACTOR_SYSTEM, route.observation(), trace);
        return trace;
    }

    static void mark(ObjectNode finding, String trace, String dispatcher) {
        finding.put(TRACE, trace).put("_branch_dispatcher", dispatcher);
    }

    /** 只接受實際通過報告及路由檢查的分流，不採用模型自述的完成狀態。 */
    static void decided(AuditLog audit, Task task, FlowRun flow) {
        flow.blockedFindings.values().stream()
                .filter(f -> f.hasNonNull(TRACE) && flow.node.equals(f.path("_branch_dispatcher").asText()))
                .forEach(f -> audit.record(task.id(), AuditLog.ACTOR_SYSTEM, DECIDED, f.path(TRACE).asText()));
    }

    /** 只在新收據通過 blockingReason 後呼叫。既有收據、沿用、略過或其他指令都不算。 */
    static void verified(AuditLog audit, Task task, FlowRun flow) {
        JsonNode finding = flow.blockedFindings.get(flow.node);
        var receipt = flow.independentEvidence;
        if (flow.documentReviewTrace!=null && receipt!=null && receipt.docOnly()
                && flow.requirementSeal!=null && flow.requirementSeal.baseline().equals(receipt.baseline())
                && SandboxE2e.documentRoute(flow).isPresent())
            audit.record(task.id(),AuditLog.ACTOR_SYSTEM,VERIFIED,flow.documentReviewTrace);
        if (finding == null || !finding.hasNonNull(TRACE) || receipt == null || receipt.docOnly()) return;
        var argv = new java.util.ArrayList<String>();
        finding.path("argv").forEach(a -> argv.add(a.asText()));
        if (receipt.commands().stream().anyMatch(c -> c.exitCode() == 0 && c.argv().equals(argv))
                && (receipt.decisions() == null || receipt.decisions().stream()
                    .anyMatch(d -> d.action() == VerificationPlan.Action.RUN && d.argv().equals(argv))))
            audit.record(task.id(), AuditLog.ACTOR_SYSTEM, VERIFIED, finding.path(TRACE).asText());
    }

    record Window(boolean mature, int legacy, int unavailable, int attempts, int tasks, int proven) {
        boolean candidate() { return mature && legacy == 0 && unavailable == 0 && tasks >= MIN_TASKS; }
        boolean ready() { return candidate() && attempts == proven; }
    }

    Window evaluate(String repo, Instant now) {
        return evaluate(POLICY,repo,now);
    }

    Window evaluate(String policy, String repo, Instant now) {
        // 以唯一事件配對，重複投遞或重驗不得灌高成功數。舊快照只要仍使用舊路由就會擋下。
        return db.queryForObject("""
                WITH observations AS (
                  SELECT id, task_id, action, detail, julianday(at) AS observed
                  FROM audit_log WHERE actor='system' AND task_id IS NOT NULL AND action IN (?,?,?)
                    AND instr(detail,?)=1 AND julianday(at)<=julianday(?)
                ), recent AS (
                  SELECT * FROM observations WHERE observed>=julianday(?)
                )
                SELECT EXISTS(SELECT 1 FROM observations WHERE observed<=julianday(?)),
                    count(*) FILTER (WHERE action=?), count(*) FILTER (WHERE action=?),
                    count(*) FILTER (WHERE action=?), count(DISTINCT task_id) FILTER (WHERE action=?),
                    count(*) FILTER (WHERE action=? AND EXISTS (
                      SELECT 1 FROM audit_log d JOIN audit_log v ON v.task_id=d.task_id AND v.detail=d.detail
                      WHERE d.task_id=r.task_id AND d.detail=r.detail AND d.actor='system' AND v.actor='system'
                        AND d.action=? AND v.action=? AND r.id<d.id AND d.id<v.id AND julianday(v.at)<=julianday(?)
                    ))
                FROM recent r
                """, (rs, i) -> new Window(rs.getBoolean(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getInt(6)), LEGACY, AGENT, UNAVAILABLE, scope(policy,repo), now.toString(),
                now.minus(WINDOW).toString(), now.minus(WINDOW).toString(),
                LEGACY, UNAVAILABLE, AGENT, AGENT, AGENT, DECIDED, VERIFIED, now.toString());
    }

    @FunctionalInterface
    interface Submit { void open(TeamDefinition.Snapshot snapshot, String owner, String request); }

    /** 由單一實例的發布事件觸發。任務標記同時是跨重啟的防重鍵，發布失敗不觸發。 */
    synchronized void published(Task source, FlowRun flow, TeamCatalog catalog, AiTeamProperties props,
                                AuditLog audit, Submit submit) {
        try {
            Instant now = Instant.now();
            var documents=evaluate(DOCUMENT,flow.snapshot.repository(),now);
            if (documents.candidate()) audit.record(source.id(),AuditLog.ACTOR_SYSTEM,REVIEW,DOCUMENT+" "+documents);
            var window = evaluate(flow.snapshot.repository(), now);
            if (!window.candidate()) return;
            audit.record(source.id(), AuditLog.ACTOR_SYSTEM, REVIEW, POLICY + " " + window);
            if (repository.isBlank() || !window.ready()) return;
            var next = catalog.snapshot();
            String owner = flow.acceptanceOwner;
            if (!Path.of(repository).isAbsolute() || !repository.equals(next.repository()) || !repository.equals(flow.snapshot.repository())
                    || !Files.isRegularFile(Path.of(repository).resolve(
                        "orchestrator/src/main/java/com/zipe/aiteam/flow/WorkScheduler.java"))
                    || !AutonomousResolution.enabled(next.definition()) || next.definition().project().verification() == null
                    || !source.slackChannel().equals(props.channelId()) || owner == null || !props.allowedUsers().contains(owner)
                    || source.requestText().startsWith(MARK)) return;
            // 已建立的 PR 也算在途。結案後至少再累積一個完整觀察期，才能重新評估。
            if (db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM task WHERE instr(request_text,?)=1
                      AND (state NOT IN ('COMPLETED','FAILED','ABORTED') OR julianday(updated_at)>=julianday(?)))
                    """, Boolean.class, MARK, now.minus(WINDOW).toString())) return;
            submit.open(next, owner, MARK + " 評估並重構 WorkScheduler.failureTarget 中直接交回實作的相容路由。"
                    + "近 30 日統計 " + window + "。先核對所有配置與舊快照相容性，用測試重播舊版、新版及失敗案例。"
                    + "只有替代能力與相容性都能證實才移除多餘判斷，否則保留並列出證據缺口。"
                    + "禁止改動授權、核准、證據、沙箱、重試上限、CI 門檻或降低測試要求。"
                    + "比較整個 flow 的分支變化，執行 Maven 回歸及文件驗證，附可查核的結果並沿正常 PR 流程交付。");
        } catch (Exception error) {
            audit.record(source.id(), AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR,
                    "相容路由評估或派工失敗，原 PR 不受影響：" + error.getClass().getSimpleName());
        }
    }
}
