package com.zipe.aiteam.slack;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SlackReportTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void transientCheckRetriesButNegativeVerdictIsFinal() throws Exception {
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        var verdict=mapper.createObjectNode().put("key","").put("complete",true).put("readOnly",true).put("supported",false);
        var judge=AnswerPolicy.recovering((r,i)->{
            if (attempts.incrementAndGet()==1) throw new java.io.IOException();
            return verdict;
        },(r,d)->{});
        assertSame(verdict,judge.check("review","input"));
        assertEquals(2,attempts.get());
        assertSame(verdict,judge.check("review","input"));
        assertEquals(3,attempts.get());
        var failed=AnswerPolicy.recovering((r,i)->{attempts.incrementAndGet();return null;},(r,d)->{});
        assertThrows(AnswerPolicy.Unavailable.class,()->failed.check("review","input"));
        assertEquals(5,attempts.get());
    }

    @Test void pausedQuestionShowsWorkflowFactsWithoutDisclosingRejectedText(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        java.nio.file.Files.createDirectory(home.resolve(".git"));
        var flow=new com.zipe.aiteam.flow.FlowRun(com.zipe.aiteam.flow.TeamCatalog.load(
                java.nio.file.Path.of("teams/node-web.json"),key->home.toString()));
        var task=new com.zipe.aiteam.task.Task("42","channel","thread","owner","private");
        task.state(com.zipe.aiteam.task.Task.State.AWAIT_HUMAN);
        var report=mapper.createObjectNode().put("route","question").put("execution_status","COMPLETED")
                .put("summary","沙箱服務位置 https://example.invalid/\n密碼\nprivateValue");
        flow.systemRetries.put(flow.node+":answer-rewrite",1);
        var view=SlackAudience.resultView(task,flow,flow.node,report);
        assertTrue(view.contains("已暫停") && view.contains("改寫 1 次") && view.contains("未取得通過紀錄"));
        assertFalse(view.contains("已完成") || view.contains("privateValue") || SlackAudience.restricted(view));
        assertEquals(view,SlackAudience.outbound(view));
        assertFalse(SlackAudience.resultView(task,flow,"other",report).contains("改寫"));
        assertEquals(com.zipe.aiteam.task.Task.State.AWAIT_HUMAN,task.state());
        assertTrue(flow.receipts.isEmpty());
        assertFalse(SlackAudience.summary(report).contains("privateValue"));
        report.remove("route");
        var rows=report.putArray("scenario_results");
        for (String status:java.util.List.of("PASS","FAIL","BLOCKED")) rows.addObject().put("status",status);
        assertTrue(SlackAudience.summary(report).contains("通過 1 項，失敗 1 項，其他 1 項"));
        report.put("summary","完成檢查\n共三項");
        assertEquals("完成檢查 共三項",SlackAudience.summary(report));
    }

    @Test void semanticSelectionNeedsTwoIndependentChecksAndCurrentPermission(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var dir=java.nio.file.Files.createDirectory(home.resolve("service-context"));
        java.nio.file.Files.createDirectory(home.resolve(".git"));
        var team=com.zipe.aiteam.flow.TeamCatalog.load(java.nio.file.Path.of("teams/node-web.json"),key->home.toString());
        var flow=new com.zipe.aiteam.flow.FlowRun(team);
        var policy=mapper.createObjectNode().put("team",team.definition().id()).put("selector","coordinator").put("reviewer","tester");
        policy.putArray("channels").add("allowed");
        policy.putArray("facts").addObject().put("key","hours").put("description","服務時間").put("text","週一到週五提供服務");
        var file=dir.resolve(team.definition().id()+".answers.json");
        java.nio.file.Files.writeString(file,policy.toString());
        var task=new com.zipe.aiteam.task.Task("12","allowed","t","u","哪些日子能用？");
        var yes=mapper.createObjectNode().put("key","hours").put("complete",true).put("supported",true).put("readOnly",true);
        var tools=java.util.List.of(new com.zipe.aiteam.flow.TeamDefinition.Reference("排程","https://example.org/a"),
                new com.zipe.aiteam.flow.TeamDefinition.Reference("服務日期","https://example.org/b"));
        assertEquals(java.util.List.of(tools.getLast()),AnswerPolicy.references(home,task,flow,tools,(r,i)->{
            assertFalse(i.contains("https:"));
            return yes.deepCopy().put("key","1");
        }));
        assertEquals(tools,AnswerPolicy.references(home,task,flow,tools,(r,i)->yes));
        assertEquals("週一到週五提供服務",AnswerPolicy.route(home,task,flow,(r,i)->yes).orElseThrow().text());
        assertTrue(AnswerPolicy.route(home,task,flow,(r,i)->yes.deepCopy().put("readOnly",r.equals("coordinator"))).isEmpty());
        assertTrue(AnswerPolicy.route(home,task,flow,(r,i)->yes.deepCopy().put("key","unknown")).isEmpty());
        assertNotNull(AnswerPolicy.review(home,task,flow,yes,"收到問題",(r,i)->yes.deepCopy().put("key","").put("supported",false)));
        assertNull(AnswerPolicy.review(home,task,flow,yes,"週一到週五提供服務",(r,i)->yes.deepCopy().put("key","")));
        assertTrue(AnswerPolicy.route(home,task,flow,(r,i)->{
            if (r.equals("tester")) java.nio.file.Files.writeString(file,"{}");
            return yes;
        }).isEmpty());
    }

    @Test void onlyPinnedUserEntryForExactQuestionAndChannel(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var dir=java.nio.file.Files.createDirectory(home.resolve("service-context"));
        var endpoint=mapper.createObjectNode().put("url","https://example.org/ui/").put("probe_url","http://localhost:9000");
        var registration=mapper.createObjectNode().put("target","node-web");
        registration.putArray("access_endpoints").add(endpoint);
        var policy=mapper.createObjectNode().put("target","node-web").put("url",endpoint.path("url").asText());
        policy.putArray("queries").add("服務入口");
        policy.putArray("channels").add("allowed");
        java.nio.file.Files.writeString(dir.resolve("node-web.json"),registration.toString());
        var file=dir.resolve("node-web.slack.json");
        java.nio.file.Files.writeString(file,policy.toString());
        assertEquals("https://example.org/ui/",SlackAnswers.lookup(home,"node-web","allowed","服務入口").orElseThrow());
        assertTrue(SlackAnswers.lookup(home,"node-web","other","服務入口").isEmpty());
        assertTrue(SlackAnswers.lookup(home,"node-web","allowed","服務入口並重啟").isEmpty());
        java.nio.file.Files.writeString(file,policy.put("url","http://localhost:9000").toString());
        assertTrue(SlackAnswers.lookup(home,"node-web","allowed","服務入口").isEmpty());
    }

    @Test void visiblePreviewAndDeliveryRequireActualAnswer() {
        var plan=mapper.createObjectNode();
        plan.putArray("scenarios").addObject().put("criterion","驗證集合完整性").put("expected_result","http://localhost:8080/");
        String preview=SlackAnswers.preview(plan);
        assertTrue(preview.contains("驗證集合完整性") && !preview.contains("localhost"));
        assertFalse(SlackAudience.restricted(preview));
        assertNotNull(SlackAnswers.correction("http://localhost:8080/"));
        assertEquals("",SlackAnswers.visible("密碼\nprivateValue"));
        var slack=org.mockito.Mockito.mock(SlackNotifier.class);
        var task=new com.zipe.aiteam.task.Task("42","c","t","u","查詢");
        assertFalse(SlackAnswers.deliver(slack,task,null,"http://localhost:8080/"));
        org.mockito.Mockito.verifyNoInteractions(slack);
        assertFalse(SlackAnswers.deliver(slack,task,null,"查詢已完成"));
        org.mockito.Mockito.verify(slack,org.mockito.Mockito.times(2)).post(SlackNotifier.Identity.SYSTEM,"c","t","任務 #42｜回答\n查詢已完成");
    }

    @Test void decodesJsonNewlinesWithoutChangingReceipt() throws Exception {
        var report = mapper.readTree("{\"route\":\"implementation\",\"execution_status\":\"COMPLETED\",\"summary\":\"保留既有實作\\n接續文件建置\"}");
        var before = report.deepCopy();
        String text = SlackReport.render(report);
        assertTrue(text.contains("保留既有實作\n接續文件建置"));
        assertTrue(text.contains("還不代表整個任務驗收通過"));
        // 沒有配置資訊時不猜節點名稱的意思，原樣顯示；白話說明由引擎依配置提供。
        assertTrue(text.contains("下一步：\nimplementation"));
        assertTrue(SlackReport.render(report, r -> "交給 Backend Agent 實作修正（" + r + "）")
                .contains("下一步：\n交給 Backend Agent 實作修正（implementation）"));
        assertFalse(text.contains("\\n"));
        assertFalse(text.contains("\"summary\""));
        assertEquals(before, report);
    }

    @Test void preservesNestedCustomFieldsAndLiteralPaths() throws Exception {
        var report = mapper.createObjectNode();
        report.put("summary", "C:\\new\\test <@U123> & \\`git status\\`");
        report.set("custom_findings", mapper.readTree("[{\"issue\":\"缺少文件\",\"severity\":\"HIGH\"}]"));
        String text = SlackReport.render(report);
        assertTrue(text.contains("C:\\new\\test"));
        assertTrue(text.contains("&lt;@U123&gt; &amp; `git status`"));
        assertTrue(text.contains("缺少文件"));
        assertTrue(text.contains("HIGH"));
        assertFalse(text.contains("{\""));
    }

    @Test void handlesMissingAndLongReports() {
        assertEquals("沒有有效報告", SlackReport.render(null));
        var report = mapper.createObjectNode().put("summary", "長".repeat(20000));
        String text = SlackReport.render(report);
        assertTrue(text.length() < 9000);
        assertTrue(text.contains("完整報告保留於任務紀錄"));
    }

    @Test void 摘要只留判定摘要阻礙與後續_其餘欄位不顯示但要說有幾個() throws Exception {
        var report = mapper.readTree("""
                {"verdict":"FAIL","summary":"6/27 情境通過","route":"triage",
                 "scenario_results":[{"id":"SC-01","expected_result":"送信成功"}],
                 "findings":["GreenMail socket 被拒"],"evidence":"mvn -B verify exit 1"}
                """);

        String text = SlackReport.brief(report);

        assertTrue(text.contains("驗收沒過"));
        assertTrue(text.contains("6/27 情境通過"));
        assertTrue(text.contains("下一步：triage"));
        // 未顯示的欄位不能靜靜消失，要讓人知道還有東西可看
        assertTrue(text.contains("還有 3 項細節沒列出來"));
        assertFalse(text.contains("SC-01"));
        assertFalse(text.contains("mvn -B verify"));
    }

    @Test void 阻礙在摘要模式一定看得到() throws Exception {
        var report = mapper.readTree("""
                {"execution_status":"BLOCKED","summary":"無法核實",
                 "blockers":["工作區唯讀，npm ci 失敗","GreenMail 無法建立 socket"]}
                """);

        String text = SlackReport.brief(report);

        assertTrue(text.contains("卡住了，需要處理"));
        assertTrue(text.contains("阻礙 2 項"));
        assertTrue(text.contains("工作區唯讀"));
    }

    @Test void 摘要過長要截斷_但不動原始報告() throws Exception {
        var report = mapper.createObjectNode().put("summary", "長".repeat(3000));
        var before = report.deepCopy();

        String text = SlackReport.brief(report);

        assertTrue(text.length() <= 161);
        assertTrue(text.contains("…"));
        assertEquals(before, report);
    }

    private static final String DECISION_REPORT = """
            {"execution_status":"COMPLETED","route":"human","summary":"%s",
             "human_decision":{"headline":"驗收時發現一個原本就存在的限制","question":"smtps 這次要一起支援嗎？",
               "options":[{"label":"另開任務處理","consequence":"這次照現況完成，smtps 另外追蹤"},
                          {"label":"這次一起支援","consequence":"要改需求、補情境、重跑實作與驗收"}],
               "recommendation":"建議另開任務，因為不是這次改壞的",
               "also_needed":["QA 環境需要補 npm 離線快取"]}}
            """;

    @Test void 決策摘要保留問題和選項影響_省略重複階段摘要() throws Exception {
        var report = mapper.readTree(DECISION_REPORT.formatted("長".repeat(3000)));

        String text = SlackReport.brief(report);

        assertTrue(text.startsWith("*為什麼停下來*"));
        assertTrue(text.contains("smtps 這次要一起支援嗎？"));
        assertTrue(text.contains("A．另開任務處理"));
        assertTrue(text.contains("B．這次一起支援"));
        assertTrue(text.contains("要改需求、補情境、重跑實作與驗收"));
        assertTrue(text.contains("建議另開任務"));
        assertTrue(text.contains("QA 環境需要補 npm 離線快取"));
        assertTrue(text.length() < 250);
        assertFalse(text.contains("長"));
        // 決定事項本身不算「沒列出來的細節」。
        assertFalse(text.contains("human_decision"));
    }

    @Test void 系統擋下報告時摘要以實際阻礙為準() throws Exception {
        var report = mapper.readTree("{\"execution_status\":\"COMPLETED\",\"route\":\"qa\"}");

        String text = SlackReport.blocked(report, "部署連接埠已被占用");

        assertEquals("本階段受阻\n部署連接埠已被占用", text);
        assertTrue(SlackReport.render(report).contains("這個階段做完了"));
    }

    @Test void 完整模式也把決定事項放最前面() throws Exception {
        String text = SlackReport.render(mapper.readTree(DECISION_REPORT.formatted("摘要")));
        assertTrue(text.startsWith("*為什麼停下來*"));
        assertFalse(text.contains("human_decision"));
    }

    @Test void 沒有決定事項時維持原本摘要() throws Exception {
        var report = mapper.readTree("{\"execution_status\":\"COMPLETED\",\"summary\":\"完成\",\"human_decision\":null}");
        assertFalse(SlackReport.hasDecision(report));
        assertFalse(SlackReport.brief(report).contains("需要你決定"));
    }

    @Test void 系統保留的路線一律翻譯_其他名稱不寫死() throws Exception {
        assertTrue(SlackReport.brief(mapper.readTree("{\"route\":\"human\"}")).contains("需要你決定"));
        assertTrue(SlackReport.brief(mapper.readTree("{\"route\":\"end\"}")).contains("結束，不發布"));
        // 任何專案自訂的節點名稱都不應被程式預設翻譯。
        assertTrue(SlackReport.brief(mapper.readTree("{\"route\":\"security_audit\"}")).contains("下一步：security_audit"));
    }

    @Test void 摘要模式同樣要遮蔽與跳脫() throws Exception {
        var report = mapper.createObjectNode().put("summary", "<@U123> & 完成");

        assertTrue(SlackReport.brief(report).contains("&lt;@U123&gt; &amp; 完成"));
        assertEquals("沒有有效報告", SlackReport.brief(null));
    }
}
