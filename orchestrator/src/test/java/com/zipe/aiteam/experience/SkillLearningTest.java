package com.zipe.aiteam.experience;

import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.store.TaskStore;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillLearningTest {
    @TempDir Path home;
    @Test void onlySuccessfulToolEventsForIndexedPathsCount() throws Exception {
        var start = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var events = new SkillReads(home, "skills", Map.of("web","sample body"), start);
        events.event("codex", """
                {"type":"item.completed","item":{"type":"command_execution","command":"cat skills/web/SKILL.md",
                "exit_code":0,"status":"completed","aggregated_output":"other"}}
                """);
        events.event("opencode", """
                {"type":"tool_use","part":{"tool":"read","state":{"status":"completed","input":{"filePath":"other/web/SKILL.md"}}}}
                """);
        String agy = """
                {"event":"step_update","step_update":{"state":"ERROR","tool_name":"read_file","tool_info":{"parameters":{"Path":"skills/web/SKILL.md"}}}}
                """;
        events.event("antigravity",agy);
        String use = """
                {"timestamp":"2025-12-31T00:00:00Z","message":{"content":[{"type":"tool_use","name":"Read","id":"a","input":{"file_path":"skills/web/SKILL.md"}}]}}
                """;
        String done = """
                {"timestamp":"2026-01-02T00:00:00Z","message":{"content":[{"type":"tool_result","tool_use_id":"a","content":"ok"}]}}
                """;
        events.event("claude-code",use);
        events.event("claude-code",done);
        assertThat(events.read).isEmpty();
        events.event("claude-code",use.replace("2025-12-31","2026-01-01"));
        events.event("claude-code",done);
        assertThat(events.read).containsExactly("web");
        events.read.clear();
        events.event("antigravity",agy.replace("ERROR","DONE"));
        assertThat(events.read).containsExactly("web");
    }

    @Test void projectSkillFeedbackIsScopedVersionedAndSeparateFromAcceptance() throws Exception {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:"+home.resolve("db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var db = new JdbcTemplate(ds);
        var task = new Task("101","channel","thread","owner","web");
        task.state(Task.State.COMPLETED);
        new TaskStore(db).save(task);
        var catalog = mock(TeamCatalog.class);
        when(catalog.enabled()).thenReturn(true);
        var skills = new SkillLearning(db,catalog);
        String schema = "{\"type\":\"object\",\"properties\":{}}";
        var JSON = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = JSON.createObjectNode().put("version",2).put("id","team");
        var policy = tree.putObject("project").put("name","web").putObject("projectSkills")
                .put("directory","docs/skills").put("proposals",true).put("maxOpenProposals",1);
        var legacy = JSON.treeToValue(tree,TeamDefinition.class);
        assertThat(JSON.valueToTree(legacy).at("/project/projectSkills").has("learning")).isFalse();
        var flow = new FlowRun(new TeamDefinition.Snapshot("v1",legacy,"repo",Map.of()));
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        assertThat(skills.prepare(task,flow,true,Map.of(),schema).schema()).isEqualTo(schema);
        policy.put("learning",true);
        var team = JSON.treeToValue(tree,TeamDefinition.class);
        flow = new FlowRun(new TeamDefinition.Snapshot("v2",team,"repo",Map.of()));
        when(catalog.snapshot()).thenReturn(flow.snapshot);
        flow.node = "test";
        var props = mock(com.zipe.aiteam.config.AiTeamProperties.class);
        when(props.logsPath()).thenReturn(home.resolve("logs"));
        Path log = Files.createDirectories(props.logsPath().resolve(task.id())).resolve("test.codex.jsonl");
        var runtime = mock(AgentRuntime.class);
        when(runtime.id()).thenReturn("codex");
        var req = mock(AgentRuntime.RuntimeRequest.class);
        when(req.taskId()).thenReturn(task.id());
        when(req.workingDirectory()).thenReturn(home);
        when(req.role()).thenReturn("test");
        Path source = Files.createDirectories(home.resolve("docs/skills/web-test")).resolve("SKILL.md");
        Files.writeString(source,"private body");
        when(req.prompt()).thenReturn(ProjectSkills.index(home,team.project().projectSkills(),new HashMap<>()));
        var read = skills.observe(task,flow,runtime,req,props);
        Files.writeString(log, """
                {"type":"item.completed","item":{"type":"command_execution","command":"cat docs/skills/web-test/SKILL.md","exit_code":0,"status":"completed","aggregated_output":"private body"}}
                """);
        Files.setLastModifiedTime(log,java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()+1000));
        read.accept(new AgentRuntime.RuntimeResult("s","",null,null,false,null,"test",null));
        assertThat(db.queryForObject("select version from skill_read",String.class)).isEqualTo(SkillLearning.digest("private body"));
        var changed = skills.observe(task,flow,runtime,req,props);
        Files.writeString(source,"new edition");
        changed.accept(new AgentRuntime.RuntimeResult("s","",null,null,false,null,"test",null));
        assertThat(db.queryForObject("select count(*) from skill_read",Integer.class)).isOne();
        var input = skills.prepare(task,flow,false,Map.of("web-test","private body"),schema);
        assertThat(input.schema()).contains("skillFeedback");
        var report = JSON.createObjectNode().put("verdict","ok");
        var feedback = report.putArray("skillFeedback");
        feedback.addObject().put("name","web-test").put("result","FAILED");
        feedback.addObject().put("name","fake").put("result","APPLIED");
        feedback.addObject().put("name","other").put("result","GAP");
        var result = new AgentRuntime.RuntimeResult("s","",report,null,false,null,"test",null);
        skills.capture(task,flow,input,result);
        assertThat(report.size()).isOne();
        assertThat(db.queryForObject("select count(*) from skill_usage",String.class)).isEqualTo("1");
        flow.node = "review";
        var review = skills.prepare(task,flow,true,Map.of(),schema);
        assertThat(review.prompt()).contains("#101 test web-test@"+SkillLearning.digest("private body").substring(0,12),"FAILED COMPLETED", "test codex web-test@", "呼叫=OK")
                .doesNotContain("private body");
        report.putArray("skillFeedback").addObject().put("name","build-web").put("result","GAP");
        skills.capture(task,flow,review,result);
        var next = new Task("102","channel","t","u","web");
        assertThat(skills.prepare(next,flow,true,Map.of(),schema).prompt()).contains("build-web@- GAP","web-test");
        assertThat(skills.prepare(new Task("103","other","t","u","web"),flow,true,Map.of(),schema)
                .prompt()).doesNotContain("#101");
        var other = new FlowRun(new TeamDefinition.Snapshot("v3",team,"other",Map.of()));
        when(catalog.snapshot()).thenReturn(other.snapshot);
        assertThat(skills.prepare(next,flow,true,Map.of(),schema).prompt()).isEmpty();
        assertThat(skills.prepare(next,other,true,Map.of(),schema).prompt()).doesNotContain("#101");
        other.skillProposal = new FlowRun.SkillProposalLink("101","build-web");
        assertThat(skills.prepare(next,other,true,Map.of(),schema).prompt()).isEmpty();
    }

}
