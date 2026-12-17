package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.review.DecisionHistory;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult;
import com.zipe.aiteam.runtime.LiveSupervisor.*;
import com.zipe.aiteam.support.Workshop;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class WorkshopTest {
    @TempDir Path home;
    final ObjectMapper json=new ObjectMapper();
    FlowRun flow(String name) throws Exception {
        Files.createDirectories(home.resolve(".git"));
        return new FlowRun(TeamCatalog.load(Path.of("teams/"+name+".json"), k->home.toString()));
    }
    @Test void objectionsSurviveResumeButNotVisitChanges() throws Exception {
        var f=flow("maven-library");
        var objection=DecisionHistory.capture(f,true,new Assessment("DRIFTING",Concern.ALTERNATIVE,"選資料不能補授權"));
        var restored=json.readValue(json.writeValueAsBytes(f),FlowRun.class);
        assertThat(DecisionHistory.notice(restored)).contains("選資料不能補授權");
        assertThat(DecisionHistory.capture(restored,true,new Assessment("ALIGNED",Concern.OTHER,"改判")).verdict()).isEqualTo("NEEDS_EVIDENCE");
        assertThat(DecisionHistory.capture(restored,true,new Assessment("ALIGNED",Concern.OTHER,objection.evidence()+" 新授權收據")).verdict()).isEqualTo("ALIGNED");
        f.visits.put(f.node,1);
        assertThat(DecisionHistory.notice(f)).isEmpty();
    }
    @Test void legacyAndBudget() throws Exception {
        var order=json.createObjectNode();
        order.putObject("support_order").put("key","sample").put("markdown","# 目的");
        var old=flow("node-web");
        assertThat(Workshop.requested(old,order)).isFalse();
        for(String name:List.of("gradle-fullstack","maven-library")){
            var f=flow(name);
            var node=f.snapshot.definition().nodes().get(f.node);
            var context=new StringBuilder();
            assertThat(Workshop.offer(f,node,"{}",context,home,0)).contains("support_order");
            assertThat(Consultation.parse(f,node,order).getFirst().role()).isEqualTo("toolsmith");
            f.consultUsed=11;
            assertThatThrownBy(()->Consultation.parse(f,node,order)).isInstanceOf(Consultation.Format.class);
        }
    }
    @Test void sourceCannotPublishOrExecute() throws Exception {
        var f=flow("gradle-fullstack");
        var q=new Consultation.Question("toolsmith","# 製作","source");
        var result=Workshop.deliver(f,q,home,home.resolve("proposal"),(id,stage,prompt,schema)->{
            var r=json.createObjectNode();
            if(id.equals("toolsmith")) r.put("kind","SOURCE").put("skill","# 使用").put("source","untrusted source");
            else {
                int offset=prompt.indexOf("version=")+8;
                r.put("version",prompt.substring(offset,offset+64)).put("evidence","僅審查").put("verdict","PASS");
            }
            return new RuntimeResult("session","",r,0d,false,null,"",null);
        },()->{});
        assertThat(result.structuredOutput().path("evidence").asText()).contains("PENDING_AUTHORIZATION","sourceSha256");
        assertThat(home.resolve("support-library")).doesNotExist();
        var n=f.snapshot.definition().nodes().get(f.node);
        var report=json.createObjectNode();
        report.putObject("support_order").put("key","source").put("markdown",q.question());
        var pending=Consultation.begin(f,n,List.of(q),report);
        Consultation.record(f,pending,0,result.structuredOutput());
        assertThatThrownBy(()->Consultation.parse(f,n,report)).hasMessageContaining("相同工具");
    }
    @Test void independentReviewRepairAndReuse() throws Exception { exercise("SKILL"); }
    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="AI_TEAM_SYSTEM_OP_SMOKE",matches="true")
    void isolatedFilter() throws Exception { exercise("FILTER"); }
    void exercise(String kind) throws Exception {
        var f=flow("gradle-fullstack");
        var q=new Consultation.Question("toolsmith","# 篩選","sample");
        var calls=new ArrayList<String>();
        f.consultUsed=1;
        var result=Workshop.deliver(f,q,home,home.resolve("task"),(id,stage,prompt,schema)->{
            calls.add(id);
            ObjectNode r=json.createObjectNode();
            if(id.equals("toolsmith")) r.put("kind",kind).put("skill","# 使用 "+stage).put("source",".id").put("input","{\"id\":1}").put("expected","1");
            else {
                int offset=prompt.indexOf("version=")+8;
                r.put("version",prompt.substring(offset,offset+64)).put("evidence","case 2")
                    .put("verdict",stage.startsWith("v1")?"REJECT":"PASS").put("input","{\"id\":2}").put("expected","2");
            }
            return new RuntimeResult("session","",r,0d,false,null,"",null);
        },()->{});
        assertThat(calls).containsExactly("toolsmith","inspector","toolsmith","inspector","tester");
        assertThat(f.consultUsed).isEqualTo(5);
        var text=result.structuredOutput().path("answer").asText();
        assertThat(text).contains("工具庫");
        String version=text.substring(text.indexOf("sample-")+7).substring(0,64);
        var reuse=new Consultation.Question("toolsmith","# 再用","sample:"+version+":{\"id\":42}");
        Workshop.Call never=(id,s,p,r)->{throw new AssertionError();};
        var used=Workshop.deliver(f,reuse,home,home.resolve("second"),never,()->{});
        assertThat(used.structuredOutput().get("answer").asText()).contains(kind.equals("FILTER")?"42":"使用 v2");
        var other=Workshop.deliver(flow("maven-library"),reuse,home,home.resolve("other"),never,()->{});
        assertThat(other.structuredOutput().get("answer").asText()).contains("重用失敗");
    }
}
