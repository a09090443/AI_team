package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.slack.*;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class FiveQuestionReplayTest {
    @TempDir Path temp;
    Path repo,definition,home;
    TeamDefinition.Snapshot snapshot;
    Task task=new Task("42","C1","1.0","U1","原始需求");
    ObjectMapper json=new ObjectMapper();

    @BeforeEach void setup() throws Exception {
        repo=Files.createDirectory(temp.resolve("project"));
        Files.createDirectory(repo.resolve(".git"));
        home=Files.createDirectory(temp.resolve("test"));
        definition=Path.of("teams/node-web.json").toAbsolutePath();
        snapshot=TeamCatalog.load(definition,key->repo.toString());
    }
    @Test void isolatedServicesUsePrivateDatabaseAndDoNotCreateSlackOrRunner() throws Exception {
        Path copy=Files.createDirectory(home.resolve("copy"));
        Files.createDirectory(copy.resolve(".git"));
        try(var context=FiveQuestionReplay.services(home,copy,snapshot,definition)) {
            assertThat(context.getBeansOfType(SlackListener.class)).isEmpty();
            assertThat(context.getBeansOfType(FlowEngine.class)).isEmpty();
            assertThat(context.getBean(AiTeamProperties.class).homePath()).isEqualTo(home);
            var isolated=context.getBean(TeamCatalog.class).snapshot();
            assertThat(isolated.definition()).isEqualTo(snapshot.definition());
            assertThat(isolated.assets()).isEqualTo(snapshot.assets());
            assertThat(Path.of(isolated.repository())).isEqualTo(copy.toRealPath());
            var store=context.getBean(TaskStore.class);
            store.save(task);
            store.saveFlow(task.id(),new FlowRun(isolated));
            assertThat(store.flow("42")).isPresent();
        }
        assertThat(home.resolve("replay.db")).exists();
        assertThat(repo.resolve("ai-team.db")).doesNotExist();
    }
    @Test void loadsOnlyRequestedTaskAndCannotWriteOriginal() throws Exception {
        Path db=temp.resolve("ai-team.db");
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+db);var s=c.createStatement()) {
            s.execute("create table task(id text,slack_channel text,slack_thread_ts text,requester_user_id text,request_text text)");
            s.execute("create table flow_run(task_id text,data text)");
            s.execute("insert into task values('42','C1','1.0','U1','原始需求')");
            try(var insert=c.prepareStatement("insert into flow_run values('42',?)")) {
                insert.setString(1,json.writeValueAsString(new FlowRun(snapshot)));
                insert.executeUpdate();
            }
        }
        byte[] before=Files.readAllBytes(db);
        try(var c=FiveQuestionReplay.openSource(temp);var s=c.createStatement()) {
            var source=FiveQuestionReplay.read(c,"42");
            assertThat(source.task().requestText()).isEqualTo("原始需求");
            assertThat(source.original().snapshot.revision()).isEqualTo(snapshot.revision());
            assertThatThrownBy(()->FiveQuestionReplay.read(c,"43")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->s.execute("delete from task")).isInstanceOf(SQLException.class);
        }
        assertThat(Files.readAllBytes(db)).isEqualTo(before);
    }
    @Test void rejectsMissingOrChangedAttachmentsAndDisabledGate() throws Exception {
        var flow=new FlowRun(snapshot);
        var source=new FiveQuestionReplay.Source(task,flow);
        assertThatThrownBy(()->FiveQuestionReplay.checkProject(source,snapshot)).hasMessageContaining("啟用五問");
        flow.attachments=new InboundFiles.Index("42","C1-1_0",List.of(),1);
        assertThatThrownBy(()->FiveQuestionReplay.attachments(temp,home,repo,source)).isInstanceOf(java.io.IOException.class);
        assertThat(repo.resolve(InboundFiles.DIR)).doesNotExist();
    }
    @Test void copiesOnlyVerifiedFilesAndRejectsChangedContent() throws Exception {
        var dir=Files.createDirectories(temp.resolve("slack-files/C1-1_0/m1/files"));
        var file=Files.writeString(dir.resolve("spec.txt"),"article");
        Files.writeString(dir.getParent().resolve("manifest.json"),
                "{\"channel\":\"C1\",\"thread\":\"1.0\",\"message\":\"m1\",\"files\":[{\"stored\":\"spec.txt\"}]}");
        var hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        var flow=new FlowRun(snapshot);
        flow.attachments=new InboundFiles.Index("42","C1-1_0",List.of(
                new InboundFiles.Attachment("m1","spec.txt",Files.size(file),hash,false)),0);
        var source=new FiveQuestionReplay.Source(task,flow);
        FiveQuestionReplay.attachments(temp,home,repo,source);
        assertThat(home.resolve("slack-files/C1-1_0/m1/files/spec.txt")).hasContent("article");
        Files.writeString(file,"different");
        assertThatThrownBy(()->FiveQuestionReplay.attachments(temp,home,repo,source)).isInstanceOf(java.io.IOException.class);
    }
    @Test void replayModelsUseStageAndIndependentReviewAndKeepCurrentRules() throws Exception {
        ObjectNode tree=json.valueToTree(snapshot.definition());
        ((ObjectNode)tree.path("project")).putObject("autonomy").put("capabilityPlanning",true)
                .put("autonomousResolution",true).putObject("requirementReview")
                .put("reviewer","tester").put("maxRevisions",3).put("maxReviewRetries",1);
        var team=json.treeToValue(tree,TeamDefinition.class);
        var base=new TeamDefinition.Snapshot("old",team,snapshot.repository(),snapshot.assets());
        var flow=new FlowRun(base);
        var source=new FiveQuestionReplay.Source(task,flow);
        var opts=FiveQuestionReplay.options(new String[]{"--test-five=42","--models=recorded","--preview"});
        try(var db=DriverManager.getConnection("jdbc:sqlite::memory:");var s=db.createStatement()) {
            s.execute("create table agent_execution(task_id,node_id,call_type,started_at,execution_id,runtime,requested_model)");
            assertThat(FiveQuestionReplay.models(db,source,team,opts).reviewer().source()).isEqualTo("snapshot");
            s.execute("""
                    insert into agent_execution values
                    ('42','intake','STAGE','1','a','claude-code','older'),
                    ('42','intake','STAGE','2','b','claude-code','author-model'),
                    ('42','intake','LIVE_REVIEW','3','c','claude-code','observer'),
                    ('43','intake','STAGE','4','d','claude-code','other')
                    """);
            flow.requirementReviews.add(json.readValue("""
                    {"task":"42","reviewer":"tester","model":"claude-code/review-model"}
                    """,RequirementReview.Entry.class));
            var selected=FiveQuestionReplay.models(db,source,team,opts);
            assertThat(selected.reviewer().model()).isEqualTo("review-model");
            var updated=selected.apply(base).definition();
            assertThat(updated.nodes().get(team.entry()).executionRole(updated).model()).isEqualTo("author-model");
            assertThat(updated.project()).isEqualTo(team.project());
            assertThat(team.roles().get("tester").model()).isNotEqualTo("review-model");
            opts.put("--reviewer","custom");
            var override=FiveQuestionReplay.models(db,source,team,opts);
            assertThat(override.author()).isEqualTo(selected.author());
            assertThat(override.apply(base).definition().roles().get("tester").model()).isEqualTo("custom");
            s.execute("update agent_execution set runtime='other'");
            assertThatThrownBy(()->FiveQuestionReplay.models(db,source,team,opts)).hasMessageContaining("runtime");
            assertThat(FiveQuestionReplay.models(db,source,team,Map.of()).apply(base).definition()).isEqualTo(team);
        }
        assertThatThrownBy(()->FiveQuestionReplay.options(new String[]{"id","--author=a","--author=b"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void strictQuestionSelectionAndScopedSchema() throws Exception {
        assertThat(QuestionReplay.parse(null)).containsExactly("Q0","Q1","Q2","Q3","Q4","Q5");
        assertThat(QuestionReplay.parse("Q1,Q3-Q5")).containsExactly("Q1","Q3","Q4","Q5");
        for (var bad:List.of("","Q6","Q-1","Q2,Q2","Q2,Q1","Q1-Q3,Q2","Q3-Q1","Q1,","Q1,,Q2"))
            assertThatThrownBy(()->FiveQuestionReplay.options(new String[]{"id","--questions="+bad}))
                    .isInstanceOf(IllegalArgumentException.class);
        var replay=new QuestionReplay(snapshot,"Q0");
        String raw=Files.readString(Path.of("teams/schemas/requirement-review.json"));
        var schema=json.readTree(replay.reviewSchema(raw));
        assertThat(schema.at("/required/0").asText()).isEqualTo("Q0");
        assertThat(schema.path("properties")).hasSize(1);
        assertThat(schema.at("/properties/Q0")).isEqualTo(json.readTree(raw).at("/properties/Q1"));
        assertThat(RequirementReview.questions(new FlowRun(snapshot))).containsExactly("Q1","Q2","Q3","Q4","Q5");
    }

    @Test void invalidInputNeverBootsApplication() {
        assertThat(FiveQuestionReplay.run(new String[]{"--test-five=../42"})).isEqualTo(2);
        assertThat(FiveQuestionReplay.run(new String[]{"--test-five=42","--other"})).isEqualTo(2);
    }
    @Test void isolatedGitSnapshotExcludesDirtyAndUntrackedFiles() throws Exception {
        for (var command:List.of(List.of("git","init","-q","-b","main"),
                List.of("git","add","example.txt"),List.of("git","-c","user.name=fixture","-c","user.email=test@example.invalid","commit","-qm","fixture"))) {
            Files.writeString(repo.resolve("example.txt"),"committed");
            assertThat(new ProcessBuilder(command).directory(repo.toFile()).start().waitFor()).isZero();
        }
        Files.writeString(repo.resolve("example.txt"),"dirty");
        Files.writeString(repo.resolve("private.txt"),"untracked");
        Path dest=home.resolve("repo");
        assertThat(FiveQuestionReplay.checkout(repo,dest,"main")).matches("[a-f0-9]{40,64}");
        assertThat(dest.resolve("example.txt")).hasContent("committed");
        assertThat(dest.resolve("private.txt")).doesNotExist();
        assertThat(repo.resolve("example.txt")).hasContent("dirty");
    }
}
