package com.zipe.aiteam.slack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.flow.TeamDefinition.*;
import com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult;
import com.zipe.aiteam.task.Task;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class RoleProgressTest {
    final SlackNotifier slack = mock(SlackNotifier.class);
    final RoleProgress progress = new RoleProgress(slack,300);
    final Task task = new Task("42","channel","parent","user","private request");
    final Role author = role("writer"), checker = role("reader"), alternate = role("alternate");
    final Node node = mock(Node.class);
    final FlowRun flow;
    final List<String> events = new CopyOnWriteArrayList<>();

    static Role role(String account) {
        return new Role(account,"cli","model","prompt",account,"app",List.of(),null,null);
    }

    RoleProgressTest() {
        var team = mock(TeamDefinition.class);
        when(team.entry()).thenReturn("work");
        when(team.roles()).thenReturn(Map.of("write", author,"verify",checker,"delegate",alternate));
        when(team.nodes()).thenReturn(Map.of("work",node));
        when(node.role()).thenReturn("write");
        when(node.gate()).thenReturn(Gate.IMPLEMENTATION);
        when(node.protectedPathFallback()).thenReturn(new Fallback("delegate",List.of("docs/**")));
        flow = new FlowRun(new Snapshot("rev",team,"repo",Map.of()));
        when(slack.progress()).thenReturn(progress);
        when(slack.independent(author)).thenReturn(true);
        when(slack.independent(checker)).thenReturn(true);
        when(slack.mentionConfigured(author)).thenReturn("<@U123>");
        when(slack.postConfigured(any(),eq("channel"),eq("parent"),anyString())).thenAnswer(i -> {
            Role role = i.getArgument(0);
            events.add("post " + role.name() + " " + i.getArgument(3));
            return "ts-" + role.name();
        });
        when(slack.updateConfigured(any(),eq("channel"),anyString(),anyString())).thenAnswer(i -> {
            Role role=i.getArgument(0);
            events.add("edit " + role.name() + " " + i.getArgument(2) + " " + i.getArgument(3));
            return true;
        });
    }

    @Test void systemProgressUsesMainAppAndNeverMentionsProjectReviewer() throws Exception {
        var team=flow.snapshot.definition();
        var system=new Role("AI Team｜獨立查核","codex","model","prompt",null,null,List.of("Read"),"medium",null);
        when(team.systemAgents()).thenReturn(mock(com.zipe.aiteam.agents.AgentPolicy.class));
        when(team.roles()).thenReturn(Map.of("system_inspector",system,"verify",checker));
        when(slack.post(eq(SlackNotifier.Identity.SYSTEM),eq("channel"),eq("parent"),anyString())).thenReturn("system-ts");
        run("system_inspector","LIVE_REVIEW","ADVICE");
        progress.flush();
        verify(slack).post(eq(SlackNotifier.Identity.SYSTEM),eq("channel"),eq("parent"),contains("獨立查核｜五問風險分析"));
        verify(slack,atLeastOnce()).updateSystemProgress(eq("channel"),eq("system-ts"),anyString());
        verify(slack,never()).postConfigured(any(),any(),any(),any());
    }

    @AfterEach void close() { progress.close(); }

    RuntimeResult run(String actor, String kind, String verdict) {
        try (var call = RoleProgress.begin(slack,task,flow,actor,kind)) {
            var result = new RuntimeResult("s","private request",new ObjectMapper().createObjectNode()
                    .put("verdict",verdict).put("summary","private request"),null,false,null,null,null);
            call.returned(result);
            return result;
        }
    }

    @Test void interruptedReviewKeepsBothRealIdentitiesAndNeverClaimsApproval() throws Exception {
        run("delegate","STAGE","COMPLETED");
        run("write","STAGE","COMPLETED");
        try (var review = new RoleProgress.Review(slack,task,flow,(actor,data)->run(actor,"OBSERVER","ALIGNED"))) {
            review.inspect("verify","private request");
            review.inspect("verify","private request");
            // 兩次回覆都未被採納，離開核對範圍時沒有決定。
        }
        progress.flush();
        assertThat(events.stream().filter(e->e.startsWith("post"))).hasSize(2);
        assertThat(events.getFirst()).contains("post writer","切換工具");
        assertThat(events).anySatisfy(e->assertThat(e).contains("edit writer ts-writer","交回結果"));
        assertThat(events.getLast()).contains("edit reader ts-reader","<@U123>","核對中斷");
        assertThat(String.join("",events)).doesNotContain("private request","核對通過","alternate","ALIGNED");
    }

    @Test void onlyValidatedDecisionMayAnnounceConfirmation() throws Exception {
        for (String block : Arrays.asList("private request",null)) {
            try (var review = new RoleProgress.Review(slack,task,flow,(actor,data)->run(actor,"OBSERVER","ALIGNED"))) {
                review.inspect("verify","");
                assertThat(review.decided(block)).isEqualTo(block);
            }
            progress.flush();
            assertThat(events.getLast()).contains(block==null?"核對通過":"核對受阻").doesNotContain("private request");
        }
    }

    @Test void respectsConfigurationAndDoesNotDuplicateDirectReplies() throws Exception {
        when(slack.independent(checker)).thenReturn(false);
        run("verify","CONSULT","COMPLETED");
        flow.dialogue=true;
        run("write","STAGE","COMPLETED");
        progress.flush();
        assertThat(events).isEmpty();
    }

    @Test void failedDeliveryDoesNotChangeResultAndNextInvocationRecovers() throws Exception {
        doThrow(new IllegalStateException("offline")).doReturn("ts-writer").when(slack)
                .postConfigured(eq(author),anyString(),anyString(),anyString());
        run("write","STAGE","BLOCKED");
        run("write","STAGE","BLOCKED");
        progress.flush();
        assertThat(events.getLast()).contains("ts-writer","已回報受阻");
    }

    @Test void overlappingCallsKeepOneMessageAndHeartbeatStopsOnExit() throws Exception {
        try (var main=RoleProgress.begin(slack,task,flow,"write","STAGE")) {
            run("write","LIVE_REVIEW","PASS");
            progress.flush();
            assertThat(events).hasSize(1);
            progress.heartbeat();
            assertThat(events.getLast()).contains("ts-writer","執行中");
        }
        progress.flush();
        progress.heartbeat();
        assertThat(events.getLast()).contains("執行中斷");
        assertThat(events).hasSize(3);
    }

    @Test void frozenBotReferenceMustBeIndependentOfMainAccount() {
        var props = mock(com.zipe.aiteam.config.AiTeamProperties.class);
        when(props.slackBotToken()).thenReturn("fixture-main");
        when(props.secretReference(author.botTokenEnv())).thenReturn("", "fixture-main", "fixture-role");
        var notifier = new SlackNotifier(props);
        try {
            assertThat(notifier.independent(author)).isFalse();
            assertThat(notifier.independent(author)).isFalse();
            assertThat(notifier.independent(author)).isTrue();
        } finally { notifier.stopPrivateQueue(); }
    }

    @Test void blockedReportsAndUnknownMentionsStaySafe() throws Exception {
        when(slack.mentionConfigured(author)).thenReturn("<!channel>");
        run("write","STAGE","COMPLETED");
        run("verify","CONSULT","BLOCKED");
        progress.flush();
        assertThat(events.getLast()).contains("協作查證","受阻");
        assertThat(events).allMatch(e -> !SlackAudience.restricted(e) && !e.contains("<!channel>"));
    }

    @Test void genericDocumentTeamHasItsOwnThreadAndRole() throws Exception {
        when(node.gate()).thenReturn(Gate.REVIEW);
        run("verify","STAGE","COMPLETED");
        flow.visits.put("work",2);
        run("verify","STAGE","COMPLETED");
        progress.flush();
        assertThat(events.stream().filter(e->e.startsWith("post reader") && e.contains("審查"))).hasSize(2);
    }
}
