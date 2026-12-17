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
    @Test void dispatchAdviceIsBoundToVisitAndSeparateFromEscalation() throws Exception {
        var f=flow("maven-library");
        var events=new java.util.ArrayList<DecisionHistory.Entry>();
        var opinion=DecisionHistory.dispatch(f,new Assessment("NEEDS_EVIDENCE",Concern.NEEDS_EVIDENCE,"請查核 @來源"),events::add);
        var restored=json.readValue(json.writeValueAsBytes(f),FlowRun.class);
        assertThat(events).hasSize(1);
        assertThat(opinion.evidence()).contains(events.getFirst().id()).doesNotContain("@");
        assertThat(DecisionHistory.notice(restored)).isEmpty();
        assertThat(DecisionHistory.dispatchNotice(restored)).contains(events.getFirst().id(),"查核");
        restored.visits.put(f.node,2);
        assertThat(DecisionHistory.dispatchNotice(restored)).isEmpty();
        DecisionHistory.dispatch(f,new Assessment("ALIGNED",Concern.OTHER,"收據相符"),events::add);
        assertThat(DecisionHistory.dispatchNotice(f)).isEmpty();
        assertThat(f.escalationHistory).hasSize(2);
    }

    @Test void legacyAndBudget() throws Exception {
        var order=json.createObjectNode();
        order.putObject("support_order").put("key","sample").put("markdown","# 目的");
        var old=flow("node-web");
        assertThat(Workshop.candidates(home,old,old.snapshot.definition().nodes().get(old.node),0,"")).isEmpty();
        assertThat(Workshop.requested(old,order)).isFalse();
        for(String name:List.of("gradle-fullstack","maven-library")){
            var f=flow(name);
            var node=f.snapshot.definition().nodes().get(f.node);
            var context=new StringBuilder();
            assertThat(Workshop.offer(f,node,"{}",context,home,0)).contains("support_order");
            assertThat(Consultation.parse(f,node,order).getFirst().role()).isEqualTo("toolsmith");
            f.consultUsed=11;
            assertThat(Workshop.candidates(home,f,node,0,"")).contains("support_order=false","非指令或授權");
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

    FlowRun lifecycle(String name,String repo,String pin,String imported) throws Exception {
        var f=flow(name);
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        var p=d.withObject("/collaboration/workshop").put("lifecycle",true);
        if(pin!=null) p.put("runnerSha256",pin).put("instructions","只執行核准規格");
        if(imported!=null) p.putArray("imports").add(imported);
        f.snapshot=new TeamDefinition.Snapshot(name,json.treeToValue(d,TeamDefinition.class),repo,f.snapshot.assets());
        Workshop.validate(f.snapshot.definition());
        f.consultUsed=1;
        return f;
    }
    Workshop.Call review(String kind,String verdict) {
        return (id,stage,prompt,schema)->{
            var r=json.createObjectNode();
            if(id.equals("toolsmith")) r.put("kind",kind).put("source",".id").put("input","{\"id\":1}")
                    .put("expected","1").put("skill","讀取編號");
            else {
                int i=prompt.indexOf("version=")+8;
                r.put("version",prompt.substring(i,i+64)).put("evidence","測試案例與限制")
                    .put("verdict",stage.endsWith("-classification")?verdict:"PASS").put("input","{\"id\":2}").put("expected","2");
            }
            return new RuntimeResult("session","",r,0d,false,null,"",null);
        };
    }
    @Test void noSharedWithoutExternalEvidenceAndNoPublicationForOneOff() throws Exception {
        var f=lifecycle("gradle-fullstack","repo-a",null,null);
        var q=new Consultation.Question("toolsmith","使用說明","info");
        assertThat(Workshop.deliver(f,q,home,home.resolve("one"),review("SKILL","TASK"),()->{}).structuredOutput()
                .path("answer").asText()).contains("限定本任務");
        assertThat(home.resolve("support-library")).doesNotExist();
        assertThat(Workshop.deliver(f,q,home,home.resolve("two"),review("SKILL","SHARED"),()->{}).structuredOutput()
                .path("answer").asText()).contains("UNCLASSIFIED");
    }
    @Test void failedInputCheckDoesNotChargeTwice() throws Exception {
        var f=flow("gradle-fullstack"); f.consultUsed=1;
        var q=new Consultation.Question("toolsmith","使用說明","help");
        Path dir=home.resolve("order");
        assertThatThrownBy(()->Workshop.deliver(f,q,home,dir,(a,b,c,d)->{throw new IllegalStateException();},()->{}))
                .isInstanceOf(IllegalStateException.class);
        Workshop.deliver(f,q,home,dir,review("SKILL","TASK"),()->{});
        assertThat(f.consultUsed).isEqualTo(3);
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="AI_TEAM_SYSTEM_OP_SMOKE",matches="true")
    void pinnedCrossProjectReplayAndQuarantine() throws Exception {
        var f=lifecycle("gradle-fullstack","repo-a",null,null);
        var q=new Consultation.Question("toolsmith","讀取編號","get-id");
        Workshop.deliver(f,q,home,home.resolve("one"),review("FILTER","PROJECT"),()->{});
        Path record;
        try(var files=Files.walk(home.resolve("one"))) {
            record=files.filter(p->p.endsWith("receipt.json")).findFirst().orElseThrow();
        }
        String pin=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(record)));
        Files.copy(record,Files.createDirectories(home.resolve("support-imports")).resolve(pin));
        String v=json.readTree(Files.readString(record)).path("version").asText();
        var next=lifecycle("maven-library","repo-b",null,pin);
        var use=new Consultation.Question("toolsmith","取得","get-id:"+v+":{\"id\":45}");
        assertThat(Workshop.deliver(next,use,home,home.resolve("two"),review("FILTER","SHARED"),()->{}).structuredOutput()
                .path("answer").asText()).contains("45");
        try(var files=Files.walk(home.resolve("two"))) {
            var r=files.filter(p->p.endsWith("receipt.json")).findFirst().orElseThrow();
            assertThat(Files.readString(r)).contains("independentReceipt","SHARED");
            Files.writeString(r,"{}");
        }
        com.zipe.aiteam.support.ToolLibrary.maintain(home,next);
        assertThat(Workshop.deliver(next,use,home,home.resolve("three"),review("FILTER","SHARED"),()->{}).structuredOutput()
                .path("answer").asText()).contains("重用失敗");
    }

    @Test void mismatchedRunnerFailsBeforeExecutionAndLeavesFailureEvidence() throws Exception {
        var pin="a".repeat(64);
        var f=lifecycle("gradle-fullstack","repo",pin,null);
        Files.createDirectories(home.resolve("support-runners").resolve(pin));
        var res=Workshop.deliver(f,new Consultation.Question("toolsmith","查核","validate"),home,home.resolve("check"),
                (id,phase,prompt,schema)->{
                    var r=review("SOURCE","PROJECT").run(id,phase,prompt,schema);
                    if ("toolsmith".equals(id)) ((ObjectNode)r.structuredOutput()).put("source","[1]").put("skill",phase);
                    return r;
                },()->{});
        assertThat(res.structuredOutput().path("answer").asText()).contains("未登錄","執行器版本或路徑不符");
        assertThat(home.resolve("support-library")).doesNotExist();
    }
    @Test void handoffRequiresCompletedConsultationAndMatchingFiles() throws Exception {
        var f=lifecycle("maven-library","repo","b".repeat(64),null);
        Path dir=Files.createDirectories(home.resolve("intake-consult-2-1-support-1"));
        Path file=Files.writeString(dir.resolve("proof.png"),"abc");
        Files.writeString(dir.resolve("outputs.json"),"{\"proof.png\":\"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad\"}");
        Files.writeString(dir.resolve("delivered.json"),"{}");
        assertThat(com.zipe.aiteam.support.ToolLibrary.outputs(f,home)).isEmpty();
        f.consultations.add(new Consultation.Answer("intake",1,2,0,"pm","toolsmith","q","key","ok","LOW",""));
        assertThat(com.zipe.aiteam.support.ToolLibrary.outputs(f,home)).contains(file.toString(),"sha256=ba7816bf","唯讀","獨立角色");
        Files.writeString(file,"changed");
        assertThat(com.zipe.aiteam.support.ToolLibrary.outputs(f,home)).doesNotContain("proof.png").contains("失效");
    }
}
