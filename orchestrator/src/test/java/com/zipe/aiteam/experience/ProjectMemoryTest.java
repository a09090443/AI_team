package com.zipe.aiteam.experience;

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
            if (r.role().equals("experience-extract"))
                out.put("title","資料庫測試").put("category","TESTING").put("conditions","SQL")
                        .put("limitations","相同版本").put("lesson","確認方言");
            else if (r.role().startsWith("experience-maintain-"))
                out.put("action",action).put("target",target).put("reason","版本比對").put("category","TESTING")
                        .put("title","資料庫驗證").put("conditions","SQL").put("limitations","相同版本").put("lesson","修正方言");
            else out.put("approved",approve).put("reason","已核對").putArray("confirmedUsage").add(1);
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
            side.put("approved",approved).put("reason","核對收據").putArray("confirmedUsage").add(999);
        } else side.put("title","資料庫測試").put("category","TESTING").put("conditions","SQL")
                .put("limitations","相同版本").put("lesson","確認方言");
        memory.inline.capture(task,flow,input,new AgentRuntime.RuntimeResult(session,"",report,null,false,null,"",null));
        assertThat(report.has(input.field())).isFalse();
        db.update("INSERT INTO stage_attempt(task_id,role,session_id,result,completed_at) VALUES(?,?,?,?,?)",
                task.id(),flow.node,session,report.toString(),"now");
        flow.receipts.put(flow.node,report);
        flow.heads.put(flow.node,flow.publishedHead);
        save(Task.State.COMPLETED);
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
}
