package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.AgentRuntime;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompletionReviewTest {
    @TempDir Path tmp;
    final ObjectMapper json=new ObjectMapper();
    final WorkspaceManager ws=mock(WorkspaceManager.class);
    final TeamDefinition.Node node=mock(TeamDefinition.Node.class);
    FlowRun flow;
    final String diff="diff --git a/api b/api\n-old\n+changed";
    final CompletionReview.Start start=new CompletionReview.Start("base","{\"scope\":{\"non_goals\":[\"keep API\"]}}","");
    @BeforeEach void setup() {
        var snapshot=mock(TeamDefinition.Snapshot.class);
        var team=mock(TeamDefinition.class);
        when(snapshot.definition()).thenReturn(team);
        when(team.roles()).thenReturn(Map.of("watch",mock(TeamDefinition.Role.class)));
        when(node.kind()).thenReturn(TeamDefinition.Kind.AGENT);
        when(node.gate()).thenReturn(TeamDefinition.Gate.IMPLEMENTATION);
        when(node.role()).thenReturn("worker");
        flow=new FlowRun(snapshot);
        flow.taskContract=true;
        flow.observerRole="watch";
        flow.node="work";
        flow.observeDriftBudget=0;
        flow.observerChecksUsed=9;
    }
    ObjectNode aligned() {
        var result=json.createObjectNode().put("verdict","ALIGNED").put("contract_quote","").put("diff_line","")
                .put("evidence","實際檔案符合本步契約");
        result.putArray("checks");
        return result;
    }
    AgentRuntime.RuntimeResult response(JsonNode reply) {
        return new AgentRuntime.RuntimeResult("session","",reply,null,false,null,null,null);
    }
    String check(CompletionReview.Observer observer) throws Exception {
        return CompletionReview.check(flow,node,start,ws,"42",json.createObjectNode(),observer,(actor,data)->{});
    }
    @Test void requiresExactContractAndDiffEvidence() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var reply=aligned().put("verdict","DRIFTING").put("contract_quote","keep API")
                .put("diff_line","+changed").put("evidence","公開 API 已被更名");
        assertThat(check((a,d)->response(reply))).contains("keep API","+changed");
        reply.put("contract_quote","HIGH");
        assertThatThrownBy(()->check((a,d)->response(reply))).hasMessageContaining("尚未確認偏差");
        reply.put("contract_quote","keep API").put("diff_line","+invented");
        assertThatThrownBy(()->check((a,d)->response(reply))).hasMessageContaining("尚未確認偏差");
    }
    @Test void advisoryHintsCannotBecomeContractAndRepeatedProofCannotOrderRework() throws Exception {
        flow.executionRecovery=true;
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var reply=aligned().put("verdict","DRIFTING").put("contract_quote","keep API")
                .put("diff_line","+changed").put("evidence","公開 API 已被更名");
        assertThat(check((a,d)->response(reply))).contains("keep API");
        reply.put("evidence","同一問題的新說法");
        assertThat(check((a,d)->response(reply))).contains("交分流","不重複要求返工");
        when(ws.implementationDiff("42","base")).thenReturn(diff+"\n+new");
        assertThat(check((a,d)->response(reply))).contains("keep API");
        var core=json.readTree(start.contract());
        ((ObjectNode)core).putObject("technical_handoff").put("unverified","only a hint");
        reply.put("contract_quote","only a hint");
        assertThatThrownBy(()->CompletionReview.validate(reply,core,diff,json.createArrayNode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void everyAttemptChecksAdviceRegardlessOfBudget() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        flow.advisoryReview=true;
        flow.requirementSeal=new RequirementReview.Seal("42","req","cfg","baseline","draft",null,null);
        var data=json.readTree("{\"suggestions\":[{\"id\":\"S-1\",\"priority\":\"HIGH\"}]}");
        flow.requirementReviews.add(new RequirementReview.Entry("42",0,"req","cfg","draft","risk","m","t",1,
                "ADVICE","",Map.of(),Map.of(),Map.of(),null,data));
        var calls=new AtomicInteger();
        for(int i=0;i<4;i++) assertThat(check((actor,input)->{
            assertThat(actor).isEqualTo("watch");
            assertThat(input).contains("HIGH","+changed","keep API");
            calls.incrementAndGet();
            var reply=aligned();
            reply.withArray("checks").addObject().put("id","S-1").put("evidence","此項屬下一步，無違約");
            return response(reply);
        })).isNull();
        assertThat(calls.get()).isEqualTo(4);
        assertThat(flow.observerChecksUsed).isEqualTo(9);
        assertThatThrownBy(()->check((a,d)->response(aligned()))).hasMessageContaining("核對未完成");
    }
    @Test void retryOnlyObserverAndNeverAcceptMissingOrChangedEvidence() throws Exception {
        when(ws.implementationDiff("42","base")).thenReturn(diff);
        var count=new AtomicInteger();
        assertThat(check((a,d)->{
            if (count.incrementAndGet()==1) throw new java.util.concurrent.TimeoutException();
            return response(aligned());
        })).isNull();
        assertThat(count.get()).isEqualTo(2);
        assertThatThrownBy(()->check((a,d)->response(aligned().put("verdict","UNVERIFIED")))).hasMessageContaining("核對未完成");
        when(ws.implementationDiff("42","base")).thenReturn(diff,"other");
        assertThatThrownBy(()->check((a,d)->response(aligned()))).hasMessageContaining("核對未完成");
        flow.taskContract=false;
        assertThat(check((a,d)->{throw new AssertionError();})).isNull();
    }
    String git(Path repo,String... args) throws Exception {
        var cmd=new ArrayList<>(List.of("git","-c","user.name=Test","-c","user.email=test@example.invalid","-c","commit.gpgsign=false"));
        cmd.addAll(List.of(args));
        var p=new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        var output=new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(output).isZero();
        return output;
    }
    @Test void actualGitPatchIncludesAllWorkWithoutStagingNewFiles() throws Exception {
        var props=mock(AiTeamProperties.class);
        when(props.workspacesPath()).thenReturn(tmp);
        when(props.gitTimeout()).thenReturn(java.time.Duration.ofSeconds(10));
        var manager=new WorkspaceManager(props);
        Path repo=Files.createDirectories(manager.pathFor("42"));
        git(repo,"init");
        Files.writeString(repo.resolve("tracked"),"before\n");
        git(repo,"add",".");git(repo,"commit","-m","base");
        String base=manager.headSha("42");
        assertThat(manager.implementationDiff("42",base)).isBlank();
        Files.writeString(repo.resolve("tracked"),"committed\n");
        git(repo,"commit","-am","update");
        Files.writeString(repo.resolve("staged"),"staged data\n");git(repo,"add","staged");
        Files.writeString(repo.resolve("tracked"),"committed\ndirty\n");
        Files.writeString(repo.resolve("new file"),"new data\n");
        assertThat(manager.implementationDiff("42",base)).contains("-before","+committed","+dirty","+new data","+staged data");
        assertThat(git(repo,"ls-files","--others","--exclude-standard")).contains("new file");
        assertThat(manager.uncommittedPaths("42")).contains("new file","tracked","staged");
    }
}
