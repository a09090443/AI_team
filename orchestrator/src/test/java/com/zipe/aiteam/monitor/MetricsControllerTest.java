package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.flow.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetricsControllerTest {
    @Test void recordsPerCallAndFiltersBeforeAggregation() throws Exception {
        var ds=new SingleConnectionDataSource("jdbc:sqlite::memory:",true);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
            var db=new JdbcTemplate(ds);
            var metrics=new ExecutionMetrics(db);
            var runtime=mock(AgentRuntime.class);
            var req=mock(AgentRuntime.RuntimeRequest.class);
            when(req.taskId()).thenReturn("8");
            when(req.model()).thenReturn("alias");
            when(runtime.id()).thenReturn("test");
            var report=new ObjectMapper().readTree("{\"private\":true}");
            var result=new AgentRuntime.RuntimeResult("private-session","private",report,0.1,false,null,null,null,List.of(
                  new ModelUsage("one",2L,3L,null,null,null,null),new ModelUsage("two",5L,4L,null,null,null,null)));
            when(runtime.execute(eq(req),any())).thenReturn(result);
            var team=mock(TeamDefinition.class);
            var node=mock(TeamDefinition.Node.class);
            when(node.gate()).thenReturn(TeamDefinition.Gate.REPORT);
            when(team.nodes()).thenReturn(Map.of("test",node));
            var flow=new FlowRun(new TeamDefinition.Snapshot("rev",team,"",Map.of()));
            flow.node="test";
            flow.visits.put("test",1);
            metrics.run(flow,"STAGE","pm",runtime,req,x->{});
            metrics.decision(flow,"8",report,true,false,false,false,"end");
            var api=new MetricsController(db);
            assertThat(api.metrics("9").get("calls")).isEqualTo(List.of());
            var calls=new ObjectMapper().valueToTree(api.metrics(null)).path("calls");
            assertThat(calls.size()).isEqualTo(1);
            assertThat(calls.get(0).path("sessionKey").asText()).matches("[a-f0-9]{64}");
            assertThat(calls.toString()).doesNotContain("private-session");
            assertThat(calls.get(0).path("inp").asInt()).isEqualTo(7);
            assertThat(calls.get(0).path("firstAccepted").asBoolean()).isTrue();
            assertThat(new MetricsProjects(api).summarize(0).rows().getFirst().estimated()).isZero();
            db.update("INSERT INTO agent_price_estimate VALUES(?,?,?)",calls.get(0).path("id").asText(),"demo",0.25);
            var summary=new MetricsProjects(api).summarize(0);
            var total=summary.rows().getFirst();
            assertThat(total.priced()).isOne();
            assertThat(total.usd()).isEqualTo(0.1);
            assertThat(total.estimated()).isOne();
            assertThat(total.estimateUsd()).isEqualTo(0.25);
            assertThat(total.tokens()).isEqualTo(14);
            assertThat(new ObjectMapper().writeValueAsString(summary)).doesNotContain("task","reportSha","revision","private");
            assertThat(calls.toString()).doesNotContain("private");
            assertThatThrownBy(()->api.metrics("bad")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally { ds.destroy(); }
    }
}
