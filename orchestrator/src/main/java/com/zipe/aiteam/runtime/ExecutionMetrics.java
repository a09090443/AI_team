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
    private final com.fasterxml.jackson.databind.JsonNode prices = rates(System.getenv("AI_TEAM_METRICS_PRICES"));

    static com.fasterxml.jackson.databind.JsonNode rates(String value) {
        try {
            if (value!=null && !value.isBlank()) return new com.fasterxml.jackson.databind.ObjectMapper().readTree(value);
        } catch (Exception invalid) {
            LoggerFactory.getLogger(ExecutionMetrics.class).warn("用量估價設定無效，略過估算");
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    record Quote(Double usd, String note) {}

    private static double charge(Long tokens, com.fasterxml.jackson.databind.JsonNode rate, String key) {
        if (tokens == null || tokens == 0) return 0;
        var unit = rate.path(key);
        return tokens > 0 && unit.isNumber() && unit.asDouble() >= 0 ? tokens * unit.asDouble() : Double.NaN;
    }

    static Quote estimate(com.fasterxml.jackson.databind.JsonNode price, List<ModelUsage> usage,
                          String runtime, String requested) {
        if (usage==null || usage.isEmpty()) return new Quote(null,"缺用量");
        if (price.path("revision").asText("").isBlank()) return new Quote(null,"未設定費率版");
        double total=0;
        boolean fallback=false;
        for (var u:usage) {
            boolean configured=u.actual()==null || u.actual().isBlank();
            String model=configured ? requested : u.actual();
            if (model==null || model.isBlank()) return new Quote(null,"缺模型");
            fallback |= configured;
            var models=price.path("models");
            var rate=models.path(runtime+":"+model);
            if (rate.isMissingNode()) rate=models.path(model);
            if (!rate.isObject()) return new Quote(null,"缺模型費率");
            if (u.input()==null || u.output()==null) return new Quote(null,"缺用量");
            long input=u.input();
            if ("codex".equals(runtime)) {
                if (u.read()==null || u.read()>input) return new Quote(null,"快取用量不明");
                input-=u.read();
            }
            total+=charge(input,rate,"input")+charge(u.output(),rate,"output")
                    +charge(u.read(),rate,"cacheRead")+charge(u.write(),rate,"cacheWrite");
            if ("opencode".equals(runtime)) total+=charge(u.reasoning(),rate,"reasoning");
        }
        return Double.isFinite(total) ? new Quote(total/1_000_000,fallback?"含指定模型":"回報模型")
                : new Quote(null,"分項費率不完整");
    }

    public ExecutionMetrics(JdbcTemplate db) {
        this.db = db;
        if (db != null) safe(() -> {
            db.update("UPDATE agent_execution SET status='INTERRUPTED' WHERE status='RUNNING'");
            db.update("INSERT INTO agent_metric_epoch SELECT 1,?,coalesce(max(id),0) FROM audit_log WHERE true ON CONFLICT DO NOTHING", now());
            backfill();
        });
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.zipe.aiteam.flow.TeamCatalog catalog;

    // Socket Mode blocks the runner before ApplicationReadyEvent can fire.
    @jakarta.annotation.PostConstruct
    public void observeConfiguration() {
        if (catalog==null || !catalog.enabled()) return;
        safe(() -> {
            var snap=catalog.snapshot();
            var team=snap.definition();
            team.roles().forEach((key,r)->observe(snap.revision(),key,"",r));
            team.nodes().forEach((key,node)->{
                if (node.role()!=null) observe(snap.revision(),node.role(),key,node.executionRole(team));
            });
        });
    }

    private void observe(String revision,String key,String node,com.zipe.aiteam.flow.TeamDefinition.Role role) {
        db.update("""
            INSERT INTO agent_model_revision(observed_at,revision,role_id,node_id,runtime,model,effort)
            SELECT ?,?,?,?,?,?,? WHERE NOT EXISTS (
              SELECT 1 FROM (SELECT * FROM agent_model_revision WHERE role_id=? AND node_id=? ORDER BY seq DESC LIMIT 1)
              WHERE runtime=? AND model IS NOT DISTINCT FROM ? AND effort IS NOT DISTINCT FROM ?)""",
            now(),revision,key,node,role.runtime(),role.model(),role.reasoningEffort(),key,node,
            role.runtime(),role.model(),role.reasoningEffort());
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
                INSERT INTO agent_execution(execution_id,task_id,node_id,role_id,config_revision,
                call_type,finished_at,status,reported_cost_usd,audit_id) VALUES(?,?,?,?,?,'HISTORY',?,'UNKNOWN',?,?) ON CONFLICT DO NOTHING""",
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
        if (flow != null && "STAGE".equals(kind)) flow.metricExecution=id;
        if (flow != null && Set.of("DISPATCH","DISPATCH_RECOVERY","LIVE_REVIEW").contains(kind))
            flow.lastDispatchExecution=id;
        safe(() -> {
            var snap = flow == null ? null : flow.snapshot;
            var node = snap == null ? null : snap.definition().nodes().get(flow.node);
            db.update("""
                INSERT INTO agent_execution(execution_id,task_id,node_id,role_id,runtime,requested_model,
                reasoning_effort,config_revision,call_type,gate,resumed,started_at,status,visit)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?, 'RUNNING',?)""",
                id,req.taskId(),flow == null ? req.role() : flow.node,role,runtime.id(),req.model(),
                req.reasoningEffort(),snap == null ? null : snap.revision(),
                flow != null && flow.dialogue && !"LIVE_REVIEW".equals(kind) ? "DIALOGUE" : kind,
                node == null ? null : Objects.toString(node.gate(),null),req.resumeSessionId()!=null?1:0,now(),
                flow == null ? null : flow.visits.get(flow.node));
        });
        long start = System.nanoTime();
        try {
            var result = runtime.execute(req,session);
            finish(id,start,result != null && !result.isError() ? "OK" : "ERROR",result,runtime.id(),req);
            return result;
        } catch (RuntimeExecutionException | RuntimeException e) {
            finish(id,start,e instanceof RuntimeTimedOut ? "TIMEOUT" :
                    Thread.currentThread().isInterrupted() || e instanceof java.util.concurrent.CancellationException
                    ? "CANCELLED" : "ERROR",null,runtime.id(),req);
            throw e;
        }
    }

    public void decision(FlowRun flow, String task, com.fasterxml.jackson.databind.JsonNode report,
                         boolean accepted, boolean resend, boolean consulting, boolean gateBlocked, String next) {
        if (db == null) return;
        safe(() -> {
            String id=flow.metricExecution;
            if (id==null || flow.dialogue) return;
            var node=flow.snapshot.definition().nodes().get(flow.node);
            String gate=Objects.toString(node.gate(),"");
            String head=accepted && node.workspace()?flow.heads.get(flow.node):flow.beforeHead;
            String event=consulting?"CONSULT":resend?"RESEND":accepted?"ACCEPTED":"BLOCKED";
            String category="UNCLASSIFIED";
            if (accepted) category="CONTRACT";
            else if (consulting || resend) category="PROTOCOL";
            else if (gateBlocked && ("VERIFICATION".equals(gate) && "FAIL".equals(report.path("verdict").asText())
                    && report.path("scenario_results").size()>0 || "REVIEW".equals(gate) && report.path("blockers").size()>0))
                category="FINDING";
            var evidence=flow.independentEvidence;
            boolean independent=evidence!=null && head!=null && head.equals(evidence.head())
                    && Objects.equals(evidence.configuration(),flow.snapshot.revision())
                    && Objects.equals(flow.baselineRevision,evidence.baseline()) && task.equals(evidence.taskId());
            db.update("""
                INSERT INTO agent_outcome_event(execution_id,event_type,category,baseline,head,before_head,
                report_sha,independent,next_node,created_at)
                SELECT execution_id,?,?,?,?,?,?,?,?,? FROM agent_execution WHERE execution_id=? AND task_id=?
                AND node_id=? AND call_type='STAGE' AND status='OK' ON CONFLICT DO NOTHING""",
                event,category,flow.baselineRevision,head,flow.beforeHead,com.zipe.aiteam.flow.Traceability.digest(report),
                independent?1:0,next,now(),id,task,flow.node);
        });
    }

    private static String fingerprint(String runtime, String session) {
        if (session==null || session.isBlank()) return null;
        try {
            var digest=java.security.MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((runtime+"\0"+session).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void finish(String id,long start,String state,RuntimeResult result,String runtime,RuntimeRequest req) {
        long ms = (System.nanoTime()-start)/1_000_000;
        safe(() -> {
            if (db.update("UPDATE agent_execution SET finished_at=?,elapsed_ms=?,status=?,reported_cost_usd=? WHERE execution_id=?",
                    now(),ms,state,result==null?null:result.costEstimate(),id)!=1) return;
            String session=result!=null && result.sessionId()!=null ? result.sessionId() : req.resumeSessionId();
            var usage=result==null ? null : result.usage();
            var quote=estimate(prices,usage,runtime,req.model());
            db.update("INSERT INTO agent_session_usage VALUES(?,?,?)",id,fingerprint(runtime,session),quote.note());
            if (usage==null) return;
            int i=0;
            for (var u:result.usage()) db.update("INSERT INTO agent_model_usage VALUES(?,?,?,?,?,?,?,?,?)",
                    id,i++,u.actual(),u.input(),u.output(),u.read(),u.write(),u.reasoning(),u.cost());
            if (quote.usd()!=null) db.update("INSERT INTO agent_price_estimate VALUES(?,?,?)",
                    id,prices.path("revision").asText(),quote.usd());
        });
    }
}
