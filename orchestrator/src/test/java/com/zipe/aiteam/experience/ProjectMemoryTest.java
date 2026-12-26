package com.zipe.aiteam.experience;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.store.TaskStore;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.util.*;
import static com.zipe.aiteam.experience.ProjectMemory.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectMemoryTest {
    @Test void q0LocationsNeverShareContentOrCrossAChannelVersionOrRepository() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve(".git"));
        var original=TeamCatalog.load(Path.of("teams/node-web.json"),key->home.toString());
        com.fasterxml.jackson.databind.node.ObjectNode d=JSON.valueToTree(original.definition());
        d.withObject("/project/autonomy/knowledgeDiscovery").put("enabled",true).put("decisionReview",true)
                .put("reuseVerifiedEvidence",true)
                .putObject("projectUnderstanding").put("enabled",true);
        d.withObject("/collaboration/inquiry").put("enabled",true).put("purposeReview",true);
        var team=JSON.treeToValue(d,TeamDefinition.class);
        var source=new FlowRun(new TeamDefinition.Snapshot("v",team,"repo",Map.of()));
        var current=new FlowRun(source.snapshot);
        source.baselineRevision="b";
        source.independentEvidence=new IndependentVerifier.Receipt("head","b","v","start","finish",List.of(),
                null,null,null,List.of(),"102",null,null,null);
        var row=JSON.createObjectNode().put("head","head").put("configuration","v").put("generation",0)
                .put("status","CITED").put("purpose","private");
        row.putArray("sources").addObject().put("path","guide.md").put("line",3).put("finding","private");
        source.understanding.add(row);
        memory.verifier=mock(IndependentVerifier.class);
        store.save(new Task("102","channel","other","owner","private"));
        store.saveFlow("102",source);
        assertThat(memory.locations(task,current,"head")).isEmpty();
        db.update("UPDATE task SET state='COMPLETED' WHERE id='102'");
        assertThat(memory.locations(task,current,"head")).contains("guide.md#L3").doesNotContain("private");
        assertThat(memory.locations(new Task("111","other","t","u","q"),current,"head")).isEmpty();
        assertThat(memory.locations(task,current,"other")).isEmpty();
        assertThat(memory.locations(task,new FlowRun(new TeamDefinition.Snapshot("v",team,"other",Map.of())),"head")).isEmpty();
        assertThat(memory.locations(task,new FlowRun(new TeamDefinition.Snapshot("w",team,"repo",Map.of())),"head")).isEmpty();
        when(memory.verifier.blockingReason(any(),eq("head"))).thenReturn("invalid");
        assertThat(memory.locations(task,current,"head")).isEmpty();
    }

    @TempDir Path home;
    JdbcTemplate db;
    TaskStore store;
    FlowRun flow;
    Task task=new Task("101","channel","thread","owner","資料庫測試");
    TeamCatalog catalog=mock(TeamCatalog.class);
    AgentRuntime runtime=mock(AgentRuntime.class);
    ProjectMemory memory;
    ExperienceLearner learner;
    Path log;
    String proof;
    String schema="{\"type\":\"object\",\"properties\":{}}";
    boolean reuse;
    int calls;
    boolean extra;
    boolean missing;
    boolean unrelated;

    @Test void onlyMutuallyConfiguredMethodsWithIndependentEvidenceTravel() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode d=JSON.valueToTree(flow.snapshot.definition());
        var c=d.putObject("collaboration").putObject("inquiry").put("enabled",true).put("pool","shared");
        c.putObject("methods").put("verify","Compare sources");
        var nodes=d.putObject("nodes");
        for (var id:List.of("extract","verify"))
            nodes.putObject(id).put("role",id).put("kind","AGENT").put("gate","REPORT");
        var team=JSON.treeToValue(d,TeamDefinition.class);
        var source=new FlowRun(new TeamDefinition.Snapshot("v",team,"private",Map.of()));
        var target=new FlowRun(new TeamDefinition.Snapshot("other",team,"public",Map.of()));
        source.baselineRevision="base";
        source.independentEvidence=new IndependentVerifier.Receipt("head","base","v","start","finish",
                List.of(new IndependentVerifier.CommandResult(List.of("check"),0,"private","sha")),
                null,null,null,List.of(),"102",null,null,null);
        for (var id:nodes.properties()) {
            source.heads.put(id.getKey(),"head");
            var report=JSON.createObjectNode();
            report.putObject("inquiry").put("decision","SUBMIT").put("method","verify").put("claim","private");
            source.receipts.put(id.getKey(),report);
        }
        store.save(new Task("102","channel","other","owner","private"));
        store.saveFlow("102",source);
        memory.verifier=mock(IndependentVerifier.class);
        assertThat(memory.methods(task,target)).isEmpty();
        db.update("UPDATE task SET state='COMPLETED' WHERE id='102'");
        assertThat(memory.methods(task,target)).contains("verify").doesNotContain("private");
        when(memory.verifier.blockingReason(any(),eq("head"))).thenReturn("invalid");
        assertThat(memory.methods(task,target)).isEmpty();
        assertThat(confirmedMethods(new com.zipe.aiteam.review.AgentInquiry.Policy(true,"shared",Map.of("verify","different")),source,"102")).isEmpty();
        source.heads.remove("extract");
        assertThat(confirmedMethods(com.zipe.aiteam.review.AgentInquiry.policy(team),source,"102")).isEmpty();
    }

    @BeforeEach void setup() throws Exception {
        var ds=new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:"+home.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        db=new JdbcTemplate(ds);
        store=new TaskStore(db);
        var policy=new MemoryPolicy(true,"one",true,true,"extract","verify",3,1,6);
        var role=new TeamDefinition.Role("role","test","model","prompt",null,null,List.of(),null);
        var team=new TeamDefinition(2,"team",null,Map.of("extract",role,"verify",role),"entry",10,Map.of(),
                null,null,null,null,null,policy);
        MemoryPolicy.validate(team);
        flow=new FlowRun(new TeamDefinition.Snapshot("revision",team,home.toString(),Map.of()));
        when(catalog.enabled()).thenReturn(true);
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        var props=mock(AiTeamProperties.class);
        when(props.homePath()).thenReturn(home);
        when(runtime.id()).thenReturn("test");
        when(runtime.execute(any())).thenAnswer(i -> {
            AgentRuntime.RuntimeRequest r=i.getArgument(0);
            assertThat(r.resumeSessionId()).isNull();
            assertThat(r.allowedTools()).isEmpty();
            calls++;
            var out=JSON.createObjectNode().put("evidence",proof);
            if (r.role().startsWith("experience-auto-")) {
                if (r.role().endsWith("-extract"))
                    out.putArray("items").addObject().put("reuse",false).put("title","測試資料來源").put("category","PROVENANCE")
                            .put("conditions","確認檔案").put("limitations","同版限制").put("lesson","核對來源雜湊");
                else {
                    out.putArray("gaps");
                    out.putArray("confirmedUsage");
                    out.put("omissions","已比對").putArray("decisions").addObject().put("index",0).put("approved",approve)
                        .put("reason","查核成功").put("query",unrelated?"unrelated":"核對來源雜湊")
                        .putArray("resolves").add(digest("查核來源").substring(0,16));
                }
            } else if (r.role().equals("experience-extract"))
                out.putArray("items").addObject().put("reuse",false).put("title","資料庫測試").put("category","TESTING").put("conditions","SQL")
                        .put("limitations","相同版本").put("lesson","確認方言");
            else if (r.role().startsWith("experience-maintain-"))
                out.put("action",action).put("target",target).put("reason","版本比對").put("category","TESTING")
                        .put("title","資料庫驗證").put("conditions","SQL").put("limitations","相同版本").put("lesson","修正方言");
            else if (r.role().equals("experience-verify")) {
                out.put("omissions","完整").putArray("decisions").addObject().put("index",0).put("approved",approve).put("reason","已核對");
                out.putArray("confirmedUsage").add(1);
            } else out.put("approved",approve).put("reason","已核對").putArray("confirmedUsage").add(1);
            if (extra && r.role().equals("experience-extract")) {
                var items=out.withArray("items");
                items.addObject().put("reuse",false).put("title","查核交付條件").put("category","REVIEW")
                        .put("conditions","規格齊全").put("limitations","同版").put("lesson","驗證差異");
                items.addObject().put("reuse",true).put("title","歷史產物重用").put("category","REUSE")
                        .put("conditions","已核對").put("limitations","同版").put("lesson","驗證來源");
                items.addObject().put("reuse",false).put("title","未核准").put("category","TEST")
                        .put("conditions","無").put("limitations","無").put("lesson","不支持");
            }
            if (extra && r.role().equals("experience-verify")) {
                for (int n:List.of(3,2,1)) out.withArray("decisions").addObject().put("index",n)
                        .put("approved",n!=3).put("reason","獨立判定");
                out.put("omissions","缺來源時不能認證重用");
            }
            return new AgentRuntime.RuntimeResult(reuse?"same":r.role(),"",out,null,false,null,"test",null);
        });
        memory=new ProjectMemory(db,catalog,props);
        learner=new ExperienceLearner(db,store,memory,catalog,props,new RuntimeRegistry(List.of(runtime)),
                mock(ExecutionSandbox.class),new DataSourceTransactionManager(ds));
        log=Files.createDirectories(home.resolve("verification-runs/101")).resolve("test.log");
        Files.writeString(log,"ok");
        flow.publishedHead="commit";
        flow.independentEvidence=new IndependentVerifier.Receipt("commit",null,"revision","start","end",
                List.of(new IndependentVerifier.CommandResult(List.of("test"),0,log.toString(),digest("ok"))),
                null,null,null,null,task.id());
        proof=learner.evidence(task,flow);
        save(Task.State.COMPLETED);
    }

    void save(Task.State state) {
        task.state(state);
        store.save(task);
        store.saveFlow(task.id(),flow);
    }
    String one(String sql) { return db.queryForObject(sql,String.class); }

    private void enableDelivery(boolean target) throws Exception {
        var tree=(ObjectNode)JSON.valueToTree(flow.snapshot);
        tree.withObject("/definition/resources").put("enabled",true);
        tree.withObject("/definition/experienceMemory").put("deliveryLearning",true).put("retrieval",true);
        var entry=tree.withObject("/definition/nodes").putObject(flow.node);
        entry.put("kind","AGENT").put("gate","TEST_PLAN").put("role","extract");
        if (target) tree.withObject("/definition/project/serviceTarget").put("name","integration")
                .putObject("checks").put("health","probe");
        else tree.withObject("/definition/project").remove("serviceTarget");
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        save(Task.State.COMPLETED);
    }

    @Test void planningDistinguishesConfiguredButBrokenFromNoEnvironmentAndOldSnapshot() throws Exception {
        var old=store.flow(task.id()).orElseThrow();
        enableDelivery(true);
        var plan=memory.prepare(task,flow,schema);
        assertThat(plan.prompt()).contains("integration","故障交修復","操作權限","未驗項");
        assertThat(LearningBatch.check(flow.snapshot.definition().experienceMemory())).contains("同版獨立收據");
        assertThat(LearningBatch.check(old.snapshot.definition().experienceMemory())).isEqualTo(LearningBatch.CHECK);
        assertThat(memory.prepare(task,old,schema).prompt()).doesNotContain("交付查證");
        assertThat(JSON.writeValueAsString(old.snapshot)).doesNotContain("deliveryLearning");
        assertThat(old.snapshot.definition().experienceMemory().compatible(flow.snapshot.definition().experienceMemory())).isTrue();
        var changed=(ObjectNode)JSON.valueToTree(flow.snapshot.definition().experienceMemory());
        changed.put("topK",1);
        assertThat(old.snapshot.definition().experienceMemory().compatible(JSON.treeToValue(changed,MemoryPolicy.class))).isFalse();
        enableDelivery(false);
        assertThat(memory.prepare(new Task("201","channel","thread","owner","排程執行"),flow,schema).prompt())
                .contains("未配置服務目標","隔離環境").doesNotContain("integration");
    }

    @Test void sameRequestKeepsItsTextAndRechecksNewFeatureBeyondPlatformHealth() throws Exception {
        var request=new Task("109","channel","new","owner","根據規格書實作API範例");
        enableDelivery(true);
        var tree=(ObjectNode)JSON.valueToTree(flow.snapshot);
        for (var gate:List.of(TeamDefinition.Gate.REQUIREMENTS,TeamDefinition.Gate.TEST_PLAN,
                TeamDefinition.Gate.VERIFICATION,TeamDefinition.Gate.REVIEW)) {
            tree.withObject("/definition/nodes/"+flow.node).put("gate",gate.name());
            flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
            when(catalog.snapshot()).thenReturn(flow.snapshot);
            String prompt=memory.prepare(request,flow,schema).prompt();
            if (gate==TeamDefinition.Gate.REQUIREMENTS || gate==TeamDefinition.Gate.TEST_PLAN)
                assertThat(prompt).contains("已配置服務目標","環境","授權","啟用","補查或改派");
            else assertThat(prompt).contains("原需求","既有功能回歸不能證明新功能可用","返工");
        }
        assertThat(request.requestText()).isEqualTo("根據規格書實作API範例");
        assertThat(calls).isZero();
    }

    @Test void ownerFeedbackIsScopedUntrustedDeduplicatedAndNeedsIndependentProof() throws Exception {
        enableDelivery(true);
        var dialogue=new FlowRun(flow.snapshot);
        dialogue.dialogue=true;
        dialogue.parentId=task.id();
        var reply=new Task("102","channel","thread","owner","為什麼服務沒有啟用？ private-value");
        var answer=JSON.createObjectNode().put("answer","reply").put("deliveryConcern","ACTIVATION");
        assertThat(memory.prepare(reply,dialogue,schema).schema()).contains("deliveryConcern");
        memory.captureDeliveryFeedback(reply,dialogue,answer,"reply");
        reply.state(Task.State.COMPLETED);
        memory.captureDeliveryFeedback(reply,dialogue,answer,"fallback");
        memory.captureDeliveryFeedback(reply,dialogue,answer.deepCopy().put("deliveryConcern","NONE"),"reply");
        for (var other:List.of(new Task("103","channel","thread","other","q"),
                new Task("104","channel","other","owner","q"),new Task("105","other","thread","owner","q"))) {
            other.state(Task.State.COMPLETED);
            assertThat(memory.prepare(other,dialogue,schema).schema()).isEqualTo(schema);
            memory.captureDeliveryFeedback(other,dialogue,answer,"reply");
        }
        assertThat(one("select count(*) from experience_obstacle")).isEqualTo("0");
        for (int i=0;i<2;i++) memory.captureDeliveryFeedback(reply,dialogue,answer,"reply");
        assertThat(one("select occurrences from experience_obstacle")).isEqualTo("1");
        assertThat(one("select head from experience_obstacle")).isEqualTo("commit");
        var next=new Task("106","channel","other","owner",task.requestText());
        var offered=memory.prepare(next,flow,schema);
        assertThat(offered.prompt()).contains("交付回饋候選","ACTIVATION","#102","未驗證").doesNotContain("private-value");
        assertThat(offered.offered()).hasSize(1);
        assertThat(memory.prepare(new Task("108","channel","t","owner","不同議題"),flow,schema).offered()).isEmpty();
        assertThat(memory.prepare(new Task("107","other","t","owner",task.requestText()),flow,schema).offered()).isEmpty();
        var previous=flow.snapshot;
        flow.snapshot=new TeamDefinition.Snapshot("rev",previous.definition(),"other-repository",Map.of());
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        assertThat(memory.prepare(next,flow,schema).offered()).isEmpty();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(calls).isZero();
    }

    @Test void candidateNeedsSeparateReviewBeforeRetirementEvenWithOneSlot() throws Exception {
        lowMode();
        enableDelivery(false);
        var prior=new Task("100","channel","old","owner",task.requestText());
        prior.state(Task.State.COMPLETED);
        store.save(prior);
        store.saveFlow(prior.id(),flow);
        var dialogue=new FlowRun(flow.snapshot);
        dialogue.parentId=prior.id();
        dialogue.dialogue=true;
        var reply=new Task("102","channel","old","owner","測試證據不足");
        reply.state(Task.State.COMPLETED);
        memory.captureDeliveryFeedback(reply,dialogue,JSON.createObjectNode()
                .put("answer","ok").put("deliveryConcern","EVIDENCE"),"ok");
        db.update("INSERT INTO experience(id,project,state,content) VALUES('old',?,'VERIFIED',?)",
                key,"{\"title\":\"資料庫測試\"}");
        var input=memory.prepare(task,flow,schema);
        assertThat(input.offered()).hasSize(1);
        assertThat(input.prompt()).contains("交付回饋候選");
        var feedback=JSON.createObjectNode();
        feedback.putArray("experienceFeedback").addObject().put("id",input.offered().keySet().iterator().next())
                .put("decision","ADAPTED").put("reason","補查本次交付證據");
        memory.feedback(task,flow,input,new AgentRuntime.RuntimeResult("s","",feedback,null,false,null,"",null));
        regularTurn(false,"qa",true);
        assertThat(one("select count(*) from experience_usage where outcome like 'CONFIRMED:%'")).isEqualTo("0");
        regularTurn(true,"independent",true);
        db.update("INSERT INTO experience_job(job,task_id,phase,state,project) VALUES('100:COMPLETED:commit','100','COMPLETED','DONE',?)",key);
        learner.tick();
        assertThat(one("select count(*) from experience_usage where outcome like 'CONFIRMED:%'")).isEqualTo("1");
        assertThat(memory.prepare(new Task("103","channel","t","owner",task.requestText()),flow,schema).prompt())
                .doesNotContain("交付回饋候選");
        assertThat(calls).isZero();
    }

    @Test void learnsOnceAndOnlyOffersWithinProjectAndChannel() {
        learner.tick();
        learner.tick();
        assertThat(one("select state from experience_job")).isEqualTo("DONE");
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(calls).isEqualTo(2);
        assertThat(memory.prepare(task,flow,schema).offered()).isEmpty();
        var other=new Task("102","other","thread","owner","資料庫");
        assertThat(memory.prepare(other,flow,schema).offered()).isEmpty();
        var next=new Task("103","channel","thread","owner","資料庫");
        var input=memory.prepare(next,flow,schema);
        assertThat(input.prompt()).contains("確認方言");
        assertThat(input.offered()).hasSize(1);
        var report=JSON.createObjectNode().put("experienceQuery","方言");
        report.putArray("experienceFeedback").addObject().put("id",input.offered().keySet().iterator().next())
                .put("decision","APPLIED").put("reason","相同版本");
        memory.feedback(next,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
        assertThat(report.isEmpty()).isTrue();
        assertThat(one("select decision from experience_usage where id=1")).isEqualTo("APPLIED");
        assertThat(one("select outcome from experience_usage where id=1")).isNull();
        assertThat(memory.prepare(next,flow,schema).offered()).hasSize(1);
        assertThat(one("select outcome from experience_usage where decision='QUERY'")).isEqualTo("MATCHES:1");
        assertThat(project(flow.snapshot,"channel")).isNotEqualTo(project(new TeamDefinition.Snapshot(
                "revision",flow.snapshot.definition(),"other",Map.of()),"channel"));
    }

    @Test void prIsProvisionalAndCompletionPromotesWithoutDuplicating() {
        save(Task.State.PR_CREATED);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("CANDIDATE");
        save(Task.State.COMPLETED);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(one("select count(*) from experience_source")).isEqualTo("2");
    }

    @Test void corruptEvidenceAndWrongVersionCannotBeLearned() throws Exception {
        flow.publishedHead="new";
        assertThat(learner.evidence(task,flow)).isEmpty();
        Files.writeString(log,"changed");
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("CANDIDATE");
        assertThat(memory.prepare(new Task("104","channel","t","u","資料庫"),flow,schema).offered()).isEmpty();
    }

    @Test void sessionReuseFailsClosedAndRetryIsBounded() {
        reuse=true;
        learner.tick();
        learner.tick();
        learner.tick();
        assertThat(one("select state from experience_job")).isEqualTo("EXHAUSTED");
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(calls).isEqualTo(4);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
    }

    @Test void failedTaskAndExpiredLeaseRecoverAsCandidateOnly() {
        save(Task.State.FAILED);
        db.update("insert into experience_job(job,task_id,phase,project,state,attempts) values('101:FAILED:commit','101','FAILED','one','RUNNING',1)");
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("CANDIDATE");
        assertThat(one("select attempts from experience_job")).isEqualTo("2");
    }

    @Test void longBlockersCannotCrowdOutRequestOrViceVersa() {
        String log=java.util.stream.IntStream.range(0,400).mapToObj(i->"failure"+i)
                .collect(java.util.stream.Collectors.joining(" "));
        flow.blockedFindings.put("check",JSON.createObjectNode().put("log",log));
        assertThat(memory.lookupTerms(task,flow)).hasSize(256).contains("資料","failure0","failure200");
        var longTask=new Task("101","channel","thread","owner",log.replace("failure","request"));
        assertThat(memory.lookupTerms(longTask,flow)).hasSize(256).contains("failure100","request100");
        flow.blockedFindings.clear();
        assertThat(memory.lookupTerms(longTask,flow)).hasSize(256).contains("request200");
    }

    @Test void skipOnlySameInputAndSameRevisionAfterExplicitRejection() {
        db.update("insert into experience(id,project,state,content) values(?,?,'VERIFIED',?)",
                "known",project(flow.snapshot,"channel"),"資料庫");
        flow.nodeFingerprints.put(flow.node,"first");
        var input=memory.prepare(task,flow,schema);
        var report=JSON.createObjectNode();
        report.putArray("experienceFeedback").addObject().put("id","known")
                .put("decision","NOT_APPLICABLE").put("reason","非本輪入口");
        memory.feedback(task,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
        var skipped=memory.prepare(task,flow,schema);
        assertThat(skipped.offered()).isEmpty();
        assertThat(skipped.prompt()).contains("known v1","免回饋").doesNotContain("資料庫");
        assertThat(one("select count(*) from experience_usage")).isEqualTo("1");
        db.update("update experience set revision=2");
        assertThat(memory.prepare(task,flow,schema).offered()).containsKey("known");
        db.update("update experience set revision=1");
        assertThat(memory.prepare(task,flow,schema).offered()).isEmpty();
        assertThat(memory.prepare(task,flow,schema,"delegate").offered()).containsKey("known");
        assertThat(calls).isZero();
    }

    @Test void explicitQueryAndUnusedNeverSuppressCurrentEvidence() {
        db.update("insert into experience(id,project,state,content) values(?,?,'VERIFIED',?)",
                "known",project(flow.snapshot,"channel"),"資料庫");
        flow.nodeFingerprints.put(flow.node,"same");
        var input=memory.prepare(task,flow,schema);
        for (String decision:List.of("NOT_APPLICABLE","UNUSED")) {
            var report=JSON.createObjectNode();
            if ("NOT_APPLICABLE".equals(decision)) report.put("experienceQuery","資料庫");
            report.putArray("experienceFeedback").addObject().put("id","known")
                    .put("decision",decision).put("reason","改從原件重查");
            memory.feedback(task,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
            input=memory.prepare(task,flow,schema);
            assertThat(input.offered()).containsKey("known");
        }
        assertThat(calls).isZero();
    }

    @Test void reentryCannotAttributeLaterProgressToAnInterruptedInvocation() throws Exception {
        stageMemory();
        db.update("insert into experience(id,project,state,content) values(?,?,'VERIFIED',?)",
                "known",project(flow.snapshot,"channel"),"資料庫");
        var input=memory.prepare(task,flow,schema);
        var report=JSON.createObjectNode();
        report.putArray("experienceFeedback").addObject().put("id","known")
                .put("decision","ADAPTED").put("reason","先查前置");
        memory.feedback(task,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
        memory.prepare(task,flow,schema);
        memory.observe(task,flow,Event.ADVANCED,"later","不同一輪");
        assertThat(one("select outcome from experience_usage where decision='ADAPTED'")).isEqualTo("REENTERED_WITHOUT_RESULT");
        assertThat(flow.pendingExperience).isEmpty();
    }

    @Test void confirmedUsageRequiresIndependentEvidenceAndAnOfferedId() {
        db.update("insert into experience(id,project,state,content) values(?,?,'VERIFIED',?)",
                "known",project(flow.snapshot,"channel"),"資料庫");
        var input=memory.prepare(task,flow,schema);
        var report=JSON.createObjectNode();
        var items=report.putArray("experienceFeedback");
        items.addObject().put("id","known").put("decision","ADAPTED").put("reason","依版本調整");
        items.addObject().put("id","other").put("decision","APPLIED").put("reason","無來源");
        memory.feedback(task,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
        assertThat(one("select count(*) from experience_usage")).isEqualTo("1");
        learner.tick();
        assertThat(one("select outcome from experience_usage")).isEqualTo("CONFIRMED:"+proof);
    }

    @Test void exhaustedBudgetAndUnavailableStoreDoNotInterruptTask() {
        db.update("insert into experience_job(job,task_id,phase,project,state,calls) values('older','101','FAILED','one','DONE',6)");
        learner.tick();
        assertThat(calls).isZero();
        assertThat(one("select state from experience_job where phase='COMPLETED'")).isEqualTo("EXHAUSTED");
        db.execute("drop table experience_usage");
        assertThat(memory.prepare(task,flow,schema).schema()).isEqualTo(schema);
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.COMPLETED);
    }

    @Test void bundledTeamsValidateAndDoNotShareSameRepositoryMemory() throws Exception {
        Files.createDirectories(home.resolve(".git"));
        learner.tick();
        for (String name:List.of("node-web","maven-library")) {
            Path manifest=Path.of("teams",name+".json").toAbsolutePath();
            var config=new org.springframework.mock.env.MockEnvironment()
                    .withProperty("AI_TEAM_DEFINITION",manifest.toString())
                    .withProperty(JSON.readTree(manifest.toFile()).at("/project/repositoryEnv").asText(),home.toString());
            var original=new TeamCatalog(config).snapshot();
            var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(original.definition());
            tree.set("experienceMemory",JSON.valueToTree(new MemoryPolicy(true,name,true,true,"coordinator","tester",3,3,6)));
            var team=JSON.treeToValue(tree,TeamDefinition.class);
            TeamCatalog.validate(team);
            var snapshot=new TeamDefinition.Snapshot("new",team,original.repository(),original.assets());
            when(catalog.snapshot()).thenReturn(snapshot);
            var next=new FlowRun(snapshot);
            assertThat(memory.prepare(new Task("102","channel","t","u","資料庫"),next,schema).offered()).isEmpty();
            assertThat(JSON.readValue(JSON.writeValueAsString(next),FlowRun.class).snapshot).isEqualTo(snapshot);
            tree.withObject("/experienceMemory").put("verifierRole","coordinator");
            assertThatThrownBy(() -> TeamCatalog.validate(JSON.treeToValue(tree,TeamDefinition.class)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("experienceMemory");
        }
    }

    String action="KEEP", target="peer";
    boolean approve=true;
    String key;

    void enableMaintenance() throws Exception {
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot.definition());
        tree.withObject("/experienceMemory").putObject("maintenance").put("enabled",true);
        var team=JSON.treeToValue(tree,TeamDefinition.class);
        MemoryPolicy.validate(team);
        flow.snapshot=new TeamDefinition.Snapshot("revision",team,home.toString(),Map.of());
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        save(Task.State.COMPLETED);
        key=project(flow.snapshot,"channel");
        db.update("insert into experience_job(job,task_id,phase,project,state,calls) values('101:COMPLETED:commit','101','COMPLETED','one','DONE',2)");
    }

    void item(String id,String state,int days) {
        db.update("insert into experience(id,project,state,content,created) values(?,?,?,?,unixepoch()-?)",
                id,key,state,"{\"title\":\"資料庫測試\",\"lesson\":\"確認方言 "+id+"\"}",days*86400);
    }

    @Test void conflictStopsRetrievalAndIndependentCorrectionLinksBothIdentities() throws Exception {
        enableMaintenance();
        item("old","VERIFIED",1);
        var next=new Task("102","channel","t","owner","資料庫");
        var input=memory.prepare(next,flow,schema);
        var report=JSON.createObjectNode();
        report.putArray("experienceFeedback").addObject().put("id","old").put("decision","CONTRADICTED").put("reason","版本變更");
        memory.feedback(next,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"",null));
        assertThat(one("select state from experience")).isEqualTo("DISPUTED");
        assertThat(memory.prepare(next,flow,schema).offered()).isEmpty();
        action="CORRECT";
        db.update("update experience_job set updated=unixepoch()");
        learner.tick();
        assertThat(one("select state from experience where id='old'")).isEqualTo("SUPERSEDED");
        assertThat(one("select revision from experience where state='VERIFIED'")).isEqualTo("2");
        assertThat(one("select related from experience_event where action='CORRECT'"))
                .isEqualTo(one("select id from experience where state='VERIFIED'"));
        assertThat(memory.prepare(next,flow,schema).prompt()).contains("修正方言");
        assertThat(calls).isEqualTo(2);
    }

    @Test void expiryUsesAnotherIntactReceiptAndNoSelfRecursion() throws Exception {
        enableMaintenance();
        item("old","VERIFIED",91);
        learner.tick();
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(one("select evidence from experience_event where action='KEEP'")).isEqualTo(proof);
        assertThat(one("select count(*) from experience_job")).isEqualTo("1");
        assertThat(calls).isEqualTo(2);
    }

    @Test void deniedOrDuplicateSessionCannotRetire() throws Exception {
        enableMaintenance();
        item("old","DISPUTED",2);
        action="RETIRE";
        approve=false;
        learner.tick();
        assertThat(one("select action from experience_event order by seq desc limit 1")).isEqualTo("DENIED");
        assertThat(one("select state from experience")).isEqualTo("DISPUTED");
        approve=true;
        reuse=true;
        item("other","DISPUTED",3);
        learner.tick();
        assertThat(one("select action from experience_event order by seq desc limit 1")).isEqualTo("ERROR");
        assertThat(one("select count(*) from experience where state='RETIRED'")).isEqualTo("0");
    }

    @Test void mergeOnlyAcceptsVerifiedPeerInSameScope() throws Exception {
        enableMaintenance();
        item("old","DISPUTED",2);
        item("peer","VERIFIED",1);
        action="MERGE";
        learner.tick();
        assertThat(one("select related from experience_event where action='MERGE'")).isEqualTo("peer");
        assertThat(one("select id from experience where state='VERIFIED'")).isEqualTo("peer");
        item("other","DISPUTED",4);
        db.update("update experience set project='foreign' where id='peer'");
        learner.tick();
        assertThat(one("select state from experience where id='other'")).isEqualTo("DISPUTED");
    }

    @Test void retireArchiveAndDeleteAreSeparateAndTraceable() throws Exception {
        enableMaintenance();
        item("old","DISPUTED",2);
        action="RETIRE";
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("RETIRED");
        db.update("update experience_event set at=unixepoch()-180*86400 where action='RETIRE'");
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("ARCHIVED");
        learner.tick();
        assertThat(one("select count(*) from experience")).isEqualTo("1");
        db.update("update experience_event set at=unixepoch()-365*86400 where action='ARCHIVE'");
        db.update("insert into experience_usage(project,task_id,node,experience_id,revision,decision,detail) values(?,'102','entry','old',1,'APPLIED','private')",key);
        learner.tick();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(one("select detail from experience_usage")).isNull();
        assertThat(one("select evidence from experience_event where action='RETIRE'")).isEqualTo(proof);
        assertThat(learner.maintenance.deleted(key,"old")).isTrue();
    }

    @Test void missingProofHoldsStaleAndArchivesExpiredCandidatesOnlyInScope() throws Exception {
        enableMaintenance();
        Files.writeString(log,"tampered");
        item("stale","STALE",31);
        item("candidate","CANDIDATE",30);
        item("rejected","REJECTED",30);
        item("superseded","SUPERSEDED",90);
        item("foreign","ARCHIVED",400);
        db.update("update experience set project='other' where id='foreign'");
        learner.tick();
        learner.tick();
        assertThat(calls).isZero();
        assertThat(one("select count(*) from experience where state='ARCHIVED'")).isEqualTo("4");
        assertThat(one("select count(*) from experience_event where action='HOLD'")).isEqualTo("1");
    }

    @Test void maintenanceHonorsSharedBudgetAndNeverUsesOriginalReceipt() throws Exception {
        enableMaintenance();
        item("old","DISPUTED",2);
        db.update("insert into experience_source values('101:COMPLETED:commit','old',?,'{}')",proof);
        learner.tick();
        assertThat(calls).isZero();
        item("blocked","STALE",2);
        db.update("update experience_job set calls=6");
        learner.tick();
        assertThat(calls).isZero();
    }

    @Test void failedApplicationStopsRecommendationWithoutAssumingCause() throws Exception {
        enableMaintenance();
        item("failed","VERIFIED",2);
        var failed=new Task("104","channel","t","owner","資料庫");
        failed.state(Task.State.FAILED);
        store.save(failed);
        db.update("insert into experience_usage(project,task_id,node,experience_id,revision,decision) values(?,'104','work','failed',1,'ADAPTED')",key);
        Files.writeString(log,"modified");
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("DISPUTED");
        assertThat(one("select action from experience_event")).isEqualTo("SUSPEND");
        assertThat(calls).isZero();
    }

    @Test void dailyCapStopsModelsButNotExpiryOrPurge() throws Exception {
        enableMaintenance();
        for (int n=0;n<5;n++)
            db.update("insert into experience_event(project,experience_id,revision,action,previous,next_state) values(?,'another',1,'RECHECK','STALE','')",key);
        item("old","VERIFIED",91);
        item("obsolete","ARCHIVED",366);
        learner.tick();
        assertThat(calls).isZero();
        assertThat(one("select state from experience")).isEqualTo("STALE");
        assertThat(learner.maintenance.deleted(key,"obsolete")).isTrue();
    }

    @Test void disabledMaintenanceNeverPurgesOldRows() {
        key=project(flow.snapshot,"channel");
        item("old","ARCHIVED",800);
        learner.tick();
        assertThat(one("select state from experience where id='old'")).isEqualTo("ARCHIVED");
    }

    private void lowMode() throws Exception {
        var team=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot.definition());
        var settings=team.withObject("/experienceMemory");
        settings.put("learningMode","LOW").put("retrieval",false);
        settings.remove(List.of("maxLearningRunsPerTask","topK","maxQueries"));
        settings.putObject("maintenance").put("enabled",true);
        var low=JSON.treeToValue(team,TeamDefinition.class);
        MemoryPolicy.validate(low);
        assertThat(low.experienceMemory().runs()).isZero();
        assertThat(low.experienceMemory().limit()).isOne();
        assertThat(low.experienceMemory().queries()).isZero();
        flow.snapshot=new TeamDefinition.Snapshot("revision",low,home.toString(),Map.of());
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        key=project(flow.snapshot,"channel");
        save(Task.State.COMPLETED);
    }

    private void regularTurn(boolean review,String session,boolean approved) throws Exception {
        flow.node=review?"review":"verification";
        var node=mock(TeamDefinition.Node.class);
        when(node.role()).thenReturn(review?"verify":"extract");
        when(node.gate()).thenReturn(review?TeamDefinition.Gate.REVIEW:TeamDefinition.Gate.VERIFICATION);
        when(node.workspace()).thenReturn(true);
        var input=memory.inline.prepare(task,flow,node,schema);
        assertThat(input.prompt()).contains(proof);
        assertThat(JSON.readTree(input.schema()).path("properties").has(input.field())).isTrue();
        var report=JSON.createObjectNode().put("execution_status","COMPLETED");
        var side=report.putObject(input.field()).put("evidence",proof);
        if (review) {
            assertThat(input.prompt()).contains("確認方言");
            var gaps=side.putArray("gaps");
            if (missing) gaps.addObject().put("priority","HIGH").put("topic","查核來源")
                .put("evidence","來源比對已通過").put("query","來源雜湊");
            side.put("omissions","已覆核").putArray("decisions").addObject().put("index",0).put("approved",approved)
                .put("reason","核對收據").put("query","資料庫測試").putArray("resolves");
            var confirmations=side.putArray("confirmedUsage").add(999);
            if (flow.snapshot.definition().experienceMemory().delivery()) {
                assertThat(input.prompt()).contains("EVIDENCE");
                confirmations.add(input.usageId().longValue());
            }
        } else side.putArray("items").addObject().put("reuse",false).put("title","資料庫測試").put("category","TESTING").put("conditions","SQL")
                .put("limitations","相同版本").put("lesson","確認方言");
        memory.inline.capture(task,flow,input,new AgentRuntime.RuntimeResult(session,"",report,null,false,null,"",null));
        assertThat(report.has(input.field())).isFalse();
        db.update("INSERT INTO stage_attempt(task_id,role,session_id,result,completed_at) VALUES(?,?,?,?,?)",
                task.id(),flow.node,session,report.toString(),"now");
        flow.receipts.put(flow.node,report);
        flow.heads.put(flow.node,flow.publishedHead);
        save(Task.State.COMPLETED);
    }

    private void documentTask() throws Exception {
        lowMode();
        flow.publishedHead="a".repeat(40);
        flow.independentEvidence=new IndependentVerifier.Receipt(flow.publishedHead,null,"revision","start","end",
                List.of(),List.of("docs/schema.md"),null,null,null,task.id());
        memory.verifier=mock(IndependentVerifier.class);
        when(memory.verifier.committedDocuments(any(),eq(flow.publishedHead))).thenReturn(true);
        proof=learner.evidence(task,flow);
        assertThat(proof).isNotBlank();
        save(Task.State.COMPLETED);
    }

    @Test void documentLowUsesExistingTurnsAndChecksAgainAfterMerge() throws Exception {
        documentTask();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(calls).isZero();
        verify(memory.verifier,atLeast(2)).committedDocuments(any(),eq(flow.publishedHead));
    }

    @Test void singleBackfillKeepsOriginalJobAndNeverClaimsAdoption() throws Exception {
        documentTask();
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        tree.withObject("/definition/experienceMemory").put("retrieval",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        save(Task.State.COMPLETED);
        learner.tick();
        String original=one("select reason from experience_job");
        assertThat(learner.backfill(task.id(),flow.publishedHead,false)).contains("verified=0");
        assertThatThrownBy(()->learner.backfill(task.id(),"b".repeat(40),true)).isInstanceOf(IllegalStateException.class);
        assertThat(calls).isZero();
        for (int i=0;i<2;i++)
            assertThat(learner.backfill(task.id(),flow.publishedHead,true)).contains("verified=1 retrieval=true");
        assertThat(calls).isEqualTo(2);
        assertThat(one("select reason from experience_job where phase='COMPLETED'")).isEqualTo(original);
        assertThat(one("select count(*) from experience_usage")).isEqualTo("0");
        assertThat(one("select sum(calls) from experience_job")).isEqualTo("2");
        var next=new Task("102","channel","t","user","另一個資料庫測試");
        assertThat(memory.prepare(next,flow,schema).prompt()).contains("確認方言");
    }

    @Test void missingHistoricalEvidenceOrRejectionNeverVerifies() throws Exception {
        documentTask();
        learner.tick();
        when(memory.verifier.committedDocuments(any(),any())).thenReturn(false);
        assertThatThrownBy(()->learner.backfill(task.id(),flow.publishedHead,true)).isInstanceOf(IllegalStateException.class);
        assertThat(calls).isZero();
        when(memory.verifier.committedDocuments(any(),any())).thenReturn(true);
        approve=false;
        assertThat(learner.backfill(task.id(),flow.publishedHead,true)).contains("verified=0");
        assertThat(one("select state from experience")).isEqualTo("REJECTED");
    }

    @Test void incrementKeepsOriginalSeparatesDecisionsAndCannotSelfCertifyReuse() throws Exception {
        documentTask();
        learner.tick();
        learner.backfill(task.id(),flow.publishedHead,true);
        String original=one("select review from experience_source");
        extra=true;
        for(int n=0;n<2;n++) assertThat(learner.backfill(task.id(),flow.publishedHead,true,true)).contains("verified=2");
        assertThat(calls).isEqualTo(4);
        assertThat(one("select count(*) from experience_source")).isEqualTo("4");
        assertThat(one("select review from experience_source where job not like 'backfill:incremental:%'")).isEqualTo(original);
        assertThat(one("select count(*) from experience where state='REJECTED'")).isEqualTo("1");
        assertThat(one("select state from experience where content like '%歷史產物重用%'")).isEqualTo("CANDIDATE");
        assertThat(one("select count(*) from experience_source where json_extract(review,'$.omissions')='缺來源時不能認證重用'")).isEqualTo("3");
    }

    @Test void rejectsDuplicateReviewIndexMissingCoverageAndSixDrafts() {
        var out=JSON.createObjectNode().put("omissions","已檢查");
        out.putArray("confirmedUsage");
        var rows=out.putArray("decisions");
        for(int n=0;n<2;n++) rows.addObject().put("index",0).put("approved",true).put("reason","核對");
        assertThatThrownBy(()->LearningBatch.review(memory,out,2,160)).isInstanceOf(IllegalArgumentException.class);
        rows.remove(1);
        out.remove("omissions");
        assertThatThrownBy(()->LearningBatch.review(memory,out,1,160)).isInstanceOf(IllegalArgumentException.class);
        for(int n=0;n<6;n++) out.withArray("items").addObject();
        assertThatThrownBy(()->LearningBatch.drafts(memory,out,JSON.createArrayNode(),160)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void receiptMustAgreeWithBothFilesAndPinnedRunner() throws Exception {
        var root=home.toRealPath();
        var file=Files.writeString(root.resolve("report.txt"),"ok");
        var receipt=root.resolve("execution.json");
        var row=JSON.createObjectNode().put("runner","pin").put("passed",true).put("exit",0);
        row.putObject("files").put("report.txt",digest("ok"));
        Files.writeString(receipt,row.toString());
        var links=JSON.createArrayNode();
        var targets=new HashMap<>(Map.of(digest("ok"),"docs/output.txt"));
        ArtifactTrace.match(links,targets,root,receipt,"99","other","8");
        Files.writeString(file,"tampered");
        ArtifactTrace.match(links,targets,root,receipt,"99","pin","8");
        assertThat(links.isEmpty()).isTrue();
        Files.writeString(file,"ok");
        ArtifactTrace.match(links,targets,root,receipt,"99","pin","8");
        assertThat(links.path(0).path("target").asText()).isEqualTo("docs/output.txt");
    }

    private void automatic(int rounds) throws Exception {
        lowMode();
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        tree.withObject("/definition/experienceMemory").put("retrieval",true).put("topK",3).put("autoLearningRounds",rounds);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        MemoryPolicy.validate(flow.snapshot.definition());
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        save(Task.State.COMPLETED);
    }

    private void recovery() {
        db.update("INSERT INTO audit_log(id,task_id,at,actor,action,detail) VALUES(900,'101','now','review','RECOVERY','備份成功不代表還原成功，另核對還原收據')");
    }

    @Test void twoSilentRolesCannotCloseAnEarlyCorrection() throws Exception {
        automatic(2);
        recovery();
        for (int i=0;i<10;i++)
            db.update("INSERT INTO stage_attempt(task_id,role,result,completed_at) VALUES('101','build','{\"summary\":\"建置完成\"}','now')");
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        learner.tick();
        assertThat(one("select reason from experience_job where phase='AUTO'")).contains("event-A900","event-S1","event-S10");
        for (int i=0;i<4;i++) learner.tick();
        assertThat(calls).isEqualTo(4);
        assertThat(one("select reason from experience_job where state='EXHAUSTED'")).contains("event-A900");
    }

    private com.fasterxml.jackson.databind.node.ObjectNode disposition(String status,String existing,String query) {
        var raw=JSON.createObjectNode();
        raw.putArray("coverage").addObject().put("status",status).put("existingId",existing).put("index",-1)
                .put("topic","復原演練").put("query",query).put("reason","需以還原收據確認").putArray("events").add("A900");
        raw.set("coverage",LearningEvents.normalize(memory,raw.path("coverage")));
        return raw;
    }

    @Test void coverageRequiresRecordedSourceAndMatchingExperience() throws Exception {
        automatic(2);
        recovery();
        var key=project(flow.snapshot,task.slackChannel());
        var pending=new HashMap<String,com.fasterxml.jackson.databind.JsonNode>();
        String id=digest("database");
        db.update("insert into experience(id,project,state,content) values(?,?,'VERIFIED',?)",id,key,"{\"title\":\"編譯成功\"}");
        var review=disposition("EXISTING",id,"如何復原備份");
        var events=learner.followup.events;
        events.check(task,key,"",review,Map.of(),pending,JSON.createObjectNode(),(i,q)->true);
        assertThat(pending).containsKey("event-A900");
        db.update("update experience set content=? where id=?","{\"title\":\"備份還原演練\"}",id);
        events.check(task,key,"",review,Map.of(),pending,JSON.createObjectNode(),(i,q)->false);
        assertThat(pending).containsKey("event-A900");
        events.check(task,key,"",review,Map.of(),pending,JSON.createObjectNode(),(i,q)->true);
        assertThat(pending).isEmpty();
        pending.put("lookup-"+id.substring(0,16),LearningFollowup.gap("lookup-"+id.substring(0,16),"查無",id,"找不到"));
        events.check(task,key,"",review,Map.of(),pending,JSON.createObjectNode(),(i,q)->true);
        assertThat(pending).isEmpty();
        var draft=JSON.createObjectNode();
        draft.putArray("items").addObject().putArray("events").add("A99999");
        assertThatThrownBy(()->events.validateSources(task,key,draft)).isInstanceOf(IllegalArgumentException.class);
        var groups=review.withArray("coverage");
        groups.add(groups.get(0).deepCopy());
        assertThatThrownBy(()->LearningEvents.normalize(memory,groups)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void uncertainEventIsPartialWithoutSpending() throws Exception {
        automatic(2);
        recovery();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        var review=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(one("select review from experience_inline"));
        review.set("coverage",disposition("UNCERTAIN","","哪份收據").path("coverage"));
        db.update("update experience_inline set review=?",review.toString());
        learner.tick(); learner.tick();
        assertThat(one("select reason from experience_job")).contains("PARTIAL","event-A900");
        assertThat(calls).isZero();
    }

    @Test void inventoryLimitsDoNotSilentlyDropEvents() throws Exception {
        automatic(2);
        for (int i=0;i<130;i++)
            db.update("insert into audit_log(task_id,at,actor,action,detail) values('101','now','role','RECOVERY','另驗回應內容')");
        learner.tick();
        assertThat(one("select reason from experience_job where phase='COMPLETED'")).contains("event-overflow","PENDING");
        assertThat(calls).isZero();
    }

    @Test void earlyCorrectionCanBeResolvedWithoutExtraCalls() throws Exception {
        automatic(2);
        db.update("insert into audit_log(id,task_id,at,actor,action,detail) values(900,'101','now','role','RECOVERY','資料庫測試應核對方言')");
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        var review=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(one("select review from experience_inline"));
        var groups=review.putArray("coverage");
        groups.addObject().put("status","NEW").put("index",0).put("topic","資料庫方言")
                .put("reason","已確認相同版本 SQL 方言").put("query","如何確認資料庫方言").putArray("events").add("A900");
        db.update("update experience_inline set review=?",review.toString());
        learner.tick(); learner.tick();
        assertThat(one("select reason from experience_job")).contains("VERIFIED","A900","passed\":true");
        assertThat(calls).isZero();
    }

    @Test void autoDoesNotSpendOnCompleteReview() throws Exception {
        automatic(2);
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        learner.tick(); learner.tick();
        assertThat(one("select reason from experience_job")).contains("VERIFIED","hit\":true");
        assertThat(calls).isZero();
        assertThat(one("select count(*) from experience_usage")).isEqualTo("0");
    }

    @Test void autoResolvesOnlyAfterReviewAndIndependentQuery() throws Exception {
        automatic(2);
        missing=true;
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        learner.tick();
        assertThat(one("select reason from experience_job where phase='AUTO'")).contains("查核來源");
        learner.tick(); learner.tick();
        assertThat(one("select reason from experience_job where phase='AUTO'")).contains("VERIFIED","hit\":true","gaps\":[]");
        assertThat(one("select count(*) from experience where state='VERIFIED'")).isEqualTo("2");
        assertThat(calls).isEqualTo(2);
        assertThat(one("select count(*) from experience_usage")).isEqualTo("0");
    }

    @Test void failedRetrievalStopsAfterTwoRoundsAndReportsOnce() throws Exception {
        automatic(2);
        unrelated=true;
        var slack=mock(com.zipe.aiteam.slack.SlackNotifier.class);
        learner.notifications(slack);
        for (int n=0;n<7;n++) learner.tick();
        assertThat(calls).isEqualTo(4);
        assertThat(one("select sum(calls) from experience_job where phase='AUTO'")).isEqualTo("4");
        assertThat(one("select reason from experience_job where state='EXHAUSTED'")).contains("lookup-");
        verify(slack,times(1)).post(any(),eq("channel"),eq("thread"),contains("EXHAUSTED"));
    }

    @Test void expiredRoundNeverSpendsAgainAndCannotLoop() throws Exception {
        automatic(2);
        learner.tick();
        db.update("update experience_job set state='RUNNING',attempts=1,calls=2,lease=1 where phase='AUTO'");
        learner.tick(); learner.tick(); learner.tick();
        assertThat(calls).isEqualTo(2);
        assertThat(one("select sum(calls) from experience_job where phase='AUTO'")).isEqualTo("4");
    }

    @Test void autoRequiresSnapshotAndFreshProof() throws Exception {
        automatic(2);
        learner.tick();
        Files.writeString(log,"changed");
        learner.tick();
        assertThat(calls).isZero();
        assertThat(one("select state from experience_job where phase='AUTO'")).isEqualTo("EXHAUSTED");
        assertThatThrownBy(()->automatic(3)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void legacyInlinePairStillPublishesWithOriginalProof() throws Exception {
        lowMode();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        db.update("""
            UPDATE experience_inline SET draft=json_set(json_extract(draft,'$.items[0]'),'$.evidence',evidence),
            review=json_set(json_extract(review,'$.decisions[0]'),'$.evidence',evidence)
            """);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(calls).isZero();
    }

    @Test void lowUsesOnlyExistingAcceptedTurnsAndNoBackgroundCallsEvenAfterMerge() throws Exception {
        lowMode();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        save(Task.State.PR_CREATED);
        learner.tick();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        save(Task.State.COMPLETED);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("VERIFIED");
        assertThat(one("select count(*) from experience_inline")).isEqualTo("0");
        assertThat(one("select sum(calls) from experience_job")).isEqualTo("0");
        item("expired","VERIFIED",100);
        learner.tick();
        assertThat(one("select state from experience where id='expired'")).isEqualTo("STALE");
        assertThat(calls).isZero();
    }

    @Test void blockedLowProposalStaysAnUnverifiedHint() throws Exception {
        lowMode();
        stageMemory();
        flow.node="verification";
        var node=mock(TeamDefinition.Node.class);
        when(node.role()).thenReturn("extract");
        when(node.gate()).thenReturn(TeamDefinition.Gate.VERIFICATION);
        when(node.workspace()).thenReturn(true);
        var input=memory.inline.prepare(task,flow,node,schema);
        var report=JSON.createObjectNode().put("execution_status","BLOCKED");
        report.putObject(input.field()).put("evidence",proof).putArray("items").addObject()
                .put("reuse",false).put("title","核對索引").put("category","TESTING").put("conditions","SQL")
                .put("limitations","相同版本").put("lesson","確認方言");
        memory.inline.capture(task,flow,input,new AgentRuntime.RuntimeResult("session","",report,null,false,null,"",null));
        assertThat(one("select label from experience_obstacle where kind='PROPOSAL'")).contains("待驗提案","核對索引","確認方言");
        assertThat(one("select count(*) from experience_inline")).isEqualTo("0");
        assertThat(one("select count(*) from experience")).isEqualTo("0");
    }

    @Test void lowNeverUpgradesSameSessionOrMissingReview() throws Exception {
        lowMode();
        regularTurn(false,"same",true);
        regularTurn(true,"same",true);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("CANDIDATE");
        assertThat(calls).isZero();
    }

    @Test void lowRespectsReviewRejection() throws Exception {
        lowMode();
        regularTurn(false,"a",true);
        regularTurn(true,"b",false);
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("REJECTED");
        assertThat(calls).isZero();
    }

    @Test void lowRejectsTamperedEvidenceWithoutPaidFallback() throws Exception {
        lowMode();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        Files.writeString(log,"changed");
        learner.tick();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(one("select count(*) from experience_inline")).isEqualTo("0");
        assertThat(calls).isZero();
    }

    @Test void lowCannotReuseReviewFromSupersededAttempt() throws Exception {
        lowMode();
        regularTurn(false,"a",true);
        regularTurn(true,"b",true);
        db.update("INSERT INTO stage_attempt(task_id,role,session_id,completed_at) VALUES('101','review','later','now')");
        learner.tick();
        assertThat(one("select state from experience")).isEqualTo("CANDIDATE");
        assertThat(calls).isZero();
    }

    @Test void oldSnapshotAndDisabledPolicyLeaveInputUnchanged() throws Exception {
        var old=JSON.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode)old).remove("experienceMemory");
        var team=JSON.treeToValue(old,TeamDefinition.class);
        assertThat(JSON.valueToTree(team).has("experienceMemory")).isFalse();
        flow.snapshot=new TeamDefinition.Snapshot("old",team,"old",Map.of());
        save(Task.State.COMPLETED);
        learner.tick();
        assertThat(calls).isZero();
        assertThat(memory.prepare(task,flow,schema).schema()).isEqualTo(schema);
        assertThat(memory.clean("password=example xoxb-12345678901234")).doesNotContain("example","xoxb-");
    }

    @Test void runtimeFailureAndRetryRemainDistinctAcrossTasksWithoutRawCommands() throws Exception {
        var tree=(ObjectNode)JSON.valueToTree(flow.snapshot);
        ((ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        flow.evidenceRecovery=true;
        save(Task.State.AWAIT_HUMAN);
        var next=new Task("103","channel","t","u","unrelated");
        var node=mock(TeamDefinition.Node.class);
        when(node.role()).thenReturn("tester");
        when(node.gate()).thenReturn(TeamDefinition.Gate.VERIFICATION);
        when(node.scope()).thenReturn(TeamDefinition.Scope.LIMITED);
        var op=new TeamDefinition.Operation(List.of("entry"),".",List.of("check","privateArg"),List.of());
        memory.environment(task,flow,node,"runner",List.of(new CommandRuns.CommandRun("check privateArg",2),
                new CommandRuns.CommandRun("check privateArg",0)),Map.of("verify",op));
        assertThat(memory.environmentHint(next,flow,node)).contains("SANDBOX_FAILURE","SANDBOX_RECHECK","exit=2","exit=0")
                .doesNotContain("privateArg");
        memory.observe(task,flow,Event.OPERATION,"receipt","隔離驗證失敗，exit=3");
        when(node.gate()).thenReturn(TeamDefinition.Gate.IMPLEMENTATION);
        assertThat(memory.environmentHint(next,flow,node)).contains("OPERATION","exit=3").doesNotContain("privateArg");
        assertThat(memory.environmentHint(new Task("104","other","t","u","x"),flow,node)).isEmpty();
    }

    @Test void capabilityHintUsesFollowupAndDoesNotCarryOtherTaskText() throws Exception {
        var tree=(ObjectNode)JSON.valueToTree(flow.snapshot);
        ((ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        flow.evidenceRecovery=true;
        save(Task.State.AWAIT_HUMAN);
        var next=new Task("103","channel","t","u","資料庫");
        var role=flow.snapshot.definition().roles().values().iterator().next();
        memory.observe(task,flow,Event.TOOL_LIMIT,ProjectMemory.toolKey(role),"private task text");
        assertThat(memory.recoveryHint(next,flow,role)).isEmpty();
        memory.observe(task,flow,Event.ADVANCED,"receipt","");
        assertThat(memory.recoveryHint(next,flow,role)).contains("候選線索").doesNotContain("private task text");
        assertThat(memory.recoveryHint(task,flow,role)).isEmpty();
        assertThat(memory.recoveryHint(new Task("104","other","t","u","x"),flow,role)).isEmpty();
    }

    @Test void unverifiedObstaclesAreScopedDeduplicatedAndNeverPromoted() throws Exception {
        var next=new Task("103","channel","t","u","資料庫");
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        memory.observe(task,flow,Event.BLOCKED,"a","資料庫");
        assertThat(one("select count(*) from experience_obstacle")).isEqualTo("0");
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        save(Task.State.AWAIT_HUMAN);
        for (String proof: List.of("a","a","b"))
            memory.observe(task,flow,Event.PREFLIGHT,proof,"資料庫操作互斥 password=example");
        assertThat(one("select occurrences from experience_obstacle")).isEqualTo("2");
        assertThat(memory.reference(task,flow)).isEmpty();
        assertThat(memory.reference(new Task("104","other","t","u","資料庫"),flow)).isEmpty();
        assertThat(memory.reference(new Task("105","channel","t","u","網頁"),flow)).isEmpty();
        assertThat(memory.reference(next,flow)).contains("受阻線索","互斥","同配置").doesNotContain("example");
        memory.observe(task,flow,Event.ADVANCED,"receipt","");
        tree.put("revision","updated");
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        var input=memory.prepare(next,flow,schema);
        assertThat(input.prompt()).contains("配置已變","非驗收通過");
        assertThat(input.offered()).hasSize(1);
        var out=JSON.createObjectNode();
        out.putArray("experienceFeedback").addObject().put("id",input.offered().keySet().iterator().next())
                .put("decision","CONTRADICTED").put("reason","已重驗");
        memory.feedback(next,flow,input,new AgentRuntime.RuntimeResult("s","",out,null,false,null,"test",null));
        assertThat(memory.reference(next,flow)).isEmpty();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(calls).isZero();
    }

    @Test void databaseDisputeAndAdviceNeverCertifyDelivery() throws Exception {
        stageMemory();
        var repairs=JSON.createArrayNode();
        repairs.addObject().put("finding","old/Q2").put("response","DISPUTE")
                .put("method","資料庫設計階段不執行遷移").put("acceptance_id","db");
        var review=new com.zipe.aiteam.review.RequirementReview.Entry("101",0,"req","revision","draft","tester",
                "model","now",1,"PASS","",Map.of(),Map.of("Q2","PASS"),Map.of("Q2","仍須測試遷移"),repairs);
        memory.review(task,flow,review);
        memory.observe(task,flow,Event.ADVISORY,"decision","資料庫尚無遷移收據");
        memory.observe(task,flow,Event.ADVANCED,"advance","");
        assertThat(db.queryForList("select kind from experience_obstacle where followup is not null",String.class))
                .containsExactlyInAnyOrder("DISPUTE","ADVISORY");
        assertThat(db.queryForObject("select label from experience_obstacle where kind='DISPUTE'",String.class))
                .contains("Q2=PASS","仍須測試遷移");
        assertThat(db.queryForObject("select count(*) from experience",Integer.class)).isZero();
    }

    private void stageMemory() throws Exception {
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        tree.withObject("/definition/resources").put("enabled",true);
        tree.withObject("/definition/collaboration/workshop").put("maker","maker").put("runnerSha256","a".repeat(64));
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        flow.node="entry";
        flow.beforeHead="old";
        save(Task.State.AWAIT_HUMAN);
    }

    @Test void indexedFilesAreHistoryNotAuthorityAndPartialIndexIsNotPromoted() throws Exception {
        stageMemory();
        var a=new Consultation.Answer("entry",1,1,0,"planner","maker","q","render:version:private","ok","LOW","");
        var order=Files.createDirectories(home.resolve("flow-assets/101/revision/entry-consult-1-1-support-1"));
        var next=new Task("102","channel","thread","owner","資料庫測試");
        var files=JSON.createObjectNode();
        for(int i=0;i<4;i++) {
            Files.writeString(order.resolve("private-"+i),"data"+i);
            files.put("private-"+i,digest("data"+i));
        }
        Files.writeString(order.resolve("outputs.json"),files.toString());
        memory.handoff(task,flow,a);
        assertThat(memory.reference(next,flow)).isEmpty();
        Files.writeString(order.resolve("delivered.json"),"{}");
        Files.writeString(order.resolve("private-3"),"changed");
        memory.handoff(task,flow,a);
        assertThat(memory.reference(next,flow)).isEmpty();
        Files.writeString(order.resolve("private-3"),"data3");
        memory.handoff(task,flow,a);
        assertThat(memory.reference(next,flow)).contains("核對 4 檔","同 HEAD","角色=maker","工具=render")
                .doesNotContain("private","flow-assets");
        var second=home.resolve("flow-assets/102/revision/entry-consult-1-1-support-1");
        Files.createDirectories(second);
        for(String name:List.of("delivered.json","private-0","private-1")) Files.copy(order.resolve(name),second.resolve(name));
        files.remove(List.of("private-2","private-3"));
        Files.writeString(second.resolve("outputs.json"),files.toString());
        memory.handoff(next,flow,a);
        flow.beforeHead="new";
        var third=new Task("103","channel","thread","owner","資料庫測試");
        assertThat(memory.reference(third,flow)).contains("核對 2 檔","核對 4 檔","須重查","未證實交付");
        assertThat(memory.reference(next,flow)).doesNotContain("核對 2 檔");
        var old=flow.snapshot;
        flow.snapshot=new TeamDefinition.Snapshot("changed",old.definition(),old.repository(),old.assets());
        assertThat(memory.reference(third,flow)).contains("配置已變，禁止沿用結論","來源配置=revision");
        flow.snapshot=new TeamDefinition.Snapshot("changed",old.definition(),"another-repository",old.assets());
        assertThat(memory.reference(third,flow)).isEmpty();
        flow.snapshot=old;
        assertThat(memory.reference(new Task("104","other","t","u","資料庫測試"),flow)).isEmpty();
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(one("select count(*) from experience_usage")).isEqualTo("0");
        var off=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        off.withObject("/definition/experienceMemory").put("retrieval",false);
        flow.snapshot=JSON.treeToValue(off,TeamDefinition.Snapshot.class);
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        assertThat(memory.reference(third,flow)).isEmpty();
        assertThat(memory.prepare(third,flow,schema).offered()).isEmpty();
        assertThat(calls).isZero();
    }

    @Test void sameTaskGetsBlockedEvidenceUntilProgressButNoCertification() throws Exception {
        stageMemory();
        memory.observe(task,flow,Event.BLOCKED,"one","需要逐項查證");
        memory.observe(task,flow,Event.BLOCKED,"two","需要逐項查證");
        var retry=memory.prepare(task,flow,schema);
        assertThat(retry.prompt()).contains("本任務待驗線索","需要逐項查證","×2");
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        memory.observe(task,flow,Event.ADVANCED,"ok","");
        assertThat(memory.prepare(task,flow,schema).prompt()).doesNotContain("需要逐項查證");
    }

    @Test void databaseOperationAndFailureStayDistinctAndCannotConfirmThemselves() throws Exception {
        stageMemory();
        var next=new Task("103","channel","t","u","資料庫測試");
        for(int exit:List.of(1,0))
            memory.operation(task,flow,"builder",new SystemOperationRunner.Receipt("id"+exit,"db-check",List.of("private"),
                    "dir",exit,"start","end","private",null));
        memory.observe(task,flow,Event.BLOCKED,"a","資料庫測試受阻");
        var input=memory.prepare(next,flow,schema);
        assertThat(input.prompt()).contains("受阻線索","階段事實","角色=builder","exit=0").doesNotContain("private");
        assertThat(input.offered()).hasSize(2);
        var report=JSON.createObjectNode();
        report.putArray("experienceFeedback").addObject().put("id",one("select id from experience_obstacle where kind='EXECUTED'"))
                .put("decision","APPLIED").put("reason","重查目前環境");
        memory.feedback(next,flow,input,new AgentRuntime.RuntimeResult("s","",report,null,false,null,"test",null));
        assertThat(one("select count(*) from experience_usage where decision='APPLIED' and outcome is null")).isEqualTo("1");
        assertThat(one("select count(*) from experience_usage where decision='UNREPORTED'")).isEqualTo("1");
        memory.observe(next,flow,Event.BLOCKED,"failure","重驗失敗");
        assertThat(one("select outcome from experience_usage where decision='APPLIED'")).startsWith("STAGE_BLOCKED:");
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(calls).isZero();
    }

    @Test void expiredObstaclesAreNotOfferedEvenBeforeNextWrite() throws Exception {
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        var next=new Task("103","channel","t","u","資料庫");
        memory.observe(task,flow,Event.WAITING,"a","資料庫驗收");
        assertThat(memory.reference(next,flow)).contains("WAITING");
        db.update("update experience_obstacle set updated=unixepoch()-31*86400");
        assertThat(memory.reference(next,flow)).isEmpty();
        memory.observe(task,flow,Event.OPERATION,"b","SQL exit=1");
        assertThat(one("select kind from experience_obstacle")).isEqualTo("OPERATION");
    }

    @Test void auxiliaryLookupDoesNotChangeFeedback() throws Exception {
        learner.tick();
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot);
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree.path("definition")).putObject("resources").put("enabled",true);
        flow.snapshot=JSON.treeToValue(tree,TeamDefinition.Snapshot.class);
        var next=new Task("103","channel","t","u","資料庫");
        assertThat(memory.reference(next,flow)).contains("確認方言");
        assertThat(memory.reference(new Task("103","other","t","u","資料庫"),flow)).isEmpty();
        assertThat(one("select count(*) from experience_usage")).isEqualTo("0");
        db.update("insert into experience_usage(project,task_id,node,experience_id,revision,decision) select project,'103','n',id,revision,'CONTRADICTED' from experience");
        assertThat(memory.reference(next,flow)).isEmpty();
    }
    @Test void waitingEventIsScopedDurableAndNeverSpendsOrPromotes() throws Exception {
        lowMode();
        var team=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.valueToTree(flow.snapshot.definition());
        team.putObject("resources").put("enabled",true);
        team.putObject("collaboration").put("agentDecisions",true);
        team.withObject("/experienceMemory").remove("maintenance");
        flow.snapshot=new TeamDefinition.Snapshot("revision",JSON.treeToValue(team,TeamDefinition.class),home.toString(),Map.of());
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        flow.lastBlockReason="缺少獨立收據";
        save(Task.State.AWAIT_HUMAN);
        learner.tick();
        assertThat(one("select count(*) from experience_job")).isEqualTo("0");
        for (int i=0;i<2;i++) memory.observe(task,flow,Event.WAITING,"stop",flow.lastBlockReason);
        db.update("update experience_job set state='RUNNING',lease=0,attempts=1");
        learner.tick();
        learner.tick();
        assertThat(one("select state from experience_job")).isEqualTo("DONE");
        assertThat(one("select count(*) from experience_obstacle where kind='DIAGNOSIS'")).isEqualTo("1");
        assertThat(one("select count(*) from experience")).isEqualTo("0");
        assertThat(store.find(task.id()).orElseThrow().state()).isEqualTo(Task.State.AWAIT_HUMAN);
        flow.transitions++;
        save(Task.State.AWAIT_HUMAN);
        memory.observe(task,flow,Event.WAITING,"stop2",flow.lastBlockReason);
        save(Task.State.RESUME_QUEUED);
        learner.tick();
        assertThat(one("select count(*) from experience_job where state='SKIPPED'")).isEqualTo("1");
        assertThat(calls).isZero();
    }
}
