package com.zipe.aiteam.runtime;

import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.runtime.AgentRuntime.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;

/** Optional telemetry. Never persist prompts, session ids, provider errors or raw output. */
@Component
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name="AI_TEAM_METRICS_ENABLED", havingValue="true")
public class ExecutionMetrics {
    public static final ExecutionMetrics OFF = new ExecutionMetrics(null);
    private static final Pattern OLD = Pattern.compile("^節點=([a-zA-Z0-9_.-]+)；配置=([a-f0-9]{64})(?:；|$)");
    private final JdbcTemplate db;

    public ExecutionMetrics(JdbcTemplate db) {
        this.db = db;
        if (db != null) safe(() -> {
            db.update("UPDATE agent_execution SET status='INTERRUPTED' WHERE status='RUNNING'");
            db.update("INSERT OR IGNORE INTO agent_metric_epoch SELECT 1,?,coalesce(max(id),0) FROM audit_log", now());
            backfill();
        });
    }

    private void backfill() {
        var rows = db.queryForList("""
                SELECT id,task_id,actor,at,substr(detail,1,200) AS head,cost_usd FROM audit_log
                WHERE id <= (SELECT audit_boundary FROM agent_metric_epoch WHERE id=1)
                AND action='RUNTIME_CALL' AND actor <> 'system' AND detail LIKE '節點=%'
                AND NOT EXISTS(SELECT 1 FROM agent_execution WHERE audit_id=audit_log.id)
                ORDER BY id LIMIT 5000""");
        for (var row : rows) {
            var m = OLD.matcher(String.valueOf(row.get("head")));
            if (m.find()) db.update("""
                INSERT OR IGNORE INTO agent_execution(execution_id,task_id,node_id,role_id,config_revision,
                call_type,finished_at,status,reported_cost_usd,audit_id) VALUES(?,?,?,?,?,'HISTORY',?,'UNKNOWN',?,?)""",
                "audit-"+row.get("id"),row.get("task_id"),m.group(1),row.get("actor"),m.group(2),
                row.get("at"),row.get("cost_usd"),row.get("id"));
        }
    }

    private static String now() { return Instant.now().toString(); }
    private void safe(Runnable work) {
        try { work.run(); }
        catch (RuntimeException e) {
            LoggerFactory.getLogger(ExecutionMetrics.class).warn("統計紀錄不完整：{}",e.getClass().getSimpleName());
        }
    }

    public RuntimeResult run(FlowRun flow, String kind, String role, AgentRuntime runtime, RuntimeRequest req,
                             Consumer<String> session) throws RuntimeExecutionException {
        if (db == null) return runtime.execute(req,session);
        String id = UUID.randomUUID().toString();
        safe(() -> {
            var snap = flow == null ? null : flow.snapshot;
            var node = snap == null ? null : snap.definition().nodes().get(flow.node);
            db.update("""
                INSERT INTO agent_execution(execution_id,task_id,node_id,role_id,runtime,requested_model,
                reasoning_effort,config_revision,call_type,gate,resumed,started_at,status,visit)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?, 'RUNNING',?)""",
                id,req.taskId(),flow == null ? req.role() : flow.node,role,runtime.id(),req.model(),
                req.reasoningEffort(),snap == null ? null : snap.revision(),
                flow != null && flow.dialogue ? "DIALOGUE" : kind,
                node == null ? null : Objects.toString(node.gate(),null),req.resumeSessionId()!=null?1:0,now(),
                flow == null ? null : flow.visits.get(flow.node));
        });
        long start = System.nanoTime();
        try {
            var result = runtime.execute(req,session);
            finish(id,start,result != null && !result.isError() ? "OK" : "ERROR",result);
            return result;
        } catch (RuntimeExecutionException | RuntimeException e) {
            finish(id,start,e instanceof RuntimeTimedOut ? "TIMEOUT" :
                    Thread.currentThread().isInterrupted() || e instanceof java.util.concurrent.CancellationException
                    ? "CANCELLED" : "ERROR",null);
            throw e;
        }
    }

    private void finish(String id,long start,String state,RuntimeResult result) {
        long ms = (System.nanoTime()-start)/1_000_000;
        safe(() -> {
            if (db.update("UPDATE agent_execution SET finished_at=?,elapsed_ms=?,status=?,reported_cost_usd=? WHERE execution_id=?",
                    now(),ms,state,result==null?null:result.costEstimate(),id)!=1 || result==null || result.usage()==null) return;
            int i=0;
            for (var u:result.usage()) db.update("INSERT INTO agent_model_usage VALUES(?,?,?,?,?,?,?,?,?)",
                    id,i++,u.actual(),u.input(),u.output(),u.read(),u.write(),u.reasoning(),u.cost());
        });
    }
}
