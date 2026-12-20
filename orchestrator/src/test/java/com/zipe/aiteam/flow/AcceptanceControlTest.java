package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.review.*;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.*;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class AcceptanceControlTest {
    private final ObjectMapper mapper=new ObjectMapper();
    private final Task task=new Task("42","channel","thread","user","依既有模式製作範例");
    private FlowRun flow;
    private ObjectNode draft;
    private int calls;
    private int reviews;
    private String vote="APPROVE";
    private String answer="REJECT";

    @BeforeEach void setup(@org.junit.jupiter.api.io.TempDir Path repo) throws Exception {
        java.nio.file.Files.createDirectory(repo.resolve(".git"));
        var s=TeamCatalog.load(Path.of("teams/node-web.json"),key->repo.toString());
        ObjectNode team=mapper.valueToTree(s.definition());
        team.withObject("/project/autonomy").put("capabilityPlanning",true).put("autonomousResolution",true)
                .putObject("requirementReview").put("reviewer","tester").put("maxRevisions",3)
                .putObject("changeControl").put("supervisor","infrastructure");
        var definition=mapper.treeToValue(team,TeamDefinition.class);
        RequirementReview.validate(definition);
        flow=new FlowRun(new TeamDefinition.Snapshot("rev",definition,s.repository(),s.assets()));
        draft=(ObjectNode)mapper.readTree("""
            {"summary":"沿用既有模式","route":"implementation","requirements":[{"id":"R","kind":"FUNCTIONAL",
            "source":"user","description":"製作範例","acceptance":"符合範例契約","acceptance_items":[
            {"id":"A","criterion":"可載入","dimension":"功能"},{"id":"B","criterion":"回應契約","dimension":"結果"}]}],
            "out_of_scope":[],"open_questions":[],"five_questions":{"Q1":"a","Q2":"b","Q3":"c","Q4":"d","Q5":"e"},
            "task_assessment":{"level":"L2","risk":"MEDIUM","uncertainty":"LOW","existing_capabilities":"動態載入",
            "reusable_assets":"同版範例","required_changes":"回應資料","evidence_refs":"README#使用",
            "route_reason":"沒有精簡路線","reassessment_conditions":"既有能力不足","change_basis":"無"}}
            """);
    }
    private ArrayNode items() { return (ArrayNode)draft.at("/requirements/0/acceptance_items"); }
    private void change(int i,String text) {
        ((ObjectNode)items().get(i)).put("criterion",text);
        draft.withObject("/task_assessment").put("change_basis","核對使用者契約及測試缺口");
    }
    private RequirementReview.Outcome run() {
        return RequirementReview.evaluate(task,flow,draft,null,"",Map.of(),input->{
            reviews++;
            var reply=mapper.createObjectNode();
            for (int i=1;i<=5;i++) reply.putObject("Q"+i).put("verdict",answer).put("evidence","同版原文");
            return reply;
        },(input,schema)->{
            calls++;
            assertThat(flow.acceptanceChanges.getLast().status()).isEqualTo("PENDING");
            assertThat(input).contains("原始需求","首版","現行","差異鍵");
            var reply=mapper.createObjectNode();
            if (vote==null) throw new IllegalStateException();
            mapper.readTree(schema).path("required").forEach(k->reply.putObject(k.asText())
                    .put("verdict",vote).put("reason","檢查替代方式").put("evidence","需求原文第 1 項"));
            return reply;
        },()->{},e->{});
    }
    @Test void onlyEvidenceOrOrderChangesDoNotSpendOrSkipIndependentReview() throws Exception {
        var schema=AutonomousResolution.schema(flow.snapshot.assets().get("schemas/requirements.json"),flow,
                flow.snapshot.definition().nodes().get(flow.node));
        assertThat(schema).contains("task_assessment","reusable_assets");
        assertThat(run()).isEqualTo(RequirementReview.Outcome.REVISE);
        items().add(items().remove(0));
        draft.withObject("/five_questions").put("Q4","實際載入檢查最終產物");
        answer="PASS";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(calls).isZero();
        assertThat(reviews).isEqualTo(2);
        RequirementReview.seal(task,flow,flow.snapshot.definition().nodes().get(flow.node),draft);
        assertThat(flow.requirementSeal).isNotNull();
    }
    @Test void examplePackagingPreferenceCannotBecomeMandatoryOnRejection() {
        run();
        vote="REJECT";
        change(0,"可載入且必須開兩個指定封裝旗標");
        assertThat(run()).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(reviews).isOne();
        assertThat(flow.acceptanceChanges.getLast().status()).isEqualTo("REJECT");
        change(0,"可載入");
        answer="PASS";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        assertThat(calls).isOne();
    }
    @Test void articleSearchTwoBatchesSurviveRestartAndRejectThird() throws Exception {
        change(0,"查詢文章標題");
        change(1,"找不到時顯示空清單");
        run();
        change(0,"查詢公開文章標題");
        run();
        flow=mapper.readValue(mapper.writeValueAsBytes(flow),FlowRun.class);
        change(1,"找不到時顯示空清單及提示");
        run();
        items().addObject().put("id","C").put("criterion","額外排序").put("dimension","功能");
        answer="PASS";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.EXHAUSTED);
        assertThat(calls).isEqualTo(2);
        assertThat(flow.requirementReviews.getLast().reason()).contains("上限");
    }
    @Test void renamingCostsBothIdsAndCannotHideASecondChange() {
        run();
        ((ObjectNode)items().get(0)).put("id","New");
        run();
        assertThat(flow.acceptanceChanges.getLast().changed()).containsExactly("item_A","item_New");
        items().remove(0);
        answer="PASS";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(calls).isOne();
        assertThat(reviews).isEqualTo(2);
    }
    @Test void incompleteAndFailedSupervisionNeverAuthorize() {
        run();
        for (String decision:Arrays.asList("NEEDS_EVIDENCE","PASS",null)) {
            vote=decision;
            change(1,"修改 "+calls);
            answer="PASS";
            assertThat(run()).isNotEqualTo(RequirementReview.Outcome.ACCEPT);
        }
        assertThat(flow.acceptanceChanges).extracting(AcceptanceControl.Record::status)
                .containsExactly("INITIAL","NEEDS_EVIDENCE","INVALID","ERROR");
        assertThat(reviews).isOne();
    }
    @Test void receiptAndAssessmentCannotBeOmittedOrForged() {
        draft.withObject("/task_assessment").remove("level");
        assertThat(run()).isEqualTo(RequirementReview.Outcome.REVISE);
        draft.withObject("/task_assessment").put("level","L3");
        run();
        change(0,"載入及回應");
        answer="PASS";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.ACCEPT);
        ((ObjectNode)flow.acceptanceChanges.getLast().decision().path("item_A")).put("verdict","REJECT");
        assertThatThrownBy(()->RequirementReview.seal(task,flow,flow.snapshot.definition().nodes().get(flow.node),draft))
                .isInstanceOf(IllegalStateException.class);
    }
    @Test void preflightStillLocksFirstDraftAndChangedScopeRequiresApproval() {
        RequirementReview.pinInitial(task,flow,draft,()->{});
        draft.withArray("out_of_scope").add("略過必要功能");
        vote="REJECT";
        assertThat(run()).isEqualTo(RequirementReview.Outcome.REVISE);
        assertThat(calls).isOne();
        assertThat(reviews).isZero();
        assertThat(flow.acceptanceChanges.getLast().changed()).containsExactly("excluded");
    }
    @Test void independentRoleAndBoundsRequired() throws Exception {
        ObjectNode team=mapper.valueToTree(flow.snapshot.definition());
        var policy=team.withObject("/project/autonomy/requirementReview/changeControl");
        for (String role:List.of("tester","coordinator","unknown")) {
            policy.put("supervisor",role);
            assertThatThrownBy(()->RequirementReview.validate(mapper.treeToValue(team,TeamDefinition.class)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        policy.put("supervisor","infrastructure").put("maxBatches",4);
        assertThatThrownBy(()->RequirementReview.validate(mapper.treeToValue(team,TeamDefinition.class)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
