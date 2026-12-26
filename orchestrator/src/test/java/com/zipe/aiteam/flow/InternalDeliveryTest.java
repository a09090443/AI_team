package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.publish.InternalDelivery;
import com.zipe.aiteam.review.SourcePlan;
import com.zipe.aiteam.slack.InboundFiles;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalDeliveryTest {
    @TempDir Path tmp;
    final ObjectMapper json = new ObjectMapper();
    FlowRun f;
    Path home, run, repo;
    List<VerificationPlan.Decision> decisions;
    WorkspaceManager ws;
    @BeforeEach void init() throws Exception {
        home = Files.createDirectory(tmp.resolve("service"));
        Files.createDirectory(home.resolve(".git"));
        var original = ConsultationTest.collaborative(TeamCatalog.load(Path.of("teams/node-web.json"), k -> home.toString()),2,4);
        ObjectNode d = json.valueToTree(original.definition());
        d.withObject("/collaboration").put("agentDecisions",true);
        d.withObject("/project").put("requirePlanApproval",true);
        var a = d.withObject("/project/autonomy").put("autoCreatePullRequest",true).put("autonomousResolution",true);
        a.putObject("requirementReview").put("reviewer","tester").put("sourcePlanning",true).put("evidencePlanning",true);
        a.putObject("internalDelivery").put("requireForAttachments",true).putArray("artifacts")
                .addObject().put("commandIndex",0).put("directory","dist").put("glob","*.js");
        var team = json.treeToValue(d,TeamDefinition.class);
        InternalDelivery.validate(team);
        f = new FlowRun(new TeamDefinition.Snapshot("rev",team,original.repository(),original.assets()));
        f.node="intake";
        f.attachments = new InboundFiles.Index("42","thread",List.of(new InboundFiles.Attachment("1","spec",10,"a",false)),0);
        InternalDelivery.protectAttachments(f);
        var report=json.createObjectNode();
        report.putObject("source_plan").put("delivery","INTERNAL");
        f.receipts.put("intake",report);
        f.baselineRevision=Traceability.digest(report);
        run=Files.createDirectories(home.resolve("verification-runs/42/run-x"));
        repo=Files.createDirectories(run.resolve("work/repo"));
        Files.createDirectory(repo.resolve("dist"));
        Files.writeString(repo.resolve("dist/app.js"),"verified");
        decisions=List.of(new VerificationPlan.Decision(0,team.project().verification().commands().get(0),
                VerificationPlan.Action.RUN,"run",List.of(),"fp",run.resolve("check-0.log").toString(),"sha",null));
        f.independentEvidence=new IndependentVerifier.Receipt("head",f.baselineRevision,"rev","start","end",
                List.of(),null,null,decisions,List.of("src/app.js"),"42",null,null,null);
        ws=mock(WorkspaceManager.class);
        when(ws.pathFor("42")).thenReturn(repo);
        when(ws.clean("42")).thenReturn(true);
        when(ws.baseSha("42")).thenReturn("base");
        when(ws.headSha("42")).thenReturn("head");
        when(ws.committedChanges(repo,"base","head")).thenReturn(List.of("src/app.js"));
        when(ws.deliveryFile(eq(repo),eq("head"),eq("src/app.js"),anyInt()))
                .thenReturn(new WorkspaceManager.DeliveryFile("100644","source".getBytes()));
    }

    @Test void stickyRouteAndLegacySnapshots() throws Exception {
        assertThat(f.internalOnly).isTrue();
        assertThat(SourcePlan.context(f)).contains("已鎖定 INTERNAL");
        assertThatThrownBy(()->InternalDelivery.requirePublicRoute(f)).isInstanceOf(IllegalStateException.class);
        var plan=json.createObjectNode().put("delivery","PULL_REQUEST");
        assertThat(InternalDelivery.problem(f,plan)).isNotNull();
        var roundTrip=json.readValue(json.writeValueAsBytes(f),FlowRun.class);
        assertThat(roundTrip.internalOnly).isTrue();
        var legacy=new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), k -> home.toString()));
        assertThat(json.writeValueAsString(legacy)).doesNotContain("\"internalOnly\"","\"internalDelivery\"");
        InternalDelivery.requirePublicRoute(legacy);
        f.internalOnly=false;
        InternalDelivery.restrict(f,f.snapshot.definition().nodes().get("intake"),f.receipts.get("intake"));
        assertThat(f.internalOnly).isTrue();
    }

    @Test void roleCanObjectAndCoordinatorGetsReason() throws Exception {
        f.node="plan";
        f.visits.put("plan",1);
        var q=new Consultation.Question("builder","check","scope");
        var pending=Consultation.begin(f,f.snapshot.definition().nodes().get("plan"),List.of(q),json.createObjectNode());
        assertThat(Consultation.answerSchema(f,pending)).contains("OUT_OF_SCOPE","PARTIAL");
        Consultation.record(f,pending,0,json.createObjectNode().put("responsibility","PARTIAL")
                .put("answer","能核對建置，發布決策缺權限").put("confidence","LOW"));
        assertThat(Consultation.answers(f)).contains("PARTIAL","缺權限");
        assertThat(Consultation.notice(f,f.snapshot.definition().nodes().get("plan"))).contains("禁止循環轉問");
    }

    @Test void internalLearningRequiresTheActualUnmodifiedArchive() throws Exception {
        InternalDelivery.capture(f,"head",run,repo,decisions);
        f.internalReceipt=InternalDelivery.finish(home,"42",f,"head",ws);
        assertThat(InternalDelivery.verified(home,"42",f)).isTrue();
        assertThat(InternalDelivery.verified(home,"43",f)).isFalse();
        Files.writeString(InternalDelivery.vault(home).resolve("service/deliveries").resolve(f.internalReceipt.file()),"changed");
        assertThat(InternalDelivery.verified(home,"42",f)).isFalse();
    }

    @Test void bundlesOnlyVerifiedContentAndRejectsTampering() throws Exception {
        Files.writeString(repo.resolve("dist/unrelated.txt"),"excluded");
        InternalDelivery.capture(f,"head",run,repo,decisions);
        var receipt=InternalDelivery.finish(home,"42",f,"head",ws);
        var root=InternalDelivery.vault(home).resolve("service");
        var file=root.resolve("deliveries").resolve(receipt.file());
        assertThat(Files.getPosixFilePermissions(file)).hasSize(2);
        assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
                .isEqualTo(receipt.sha256());
        try (ZipFile zip=new ZipFile(file.toFile())) {
            assertThat(zip.stream().map(java.util.zip.ZipEntry::getName)).containsExactlyInAnyOrder(
                    "manifest.json","source/src/app.js","test-reports/independent.json","review/receipts.json",
                    "artifacts/dist/app.js","checksums.sha256");
        }
        Files.writeString(root.resolve("builds/42/run-x").resolve(f.internalBuild.hashes().get("dist/app.js")),"modified");
        assertThatThrownBy(()->InternalDelivery.inspect(f,home,"42","head")).hasMessageContaining("摘要不符");
        assertThatThrownBy(()->InternalDelivery.finish(home,"42",f,"head",ws)).hasMessageContaining("已變更");
    }

    @Test void retainedArchiveCanBeInspectedWithoutExportingContentsOrAccessToOtherTasks() throws Exception {
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(repo.resolve("dist/app.js")))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("lib/component.class"));
            zip.write("sensitive content".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        InternalDelivery.capture(f,"head",run,repo,decisions);
        VerificationScenes.discard(run);
        var entries=InternalDelivery.inspect(f,home,"42","head");
        assertThat(entries.toString()).contains("lib/component.class","sha256").doesNotContain("sensitive content");
        assertThatThrownBy(()->InternalDelivery.inspect(f,home,"43","head")).hasMessageContaining("非本輪");
        assertThatThrownBy(()->InternalDelivery.inspect(f,home,"42","different")).hasMessageContaining("非本輪");
    }

    private void configureInspection(String mode) throws Exception {
        ObjectNode definition=json.valueToTree(f.snapshot.definition());
        var output=(ObjectNode)definition.at("/project/autonomy/internalDelivery/artifacts/0");
        output.remove("inspection");
        if (mode!=null) output.put("inspection",mode);
        var team=json.treeToValue(definition,TeamDefinition.class);
        var assets=new java.util.HashMap<>(f.snapshot.assets());
        InternalDelivery.register(team,assets);
        f.snapshot=new TeamDefinition.Snapshot("rev",team,f.snapshot.repository(),assets);
    }

    @Test void previewFollowsSnapshotPolicyEvenWhenNameDoesNotLookLikeAnArchive() throws Exception {
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(repo.resolve("dist/app.js")))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("lib/app.js"));
        }
        InternalDelivery.capture(f,"head",run,repo,decisions);
        for (String mode:java.util.Arrays.asList(null,"DIGEST","ZIP_DIRECTORY","DIGEST")) {
            configureInspection(mode);
            var item=InternalDelivery.inspect(f,home,"42","head").getFirst();
            assertThat(item.has("zipEntries")).isEqualTo("ZIP_DIRECTORY".equals(mode));
            assertThat(item.has("sha256")).isTrue();
        }
        assertThatThrownBy(() -> configureInspection("shell")).isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class);
        assertThatThrownBy(() -> json.readValue("1", InternalDelivery.Inspection.class))
                .isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class);
        configureInspection("ZIP_DIRECTORY");
        ObjectNode definition=json.valueToTree(f.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ArrayNode)definition.at("/project/autonomy/internalDelivery/artifacts"))
                .addObject().put("commandIndex",0).put("directory","dist").put("glob","app.*").put("inspection","DIGEST");
        f.snapshot=new TeamDefinition.Snapshot("rev",json.treeToValue(definition,TeamDefinition.class),
                f.snapshot.repository(),f.snapshot.assets());
        assertThat(InternalDelivery.inspect(f,home,"42","head").getFirst().has("zipEntries")).isFalse();
    }

    @Test void configuredPreviewNeverExtractsUnsafeMembers() throws Exception {
        configureInspection("ZIP_DIRECTORY");
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(repo.resolve("dist/app.js")))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("../escape"));
        }
        InternalDelivery.capture(f,"head",run,repo,decisions);
        assertThatThrownBy(() -> InternalDelivery.inspect(f,home,"42","head")).hasMessageContaining("路徑無效");
    }

    @Test void noPublicIssueOrManualPublishForPrivateTask() {
        f.githubIssue=new GitHubIssueFlow.Link();
        var publisher=mock(com.zipe.aiteam.publish.PullRequestPublisher.class);
        var slack=mock(com.zipe.aiteam.slack.SlackNotifier.class);
        var task=new com.zipe.aiteam.task.Task("42","channel","thread","owner","test");
        task.state(com.zipe.aiteam.task.Task.State.AWAIT_HUMAN);
        f.acceptanceOwner="owner";
        var publication=new FlowPublication(null,null,null,null,null,slack,null,publisher,null,null,null);
        assertThat(publication.askOnIssue(task,f,f.snapshot.definition().nodes().get("intake"),json.createObjectNode())).isNull();
        publication.ownerPublish(task,f,"owner",job -> fail("禁止加入發布佇列"));
        verifyNoInteractions(publisher);
    }

    @Test void noOutputOrRedirectCannotPass() throws Exception {
        Files.delete(repo.resolve("dist/app.js"));
        assertThatThrownBy(()->InternalDelivery.capture(f,"head",run,repo,decisions)).hasMessageContaining("缺少");
        Files.createSymbolicLink(repo.resolve("dist/link.js"),Files.writeString(tmp.resolve("outside"),"secret"));
        assertThatThrownBy(()->InternalDelivery.capture(f,"head",run,repo,decisions)).hasMessageContaining("類型");
        assertThatThrownBy(()->InternalDelivery.finish(home,"42",f,"head",ws)).hasMessageContaining("缺少建置");
    }
}
