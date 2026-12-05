package com.zipe.aiteam.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class AuditLogTest {
    @TempDir Path tmp;

    /** 停止說明的經過：只取這個任務的狀態、退回、錯誤、恢復與按鈕，舊到新，台北時間。 */
    @Test void recentReturnsTheTasksLatestRelevantEventsOldestFirst() {
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        AuditLog audit = new AuditLog(jdbc);
        audit.record("1", AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_REJECTED, "第一次退回");
        audit.record("1", "infrastructure", AuditLog.ACTION_RUNTIME, "節點=deploy；配置=abc");
        audit.record("2", AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "別的任務");
        audit.record("1", AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_ERROR, "x".repeat(400));
        audit.record("1", "U1", AuditLog.ACTION_BUTTON, "續跑");

        var recent = audit.recent("1", 2);
        assertThat(recent).hasSize(2);
        assertThat(recent.get(0)).matches("\\d{2}-\\d{2} \\d{2}:\\d{2} system ERROR：x{300}…");
        assertThat(recent.get(1)).endsWith("U1 BUTTON：續跑");
        assertThat(audit.recent("1", 20)).hasSize(3).noneMatch(line -> line.contains("RUNTIME_CALL") || line.contains("別的任務"));
        assertThat(new AuditLog(new JdbcTemplate(new org.sqlite.SQLiteDataSource())).recent("1", 5)).isEmpty();
    }
}
