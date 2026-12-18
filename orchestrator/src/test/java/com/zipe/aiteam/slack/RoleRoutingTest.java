package com.zipe.aiteam.slack;

import com.slack.api.model.event.AppMentionEvent;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.*;
import org.junit.jupiter.api.*;
import java.util.Set;
import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.request.chat.ChatPostEphemeralRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class RoleRoutingTest {
    AiTeamProperties props = mock(AiTeamProperties.class);
    TaskOrchestrator app = mock(TaskOrchestrator.class);
    TaskStore store = mock(TaskStore.class);
    SlackNotifier slack = mock(SlackNotifier.class);
    SlackListener listener = new SlackListener(props, app, slack, store, mock(AuditLog.class));
    AppMentionEvent event = new AppMentionEvent();

    @Test void personalSettingsNeverDispatchWork() {
        event.setText("<@SYS> 開發者模式 開啟");
        listener.handleMention("enable", event, SlackNotifier.Identity.SYSTEM);
        verify(slack).developerCommand("C1", "U1", "t", "開啟");
        event.setChannel("C2");
        listener.handleMention("wrong", event, SlackNotifier.Identity.SYSTEM);
        event.setChannel("C1"); event.setUser("U2");
        listener.handleMention("denied", event, SlackNotifier.Identity.SYSTEM);
        verify(slack, times(1)).developerCommand(any(), any(), any(), any());
        verifyNoInteractions(app);
    }

    @Test void personalUpdatesIsolateUsersChannelsAndSessions() throws Exception {
        when(props.channelId()).thenReturn("");
        when(props.allowedUsers()).thenReturn(Set.of("U1", "U2"));
        var client = mock(MethodsClient.class);
        var response = mock(com.slack.api.methods.response.chat.ChatPostEphemeralResponse.class);
        when(response.isOk()).thenReturn(true);
        when(client.chatPostEphemeral(any(ChatPostEphemeralRequest.class))).thenReturn(response);
        var jobs = new java.util.ArrayDeque<Runnable>();
        var mode = new DeveloperMode(props, () -> client, jobs::add);
        mode.command("C1", "U1", "t", "開啟");
        mode.command("C2", "U2", "t", "開啟");
        mode.command("C1", "U2", "t", "狀態");
        mode.command("C1", "U2", "t", "錯誤選項");
        clearInvocations(client);
        mode.progress("C1", "parent", () -> "階段統計");
        jobs.remove().run();
        verify(client).chatPostEphemeral(argThat((ChatPostEphemeralRequest r) ->
                "C1".equals(r.getChannel()) && "U1".equals(r.getUser()) && "parent".equals(r.getThreadTs())
                        && "階段統計".equals(r.getText())));
        mode.progress("C1", "parent", () -> "之前的通知");
        mode.command("C1", "U1", "t", "關閉");
        mode.progress("C1", "parent", () -> "已關閉");
        mode.command("C1", "U1", "t", "開啟");
        new DeveloperMode(props, () -> client, jobs::add).progress("C1", "parent", () -> "重啟");
        clearInvocations(client);
        jobs.remove().run();
        assertThat(jobs).isEmpty();
        verifyNoInteractions(client);
    }

    @Test void failedEphemeralNeverFallsBackToChannel() throws Exception {
        var client = mock(MethodsClient.class);
        when(client.chatPostEphemeral(any(ChatPostEphemeralRequest.class))).thenThrow(new java.io.IOException());
        var mode = new DeveloperMode(props, () -> client, Runnable::run);
        mode.command("C1", "U1", "t", "開啟");
        mode.progress("C1", "parent", () -> "五問與資安");
        verify(client).chatPostEphemeral(argThat((ChatPostEphemeralRequest r) -> SlackAudience.PRIVATE.equals(r.getText())));
        verify(client, times(2)).chatPostEphemeral(any(ChatPostEphemeralRequest.class));
        verifyNoMoreInteractions(client);
    }

    @Test void developerSummaryOnlyIncludesCounts() {
        var task = mock(Task.class);
        when(task.id()).thenReturn("42");
        when(task.slackChannel()).thenReturn("C1");
        when(task.slackThreadTs()).thenReturn("parent");
        var flow = new com.zipe.aiteam.flow.FlowRun();
        flow.node = "hidden"; flow.visits.put(flow.node, 3); flow.repeats.put(flow.node, 2);
        var node = mock(com.zipe.aiteam.flow.TeamDefinition.Node.class);
        when(node.gate()).thenReturn(com.zipe.aiteam.flow.TeamDefinition.Gate.VERIFICATION);
        var report = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("summary", "資安");
        report.putArray("scenario_results").addObject().put("status", "PASS").put("name", "五問");
        SlackAudience.milestone(slack, task, flow, node, report, "秘密", "hidden", true);
        verify(slack).developerProgress(eq("C1"), eq("parent"), argThat(summary -> {
            assertThat(summary.get()).contains("驗收重送", "第 3 次", "重試 1 次", "通過 1 項")
                    .doesNotContain("hidden", "資安", "五問", "秘密");
            return true;
        }));
        verifyNoMoreInteractions(slack);
    }

    @BeforeEach void setup() {
        when(props.allowedUsers()).thenReturn(Set.of("U1", "BOTUSER")); when(props.channelId()).thenReturn("C1");
        when(store.markEventSeen(anyString())).thenReturn(true);
        when(slack.mention(SlackNotifier.Identity.QA)).thenReturn("<@QA>");
        when(slack.mention(SlackNotifier.Identity.BACKEND)).thenReturn("<@BE>");
        when(slack.isAgentUser("BOTUSER")).thenReturn(true);
        event.setUser("U1"); event.setChannel("C1"); event.setTs("t"); event.setText("<@QA> 要測哪些情境？");
    }
    @AfterEach void close() { listener.stop(); }
    void send() { listener.handleMention("event", event, SlackNotifier.Identity.QA); }
    @Test void allowedHumanDispatchesToExactRoleAndThread() {
        event.setThreadTs("parent"); send();
        verify(app).requestRole(SlackNotifier.Identity.QA, "C1", "parent", "U1", "要測哪些情境？");
        verify(app, never()).createAndSubmit(any(), any(), any(), any());
    }
    @Test void unauthorizedHumanRejected() { event.setUser("U2"); send(); verifyNoInteractions(app); }
    @Test void otherChannelIgnored() { event.setChannel("C2"); send(); verifyNoInteractions(app); }
    @Test void botMetadataRejectedEvenIfWhitelisted() { event.setBotId("B123"); send(); verifyNoInteractions(app, store); }
    @Test void agentUserRejectedEvenWithoutBotMetadata() { event.setUser("BOTUSER"); send(); verifyNoInteractions(app, store); }
    @Test void duplicateDeliveryDoesNotDispatch() { when(store.markEventSeen("QA:event")).thenReturn(false); send(); verifyNoInteractions(app); }
    @Test void missingEventKeyRejected() { listener.handleMention(null, event, SlackNotifier.Identity.QA); verifyNoInteractions(app, store); }
    @Test void multipleAgentTargetsRejected() { event.setText("<@QA> <@BE> 執行 修改功能"); send(); verifyNoInteractions(app); }
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path home;
    com.slack.api.model.File attachment() {
        var f = new com.slack.api.model.File(); f.setId("F1"); f.setName("log.txt"); f.setSize(10);
        f.setUrlPrivateDownload("https://files.slack.com/files-pri/T1-F1/log.txt"); return f;
    }
    @Test void attachedFilesAreRegisteredAndAppendedForTheReceivingRole() {
        when(app.acceptsSlackFiles()).thenReturn(true); when(props.homePath()).thenReturn(home); when(props.slackFilesMaxBytes()).thenReturn(1024L);
        event.setThreadTs("parent"); event.setFiles(java.util.List.of(attachment())); send();
        verify(app).requestRole(eq(SlackNotifier.Identity.QA), eq("C1"), eq("parent"), eq("U1"),
                argThat(t -> t.startsWith("要測哪些情境？") && t.contains(".ai-team-inbox/C1-parent/t/F1-log.txt")));
        org.assertj.core.api.Assertions.assertThat(home.resolve("slack-files/C1-parent/t/manifest.json")).exists();
    }
    @Test void disabledFilesAreNotHandedToAgentAndUserIsTold() {
        when(app.acceptsSlackFiles()).thenReturn(false);
        event.setFiles(java.util.List.of(attachment())); send();
        verify(app).requestRole(eq(SlackNotifier.Identity.QA), eq("C1"), eq("t"), eq("U1"), argThat(t -> t.contains("未啟用接收附檔")));
        verify(slack).post(eq(SlackNotifier.Identity.SYSTEM), eq("C1"), eq("t"), contains("沒有交給 agent"));
    }
    @Test void messageWithoutFilesIsUnchanged() {
        send();
        verify(app).requestRole(SlackNotifier.Identity.QA, "C1", "t", "U1", "要測哪些情境？");
        verify(app, never()).acceptsSlackFiles();
    }
    @Test void newConfiguredRoleNeedsNoEnumOrSwitchCase() {
        var frontend = SlackNotifier.Identity.of("frontend", "Frontend Agent");
        when(props.identities()).thenReturn(java.util.List.of(SlackNotifier.Identity.SYSTEM, frontend));
        when(slack.mention(frontend)).thenReturn("<@FE>"); event.setText("<@FE> 這頁如何測試？");
        listener.handleMention("new-event", event, frontend);
        verify(app).requestRole(frontend, "C1", "t", "U1", "這頁如何測試？");
    }
}
