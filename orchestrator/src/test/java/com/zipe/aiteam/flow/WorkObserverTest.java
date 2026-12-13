package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;
import static com.zipe.aiteam.flow.WorkObserver.Status.*;
import static org.assertj.core.api.Assertions.*;

/** 觀察者的決定性狀態計算：以依賴與 flow 狀態推得每個工作項 PENDING/READY/RUNNING/DONE/BLOCKED 與進度摘要。 */
class WorkObserverTest {

    private static Node agent(String... requires) {
        return new Node(Kind.AGENT, "r", "s.json", Scope.READ_ONLY, Gate.REPORT, false,
                List.of(), null, "end", "human", Map.of(), List.of(requires), 3, 900, 40, null);
    }

    /** 菱形：a →（b、c）→ d。以有序 LinkedHashMap 固定 a、b、c、d 的迭代順序（Map.of 無序）。 */
    private WorkGraph diamond() {
        Map<String, Node> nodes = new LinkedHashMap<>();
        nodes.put("a", agent());
        nodes.put("b", agent("a"));
        nodes.put("c", agent("a"));
        nodes.put("d", agent("b", "c"));
        return WorkGraph.fromDefinition(new TeamDefinition(2, "t", null, null, "a", 24, nodes));
    }

    @Test void readyAndPendingFromDependenciesAlone() {
        var st = WorkObserver.statuses(diamond(), Set.of(), Set.of(), null);
        assertThat(st).containsEntry("a", READY).containsEntry("b", PENDING)
                .containsEntry("c", PENDING).containsEntry("d", PENDING);
        assertThat(WorkObserver.doneCount(st)).isZero();
        assertThat(WorkObserver.allDone(st)).isFalse();
    }

    @Test void runningAndReadyAfterFirstCompletes() {
        var st = WorkObserver.statuses(diamond(), Set.of("a"), Set.of(), "b");
        assertThat(st).containsEntry("a", DONE).containsEntry("b", RUNNING)
                .containsEntry("c", READY).containsEntry("d", PENDING);
    }

    @Test void blockedItemAndStillPendingDependent() {
        var st = WorkObserver.statuses(diamond(), Set.of("a", "b"), Set.of("c"), null);
        assertThat(st).containsEntry("a", DONE).containsEntry("b", DONE)
                .containsEntry("c", BLOCKED).containsEntry("d", PENDING); // d 的依賴 c 尚未完成
    }

    @Test void allDoneWhenEveryItemHasReceipt() {
        var st = WorkObserver.statuses(diamond(), Set.of("a", "b", "c", "d"), Set.of(), null);
        assertThat(WorkObserver.allDone(st)).isTrue();
        assertThat(WorkObserver.doneCount(st)).isEqualTo(4);
    }

    @Test void progressUsesOnlyApprovedItemsAndNamesTheBlockedDependency() throws Exception {
        var flow = new FlowRun();
        flow.workPlan = new ObjectMapper().readTree("""
            {"items":[{"id":"review","depends_on":["verify"]},{"id":"verify","depends_on":["implement","plan"]},
                      {"id":"implement","depends_on":["plan"]},{"id":"plan","depends_on":[]}]}
            """);
        var result = JsonNodeFactory.instance.objectNode();
        for (String id : List.of("plan","implement","intake","triage","review")) flow.receipts.put(id, result);
        flow.blockedFindings.put("verify", result);
        assertThat(WorkObserver.planProgress(flow)).isEqualTo(
                "進度 2／4：plan（完成）、implement（完成）、verify（受阻）、review（等待 verify）");
        flow.receipts.remove("implement");
        assertThat(WorkObserver.planProgress(flow)).contains("進度 1／4", "verify（等待 implement）", "review（等待 verify）");
        flow.activeNode = "implement";
        assertThat(WorkObserver.planProgress(flow)).contains("implement（執行中）");
    }

    @Test void prerequisitesRespectBothBranchesAndSkipUnrelatedWork() {
        assertThat(diamond().prerequisites("d")).containsExactly("a", "b", "c");
        assertThat(diamond().prerequisites("b")).containsExactly("a");
    }

    @Test void progressLineSummarises() {
        var st = WorkObserver.statuses(diamond(), Set.of("a"), Set.of(), "b");
        assertThat(WorkObserver.progressLine(st)).isEqualTo("進度 1／4：a ✓、b ▶、c ·、d …");
    }

    @Test void driftReasonOnlyForDriftingVerdict() throws Exception {
        var item = new WorkItem("wi", Kind.AGENT, "builder", null, null, false, List.of(), null, null, null, null, "實作登入", List.of("AC1"));
        var mapper = new ObjectMapper();
        assertThat(WorkObserver.driftReason(mapper.readTree("{\"verdict\":\"DRIFTING\",\"evidence\":\"改了無關模組\"}"), item))
                .contains("偏離", "wi", "改了無關模組");
        assertThat(WorkObserver.driftReason(mapper.readTree("{\"verdict\":\"ALIGNED\"}"), item)).isNull();
        assertThat(WorkObserver.driftReason(mapper.readTree("{}"), item)).isNull(); // 無法辨識不擋
    }

    @Test void observerBudgetGatesInvocation() {
        var policy = new DynamicPlanPolicy("p", "t", "a", Map.of("x", agent()), 2);
        var flow = new FlowRun();
        assertThat(WorkObserver.canObserve(policy, flow)).isTrue();
        flow.observerChecksUsed = 2;
        assertThat(WorkObserver.canObserve(policy, flow)).isFalse();
        assertThat(WorkObserver.canObserve(new DynamicPlanPolicy("p", "t", "a", Map.of("x", agent())), new FlowRun())).isFalse();
    }

    @Test void derivesStatusesFromFlowRun() {
        var flow = new FlowRun();
        flow.receipts.put("a", JsonNodeFactory.instance.objectNode());
        flow.receipts.put("notInGraph", JsonNodeFactory.instance.objectNode()); // 圖外收據忽略
        flow.blockedFindings.put("c", JsonNodeFactory.instance.objectNode());
        flow.activeNode = "b";
        var st = WorkObserver.statuses(diamond(), flow);
        assertThat(st.keySet()).containsExactly("a", "b", "c", "d"); // 只含圖內項目
        assertThat(st).containsEntry("a", DONE).containsEntry("b", RUNNING)
                .containsEntry("c", BLOCKED).containsEntry("d", PENDING);
    }
}
