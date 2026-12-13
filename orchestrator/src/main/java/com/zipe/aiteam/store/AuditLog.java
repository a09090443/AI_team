package com.zipe.aiteam.store;

import com.zipe.aiteam.task.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/**
 * 稽核紀錄。同時寫入資料庫與應用程式 log。
 *
 * 先前的版本在任務開始執行後就一片空白，完成與否只能靠使用者回報。
 * 稽核是 Orchestrator 的三大職責之一（另兩項是任務狀態機與審批閘門）。
 *
 * 查詢方式：
 *   sqlite3 ~/ai-team/ai-team.db "SELECT at,actor,action,detail FROM audit_log WHERE task_id='1001' ORDER BY id"
 */
@Component
public class AuditLog {

    private static final Logger log = LoggerFactory.getLogger(AuditLog.class);

    public static final String ACTION_RECEIVED    = "RECEIVED";
    public static final String ACTION_STATE       = "STATE_CHANGE";
    public static final String ACTION_RUNTIME     = "RUNTIME_CALL";
    public static final String ACTION_BUTTON      = "BUTTON";
    public static final String ACTION_ERROR       = "ERROR";
    public static final String ACTION_REJECTED    = "REJECTED";
    public static final String ACTION_RECOVERY    = "RECOVERY";
    /** Agent 想用但被權限設定擋下的工具呼叫。不記錄的話會被誤判成 agent 能力不足。 */
    public static final String ACTION_DENIED      = "TOOL_DENIED";
    /** 負責人以 agent 提出的結案選項結束任務；狀態仍是 ABORTED，但啟動清理時保留工作區。 */
    public static final String ACTION_OWNER_CLOSE = "OWNER_CLOSE";

    /** 總控核發一張工作單（含已核准工作圖的首次派發）；workOrders 只留最新，次數以這筆稽核計算。 */
    public static final String ACTION_DISPATCH    = "DISPATCH";

    public static final String ACTOR_SYSTEM = "system";

    private final JdbcTemplate jdbc;
    /** 監控頁開啟時用來推即時事件；單元測試直接 new 時為 null，略過。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String taskId, String actor, String action, String detail) {
        record(taskId, actor, action, detail, null, null);
    }

    public void record(String taskId, String actor, String action, String detail,
                       Double costUsd, String sessionId) {
        try {
            jdbc.update("""
                    INSERT INTO audit_log (task_id, at, actor, action, detail, cost_usd, session_id)
                    VALUES (?,?,?,?,?,?,?)
                    """,
                    taskId, Instant.now().toString(), actor, action,
                    truncate(detail), costUsd, sessionId);
            publish(new com.zipe.aiteam.monitor.MonitorEvents.AuditAppended(taskId, action));
        } catch (Exception e) {
            // 稽核寫入失敗不應該讓任務失敗，但要讓人看得到
            log.error("稽核紀錄寫入失敗 task={} action={}", taskId, action, e);
        }

        if (ACTION_ERROR.equals(action)) {
            log.error("[稽核] task={} actor={} {} : {}", taskId, actor, action, truncate(detail));
        } else {
            log.info("[稽核] task={} actor={} {} : {}{}", taskId, actor, action, truncate(detail),
                    costUsd == null ? "" : String.format(" (US$%.4f)", costUsd));
        }
    }

    /** 任務是否留有某種稽核事件。查詢失敗會拋出例外，由呼叫端決定保守做法。 */
    public boolean has(String taskId, String action) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE task_id=? AND action=?",
                Integer.class, taskId, action);
        return n != null && n > 0;
    }

    public Optional<Instant> latestOwnerClose(String taskId, String owner) {
        return jdbc.query("""
                SELECT at FROM audit_log WHERE task_id=? AND action=? AND actor=? ORDER BY id DESC LIMIT 1
                """, (rs, row) -> Instant.parse(rs.getString(1)), taskId, ACTION_OWNER_CLOSE, owner)
                .stream().findFirst();
    }

    /**
     * 任務近期的狀態、退回、錯誤、恢復與按鈕紀錄（舊到新），每筆「HH:mm 角色 動作：內容」（台北時間），給停止說明當經過。
     * 查詢失敗回空清單：停止說明少了經過仍要能貼出。
     */
    public java.util.List<String> recent(String taskId, int limit) {
        try {
            var zone = java.time.ZoneId.of("Asia/Taipei");
            var format = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone);
            java.util.List<String> rows = new java.util.ArrayList<>(jdbc.query("""
                    SELECT at, actor, action, detail FROM audit_log
                    WHERE task_id=? AND action IN (?,?,?,?,?) ORDER BY id DESC LIMIT ?
                    """, (rs, row) -> {
                        String detail = rs.getString(4);
                        if (detail != null && detail.length() > 300) detail = detail.substring(0, 300) + "…";
                        String at;
                        try { at = format.format(Instant.parse(rs.getString(1))); } catch (Exception e) { at = rs.getString(1); }
                        return at + " " + rs.getString(2) + " " + rs.getString(3) + "：" + (detail == null ? "" : detail);
                    }, taskId, ACTION_STATE, ACTION_REJECTED, ACTION_ERROR, ACTION_RECOVERY, ACTION_BUTTON, limit));
            java.util.Collections.reverse(rows);
            return rows;
        } catch (Exception e) {
            log.warn("讀取任務 {} 的近期稽核紀錄失敗", taskId, e);
            return java.util.List.of();
        }
    }

    /** 狀態轉換是最常查的事件，給它一個專用入口確保格式一致。 */
    public void stateChange(Task task, Task.State from, Task.State to, String actor) {
        record(task.id(), actor, ACTION_STATE, from + " → " + to);
    }

    private void publish(Object event) {
        if (events == null) return;
        try { events.publishEvent(event); }
        catch (Exception e) { log.warn("監控事件推送失敗：{}", e.toString()); }
    }

    private static String truncate(String s) {
        if (s == null) return null;
        return s.length() <= 2000 ? s : s.substring(0, 2000) + "…";
    }
}
