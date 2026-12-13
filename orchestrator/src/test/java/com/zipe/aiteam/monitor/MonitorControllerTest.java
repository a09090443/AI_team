package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamCatalog;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.store.TaskStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 以真實 SQLite、內附 node-web 配置與 flow-assets 檔案驗證各 API；不啟動 Slack 或 runtime。 */
class MonitorControllerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path tmp;
    private MockMvc mvc;
    private MonitorStream stream;

    @BeforeEach void setup() throws Exception {
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        var store = new TaskStore(jdbc);
        var audit = new AuditLog(jdbc);
        String now = Instant.now().toString();
        jdbc.update("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
                "1001", "C1", "1.0", "U1", "新增登入頁，token xoxb-1234567890-abcdefghij 不可外洩", "AWAIT_HUMAN", now, now);
        jdbc.update("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
                "1002", "C1", "2.0", "U1", "legacy 任務", "COMPLETED", now, now);

        Files.createDirectories(tmp.resolve("repo/.git"));
        var snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("repo").toString());
        var flow = new FlowRun(snapshot);
        String first = snapshot.definition().entry();
        flow.receipts.put(first, JSON.readTree("{\"summary\":\"需求已整理\"}"));
        flow.visits.put(first, 2);
        flow.node = "implementation";
        flow.activeNode = "implementation";
        flow.context = "使用者補充：請用繁體中文";
        flow.consultUsed = 1;
        store.saveFlow("1001", flow);

        audit.record("1001", "pm", AuditLog.ACTION_RUNTIME, "節點=" + first + "；配置=" + snapshot.revision());
        audit.record("1001", "backend", AuditLog.ACTION_RUNTIME, "節點=implementation；配置=" + snapshot.revision());
        audit.record("1001", "pm", AuditLog.ACTION_DISPATCH, "節點=implementation；角色=backend");
        audit.record("1001", AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_STATE, "STAGE_RUNNING → AWAIT_HUMAN");

        Path call = Files.createDirectories(tmp.resolve("flow-assets/1001").resolve(snapshot.revision()).resolve("implementation-call-42"));
        Files.writeString(call.resolve("system.md"), "系統提示");
        Files.writeString(call.resolve("prompt.md"), "本輪任務 ghp_abcdefghijklmnopqrstuvwxyz123456");

        var props = mock(AiTeamProperties.class);
        when(props.homePath()).thenReturn(tmp);
        when(props.githubToken()).thenReturn("");
        stream = new MonitorStream();
        var controller = new MonitorController(new MonitorQueries(jdbc), store, props, stream);
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new LoopbackOnlyFilter()).build();
    }

    @AfterEach void close() { stream.close(); }

    @Test void listsTasksNewestFirstWithFlowPosition() throws Exception {
        mvc.perform(get("/monitor/api/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("1002"))
                .andExpect(jsonPath("$[1].id").value("1001"))
                .andExpect(jsonPath("$[1].node").value("implementation"))
                .andExpect(jsonPath("$[1].activeNode").value("implementation"));
        mvc.perform(get("/monitor/api/tasks").param("state", "AWAIT_HUMAN"))
                .andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/monitor/api/tasks").param("before", "1002"))
                .andExpect(jsonPath("$[0].id").value("1001"));
    }

    @Test void summaryRedactsTheRequestAndReportsFlowPosition() throws Exception {
        mvc.perform(get("/monitor/api/tasks/1001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task.request").value(not(containsString("xoxb-1234567890"))))
                .andExpect(jsonPath("$.flow.node").value("implementation"))
                .andExpect(jsonPath("$.flow.project").exists());
        mvc.perform(get("/monitor/api/tasks/1002")).andExpect(status().isOk()).andExpect(jsonPath("$.flow").doesNotExist());
    }

    @Test void timelineSupportsCursor() throws Exception {
        mvc.perform(get("/monitor/api/tasks/1001/timeline"))
                .andExpect(jsonPath("$", hasSize(4)))
                .andExpect(jsonPath("$[2].action").value("DISPATCH"));
        mvc.perform(get("/monitor/api/tasks/1001/timeline").param("after", "3"))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].action").value("STATE_CHANGE"));
    }

    @Test void graphShowsStatusesAndControlEdges() throws Exception {
        mvc.perform(get("/monitor/api/tasks/1001/graph"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.current").value("implementation"))
                .andExpect(jsonPath("$.nodes[?(@.id=='implementation')].status").value(hasItem("RUNNING")))
                .andExpect(jsonPath("$.nodes[0].status").value("DONE"))
                .andExpect(jsonPath("$.nodes[0].visits").value(2))
                .andExpect(jsonPath("$.edges[?(@.type=='next')]").isNotEmpty());
        mvc.perform(get("/monitor/api/tasks/1002/graph")).andExpect(status().isNotFound());
    }

    @Test void briefPromptsMemoryAndRoundTrips() throws Exception {
        mvc.perform(get("/monitor/api/tasks/1001/brief"))
                .andExpect(jsonPath("$.request").value(containsString("新增登入頁")));
        mvc.perform(get("/monitor/api/tasks/1001/prompts"))
                .andExpect(jsonPath("$.frozen.roles").isNotEmpty())
                .andExpect(jsonPath("$.calls[0].call").value("implementation-call-42"));
        String revision = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.resolve("repo").toString()).revision();
        mvc.perform(get("/monitor/api/tasks/1001/prompts/" + revision + "/implementation-call-42/prompt.md"))
                .andExpect(jsonPath("$.text").value(not(containsString("ghp_abcdef"))));
        mvc.perform(get("/monitor/api/tasks/1001/memory"))
                .andExpect(jsonPath("$.shared[?(@.key=='context')].chars").value(hasItem(12)))
                .andExpect(jsonPath("$.shared[?(@.key=='receipts')].entries").value(hasItem(1)));
        mvc.perform(get("/monitor/api/tasks/1001/roundtrips"))
                .andExpect(jsonPath("$.switches.total").value(1))
                .andExpect(jsonPath("$.rework.total").value(1))
                .andExpect(jsonPath("$.consult.used").value(1))
                .andExpect(jsonPath("$.dispatch.count").value(1))
                .andExpect(jsonPath("$.dispatch.estimated").value(false));
    }

    @Test void rejectsBadIdsUnknownTasksAndRemoteClients() throws Exception {
        mvc.perform(get("/monitor/api/tasks/abc")).andExpect(status().isBadRequest());
        mvc.perform(get("/monitor/api/tasks/9999")).andExpect(status().isNotFound());
        mvc.perform(get("/monitor/api/tasks/1001/prompts/x/implementation-call-42/..%2Fsecret.md")).andExpect(status().is4xxClientError());
        mvc.perform(get("/monitor/api/tasks").with(request -> { request.setRemoteAddr("10.0.0.5"); return request; }))
                .andExpect(status().isForbidden());
    }

    @Test void rootRedirectsToTheBundledPage() throws Exception {
        mvc.perform(get("/monitor/")).andExpect(status().isFound()).andExpect(header().string("Location", "/monitor/index.html"));
    }
}
