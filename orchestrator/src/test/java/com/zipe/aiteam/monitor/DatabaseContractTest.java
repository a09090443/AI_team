package com.zipe.aiteam.monitor;

import com.zipe.aiteam.store.TaskStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.nio.file.Path;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class DatabaseContractTest {
    @Test
    void archivedInputsSurviveMovingHome(@TempDir Path home) throws Exception {
        var ds=new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:"+home.resolve("test.db"));
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("schema.sql")).execute(ds);
        var db=new JdbcTemplate(ds);
        var dir=java.nio.file.Files.createDirectories(home.resolve("flow-assets/10/v1/qa-call-01"));
        var system=dir.resolve("system.md");
        for (String file:List.of("system.md","prompt.md","ignore.env"))
            java.nio.file.Files.writeString(dir.resolve(file),"shared ".repeat(500));
        for (int i=0;i<2;i++) com.zipe.aiteam.store.DispatchArchive.save(db,"scope",home,"10",system);
        assertThat(db.queryForObject("SELECT count(*) FROM artifact_blob",Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM task_artifact",Integer.class)).isEqualTo(2);
        var archive=new ArchivedInputs(db,"scope");
        var fresh=home.resolve("fresh");
        assertThat(archive.calls(fresh,"10")).hasSize(1);
        assertThat(archive.read(fresh,"10","v1","qa-call-01","system.md",List.of()).text()).isEqualTo("shared ".repeat(500));
        db.update("UPDATE artifact_blob SET raw_size=3");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> archive.read(fresh,"10","v1","qa-call-01","system.md",List.of()))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="AI_TEAM_DB_NAME",matches="dual_test")
    void migratedHistory(@TempDir Path empty) throws Exception {
        String port=System.getenv("AI_TEAM_DB_PORT");
        var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/dual_test",
                System.getenv("AI_TEAM_DB_USERNAME"),System.getenv("AI_TEAM_DB_PASSWORD")));
        var q=new MonitorQueries(db);
        assertThat(q.tasks(null,null,10)).hasSize(1);
        assertThat(q.task("1001")).isPresent();
        assertThat(q.historyBounds("1001")).containsKey("execution");
        for (var type:List.of("audit","attempt","execution")) q.historyRows("1001",type,0,50);
        q.recentReports("1001");
        new MetricsController(db).metrics(null);
        assertThat(db.queryForObject("SELECT json_extract(?,?)",String.class,"{\"ok\":true}","$.ok")).isEqualTo("1");
        assertThat(db.queryForObject("SELECT count(*) FROM json_each(?,?)",Integer.class,"{\"a\":[1,2]}","$.a")).isEqualTo(2);
        var archive=new ArchivedInputs(db,"test");
        assertThat(archive.calls(empty,"1001")).hasSize(1);
        assertThat(archive.read(empty,"1001","v1","qa-call-001","prompt.md",List.of()).text()).isEqualTo("test ".repeat(300));
        assertThat(new ArchivedInputs(db,"other").calls(empty,"1001")).isEmpty();
        var store=new TaskStore(db);
        store.initSequence();
        assertThat(Long.parseLong(store.nextTaskId())).isGreaterThan(1036);
    }
}
