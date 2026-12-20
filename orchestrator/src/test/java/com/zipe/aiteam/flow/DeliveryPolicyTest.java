package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.publish.DeliveryPolicy;
import com.zipe.aiteam.publish.InternalDelivery;
import com.zipe.aiteam.review.SourcePlan;
import com.zipe.aiteam.slack.InboundFiles;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class DeliveryPolicyTest {
    @TempDir Path tmp;
    final ObjectMapper json=new ObjectMapper();
    final Task task=new Task("42","C","1.1","owner","request");
    FlowRun f;
    ObjectNode baseline,plan,disclosure,review;
    TeamDefinition.Node intake,inspector;

    @BeforeEach void setup() throws Exception {
        Files.createDirectory(tmp.resolve(".git"));
        var snapshot=TeamCatalog.load(Path.of("teams/node-web.json"),k -> tmp.toString());
        ObjectNode d=json.valueToTree(snapshot.definition());
        var a=d.withObject("/project").put("requirePlanApproval",true).withObject("/autonomy");
        a.put("autoCreatePullRequest",true).put("autonomousResolution",true);
        a.putObject("requirementReview").put("reviewer","tester").put("sourcePlanning",true).put("evidencePlanning",true);
        var p=a.putObject("internalDelivery").put("requireForAttachments",false);
        p.putArray("artifacts").addObject().put("commandIndex",0).put("directory","dist").put("glob","*.js");
        p.set("deliveryPolicy",json.readTree("""
          {"mode":"AGENT_DECISION","allowedDestinations":["PULL_REQUEST","INTERNAL"],"unknownClassification":"INTERNAL",
          "requireClassificationEvidence":true,"requireIndependentReview":true,"allowAutomaticRestriction":true,
          "allowAutomaticDeclassification":false}
          """));
        var team=json.treeToValue(d,TeamDefinition.class);
        InternalDelivery.validate(team);
        f=new FlowRun(new TeamDefinition.Snapshot("rev",team,tmp.toString(),snapshot.assets()));
        intake=team.nodes().get("intake");
        inspector=team.nodes().get("review");
        baseline=json.createObjectNode();
        baseline.putArray("requirements").addObject().put("id","R1");
        plan=baseline.putObject("source_plan").put("delivery","PULL_REQUEST").put("context","example");
        plan.putArray("files");
        plan.putArray("links").addObject().put("id","R1").put("source","USER_TASK").put("ref","request")
                .put("necessity","REQUIRED").put("reason","explicit");
        disclosure=plan.putObject("disclosure").put("intent","UNSPECIFIED").put("internal_use","AUTHORIZED")
                .put("internal_basis","approved development workspace");
        assess(disclosure.putObject("output"));
        disclosure.putArray("inputs");
        add("REQUEST"); add("LINK:R1");
        review=json.createObjectNode();
        assess(review.putObject("disclosure_review")).put("decision","PULL_REQUEST").put("sources","source license §1")
                .put("changes","src/app.js:1").put("artifacts","no binaries in branch").put("history","base..head");
    }
    ObjectNode assess(ObjectNode o) {
        return o.put("classification","PUBLIC").put("scope","redistribute example").put("evidence","project license §1");
    }
    ObjectNode add(String ref) {
        return assess(disclosure.withArray("inputs").addObject()).put("ref",ref).put("use","INCLUDED");
    }
    @Test void invalidDisclosurePointsToTheRowWithoutEchoingTheValueOrGrantingAccess() {
        var extra=add("private-invalid-reference");
        assertThat(InternalDelivery.problem(f,plan)).contains("inputs[2].ref","REQUEST")
                .doesNotContain("private-invalid-reference");
        extra.put("ref","REQUEST");
        assertThat(InternalDelivery.problem(f,plan)).contains("inputs[2].ref");
        disclosure.withArray("inputs").remove(2);
        var link=(ObjectNode)disclosure.at("/inputs/1");
        link.put("scope"," ");
        assertThat(InternalDelivery.problem(f,plan)).contains("inputs[1]","scope");
        link.put("scope","redistribute example");
        assertThat(InternalDelivery.problem(f,plan)).isNull();
    }
    void seal() {
        InternalDelivery.restrict(f,intake,baseline);
        assertThat(SourcePlan.problem(f,baseline)).isNull();
        f.baselineRevision=Traceability.digest(baseline);
        f.receipts.put("intake",baseline);
        review.withObject("/disclosure_review").put("baseline",f.baselineRevision);
        var checked=review.withObject("/disclosure_review").putArray("verified_inputs");
        for (var row:disclosure.path("inputs"))
            checked.addObject().put("ref",row.path("ref").asText()).put("evidence","checked source §1")
                    .put("finding",row.path("use").asText().equals("EXCLUDED")?"EXCLUDED":"PUBLIC");
        f.receipts.put("review",review);
        f.heads.put("review","head");
        f.node="approval";
    }

    @Test void publicFileMayBeReleasedOnlyWithSameVersionEvidence() throws Exception {
        var message=Files.createDirectories(tmp.resolve("slack-files/C-1_1/1_1/files"));
        Files.writeString(message.resolve("spec.pdf"),"demo");
        Files.writeString(message.getParent().resolve("manifest.json"),"""
           {"channel":"C","thread":"1.1","message":"1.1","files":[{"stored":"spec.pdf"}]}
           """);
        var hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("demo".getBytes()));
        f.attachments=new InboundFiles.Index("42","C-1_1",List.of(new InboundFiles.Attachment("1_1","spec.pdf",4,hash,false)),0);
        InternalDelivery.protectThread(f,tmp,task);
        InternalDelivery.protectAttachments(f);
        String ref=SourcePlan.originals(f).iterator().next();
        plan.withArray("files").addObject().put("mode","SPECIFICATION").put("basis","public spec").put("scope","test").put("ref",ref);
        assertThat(SourcePlan.problem(f,baseline)).isNotNull();
        add(ref);
        seal();
        assertThat(f.internalOnly).isFalse();
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNull();
        DeliveryPolicy.verifyInputs(f,tmp,task);
        InternalDelivery.requirePublicRoute(f);
        assertThat(DeliveryPolicy.publicText(f,"safe",()->"secret")).isEqualTo("safe");
        assertThat(DeliveryPolicy.publicationProblem(f,"new-head",null)).isNotNull();
        Files.writeString(message.resolve("spec.pdf"),"tampered");
        assertThatThrownBy(()->DeliveryPolicy.verifyInputs(f,tmp,task)).isInstanceOf(java.io.IOException.class);
    }

    @Test void privateSlackTextAndUnknownOutputRestrictRegardlessOfPublicIntent() {
        disclosure.put("intent","PUBLIC");
        ((ObjectNode)disclosure.at("/inputs/0")).put("classification","CONFIDENTIAL");
        seal();
        assertThat(f.internalOnly).isTrue();
        assertThatThrownBy(()->InternalDelivery.requirePublicRoute(f)).isInstanceOf(IllegalStateException.class);
        ((ObjectNode)disclosure.at("/inputs/0")).put("classification","PUBLIC");
        InternalDelivery.restrict(f,intake,baseline);
        assertThat(f.internalOnly).isTrue();
    }

    @Test void unknownOutputUsesInternalOnlyWhenAuthorized() {
        disclosure.withObject("/output").put("classification","UNKNOWN");
        disclosure.put("internal_use","UNCONFIRMED");
        assertThat(SourcePlan.problem(f,baseline)).contains("內部使用");
        disclosure.put("internal_use","AUTHORIZED");
        seal();
        assertThat(f.internalOnly).isTrue();
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNull();
    }

    @Test void exclusionsNeedIndependentReviewAndCanOnlyTighten() {
        ((ObjectNode)disclosure.at("/inputs/1")).put("classification","CONFIDENTIAL").put("use","EXCLUDED")
                .put("scope","omitted private example");
        seal();
        assertThat(f.internalOnly).isFalse();
        assertThat(InternalDelivery.needsOutput(f,0)).isTrue();
        var result=review.withObject("/disclosure_review");
        result.put("history"," ");
        assertThat(DeliveryPolicy.reviewProblem(f,inspector,review)).isNotNull();
        result.put("history","original in commit").put("decision","INTERNAL").put("classification","INTERNAL");
        assertThat(DeliveryPolicy.reviewProblem(f,inspector,review)).isNull();
        assertThat(f.internalOnly).isTrue();
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNull();
        assertThatThrownBy(()->InternalDelivery.requirePublicRoute(f)).isInstanceOf(IllegalStateException.class);
    }

    @Test void missingOrContradictoryEvidenceCannotPublish() {
        seal();
        var checked=review.withObject("/disclosure_review").withArray("verified_inputs");
        ((ObjectNode)checked.get(0)).put("finding","UNKNOWN");
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNotNull();
        ((ObjectNode)checked.get(0)).put("finding","PUBLIC");
        checked.remove(1);
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNotNull();
    }

    @Test void noWaiverForStaleMissingOrBlockedReview() {
        seal();
        assertThat(DeliveryPolicy.publicationProblem(f,"head","technical failure")).isEqualTo("technical failure");
        review.withObject("/disclosure_review").put("decision","BLOCKED");
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNotNull();
        review.withObject("/disclosure_review").put("decision","PULL_REQUEST").put("baseline","stale");
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNotNull();
        f.receipts.remove("review");
        assertThat(DeliveryPolicy.publicationProblem(f,"head",null)).isNotNull();
    }

    @Test void intentEvidenceAndSchemaSurviveRoundTrip() throws Exception {
        var schema=json.createObjectNode();
        SourcePlan.extend(f,schema.putObject("properties"),schema);
        assertThat(schema.at("/properties/source_plan/properties/disclosure/properties/inputs/items/required").toString())
                .contains("classification","ref","evidence","scope","use");
        disclosure.put("intent","INTERNAL");
        seal();
        var copy=json.readValue(json.writeValueAsBytes(f),FlowRun.class);
        assertThat(copy.internalOnly).isTrue();
        StringBuilder context=new StringBuilder();
        assertThat(DeliveryPolicy.reviewSchema(copy,inspector,"{}",context)).contains("disclosure_review",f.baselineRevision);
        assertThat(context.toString()).contains("提交","授權");
        disclosure.withObject("/output").put("evidence"," ");
        assertThat(SourcePlan.problem(f,baseline)).isNotNull();
    }

    @Test void rejectsContradictoryOrWeakenedPolicy() throws Exception {
        ObjectNode d=json.valueToTree(f.snapshot.definition());
        var p=d.withObject("/project/autonomy/internalDelivery");
        p.put("requireForAttachments",true);
        assertThatThrownBy(()->InternalDelivery.validate(json.treeToValue(d,TeamDefinition.class))).isInstanceOf(IllegalArgumentException.class);
        p.put("requireForAttachments",false).withObject("/deliveryPolicy").put("allowAutomaticDeclassification",true);
        assertThatThrownBy(()->InternalDelivery.validate(json.treeToValue(d,TeamDefinition.class))).isInstanceOf(IllegalArgumentException.class);
    }
}
