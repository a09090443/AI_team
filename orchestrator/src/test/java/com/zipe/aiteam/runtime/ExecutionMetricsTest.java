package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionMetricsTest {
    @Test void estimatesOnlyCompleteReportedModels() {
        var prices=ExecutionMetrics.rates("""
                {"revision":"test","models":{"known":{"input":1,"output":2}}}
                """);
        var one=new ModelUsage("known",1000000L,500000L,null,null,null,null);
        assertThat(ExecutionMetrics.estimate(prices,List.of(one))).isEqualTo(2.0);
        assertThat(ExecutionMetrics.estimate(prices,List.of(one,new ModelUsage(null,1L,1L,null,null,null,null)))).isNull();
    }

    @Test void collectsWithoutChangingExecutionOrReplayingHistory() throws Exception {
        var ds=new SingleConnectionDataSource("jdbc:sqlite::memory:",true);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
            var db=new JdbcTemplate(ds);
            db.update("insert into audit_log(task_id,at,actor,action,detail) values('1','2026-01-01','qa','RUNTIME_CALL',?)",
                    "節點=verify；配置="+"a".repeat(64));
            var metrics=new ExecutionMetrics(db);
            var r=mock(AgentRuntime.class);
            var req=mock(AgentRuntime.RuntimeRequest.class);
            when(req.taskId()).thenReturn("2");
            when(req.role()).thenReturn("plan");
            when(req.model()).thenReturn("alias");
            when(r.id()).thenReturn("test");
            var usage=ModelUsage.claude(new ObjectMapper().readTree(
                    "{\"modelUsage\":{\"real\":{\"inputTokens\":12,\"outputTokens\":0},\"helper\":{\"inputTokens\":2}}}"));
            var result=new AgentRuntime.RuntimeResult(null,"private",null,0.5,false,null,null,null,usage);
            when(r.execute(eq(req),any())).thenReturn(result).thenThrow(new AgentRuntime.RuntimeExecutionException("private"));
            assertThat(metrics.run(null,"STAGE","pm",r,req,x->{})).isSameAs(result);
            assertThatThrownBy(()->metrics.run(null,"STAGE","pm",r,req,x->{})).isInstanceOf(AgentRuntime.RuntimeExecutionException.class);
            new ExecutionMetrics(db);
            assertThat(db.queryForList("select status from agent_execution",String.class)).containsExactlyInAnyOrder("OK","ERROR","UNKNOWN");
            assertThat(db.queryForList("select output_tokens from agent_model_usage order by ordinal",Long.class)).containsExactly(0L,null);
            assertThat(db.queryForObject("select sum(input_tokens) from agent_model_usage",Long.class)).isEqualTo(14L);
            db.execute("drop table agent_execution");
            doReturn(result).when(r).execute(eq(req),any());
            assertThat(metrics.run(null,"STAGE","pm",r,req,x->{})).isSameAs(result);
        } finally { ds.destroy(); }
    }
}
