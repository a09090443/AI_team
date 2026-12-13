package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/** #1014：implementation 已成功並提交，卻因 for 迴圈被 ToolTrust 否決，verification 永遠啟動不了。 */
class ContractRecoveryTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String HEAD = "fa96f9f0000000000000000000000000000000000";
    @TempDir Path tmp;
    private FlowRun flow;

    @BeforeEach void setup() throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve(".git"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/maven-library.json"), key -> repo.toString()));
        flow.node = "verification";
        flow.workspaceReady = true;
    }

    private JsonNode successfulImplementation() throws Exception {
        var report = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree("{\"execution_status\":\"COMPLETED\",\"failure_report\":null,\"status\":\"SUCCESS\","
                + "\"summary\":\"已修正 TLS\",\"quality_gate\":{\"verify_passed\":true},\"boundary_conflict\":null}");
        report.put("issue_revision", IssueTracker.revision(flow));
        report.putArray("issue_updates"); report.putArray("issue_checks");
        return report;
    }

    @Test void restoresAWronglyRejectedSuccessfulImplementation() throws Exception {
        flow.blockedFindings.put("implementation", successfulImplementation());

        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, true)).isNull();
        assertThat(ContractRecovery.candidate(flow, HEAD, true)).isEqualTo("implementation");

        ContractRecovery.restore(flow, "implementation", HEAD);

        assertThat(flow.receipts).containsKey("implementation");
        assertThat(flow.heads).containsEntry("implementation", HEAD);
        assertThat(flow.blockedFindings).doesNotContainKey("implementation");
        assertThat(FlowGates.blockingReason(flow.snapshot.definition().nodes().get("implementation"),
                flow.receipts.get("implementation"), flow)).isNull();
    }

    /** #1072：只被節點閘門否決、原因已排除且 commit 相同才自動恢復；其他否決來源（指令紀錄矛盾等）仍要真人。 */
    @Test void automaticOnlyForGateOnlyRejectionsOnTheSameCommit() throws Exception {
        var implementation = flow.snapshot.definition().nodes().get("implementation");
        flow.blockedFindings.put("implementation", successfulImplementation());
        flow.attemptHeads.put("implementation", HEAD);
        assertThat(ContractRecovery.automatic(flow, "implementation", implementation, HEAD)).isFalse();

        flow.systemRetries.put("implementation" + ContractRecovery.GATE_ONLY, 1);
        assertThat(ContractRecovery.automatic(flow, "implementation", implementation, HEAD)).isTrue();
        assertThat(ContractRecovery.automatic(flow, "implementation", implementation, "other")).isFalse();
        assertThat(ContractRecovery.automatic(flow, "implementation", implementation, null)).isFalse();

        ContractRecovery.restore(flow, "implementation", HEAD);
        assertThat(flow.systemRetries).doesNotContainKey("implementation" + ContractRecovery.GATE_ONLY);
    }

    @Test void refusesAReportThatGenuinelyFailedItsGate() throws Exception {
        // 真正失敗的報告不是被誤判，不能靠這條路洗成有效。
        flow.blockedFindings.put("implementation", mapper.readTree("{\"execution_status\":\"COMPLETED\","
                + "\"failure_report\":null,\"status\":\"FAILED\",\"summary\":\"建置失敗\","
                + "\"quality_gate\":{\"verify_passed\":false},\"boundary_conflict\":null}"));

        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, true))
                .contains("原始報告本身沒有通過節點閘門");
        assertThat(ContractRecovery.candidate(flow, HEAD, true)).isNull();
    }

    @Test void refusesWhenThereIsNoRejectedReport() {
        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, true)).contains("沒有節點");
    }

    @Test void refusesADirtyWorkspace() throws Exception {
        flow.blockedFindings.put("implementation", successfulImplementation());
        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, false)).contains("未提交修改");
    }

    @Test void refusesWhenHeadIsUnknown() throws Exception {
        flow.blockedFindings.put("implementation", successfulImplementation());
        assertThat(ContractRecovery.blockingReason(flow, "implementation", null, true)).contains("HEAD");
    }

    @Test void refusesReadOnlyNodesBecauseTheirOutputIsAClaim() throws Exception {
        // plan 是 verification 的前置依賴，但它是 READ_ONLY；工具遭拒會直接動搖主張型產出。
        flow.blockedFindings.put("plan", mapper.readTree("{\"execution_status\":\"COMPLETED\",\"failure_report\":null}"));
        assertThat(ContractRecovery.blockingReason(flow, "plan", HEAD, true)).contains("唯讀節點");
    }

    @Test void refusesNodesThatAreNotADependencyOfTheCurrentNode() throws Exception {
        flow.blockedFindings.put("implementation", successfulImplementation());
        flow.node = "triage";
        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, true)).contains("不是目前節點");
    }

    @Test void refusesWhenAValidReceiptAlreadyExists() throws Exception {
        flow.receipts.put("implementation", successfulImplementation());
        flow.blockedFindings.put("implementation", successfulImplementation());
        assertThat(ContractRecovery.blockingReason(flow, "implementation", HEAD, true)).contains("不需要恢復");
    }

    @Test void confirmedIssueUsesExistingQaOnlyForTheSameHeadAndInventory() {
        var nodes = flow.snapshot.definition().nodes();
        flow.node = nodes.entrySet().stream().filter(e -> e.getValue().gate() == TeamDefinition.Gate.REQUIREMENTS)
                .findFirst().orElseThrow().getKey();
        var baseline = mapper.createObjectNode().put("summary", "approved requirements");
        flow.receipts.put(flow.node, baseline);
        flow.baselineRevision = Traceability.digest(baseline);
        flow.supplements = 1;
        var old = mapper.createObjectNode().put("description", "build coverage").put("scope", "DECISION");
        old.putArray("requirement_ids").add("REQ-build");
        flow.issueInventory.put("ISSUE-build", old);
        String checked = IssueTracker.revision(flow);
        flow.issueInventory.put("ISSUE-build", old.deepCopy().put("scope", "REPAIR"));
        var qa = mapper.createObjectNode().put("issue_revision", checked);
        qa.putArray("issue_checks").addObject().put("id", "ISSUE-build").put("status", "PASS");
        flow.blockedFindings.put("verification", qa);
        flow.systemRetries.put("verification" + ContractRecovery.GATE_ONLY, 1);
        flow.attemptHeads.put("verification", HEAD);
        ContractRecovery.rememberConfirmedIssues(flow, Map.of("ISSUE-build", old), checked);

        assertThat(ContractRecovery.confirmedReview(flow, HEAD)).isNotNull();
        assertThat(ContractRecovery.confirmedReview(flow, "other")).isNull();
        flow.issueInventory.put("ISSUE-build", old.deepCopy().put("scope", "REPAIR").put("description", "other work"));
        assertThat(ContractRecovery.confirmedReview(flow, HEAD)).isNull();
    }
}
