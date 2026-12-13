package com.zipe.aiteam.monitor;

/**
 * 監控頁的即時事件。只帶任務編號與事件種類，前端收到後再以 API 取細節；
 * 未開啟監控頁時沒有監聽者，發布只是空轉。
 */
public final class MonitorEvents {
    private MonitorEvents() {}

    /** audit_log 新增一筆。 */
    public record AuditAppended(String taskId, String action) {}

    /** flow_run 快照已覆寫。 */
    public record FlowSaved(String taskId) {}
}
