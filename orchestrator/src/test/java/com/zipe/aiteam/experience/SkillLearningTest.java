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
        assertThat(review.prompt()).contains("#101 test web-test@"+SkillLearning.digest("private body").substring(0,12),"FAILED COMPLETED")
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
