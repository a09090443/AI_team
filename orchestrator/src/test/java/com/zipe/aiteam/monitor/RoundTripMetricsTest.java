package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.store.AuditLog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RoundTripMetricsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private long id;

    private MonitorQueries.AuditRow row(String actor, String action, String detail) {
        return new MonitorQueries.AuditRow(++id, "2026-12-13T00:00:0" + (id % 10) + "Z", actor, action, detail, null, null);
    }

    /** 角色切換只看一般執行的 RUNTIME_CALL；諮詢、預審與系統代跑不進交接鏈。 */
    @Test void countsRoleSwitchesFromWorkCallsOnly() throws Exception {
        List<MonitorQueries.AuditRow> audit = new ArrayList<>();
        audit.add(row("coordinator", AuditLog.ACTION_RUNTIME, "節點=intake；配置=abc"));
        audit.add(row("builder", AuditLog.ACTION_RUNTIME, "節點=implementation；配置=abc"));
        audit.add(row("tester", AuditLog.ACTION_RUNTIME, "回答節點 implementation 的諮詢；配置=abc"));
        audit.add(row(AuditLog.ACTOR_SYSTEM, AuditLog.ACTION_RUNTIME, "節點=implementation；代跑 npm test"));
        audit.add(row("builder", AuditLog.ACTION_RUNTIME, "節點=implementation（分段改派）；配置=abc"));
        audit.add(row("coordinator", AuditLog.ACTION_RUNTIME, "節點=triage；配置=abc"));
        audit.add(row("builder", AuditLog.ACTION_RUNTIME, "節點=implementation；配置=abc"));
        audit.add(row("reviewer", AuditLog.ACTION_RUNTIME, "驗收腳本預審 run.sh；節點=plan"));
        audit.add(row("coordinator", AuditLog.ACTION_DISPATCH, "節點=implementation；角色=builder"));
        audit.add(row("coordinator", AuditLog.ACTION_DISPATCH, "節點=implementation；角色=builder"));

        var result = RoundTripMetrics.compute(audit, JSON.readTree("{}"), 4);

        assertThat(result.switches().total()).isEqualTo(3);
        assertThat(result.switches().sequence()).extracting(RoundTripMetrics.Call::node)
                .containsExactly("intake", "implementation", "implementation", "triage", "implementation");
        assertThat(result.switches().pairs()).containsExactly(new RoundTripMetrics.Pair("builder", "coordinator", 3));
        assertThat(result.switches().directed()).contains(new RoundTripMetrics.Edge("builder", "coordinator", 1),
                new RoundTripMetrics.Edge("coordinator", "builder", 2));
        assertThat(result.switches().auxiliaryCalls()).isEqualTo(2);
        assertThat(result.dispatch()).isEqualTo(new RoundTripMetrics.Dispatch(2, false));
        assertThat(result.consult().limit()).isEqualTo(4);
    }

    @Test void reworkCombinesVisitsHandoffsAndReworkOrders() throws Exception {
        var flow = JSON.readTree("""
                {"visits":{"intake":1,"implementation":3,"verification":2},
                 "automaticHandoffs":2,"automaticHandoffExtraBudget":2,
                 "workOrders":{"implementation":{"rework":"驗收失敗返工"},"verification":{"rework":"首次執行"}},
                 "consultUsed":3,"consultations":[{},{}]}
                """);
        var result = RoundTripMetrics.compute(List.of(), flow, null);
        assertThat(result.rework().total()).isEqualTo(3);
        assertThat(result.rework().byNode()).containsEntry("implementation", 2).containsEntry("verification", 1).doesNotContainKey("intake");
        assertThat(result.rework().automaticHandoffs()).isEqualTo(2);
        assertThat(result.rework().automaticHandoffLimit()).isEqualTo(8);
        assertThat(result.rework().reworkOrders()).isEqualTo(1);
        assertThat(result.consult()).isEqualTo(new RoundTripMetrics.Consult(3, 2, null));
    }

    /** 舊任務沒有 DISPATCH 稽核時退回 assignmentHistory 並標示推估。 */
    @Test void dispatchFallsBackToAssignmentHistoryAsAnEstimate() throws Exception {
        var flow = JSON.readTree("{\"assignmentHistory\":[{},{},{}]}");
        assertThat(RoundTripMetrics.compute(List.of(), flow, null).dispatch()).isEqualTo(new RoundTripMetrics.Dispatch(3, true));
        assertThat(RoundTripMetrics.compute(List.of(), null, null).dispatch()).isEqualTo(new RoundTripMetrics.Dispatch(0, false));
    }

    @Test void parsesNodeIdsFromAuditDetail() {
        assertThat(RoundTripMetrics.node("節點=wi；配置=x")).isEqualTo("wi");
        assertThat(RoundTripMetrics.node("節點=implementation（分段改派）；配置=x")).isEqualTo("implementation");
        assertThat(RoundTripMetrics.node("回答節點 wi 的諮詢")).isNull();
        assertThat(RoundTripMetrics.node(null)).isNull();
    }
}
