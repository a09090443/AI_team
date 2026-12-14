package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamCatalog;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.store.TaskStore;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 只供本機開發檢查監控頁：以假資料建立 SQLite 與 flow-assets，只載入監控 bean，不連 Slack、不呼叫 runtime。
 * 每 8 秒追加一筆稽核，用來確認 SSE 即時更新。用法：在 orchestrator 目錄以 test classpath 執行本類別，參數為資料目錄與埠號。
 */
public final class MonitorDevServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Configuration
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    @Import({MetricsProjects.class, MetricsController.class, MonitorController.class, MonitorQueries.class, MonitorStream.class, LoopbackOnlyFilter.class})
    static class Config {
        static Path home;

        @Bean JdbcTemplate jdbc() {
            var ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + home.resolve("ai-team.db"));
            return new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(ds.getUrl(), true));
        }
        @Bean TaskStore taskStore(JdbcTemplate jdbc) { return new TaskStore(jdbc); }
        @Bean AuditLog auditLog(JdbcTemplate jdbc) { return new AuditLog(jdbc); }
        @Bean AiTeamProperties props() {
            var props = Mockito.mock(AiTeamProperties.class);
            Mockito.when(props.homePath()).thenReturn(home);
            Mockito.when(props.githubToken()).thenReturn("");
            return props;
        }
    }

    public static void main(String[] args) throws Exception {
        Path home = Path.of(args.length > 0 ? args[0] : "target/monitor-dev").toAbsolutePath();
        String port = args.length > 1 ? args[1] : "8787";
        Files.createDirectories(home);
        Files.deleteIfExists(home.resolve("ai-team.db"));
        Config.home = home;
        seed(home);
        var app = new SpringApplication(Config.class);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        app.setDefaultProperties(Map.of("server.address", "127.0.0.1", "server.port", port, "spring.main.banner-mode", "off"));
        // application.yml 設定 web-application-type=none，命令列參數才蓋得過（與正式啟動 MonitorSettings 相同做法）。
        var context = app.run("--spring.main.web-application-type=servlet");
        AuditLog audit = context.getBean(AuditLog.class);
        var timer = Executors.newSingleThreadScheduledExecutor();
        int[] n = {0};
        timer.scheduleAtFixedRate(() -> audit.record("1001", n[0]++ % 2 == 0 ? "builder" : "coordinator", AuditLog.ACTION_RUNTIME,
                (n[0] % 2 == 1 ? "節點=implementation" : "節點=triage") + "；配置=dev（模擬事件 " + n[0] + "）"), 8, 8, TimeUnit.SECONDS);
    }

    private static void seed(Path home) throws Exception {
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + home.resolve("ai-team.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        var store = new TaskStore(jdbc);
        var audit = new AuditLog(jdbc);
        String now = Instant.now().toString();
        jdbc.update("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
                "1001", "C1", "1.0", "U1", "新增登入頁與忘記密碼流程，並補齊 E2E 測試", "STAGE_RUNNING", now, now);
        jdbc.update("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
                "1000", "C1", "0.9", "U1", "修正首頁載入過慢", "AWAIT_HUMAN", now, now);
        Files.createDirectories(home.resolve("repo/.git"));
        var snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> home.resolve("repo").toString());
        var flow = new FlowRun(snapshot);
        String entry = snapshot.definition().entry();
        flow.receipts.put(entry, JSON.readTree("{\"summary\":\"需求已整理：登入、忘記密碼、E2E\"}"));
        flow.visits.put(entry, 1);
        flow.visits.put("implementation", 3);
        flow.node = "implementation";
        flow.activeNode = "implementation";
        flow.context = "使用者補充：密碼重設信要用繁體中文。\n實作受阻：缺少 SMTP 測試設定，已交分流。";
        flow.consultUsed = 2;
        flow.automaticHandoffs = 4;
        store.saveFlow("1001", flow);
        store.saveFlow("1000", new FlowRun(snapshot));
        String[][] events = {
                {"system", AuditLog.ACTION_RECEIVED, "收到需求"},
                {"system", AuditLog.ACTION_STATE, "QUEUED → STAGE_RUNNING"},
                {"pm", AuditLog.ACTION_RUNTIME, "節點=" + entry + "；配置=" + snapshot.revision()},
                {"pm", AuditLog.ACTION_DISPATCH, "節點=implementation；角色=backend；原因=依核准計畫；返工=首次執行"},
                {"backend", AuditLog.ACTION_RUNTIME, "節點=implementation；配置=" + snapshot.revision()},
                {"system", AuditLog.ACTION_REJECTED, "驗收失敗：缺少 SMTP 設定"},
                {"pm", AuditLog.ACTION_RUNTIME, "節點=triage；配置=" + snapshot.revision()},
                {"qa", AuditLog.ACTION_RUNTIME, "回答節點 implementation 的諮詢；配置=" + snapshot.revision()},
                {"backend", AuditLog.ACTION_RUNTIME, "節點=implementation；配置=" + snapshot.revision()},
        };
        for (String[] e : events) audit.record("1001", e[0], e[1], e[2]);
        Path call = Files.createDirectories(home.resolve("flow-assets/1001").resolve(snapshot.revision()).resolve("implementation-call-1"));
        Files.writeString(call.resolve("system.md"), snapshot.assets().getOrDefault(snapshot.definition().roles().values().iterator().next().prompt(), "（無）"));
        Files.writeString(call.resolve("prompt.md"), "使用者需求：\n新增登入頁與忘記密碼流程\n\n（測試遮蔽）ghp_abcdefghijklmnopqrstuvwxyz123456");
        Files.writeString(call.resolve("input.json"), "{\"node\":\"implementation\",\"checks\":[\"objective\",\"acceptance\"]}");
    }
}
