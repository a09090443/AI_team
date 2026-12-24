package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class PlanApprovalTest {
    @TempDir Path tmp;
    FlowRun flow;
    @BeforeEach void setup() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.toString()));
        flow.acceptanceOwner = "owner"; flow.baselineRevision = "baseline";
        flow.receipts.put("plan", new ObjectMapper().createObjectNode().put("approved", true));
    }
    @Test void modelApprovalAndBuildReceiptCannotApprovePlan() {
        flow.independentEvidence = new IndependentVerifier.Receipt("head", "baseline", flow.snapshot.revision(), "start", "end", List.of());
        assertThat(PlanApproval.blockingReason(flow, "plan")).contains("真人核准");
    }
    @Test void wrongOwnerOrDigestRejected() {
        assertThatThrownBy(() -> PlanApproval.approve(flow, "plan", Traceability.digest(flow.receipts.get("plan")), "bot"))
                .hasMessageContaining("核准者或版本不符");
        assertThatThrownBy(() -> PlanApproval.approve(flow, "plan", "old", "owner")).hasMessageContaining("核准者或版本不符");
    }
    @Test void approvalInvalidatedByPlanBaselineOrConfigurationChanges() {
        flow.planApprovals.put("plan", PlanApproval.approve(flow, "plan", Traceability.digest(flow.receipts.get("plan")), "owner"));
        assertThat(PlanApproval.blockingReason(flow, "plan")).isNull();
        flow.baselineRevision = "changed";
        assertThat(PlanApproval.blockingReason(flow, "plan")).isNotNull();
        flow.baselineRevision = "baseline";
        flow.receipts.put("plan", new ObjectMapper().createObjectNode().put("revised", true));
        assertThat(PlanApproval.blockingReason(flow, "plan")).isNotNull();
    }
    @Test void staleApprovalIsNotCurrentEvenWhenApprovalGateIsDisabled() throws Exception {
        var mapper = new ObjectMapper();
        var def = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(flow.snapshot.definition());
        ((com.fasterxml.jackson.databind.node.ObjectNode) def.path("project")).put("requirePlanApproval", false);
        var off = new FlowRun(new TeamDefinition.Snapshot(flow.snapshot.revision(), mapper.treeToValue(def, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets()));
        off.acceptanceOwner = "owner"; off.baselineRevision = "baseline";
        off.receipts.put("plan", flow.receipts.get("plan"));
        off.planApprovals.put("plan", new PlanApproval("plan", Traceability.digest(off.receipts.get("plan")), "baseline",
                off.snapshot.revision(), "owner", "t"));
        assertThat(PlanApproval.isCurrent(off, "plan")).isTrue();
        assertThat(FlowGates.decisionFacts(off)).contains("本版有效計畫核准鍵=[plan]");
        off.baselineRevision = "changed";
        assertThat(PlanApproval.blockingReason(off, "plan")).as("閘門關閉時不阻擋").isNull();
        assertThat(PlanApproval.isCurrent(off, "plan")).isFalse();
        assertThat(FlowGates.decisionFacts(off)).as("舊收據不能列為本版有效").contains("本版有效計畫核准鍵=[]");
        off.baselineRevision = "baseline"; off.acceptanceOwner = "someone-else";
        assertThat(PlanApproval.isCurrent(off, "plan")).isFalse();
    }
}
