package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ReviewCoverageTest {
    final ObjectMapper mapper = new ObjectMapper();

    FlowRun flow(boolean coverage, boolean defer) throws Exception {
        ObjectNode d = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/node-web.json")));
        ((ObjectNode) d.path("project")).set("autonomy", mapper.readTree(
                "{\"modelTimeoutRecoveries\":0,\"maxTimeoutSeconds\":0,\"verificationContinuations\":0,"
                        + "\"requirementChangeOptions\":false,\"channelCommandRouting\":false,\"deferUnverifiable\":" + defer
                        + ",\"reviewCoverage\":" + coverage + "}"));
        TeamDefinition definition = mapper.treeToValue(d, TeamDefinition.class);
        TeamCatalog.validate(definition);
        FlowRun f = new FlowRun();
        f.snapshot = new TeamDefinition.Snapshot("r", definition, "/repo", java.util.Map.of());
        f.receipts.put(definition.entry(), mapper.readTree("""
                {"requirements":[{"id":"R1","acceptance_items":[{"id":"A1"},{"id":"A2"}]},
                                 {"id":"R2","acceptance_items":[{"id":"B1"}]}]}
                """));
        f.baselineRevision = Traceability.digest(f.receipts.get(definition.entry()));
        return f;
    }
    TeamDefinition.Node review(FlowRun f) { return f.snapshot.definition().nodes().get("review"); }
    ObjectNode report(String... checks) throws Exception {
        ObjectNode r = (ObjectNode) mapper.readTree("{\"blockers\":[],\"verdict\":\"APPROVE\"}");
        var array = r.putArray("acceptance_checks");
        for (String c : checks) {
            String[] p = c.split(":");
            array.addObject().put("acceptance_id", p[0]).put("status", p[1]).put("evidence", "job " + p[0]);
        }
        return r;
    }

    @Test void schemaGetsARequiredPerItemArray() throws Exception {
        JsonNode schema = mapper.readTree(ReviewCoverage.extendSchema(
                Files.readString(Path.of("teams/schemas/review.json"))));
        assertThat(schema.path("required").toString()).contains("acceptance_checks");
        assertThat(schema.path("properties").path("acceptance_checks").path("items").path("properties").path("status").path("enum").toString())
                .contains("VERIFIED", "BLOCKED", "DEFERRED");
    }

    @Test void everyAcceptanceItemMustBeJudgedOnceAndBlockedItemsNeedBlockers() throws Exception {
        FlowRun f = flow(true, false);
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:VERIFIED", "B1:VERIFIED"))).isNull();
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "B1:VERIFIED"))).contains("缺少驗收項目 A2");
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:VERIFIED", "B1:VERIFIED", "A1:VERIFIED"))).contains("重複");
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:VERIFIED", "B1:VERIFIED", "X9:VERIFIED"))).contains("未知");
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:BLOCKED", "B1:VERIFIED"))).contains("blockers 是空的");
        var blocked = report("A1:VERIFIED", "A2:BLOCKED", "B1:VERIFIED");
        blocked.withArray("blockers").add("A2 缺少失敗情境的結束碼");
        assertThat(ReviewCoverage.reason(f, review(f), blocked)).isNull();
        assertThat(ReviewCoverage.reason(f, review(f), mapper.createObjectNode())).contains("缺少 acceptance_checks");
        // 非審查節點、或未開啟：不檢查。
        assertThat(ReviewCoverage.reason(f, f.snapshot.definition().nodes().get("verification"), mapper.createObjectNode())).isNull();
        FlowRun off = flow(false, false);
        assertThat(ReviewCoverage.enabled(off)).isFalse();
        assertThat(ReviewCoverage.reason(off, review(off), mapper.createObjectNode())).isNull();
        assertThat(ReviewCoverage.priorNotice(off, "review", List.of())).isEmpty();
    }

    @Test void deferredOnlyForItemsThePlanDeferred() throws Exception {
        FlowRun f = flow(true, true);
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:DEFERRED", "B1:VERIFIED"))).contains("A2 不在");
        f.receipts.put("plan", mapper.readTree("{\"deferred_acceptance\":[{\"acceptance_id\":\"A2\",\"reason\":\"r\",\"needs\":\"n\"}]}"));
        assertThat(ReviewCoverage.reason(f, review(f), report("A1:VERIFIED", "A2:DEFERRED", "B1:VERIFIED"))).isNull();
    }

    @Test void reReviewGetsThePreviousVerdictsAndReopeningIsReported() throws Exception {
        FlowRun f = flow(true, false);
        var previous = report("A1:VERIFIED", "A2:BLOCKED", "B1:VERIFIED");
        ReviewCoverage.stampHead(f, previous, "a".repeat(40));
        f.blockedFindings.put("review", previous);
        assertThat(ReviewCoverage.priorHead(f, "review")).isEqualTo("a".repeat(40));
        String notice = ReviewCoverage.priorNotice(f, "review", List.of("qa/sandbox-e2e.sh"));
        assertThat(notice).contains("VERIFIED：A1、B1", "BLOCKED：A2", "qa/sandbox-e2e.sh", "維持原判定");
        assertThat(ReviewCoverage.priorNotice(f, "review", List.of())).contains("（無）");
        var now = report("A1:BLOCKED", "A2:VERIFIED", "B1:VERIFIED");
        assertThat(ReviewCoverage.reopened(f, "review", now)).containsOnlyKeys("A1").containsValue("job A1");
        // agent 自己寫的 commit 不算：只接受系統記下的完整 SHA。
        var forged = report("A1:VERIFIED");
        ReviewCoverage.stampHead(f, forged.put("_reviewed_head", "x"), "head1");
        assertThat(forged.has("_reviewed_head")).isFalse();
    }
}
