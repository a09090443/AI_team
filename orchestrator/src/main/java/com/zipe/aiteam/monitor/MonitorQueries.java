package com.zipe.aiteam.monitor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 監控頁的唯讀查詢。刻意共用主服務的 JdbcTemplate（Hikari 只有 1 條連線、SQLite 未開 WAL）：
 * 另開連線讀取會讓主服務寫入撞上 SQLITE_BUSY；共用連線則只是排隊，每個查詢都有上限，佔用時間很短。
 */
@Component
@ConditionalOnWebApplication
public class MonitorQueries {
    static final int MAX_TASKS = 200;
    static final int MAX_AUDIT = 500;
    static final int MAX_METRIC_ROWS = 5000;

    private final JdbcTemplate jdbc;
    final ArchivedInputs inputs;

    public MonitorQueries(JdbcTemplate jdbc) { this.jdbc = jdbc; this.inputs = new ArchivedInputs(jdbc,System.getenv("AI_TEAM_ARTIFACT_SCOPE")); }

    public record TaskRow(String id, String state, String requester, String request, String createdAt, String updatedAt,
                          String node, String activeNode, boolean dialogue, String continuationOf, String successor,
                          boolean blocked) {}

    public record StateCount(String state, long count) {}

    public record StageReport(long id, String node, String at, String report) {}

    /** 每種來源各自固定讀取上界。分頁之間不佔用服務唯一的連線。 */
    public Map<String,Long> historyBounds(String id) {
        return jdbc.queryForObject("""
                SELECT (SELECT coalesce(max(id),0) FROM audit_log WHERE task_id=?),
                       (SELECT coalesce(max(id),0) FROM stage_attempt WHERE task_id=?),
                       (SELECT coalesce(max(rowid),0) FROM agent_execution WHERE task_id=?)
                """, (rs,n) -> Map.of("audit",rs.getLong(1),"attempt",rs.getLong(2),"execution",rs.getLong(3)),id,id,id);
    }

    public List<Map<String,Object>> historyRows(String id, String source, long after, long until) {
        if (after < 0 || until < after) throw new IllegalArgumentException("歷程游標超出範圍");
        String sql = switch (source) {
            case "audit" -> """
                SELECT id,at,actor,action,detail,cost_usd FROM audit_log
                WHERE task_id=? AND id>? AND id<=? ORDER BY id LIMIT 250
                """;
            case "attempt" -> """
                SELECT id,completed_at at,role node,length(result) chars,
                       CASE WHEN length(result)<=524288 THEN result END report
                FROM stage_attempt WHERE task_id=? AND id>? AND id<=? ORDER BY id LIMIT 16
                """;
            case "execution" -> """
                SELECT rowid id,coalesce(started_at,finished_at) at,finished_at,execution_id,node_id node,role_id actor,
                       call_type,runtime,requested_model,reasoning_effort,config_revision,gate,visit,resumed,
                       elapsed_ms,status,reported_cost_usd,audit_id,
                       (SELECT json_group_array(json_object('model',actual_model,'input',input_tokens,
                           'output',output_tokens,'read',cache_read_tokens,'write',cache_write_tokens,
                           'reasoning',reasoning_tokens,'usd',model_cost_usd))
                        FROM agent_model_usage u WHERE u.execution_id=e.execution_id) usage
                FROM agent_execution e WHERE task_id=? AND rowid>? AND rowid<=? ORDER BY rowid LIMIT 100
                """;
            default -> throw new IllegalArgumentException("未知歷程來源");
        };
        if (source.equals("execution") && postgres())
            sql = sql.replace("json_group_array(json_object(", "json_agg(json_build_object(")
                    .replace("model_cost_usd))","model_cost_usd))::text");
        return jdbc.queryForList(sql,id,after,until);
    }

    private boolean postgres() {
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)
                c -> "PostgreSQL".equals(c.getMetaData().getDatabaseProductName())));
    }

    public List<StageReport> knowledgeReports(String id) {
        String extract=postgres() ? "(result::jsonb #> '{source_plan,knowledge}')::text"
                : "json_extract(result,'$.source_plan.knowledge')";
        return jdbc.query("SELECT id,role,completed_at,part FROM (SELECT id,role,completed_at,CASE WHEN json_valid(result) THEN "
                +extract+" END AS part FROM stage_attempt WHERE task_id=?) k WHERE part IS NOT NULL ORDER BY id DESC LIMIT 20",
                (rs,n) -> new StageReport(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4)),id);
    }

    public List<StageReport> recentReports(String id) {
        if (postgres()) return jdbc.query("""
                SELECT id, role, completed_at, CASE WHEN json_valid(result) THEN json_build_object(
                    'summary',result::jsonb->'summary','status',result::jsonb->'status',
                    'verdict',result::jsonb->'verdict','resolution',result::jsonb->'resolution',
                    'findings',result::jsonb->'findings')::text END
                FROM stage_attempt WHERE task_id = ? ORDER BY id DESC LIMIT 50
                """, (rs, n) -> new StageReport(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4)),id);
        return jdbc.query("""
                SELECT id, role, completed_at, CASE WHEN json_valid(result) THEN json_object(
                    'summary', json_extract(result,'$.summary'), 'status', json_extract(result,'$.status'),
                    'verdict', json_extract(result,'$.verdict'), 'resolution', json_extract(result,'$.resolution'),
                    'findings', json_extract(result,'$.findings')) END
                FROM stage_attempt WHERE task_id = ? ORDER BY id DESC LIMIT 50
                """, (rs, n) -> new StageReport(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), id);
    }

    public List<StateCount> overview() {
        return jdbc.query("SELECT state, count(*) FROM task GROUP BY state ORDER BY state",
                (rs, n) -> new StateCount(rs.getString(1), rs.getLong(2)));
    }

    public List<AuditRow> recovery(String id) {
        return jdbc.query("""
                SELECT id, at, actor, action, detail, cost_usd, session_id FROM audit_log
                WHERE task_id = ? AND action IN ('ERROR','REJECTED','TOOL_DENIED','DISPATCH','RECOVERY','STATE_CHANGE')
                ORDER BY id DESC LIMIT 100
                """, (rs, n) -> auditRow(rs), id);
    }

    public record AuditRow(long id, String at, String actor, String action, String detail, Double costUsd, String sessionId) {}

    public record AttemptRow(long id, String node, String sessionId, String completedAt, int resultChars) {}

    public List<TaskRow> tasks(String state, Long before, int limit) {
        int capped = Math.max(1, Math.min(limit, MAX_TASKS));
        return jdbc.query("""
                SELECT t.id, t.state, t.requester_user_id, substr(t.request_text, 1, 200), t.created_at, t.updated_at,
                       CASE WHEN json_valid(f.data) THEN json_extract(f.data, '$.node') END,
                       CASE WHEN json_valid(f.data) THEN json_extract(f.data, '$.activeNode') END,
                       CASE WHEN json_valid(f.data) THEN json_extract(f.data, '$.dialogue') END,
                       CASE WHEN json_valid(f.data) THEN json_extract(f.data, '$.continuationOf') END,
                       CASE WHEN json_valid(f.data) THEN json_extract(f.data, '$.successor') END,
                       CASE WHEN json_valid(f.data) THEN EXISTS (SELECT 1 FROM json_each(f.data, '$.blockedFindings') WHERE key IS NOT NULL) END
                FROM task t LEFT JOIN flow_run f ON f.task_id = t.id
                WHERE (CAST(? AS TEXT) IS NULL OR t.state = ?) AND (CAST(? AS INTEGER) IS NULL OR CAST(t.id AS INTEGER) < ?)
                ORDER BY CAST(t.id AS INTEGER) DESC LIMIT ?
                """, (rs, n) -> new TaskRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getInt(9) == 1,
                        rs.getString(10), rs.getString(11), rs.getBoolean(12)),
                state, state, before, before, capped);
    }

    public record TaskDetail(String id, String state, String channel, String requester, String request, int redoCount,
                             String failureReason, String createdAt, String updatedAt) {}

    public java.util.Optional<TaskDetail> task(String id) {
        return jdbc.query("""
                SELECT id, state, slack_channel, requester_user_id, request_text, redo_count, failure_reason, created_at, updated_at
                FROM task WHERE id = ?
                """, (rs, n) -> new TaskDetail(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getInt(6), rs.getString(7), rs.getString(8), rs.getString(9)), id).stream().findFirst();
    }

    /** flow_run 的原始 JSON（不經 FlowRun 反序列化），legacy 任務沒有時為 null。 */
    public String flowJson(String id) {
        return jdbc.query("SELECT data FROM flow_run WHERE task_id = ?", (rs, n) -> rs.getString(1), id).stream().findFirst().orElse(null);
    }

    public List<AuditRow> audit(String taskId, long after, int limit) {
        int capped = Math.max(1, Math.min(limit, MAX_AUDIT));
        return jdbc.query("""
                SELECT id, at, actor, action, detail, cost_usd, session_id FROM audit_log
                WHERE task_id = ? AND id > ? ORDER BY id LIMIT ?
                """, (rs, n) -> auditRow(rs), taskId, after, capped);
    }

    /** 指標用：指定種類的稽核（舊到新），上限 5000 筆。 */
    public List<AuditRow> auditOf(String taskId, Collection<String> actions) {
        if (actions.isEmpty()) return List.of();
        String marks = String.join(",", java.util.Collections.nCopies(actions.size(), "?"));
        Object[] args = new Object[actions.size() + 2];
        args[0] = taskId;
        int i = 1;
        for (String action : actions) args[i++] = action;
        args[i] = MAX_METRIC_ROWS;
        return jdbc.query("SELECT id, at, actor, action, detail, cost_usd, session_id FROM audit_log WHERE task_id = ? AND action IN ("
                + marks + ") ORDER BY id LIMIT ?", (rs, n) -> auditRow(rs), args);
    }

    public List<AttemptRow> attempts(String taskId) {
        return jdbc.query("""
                SELECT id, role, session_id, completed_at, length(result) FROM stage_attempt
                WHERE task_id = ? ORDER BY id LIMIT ?
                """, (rs, n) -> new AttemptRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)),
                taskId, MAX_METRIC_ROWS);
    }

    private static AuditRow auditRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        double cost = rs.getDouble(6);
        Double costUsd = rs.wasNull() ? null : cost;
        return new AuditRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), costUsd, rs.getString(7));
    }
}
