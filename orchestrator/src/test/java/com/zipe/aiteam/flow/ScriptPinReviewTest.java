package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 釘選驗收腳本改版、停給負責人前的 agent 預審（#1073：第一版斷言太弱，核准跑完後才被發現，多核准一次）。 */
class ScriptPinReviewTest {
    final ObjectMapper mapper = new ObjectMapper();
    final ScriptPinChange.Pending pending = new ScriptPinChange.Pending("sandbox-e2e", "qa/sandbox-e2e.sh",
            "a".repeat(64), "b".repeat(64), "c".repeat(40));

    FlowRun flow(boolean enabled) throws Exception {
        ObjectNode d = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/node-web.json")));
        ((ObjectNode) d.path("project")).set("autonomy", mapper.readTree("{\"scriptPinReview\":" + enabled + "}"));
        TeamDefinition definition = mapper.treeToValue(d, TeamDefinition.class);
        TeamCatalog.validate(definition);
        FlowRun f = new FlowRun();
        f.snapshot = new TeamDefinition.Snapshot("r", definition, "/repo", java.util.Map.of());
        f.receipts.put("plan", mapper.readTree("""
                {"scenarios":[{"id":"P1","criterion":"SOAP Body 完整比對","operation_ids":["sandbox-e2e"]},
                              {"id":"P2","criterion":"讀檔","operation_ids":["inspect-content"]},
                              {"id":"P3","criterion":"健康反例","operation_ids":["inspect-content","sandbox-e2e"]}]}
                """));
        return f;
    }
    JsonNode report(String verdict, String coverage, String gaps) throws Exception {
        ObjectNode r = mapper.createObjectNode().put("verdict", verdict).put("summary", "s");
        var c = r.putArray("coverage");
        for (String id : coverage.split(",")) if (!id.isBlank()) c.addObject().put("scenario_id", id).put("how", "sandbox-check.cjs:100 結構斷言");
        var g = r.putArray("gaps");
        for (String id : gaps.split(",")) if (!id.isBlank()) g.addObject().put("scenario_id", id).put("problem", "只比對部分字串");
        return r;
    }

    @Test void preReviewDistinguishesDeclaredEvidenceFromOutputTail() {
        assertThat(ScriptPinReview.INSTRUCTIONS)
                .contains("AI_TEAM_EVIDENCE:", "整份輸出", "EXEC_EVIDENCE", "EXEC_OUTPUT", "EXEC_EVIDENCE_OMITTED",
                        "不可只因標記在前段", "300 字", "120 筆", "56 KB", "舊 broker")
                .doesNotContain("收據只保留尾段");
    }

    @Test void onlyEnabledTeamsReviewAndTheUniquePlanNodeReviewsReadOnly() throws Exception {
        assertThat(ScriptPinReview.enabled(flow(false))).isFalse();
        FlowRun f = flow(true);
        assertThat(ScriptPinReview.enabled(f)).isTrue();
        assertThat(ScriptPinReview.planNode(f)).isEqualTo("plan");
        var reviewer = ScriptPinReview.reviewer(f.snapshot.definition().nodes().get("plan"));
        assertThat(reviewer.role()).isEqualTo("tester");
        assertThat(reviewer.scope()).isEqualTo(TeamDefinition.Scope.READ_ONLY);
        assertThat(reviewer.writablePaths()).isEmpty();
        assertThat(reviewer.instructions()).isNull();
        f.receipts.remove("plan");
        assertThat(ScriptPinReview.planNode(f)).isNull();
    }

    @Test void coverageMustListEveryScenarioThatUsesTheOperation() throws Exception {
        FlowRun f = flow(true);
        assertThat(ScriptPinReview.scenarioIds(f, "plan", "sandbox-e2e")).containsExactly("P1", "P3");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("READY", "P1,P3", ""))).isNull();
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("GAPS", "P1,P3", "P1"))).isNull();
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("READY", "P1", ""))).contains("缺少情境 P3");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("READY", "P1,P3,P2", ""))).contains("未知的情境 P2");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("READY", "P1,P3,P1", ""))).contains("重複");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("READY", "P1,P3", "P1"))).contains("必須是 GAPS");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", report("GAPS", "P1,P3", ""))).contains("gaps 是空的");
        assertThat(ScriptPinReview.reason(f, "plan", "sandbox-e2e", mapper.createObjectNode())).contains("READY 或 GAPS");
    }

    @Test void contextCarriesTheDiffTheRelatedScenariosAndAnyCorrection() throws Exception {
        FlowRun f = flow(true);
        var request = new ScriptPinReview.Request(pending, "從上次核准的 commit 1234567", "+assert", List.of("qa/sandbox-check.cjs"), null);
        String context = ScriptPinReview.context(f, "plan", request);
        assertThat(context).contains("qa/sandbox-e2e.sh", "+assert", "qa/sandbox-check.cjs", "從上次核准的 commit 1234567",
                "SOAP Body 完整比對", "健康反例").doesNotContain("\"讀檔\"");
        assertThat(ScriptPinReview.context(f, "plan", request.withCorrection("驗收腳本預審格式更正：x"))).contains("格式更正：x");
    }

    @Test void outcomeFeedsTheSendBackAndTheOwnerCardWhichSaysItIsNotAnApproval() throws Exception {
        var gaps = ScriptPinReview.outcome(report("GAPS", "P1,P3", "P1"));
        assertThat(gaps.ready()).isFalse();
        assertThat(ScriptPinReview.sendBack(pending, gaps)).contains("P1：只比對部分字串", "再預審");
        assertThat(ScriptPinReview.notice(gaps, 2)).contains("不是核准", "已退回修改 2 次", "P1：只比對部分字串");
        var ready = ScriptPinReview.outcome(report("READY", "P1,P3", ""));
        assertThat(ScriptPinReview.notice(ready, 0)).contains("不是核准", "P1：sandbox-check.cjs:100");
        assertThat(ScriptPinReview.notice(null, 0)).isEmpty();
        assertThat(ScriptPinReview.key(pending)).isEqualTo("sandbox-e2e@" + "b".repeat(64));
    }

    @Test void ownerCardShowsWhereTheDiffStarts() {
        String diff = "--- a\n+++ b\n+x\n";
        assertThat(ScriptPinChange.notice(pending, diff)).contains("從任務起點到 commit ccccccc");
        assertThat(ScriptPinChange.notice(pending, diff, "d".repeat(40), "")).contains("從上次核准的 commit ddddddd到 commit ccccccc");
        assertThat(ScriptPinChange.diffMessage(pending, diff, "d".repeat(40))).contains("從上次核准的 commit ddddddd");
    }
}
