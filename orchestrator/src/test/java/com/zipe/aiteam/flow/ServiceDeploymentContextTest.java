package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.store.TaskStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ServiceDeploymentContextTest {
    @TempDir Path tmp;
    @Test void historyAndRecoveryAreBackgroundNotNewChecks() throws Exception {
        Path dir=Files.createDirectories(tmp.resolve("service-context"));
        Files.writeString(dir.resolve("sit.json"), """
                {"target":"sit","host":"Windows 宿主機","program":"C:/tools/broker.py",
                 "config_file":"C:/private/host.json","start_command":"python broker.py host.json",
                 "history":[{"at":"2026-10-11","task":"1036","outcome":"START_PASS","evidence":"receipt-1"}],
                 "password":"DO_NOT_INCLUDE"}
                """);
        String text=ServiceDeploymentContext.notice(tmp,"sit",List.of(new TaskStore.ServiceHistory("1036","yesterday",
                "{\"service_status\":\"RUNNING\",\"checks\":[{\"name\":\"health\",\"status\":\"PASS\",\"exit_code\":0}]}")));
        assertThat(text).contains("1036","yesterday","RUNNING","health=PASS exit=0","Windows 宿主機",
                "C:/tools/broker.py","python broker.py host.json","receipt-1","不得用歷史結果填本次 checks")
                .doesNotContain("DO_NOT_INCLUDE");
    }
    @Test void sandboxUserHostTellsTheAgentWhichAddressTheSystemWillProbe() throws Exception {
        Path dir=Files.createDirectories(tmp.resolve("service-context"));
        Files.writeString(dir.resolve("sandbox.json"),"{\"target\":\"sandbox\",\"user_host\":\"192.0.2.20\"}");
        assertThat(ServiceDeploymentContext.notice(tmp,"sandbox",List.of()))
                .contains("使用者電腦連這台沙箱的位址：192.0.2.20","http://192.0.2.20:<實際對外埠><應用路徑>","不需要等人登錄入口",
                        "在沙箱內連不上不代表服務失敗","系統只送 GET");
    }
    @Test void testStageNoticeListsLatestDeploymentAndRegisteredUrlsOnly() throws Exception {
        assertThat(ServiceDeploymentContext.testStageNotice(tmp,"sandbox",List.of())).isEmpty();
        Path dir=Files.createDirectories(tmp.resolve("service-context"));
        Files.writeString(dir.resolve("sandbox.json"),"""
                {"target":"sandbox","config_file":"/private/ssh.json",
                 "access_endpoints":[{"audience":"Windows 瀏覽器","url":"http://192.0.2.20:18080/app/","probe_url":"http://10.0.0.5:18080/app/"}]}
                """);
        assertThat(ServiceDeploymentContext.notice(tmp,"sandbox",List.of()))
                .contains("角色沙箱連線失敗不能代表", "Agent VM 獨立實測", "完整 url");
        var probes = new java.util.ArrayList<String>();
        assertThat(ServiceSupport.liveStatus(tmp,"sandbox",url -> { probes.add(url); return 200; }))
                .contains("200", "非交付收據").doesNotContain("http");
        assertThat(probes).containsExactly("http://10.0.0.5:18080/app/");
        String text=ServiceDeploymentContext.testStageNotice(tmp,"sandbox",List.of(
                new TaskStore.ServiceHistory("1046","2026-11-14","{\"service_status\":\"RUNNING\"}"),
                new TaskStore.ServiceHistory("1024","2026-11-05","{\"service_status\":\"RUNNING\"}")));
        assertThat(text).contains("sandbox","任務 #1046","RUNNING","http://192.0.2.20:18080/app/（Windows 瀏覽器）",
                        "不是本任務的 commit","不能拿它當本次驗收證據","延後驗收")
                .doesNotContain("1024","10.0.0.5","/private/ssh.json");
        Files.writeString(dir.resolve("sandbox.json"),"{\"target\":\"other\",\"access_endpoints\":[{\"url\":\"http://x/\"}]}");
        assertThat(ServiceDeploymentContext.testStageNotice(tmp,"sandbox",List.of())).isEmpty();
        assertThat(ServiceSupport.liveStatus(tmp,"sandbox",url -> { throw new AssertionError(); })).isEmpty();
    }
    /** 沒有登錄入口的專案：從最近一次 RUNNING 部署摘要取 user_host 的網址並當場實測，所有接沙箱的專案都適用。 */
    @Test void testStageNoticeDerivesUrlsFromTheLastRunningDeploymentWithoutRegistration() throws Exception {
        Path dir=Files.createDirectories(tmp.resolve("service-context"));
        Files.writeString(dir.resolve("sandbox.json"),"{\"target\":\"sandbox\",\"user_host\":\"192.0.2.20\"}");
        List<String> probed=new ArrayList<>();
        String text=ServiceDeploymentContext.testStageNotice(tmp,"sandbox",List.of(
                new TaskStore.ServiceHistory("1050","2026-11-15","{\"service_status\":\"FAILED\",\"summary\":\"http://192.0.2.20:9/bad/\"}"),
                new TaskStore.ServiceHistory("1046","2026-11-14","{\"service_status\":\"RUNNING\",\"summary\":"
                        + "\"入口 http://192.0.2.20:18080/app/ 與 http://127.0.0.1:8080/x、http://192.0.2.20:18080/app/api/a、http://192.0.2.20:18080/app/api/b\"}")),
                url -> { probed.add(url); return url.endsWith("/a") ? null : 206; });
        assertThat(probed).containsExactly("http://192.0.2.20:18080/app/","http://192.0.2.20:18080/app/api/a");
        assertThat(text).contains("任務 #1050","http://192.0.2.20:18080/app/（取自最近一次 RUNNING","HTTP 206","/app/api/a（","連不上")
                .doesNotContain("127.0.0.1","/bad/","/api/b");
    }
    @Test void absentInvalidAndMismatchedContextNeverInventRecovery() throws Exception {
        assertThat(ServiceDeploymentContext.notice(tmp,"sit",List.of())).contains("不代表從未部署","尚無完整");
        Path dir=Files.createDirectories(tmp.resolve("service-context"));
        Files.writeString(dir.resolve("sit.json"),"{\"target\":\"other\",\"start_command\":\"WRONG_COMMAND\"}");
        assertThat(ServiceDeploymentContext.notice(tmp,"sit",List.of())).contains("目標不符").doesNotContain("WRONG_COMMAND");
        assertThat(ServiceDeploymentContext.notice(tmp,"../sit",List.of())).contains("尚無完整");
        Files.writeString(dir.resolve("sit.json"),"broken");
        assertThat(ServiceDeploymentContext.notice(tmp,"sit",List.of())).contains("無法讀取");
    }
    @Test void queryIsScopedByChannelTargetNodeAndCurrentTask() throws Exception {
        var ds=new org.sqlite.SQLiteDataSource();ds.setUrl("jdbc:sqlite:"+tmp.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc=new JdbcTemplate(ds);var store=new TaskStore(jdbc);
        insert(jdbc,"1","channel","sit","deploy","SERVICE");
        insert(jdbc,"2","other-channel","sit","deploy","SERVICE");
        insert(jdbc,"3","channel","other-target","deploy","SERVICE");
        insert(jdbc,"4","channel","sit","triage","REPORT");
        insert(jdbc,"5","channel","sit","deploy","SERVICE");
        assertThat(store.serviceHistory("channel","sit","5")).extracting(TaskStore.ServiceHistory::taskId).containsExactly("1");
    }
    void insert(JdbcTemplate jdbc,String id,String channel,String target,String node,String gate) throws Exception {
        jdbc.update("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES (?,?, 'thread','user','deploy','COMPLETED','now','now')",id,channel);
        String flow=new ObjectMapper().writeValueAsString(Map.of("snapshot",Map.of("definition",Map.of(
                "project",Map.of("serviceTarget",Map.of("name",target)),"nodes",Map.of(node,Map.of("gate",gate))))));
        jdbc.update("INSERT INTO flow_run(task_id,data) VALUES (?,?)",id,flow);
        String report=new ObjectMapper().writeValueAsString(Map.of("target",target,"service_status","RUNNING"));
        jdbc.update("INSERT INTO stage_attempt(task_id,role,result,completed_at) VALUES (?,?,?,'now')",id,node,report);
    }
}
