package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.review.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectKnowledgeTest {
    @TempDir Path repo;
    final ObjectMapper json=new ObjectMapper();
    WorkspaceManager git;
    FlowRun f;
    ObjectNode report, knowledge, row;
    String head;
    ProjectKnowledge.Discovery dispatch;

    void run(String... args) throws Exception {
        var command=new java.util.ArrayList<>(java.util.List.of("git","-c","user.name=test","-c","user.email=test@example.invalid"));
        command.addAll(java.util.List.of(args));
        var process=new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String log=new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(log).isZero();
    }

    @BeforeEach void setup() throws Exception {
        run("init","-q");
        Files.writeString(repo.resolve("guide.md"),"Index\nSearch the published articles\n");
        Files.writeString(repo.resolve("app.js"),"const query = publishedOnly;\n");
        run("add","guide.md","app.js");
        run("commit","-qm","fixture");
        var props=mock(AiTeamProperties.class);
        when(props.gitTimeout()).thenReturn(Duration.ofSeconds(10));
        git=new WorkspaceManager(props);
        head=git.knowledgeHead(repo);
        var s=TeamCatalog.load(Path.of("teams/node-web.json"),key->repo.toString());
        ObjectNode d=json.valueToTree(s.definition());
        var a=d.withObject("/project/autonomy").put("autonomousResolution",true).put("capabilityPlanning",true);
        a.putObject("requirementReview").put("reviewer","tester").put("maxRevisions",3)
                .put("sourcePlanning",true).put("evidencePlanning",true);
        a.putObject("knowledgeDiscovery").put("enabled",true);
        f=new FlowRun(new TeamDefinition.Snapshot("test",json.treeToValue(d,TeamDefinition.class),repo.toString(),s.assets()));
        f.node="intake";
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        report=json.createObjectNode();
        report.putArray("requirements").addObject().put("id","R1");
        var plan=report.putObject("source_plan").put("context","test");
        plan.putArray("files");
        plan.putArray("links").addObject().put("id","R1").put("source","USER_TASK")
                .put("ref","request").put("necessity","REQUIRED").put("reason","test");
        knowledge=plan.putObject("knowledge").put("entry","").put("fallback","no index, read guide").put("discovery","read guide").put("conflicts","").put("gaps","");
        row=knowledge.putArray("sources").addObject().put("id","K1").put("kind","guide")
                .put("path","guide.md").put("anchor","published articles").put("finding","search published only");
        row.putArray("requirements").add("R1");
        row.putArray("depends_on");
        for(int i=1;i<=5;i++) report.withObject("/five_questions").put("Q"+i,"answer");
    }

    String check() {
        dispatch.record(report);
        return SourcePlan.problem(f,report);
    }

    @Test void discoveryAndReuse() throws Exception {
        var schema=json.createObjectNode();
        SourcePlan.extend(f,schema.putObject("properties"),schema);
        assertThat(schema.at("/properties/source_plan/properties/knowledge/properties/sources/items/required").toString()).contains("depends_on");
        assertThat(ProjectKnowledge.instructions(f,f.snapshot.definition().nodes().get("intake"))).contains("先探索");
        assertThat(check()).isNull();
        assertThat(knowledge.at("/checks/proofs/0/line").asInt()).isEqualTo(2);
        f.receipts.put("intake",report);
        assertThat(ProjectKnowledge.handoff(f,git,repo)).contains("search published only").doesNotContain("版本改變");
        assertThat(SourcePlan.context(f)).doesNotContain("published articles");
        run("commit","--allow-empty","-qm","next");
        assertThat(ProjectKnowledge.handoff(f,git,repo)).contains("版本改變");
        assertThat(check()).isNotNull();
    }

    @Test void navigationIsDiscoveredAndConnected() throws Exception {
        Files.writeString(repo.resolve("llms.txt"),"Articles reference [guide](guide.md) [unsafe](../outside.md) [remote](https://invalid)");
        run("add","llms.txt");
        run("commit","-qm","navigation");
        head=git.knowledgeHead(repo);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        ProjectKnowledge.pin(f.snapshot.definition(),assets);
        f.snapshot=new TeamDefinition.Snapshot("pinned",f.snapshot.definition(),repo.toString(),assets);
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        assertThat(dispatch.context()).contains("llms.txt","guide.md").doesNotContain("outside.md","https://invalid");
        knowledge.put("entry","K0").put("fallback","");
        var index=knowledge.withArray("sources").insertObject(0).put("id","K0").put("kind","index")
                .put("path","llms.txt").put("anchor","Articles reference").put("finding","follow the guide");
        index.putArray("requirements");
        index.putArray("depends_on");
        assertThat(check()).contains("導航");
        row.withArray("depends_on").add("K0");
        assertThat(check()).isNull();
    }

    @Test void staleGraphFallbackAndTamper() {
        row.put("anchor","removed graph entry");
        assertThat(check()).contains("未命中");
        row.put("path","app.js").put("anchor","query = publishedOnly");
        knowledge.put("gaps","graph outdated, checked implementation");
        assertThat(check()).isNull();
        row.put("finding","changed");
        assertThat(SourcePlan.problem(f,report)).isNotNull();
        row.withArray("depends_on").add("K1");
        assertThat(check()).contains("相依");
        row.withArray("depends_on").removeAll();
        report.withArray("requirements").addObject().put("id","R2");
        assertThat(check()).contains("R2");
    }

    @Test void rejectForgedOutsideAndUntracked() throws Exception {
        Files.writeString(repo.resolve("other.md"),"published articles");
        for(String path:java.util.List.of("../guide.md","other.md",".git/config","/guide.md")) {
            row.put("path",path);
            knowledge.putObject("checks").put("matched",true);
            assertThat(check()).isNotNull();
        }
    }

    @Test void correctionKeepsValidSourcesAndStopsAtBudget() {
        var node=f.snapshot.definition().nodes().get(f.node);
        row.put("anchor","article");
        assertThat(check()).contains("8–120");
        assertThat(RequirementReview.beforeSubmission(f,node,report,null,x->java.util.Optional.empty(),s->{})).isTrue();
        assertThat(f.context).contains("anchor");
        assertThat(RequirementReview.beforeSubmission(f,node,report,null,x->java.util.Optional.empty(),s->{})).isFalse();
        row.put("anchor","published articles");
        assertThat(check()).isNull();
        ObjectNode reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","PASS").put("evidence","[K1] guide.md line 2 confirms publication");
        assertThat(RequirementReview.evaluate(new Task("52","C","1.1","owner","test"),f,report,null,"",
                input->reply,()->{},e->{})).isEqualTo(RequirementReview.Outcome.ACCEPT);
    }

    @Test void oldSnapshotAndLimits() throws Exception {
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        d.withObject("/project/autonomy").remove("knowledgeDiscovery");
        f.snapshot=new TeamDefinition.Snapshot("old",json.treeToValue(d,TeamDefinition.class),repo.toString(),f.snapshot.assets());
        dispatch=ProjectKnowledge.prepare(f,f.snapshot.definition().nodes().get("intake"),git,repo);
        assertThat(dispatch.instructions()).isEmpty();
        assertThat(dispatch.context()).isEmpty();
        ((ObjectNode)report.path("source_plan")).remove("knowledge");
        assertThat(check()).isNull();
        assertThat(ProjectKnowledge.instructions(f,f.snapshot.definition().nodes().get("intake"))).isEmpty();
        assertThat(json.valueToTree(f.snapshot).toString()).doesNotContain("knowledgeDiscovery");
        assertThatThrownBy(()->new ProjectKnowledge.Policy(true,true,25,12000,null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void reviewerMustReferenceRealSource() {
        assertThat(check()).isNull();
        var task=new Task("51","C","1.1","owner","test");
        ObjectNode reply=json.createObjectNode();
        for(int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict","PASS").put("evidence","[K9] test");
        assertThat(RequirementReview.evaluate(task,f,report,null,"",input->reply,()->{},e->{}))
                .isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(f.requirementReviews.getLast().verdicts()).containsEntry("Q2","NEEDS_EVIDENCE");
    }
}
