package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.agents.DispatchRecovery.*;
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
    private TaskStore store;

    @BeforeEach void setup() throws Exception {
        var ds = new org.sqlite.SQLiteDataSource(); ds.setUrl("jdbc:sqlite:" + tmp.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        store = new TaskStore(jdbc);
        var audit = new AuditLog(jdbc);
        jdbc.update("INSERT INTO stage_attempt(task_id,role,result,completed_at) VALUES (?,?,?,?)",
                "1001", "verification", """
                {"resolution":[{"problem":"timeout","attempt":"xoxb-1234567890-abcdefghij"}],"private":"hidden"}
                """, Instant.now().toString());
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
        var catalog = mock(TeamCatalog.class);
        when(catalog.enabled()).thenReturn(true);
        when(catalog.snapshot()).thenReturn(snapshot);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "catalog", catalog);
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new LoopbackOnlyFilter()).build();
    }

    @Test void knowledgeExcludesRawTextAndMasksSecrets() throws Exception {
        var report=JSON.readTree("""
                {"source_plan":{"knowledge":{"discovery":"xoxb-1234567890-abcdefghij","sources":[{"id":"K1","anchor":"private fragment"}]}}}
                """);
        store.saveStage("1001",new com.zipe.aiteam.task.StageOutcome("intake","session",report,null,1));
        mvc.perform(get("/monitor/api/tasks/1001/knowledge")).andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts[0].knowledge.sources[0].id").value("K1"))
                .andExpect(content().string(not(containsString("private fragment"))))
                .andExpect(content().string(not(containsString("xoxb-"))));
        mvc.perform(get("/monitor/api/tasks/1002/knowledge")).andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts").isEmpty());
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

    @Test void recoveryShowsAssignmentAndVerificationWithoutRawReplies() throws Exception {
        var flow = store.flow("1001").orElseThrow();
        flow.dispatchIncidents.put("incident",new Event("incident","intake","plan","coordinator",
                Kind.PROPOSAL,"handoff","invalid",java.util.List.of("tester"),"version",State.VERIFIED,
                new Order("incident","REVISE","coordinator","evidence","private instructions","recheck"),
                JSON.createObjectNode().put("role","tester").put("reason","private response"),"verified"));
        store.saveFlow("1001",flow);
        mvc.perform(get("/monitor/api/tasks/1001/recovery"))
                .andExpect(jsonPath("$.dispatchIncidents.incident.state").value("VERIFIED"))
                .andExpect(jsonPath("$.dispatchIncidents.incident.owner").value("coordinator"))
                .andExpect(jsonPath("$.dispatchIncidents.incident.selected").value("tester"))
                .andExpect(content().string(not(containsString("private instructions"))))
                .andExpect(content().string(not(containsString("private response"))));
    }

    @Test void overviewAndRecoverySeparateHumanWaitFromBlockedFindings() throws Exception {
        mvc.perform(get("/monitor/api/overview"))
                .andExpect(jsonPath("$[0].state").value("AWAIT_HUMAN"))
                .andExpect(jsonPath("$[0].count").value(1))
                .andExpect(jsonPath("$[1].state").value("COMPLETED"));
        var flow = store.flow("1001").orElseThrow();
        flow.blockedFindings.put("verification", JSON.readTree("{\"reason\":\"xoxb-1234567890-abcdefghij\"}"));
        store.saveFlow("1001", flow);
        mvc.perform(get("/monitor/api/tasks"))
                .andExpect(jsonPath("$[0].blocked").value(false))
                .andExpect(jsonPath("$[1].blocked").value(true))
                .andExpect(content().string(not(containsString("xoxb-1234567890"))));
        mvc.perform(get("/monitor/api/tasks/1001/recovery"))
                .andExpect(jsonPath("$.events[0].action").value("STATE_CHANGE"))
                .andExpect(jsonPath("$.events[1].action").value("DISPATCH"))
                .andExpect(jsonPath("$.attempts[0].report.resolution[0].problem").value("timeout"))
                .andExpect(jsonPath("$.attempts[0].report.private").doesNotExist())
                .andExpect(jsonPath("$.blockedFindings.verification").exists())
                .andExpect(content().string(not(containsString("xoxb-1234567890"))))
                .andExpect(jsonPath("$.snapshot").doesNotExist());
    }

    @Test void acceptanceOnlyIncludesResultsBoundToCurrentPlanAndBaseline() throws Exception {
        var flow = store.flow("1001").orElseThrow();
        flow.baselineRevision = "v1";
        flow.receipts.put("intake", JSON.readTree("""
                {"requirements":[{"id":"R1","acceptance_items":[{"id":"A1"}]}]}
                """));
        var plan = JSON.readTree("""
                {"baseline_revision":"v1","scenarios":[{"id":"S1","requirement_ids":["R1"],"acceptance_ids":["A1"]}]}
                """);
        flow.receipts.put("plan", plan);
        flow.receipts.put("verification", JSON.readTree("""
                {"baseline_revision":"v1","plan_revision":"%s","scenario_results":[{"scenario_id":"S1","status":"PASS"}]}
                """.formatted(com.zipe.aiteam.flow.Traceability.digest(plan))));
        store.saveFlow("1001", flow);
        String url = "/monitor/api/tasks/1001/acceptance";
        mvc.perform(get(url)).andExpect(jsonPath("$.requirements[0].id").value("R1"))
                .andExpect(jsonPath("$.plans.plan[0].acceptance_ids[0]").value("A1"))
                .andExpect(jsonPath("$.checks[0].results[0].scenario_id").value("S1"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) plan).put("summary", "另一版");
        store.saveFlow("1001", flow);
        mvc.perform(get(url)).andExpect(jsonPath("$.checks[0].results").doesNotExist());
        flow.baselineRevision = "v2";
        store.saveFlow("1001", flow);
        mvc.perform(get(url)).andExpect(jsonPath("$.plans.plan").doesNotExist());
        mvc.perform(get("/monitor/api/tasks/1002/acceptance")).andExpect(content().json("{}"));
    }

    @Test void agentsExposeOnlyRosterAndLiveCallsNotStoredActiveNodes() throws Exception {
        mvc.perform(get("/monitor/api/agents")).andExpect(status().isOk())
                .andExpect(jsonPath("$.project").isNotEmpty())
                .andExpect(jsonPath("$.roles[*].runtime").value(hasItem("claude-code")))
                .andExpect(jsonPath("$.roles[*].model").value(hasItem("opus")))
                .andExpect(jsonPath("$.roles[0].botTokenEnv").doesNotExist())
                .andExpect(jsonPath("$.active").isEmpty());
    }

    @Test void historySeparatesSourcesAndRedactsReportsAndInputs() throws Exception {
        String base="/monitor/api/tasks/1001/history";
        var manifest=JSON.readTree(mvc.perform(get(base)).andExpect(status().isOk())
                .andExpect(jsonPath("$.bounds.attempt").value(1))
                .andExpect(jsonPath("$.request",not(containsString("xoxb-"))))
                .andExpect(jsonPath("$.evidence.receipts").exists())
                .andReturn().getResponse().getContentAsByteArray());
        mvc.perform(get(base+"/attempt?after=0&until=1")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].report.resolution[0].problem").value("timeout"))
                .andExpect(content().string(not(containsString("hidden"))))
                .andExpect(content().string(not(containsString("xoxb-"))));
        mvc.perform(get(base+"/attempt?after=1&until=1")).andExpect(content().json("[]"));
        mvc.perform(get(base+"/execution?after=0&until=1")).andExpect(status().isOk());
        mvc.perform(get(base+"/audit?after=0&until=2")).andExpect(jsonPath("$.length()").value(2));
        mvc.perform(get(base+"/audit?after=2&until=1")).andExpect(status().isBadRequest());
        mvc.perform(get(base+"/other?after=0&until=1")).andExpect(status().isBadRequest());
        mvc.perform(get(base+"/input/"+manifest.path("revision").asText()+"/implementation-call-42"))
                .andExpect(jsonPath("$.gaps.length()").value(2))
                .andExpect(content().string(not(containsString("ghp_"))));
        mvc.perform(get("/monitor/api/tasks/1002/history/attempt?after=0&until=1")).andExpect(content().json("[]"));
        mvc.perform(get("/monitor/api/tasks/1002/history")).andExpect(jsonPath("$.gaps").isNotEmpty());
        var raw=JSON.createObjectNode().put("secret","never").put("message","password=never https://u:never@example.org");
        org.junit.jupiter.api.Assertions.assertFalse(Redaction.history(raw,java.util.List.of()).toString().contains("never"));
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
