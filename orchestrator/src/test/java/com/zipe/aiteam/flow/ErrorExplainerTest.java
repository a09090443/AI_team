package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.runtime.AgentRuntime;
import com.zipe.aiteam.runtime.RuntimeRegistry;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.task.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ErrorExplainerTest {
    @TempDir Path tmp;
    AiTeamProperties props = mock(AiTeamProperties.class);
    RuntimeRegistry runtimes = mock(RuntimeRegistry.class);
    AgentRuntime runtime = mock(AgentRuntime.class);
    AuditLog audit = mock(AuditLog.class);
    ErrorExplainer explainer;
    Task task = new Task("1019", "c", "t", "u", "多組 SMTP 容錯");
    Exception error = new AgentRuntime.RuntimeExecutionException(
            "已確認：Claude Code 回報 error_max_turns，結束碼 1；TOKEN=private123");

    /** #1071 的實際經過：部署報告兩次因同一規則被退回，之後模型逾時才停給人。 */
    static final List<String> HISTORY_1071 = List.of(
            "12-04 22:55 system REJECTED：服務檢查引用未知驗收項目",
            "12-04 22:56 coordinator STATE_CHANGE：自主派工：Assignment[source=triage, node=deploy]",
            "12-04 22:56 system REJECTED：服務檢查引用未知驗收項目",
            "12-04 23:26 system ERROR：任務在「建置服務與可用性檢查」這一步執行時：RuntimeTimedOut: PT30M");

    @BeforeEach void setup() {
        when(props.homePath()).thenReturn(tmp.resolve("home"));
        when(props.userHome()).thenReturn(tmp.resolve("user"));
        when(props.explainerEnabled()).thenReturn(true);
        when(props.explainerModel()).thenReturn("haiku");
        when(runtimes.require("claude-code")).thenReturn(runtime);
        explainer = new ErrorExplainer(props, runtimes, audit);
    }

    AgentRuntime.RuntimeResult answer(String json) throws Exception {
        return new AgentRuntime.RuntimeResult("s1", "", new ObjectMapper().readTree(json), 0.01, false, tmp.resolve("log"), "haiku", null);
    }

    static String json(String who, String todo) {
        return "{\"who_acts\":\"" + who + "\",\"what_happened\":\"agent 在限定步數內沒做完，原因還不確定\","
                + "\"cause_confirmed\":false,\"what_you_can_do\":\"" + todo + "\"}";
    }

    @Test void plainExplanationUsesNoToolsTheConfiguredModelAndMaskedErrorText() throws Exception {
        AtomicReference<AgentRuntime.RuntimeRequest> sent = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> {
            sent.set(c.getArgument(0));
            return answer(json("you", "按「繼續執行」"));
        });

        String text = explainer.explain(task, "任務在「implementation」這一步執行時", error, List.of("繼續執行：現在直接繼續就會開始處理", "告訴它還缺什麼：你寫的內容會進入流程脈絡"));

        assertThat(text).startsWith("*結論：需要你決定下一步*").contains("*卡在哪裡*（原因尚未確認）\nagent 在限定步數內沒做完")
                .contains("*下一步*\n按「繼續執行」")
                .doesNotContain("Exception").doesNotContain("給維護者");
        var request = sent.get();
        assertThat(request.allowedTools()).isEmpty();
        assertThat(request.model()).isEqualTo("haiku");
        assertThat(request.jsonSchema()).isEqualTo(ErrorExplainer.SCHEMA);
        assertThat(request.prompt()).contains("・繼續執行：現在直接繼續就會開始處理\n・告訴它還缺什麼：").contains("error_max_turns")
                .doesNotContain("private123");
        verify(audit).record(eq("1019"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_ERROR), contains("RuntimeExecutionException"));
    }

    /** #1071：說明 agent 看得到被退回的經過，系統問題附上系統產生的維護者摘要，不叫使用者「通知管理者」。 */
    @Test void stopWithHistoryIsJudgedAsSystemProblemAndCarriesAMaintainerNote() throws Exception {
        AtomicReference<AgentRuntime.RuntimeRequest> sent = new AtomicReference<>();
        when(runtime.execute(any(), any())).thenAnswer(c -> {
            sent.set(c.getArgument(0));
            return answer(json("system", "把下方技術摘要貼給 Claude Code 修正，修好後再按「繼續執行」"));
        });

        String text = explainer.explainStop(task, "任務在「建置服務與可用性檢查」這一步停下", "阻礙：服務檢查引用未知驗收項目 TOKEN=private123",
                List.of("繼續執行：照原配置重跑停下的這一步"), new ErrorExplainer.Context("deploy", HISTORY_1071));

        assertThat(sent.get().prompt()).contains("同一原因近期出現 2 次：服務檢查引用未知驗收項目")
                .contains("這個任務最近的紀錄").contains("RuntimeTimedOut").doesNotContain("private123");
        assertThat(ErrorExplainer.RULES).contains("唯一的管理者").contains("不要寫「通知管理者」").contains("who_acts");
        assertThat(text).startsWith("*結論：這是系統問題，Slack 上的選項解決不了，需要修系統*")
                .contains("*給維護者（可直接貼給 Claude Code）*\n```\n任務 #1019 停在節點 deploy")
                .contains("停止原因：阻礙：服務檢查引用未知驗收項目").contains("同一原因近期出現 2 次")
                .contains("近期退回與錯誤：").contains("task_id='1019'")
                .doesNotContain("通知管理者").doesNotContain("private123");
    }

    @Test void stopFallbackKeepsTheRawReasonAndTheMaintainerNote() throws Exception {
        when(runtime.execute(any(), any())).thenThrow(new AgentRuntime.RuntimeExecutionException("quota"));

        String text = explainer.explainStop(task, "情境", "工作區尚有未提交修改", List.of(), new ErrorExplainer.Context("approval", List.of()));

        assertThat(text).startsWith("這一步停下了，自動白話說明暫時無法產生").contains("工作區尚有未提交修改")
                .contains("任務 #1019 停在節點 approval").doesNotContain("通知管理者");
    }

    @Test void briefSystemExplanationPointsToAuditInsteadOfPrintingLogs() throws Exception {
        when(props.briefReports()).thenReturn(true);
        when(runtime.execute(any(), any())).thenAnswer(c -> {
            AgentRuntime.RuntimeRequest request = c.getArgument(0);
            assertThat(java.nio.file.Files.readString(request.systemPromptFile())).contains("障礙與下一步各用一句");
            assertThat(request.prompt()).contains("RuntimeTimedOut");
            return answer(json("system", "把下方技術摘要貼給維護者"));
        });

        String text = explainer.explainStop(task, "部署", "部署連接埠已被占用", List.of(),
                new ErrorExplainer.Context("deploy", HISTORY_1071));

        assertThat(text).startsWith("*需要修正系統*").contains("把任務編號交給維護者查稽核紀錄")
                .doesNotContain("RuntimeTimedOut", "sqlite3", "下方技術摘要");
        assertThat(text.length()).isLessThan(100);
    }

    @Test void repeatedOnlyCountsTheSameRejectionOrErrorTwiceOrMore() {
        assertThat(ErrorExplainer.repeated(HISTORY_1071)).isEqualTo("同一原因近期出現 2 次：服務檢查引用未知驗收項目");
        assertThat(ErrorExplainer.repeated(HISTORY_1071.subList(1, 4))).isEmpty();
        assertThat(ErrorExplainer.repeated(null)).isEmpty();
    }

    @Test void runtimeFailureFallsBackToAFixedPlainSentence() throws Exception {
        when(runtime.execute(any(), any())).thenThrow(new AgentRuntime.RuntimeExecutionException("quota"));

        String text = explainer.explain(task, "情境", error, List.of());

        assertThat(text).startsWith("這一步因系統錯誤停下，自動白話說明暫時無法產生。").contains("error_max_turns")
                .contains("給維護者（可直接貼給 Claude Code）").contains("任務 #1019").doesNotContain("通知管理者")
                .doesNotContain("Exception").doesNotContain("private123");
    }

    /** #1042：帳號被拒時說明 agent 用同一個帳號必定失敗，改用固定中文說明，不呼叫模型。 */
    @Test void providerAccessDeniedUsesFixedPlainTextWithoutCallingAModel() throws Exception {
        var denied = new com.zipe.aiteam.runtime.ProviderAccessDenied(com.zipe.aiteam.runtime.ProviderAccessDenied.Kind.ORGANIZATION,
                "claude-code", "供應商拒絕存取：Your organization has disabled Claude subscription access");

        String text = explainer.explain(task, "任務在「分析」這一步執行時", new RuntimeException("wrap", denied), List.of());

        assertThat(text).startsWith("*AI 服務帳號無法使用*").contains("系統管理者").doesNotContain("Your organization");
        verify(runtime, never()).execute(any(), any());
        verify(audit).record(eq("1019"), eq(AuditLog.ACTOR_SYSTEM), eq(AuditLog.ACTION_ERROR), contains("Your organization"));
    }

    @Test void explainerOwnAccountFailureDoesNotPasteEnglishOriginal() throws Exception {
        when(runtime.execute(any(), any())).thenThrow(new com.zipe.aiteam.runtime.ProviderAccessDenied(
                com.zipe.aiteam.runtime.ProviderAccessDenied.Kind.LOGIN, "claude-code", "Not logged in · Please run /login"));

        String text = explainer.explain(task, "情境", error, List.of());

        assertThat(text).contains("產生說明用的 AI 服務帳號目前無法使用").contains("給維護者").doesNotContain("通知管理者")
                .doesNotContain("Not logged in");
    }

    @Test void incompleteAnswerFallsBack() throws Exception {
        when(runtime.execute(any(), any())).thenReturn(answer("{\"what_happened\":\"只有一段\"}"));
        assertThat(explainer.explain(task, "情境", error, List.of())).startsWith("這一步因系統錯誤停下");
        // 少了誰要處理的判斷也不採用：訊息開頭的結論是這次修正的重點。
        when(runtime.execute(any(), any())).thenReturn(answer(json("you", "x").replace("\"who_acts\":\"you\",", "")));
        assertThat(explainer.explain(task, "情境", error, List.of())).startsWith("這一步因系統錯誤停下");
    }

    @Test void disabledExplainerNeverCallsAModel() throws Exception {
        when(props.explainerEnabled()).thenReturn(false);

        assertThat(explainer.explain(task, "情境", error, List.of())).startsWith("這一步因系統錯誤停下");
        verify(runtime, never()).execute(any(), any());
    }
}
