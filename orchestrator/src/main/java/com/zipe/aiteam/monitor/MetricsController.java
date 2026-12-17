package com.zipe.aiteam.monitor;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnWebApplication
public class MetricsController {
    private final JdbcTemplate db;
    static final int LIMIT=5000;
    public MetricsController(JdbcTemplate db) { this.db=db; }

    @GetMapping("/monitor/api/metrics")
    public Map<String,Object> metrics(@RequestParam(required=false) String task) {
        if (task!=null && !task.matches("[0-9]{1,12}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var result=new LinkedHashMap<String,Object>();
        result.put("epoch",db.queryForList("SELECT started_at FROM agent_metric_epoch",String.class));
        if (task==null) result.put("changes",db.queryForList("""
            SELECT observed_at AS at,revision,role_id AS role,node_id AS node,runtime,model,effort
            FROM agent_model_revision ORDER BY seq DESC LIMIT 300"""));
        var data=read(task);
        result.put("truncated",data.size()>LIMIT);
        if (data.size()>LIMIT) data.removeFirst();
        QualityEvidence.link(data);
        result.put("calls",data);
        return result;
    }

    private List<Map<String,Object>> read(String task) {
        String filter=task==null?"":" WHERE task_id=?";
        String sql="""
            WITH recent AS (SELECT rowid seq,* FROM agent_execution %s ORDER BY rowid DESC LIMIT 5001),
            usage AS (
              SELECT u.execution_id,
                CASE WHEN count(input_tokens)=count(*) THEN sum(input_tokens) END AS inp,
                CASE WHEN count(output_tokens)=count(*) THEN sum(output_tokens) END AS outp,
                sum(cache_read_tokens) AS "cacheRead",sum(cache_write_tokens) AS "cacheWrite",
                sum(reasoning_tokens) AS reasoning,group_concat(DISTINCT actual_model) AS actual
              FROM recent JOIN agent_model_usage u ON recent.execution_id=u.execution_id GROUP BY u.execution_id)
            SELECT e.execution_id AS id,e.task_id AS task,e.role_id AS role,e.node_id AS node,e.runtime,
              nullif(e.requested_model,'') AS model,e.reasoning_effort AS effort,e.config_revision AS revision,
              e.call_type AS kind,e.gate,e.visit,e.resumed,coalesce(e.started_at,e.finished_at) AS at,
              e.elapsed_ms AS ms,e.status,e.reported_cost_usd AS cost,e.audit_id AS audit,
              s.session_hash AS "sessionKey",s.pricing_note AS "pricingNote",
              pr.estimated_usd AS estimate,pr.pricing_revision AS pricing,u.inp,u.outp,u."cacheRead",u."cacheWrite",u.reasoning,u.actual,
              o.event_type AS event,o.category,o.baseline,o.head,o.before_head AS "beforeHead",
              o.report_sha AS "reportSha",o.independent,o.next_node AS next,t.state,t.created_at AS "taskStart",t.updated_at AS "taskEnd"
            FROM recent e LEFT JOIN usage u ON e.execution_id=u.execution_id
            LEFT JOIN agent_outcome_event o ON o.execution_id=e.execution_id
            LEFT JOIN agent_session_usage s ON s.execution_id=e.execution_id
            LEFT JOIN agent_price_estimate pr ON pr.execution_id=e.execution_id
            LEFT JOIN task t ON t.id=e.task_id ORDER BY e.seq
            """.formatted(filter);
        return db.queryForList(sql,task==null?new Object[0]:new Object[]{task});
    }
}
