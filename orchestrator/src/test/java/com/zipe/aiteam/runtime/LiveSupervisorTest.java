package com.zipe.aiteam.runtime;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.store.AuditLog;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class LiveSupervisorTest {
    @TempDir Path dir;
    final List<String> audit = Collections.synchronizedList(new ArrayList<>());
    LiveSupervisor monitor(boolean ai) {
        return new LiveSupervisor(new AiTeamProperties() {
            @Override public Path logsPath() { return dir; }
        }, new AuditLog(null) {
            @Override public void record(String task, String actor, String action, String detail) { audit.add(detail); }
        }, true, ai);
    }

    @Test void dispatchRequestsEvidenceUsingTheExistingSlot() throws Exception {
        var runtime=org.mockito.Mockito.mock(AgentRuntime.class);
        Files.createDirectories(dir.resolve("66"));
        var m=monitor(true);
        var assessment=m.assessDecision(runtime,new LiveSupervisor.Subject("66","plan",dir,"model",null),
                "核對指南","已有收據",false,true,req -> {
                    assertThat(req.jsonSchema()).contains("NEEDS_EVIDENCE");
                    assertThat(Files.readString(req.systemPromptFile())).contains("必要性","反證","豁免");
                    var out=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                            .put("verdict","NEEDS_EVIDENCE").put("concern","CONTRACT").put("evidence","查核版本");
                    return new AgentRuntime.RuntimeResult(null,null,out,null,false,null,null,null);
                });
        assertThat(m.decision("66","plan",LiveSupervisor.Priority.DISPATCH,"facts",f -> assessment))
                .contains(LiveSupervisor.Concern.NEEDS_EVIDENCE);
        assertThat(audit.toString()).contains("NEEDS_EVIDENCE","查核版本");
        assertThat(m.decision("66","plan",LiveSupervisor.Priority.DISPATCH,"facts",f -> {throw new AssertionError();})).isEmpty();
    }

    @Test void preservesIncidentReasonEvenWhenAligned() throws Exception {
        var runtime=org.mockito.Mockito.mock(AgentRuntime.class);
        Files.createDirectories(dir.resolve("43"));
        var result=monitor(true).assessDecision(runtime,new LiveSupervisor.Subject("43","planning",dir,"model",null),
                "更新文件","異議",req -> {
                    assertThat(Files.readString(req.systemPromptFile())).contains("雙向核對");
                    var output=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                            .put("verdict","ALIGNED").put("concern","OTHER").put("evidence","缺少交付證據");
                    return new AgentRuntime.RuntimeResult(null,null,output,null,false,null,null,null);
                });
        assertThat(result.evidence()).isEqualTo("缺少交付證據");
    }

    private String event(String command, int exit) {
        return "{\"type\":\"item.completed\",\"item\":{\"type\":\"command_execution\",\"command\":\""
                + command + "\",\"exit_code\":" + exit + "}}\n";
    }

    @Test void inFlightRecheckBeforeStageReturnsAndNoSecondChargeOnResume() throws Exception {
        var calls = new AtomicInteger();
        var probes = new AtomicInteger();
        var monitor = monitor(true);
        String data = event("private-input",7) + event("diagnose",0) + event("private-input",7);
        try (var watch = monitor.prepare("1","start","codex")) {
            assertThat(LiveSupervisor.instructions(watch)).contains("supervision-");
            watch.verifyWith(() -> { probes.incrementAndGet(); return "Agent VM 200"; });
            LiveSupervisor.start(watch, id -> {}, facts -> {
                assertThat(facts).contains("Agent VM 200").doesNotContain("private-input");
                calls.incrementAndGet();
                return "DRIFTING";
            });
            // 檔案系統自動寫入的 mtime 可能落後 Instant.now() 一個時鐘刻度。
            // 明確標記本輪產生的事件，保留正式監督的舊檔過濾及原等待上限。
            Path events = Files.writeString(dir.resolve("1/start.codex.jsonl"), data);
            Files.setLastModifiedTime(events, java.nio.file.attribute.FileTime.from(Instant.now()));
            for (int i=0; i<100 && !audit.toString().contains("判定偏離"); i++) Thread.sleep(100);
            assertThat(audit.toString()).contains("同一操作", "Agent VM 200", "判定偏離").doesNotContain("private-input");
            assertThat(probes.get()).isOne();
        }
        try (var next = monitor(true).prepare("1","build","codex")) {
            next.events.read(dir.resolve("1/start.codex.jsonl"), Instant.EPOCH);
            next.check(12, f -> { calls.incrementAndGet(); return "ALIGNED"; });
            assertThat(calls.get()).isOne();
        }
    }

    @Test void repeatedVisitGetsEarlyGuidanceAndDriftEvidenceWithoutClaimingAcknowledgment() throws Exception {
        try (var w=monitor(true).prepare("42","work","codex")) {
            w.prepareHandoff("context",Set.of("work"),2);
            assertThat(LiveSupervisor.instructions(w)).contains("第 2 次到訪","執行前比對");
            assertThat(audit.toString()).contains("派工前提醒").doesNotContain("已收訖");
            w.events.read(Files.writeString(dir.resolve("failure"),event("probe",7)+event("probe",7)),Instant.EPOCH);
            w.check(3,facts->{
                w.explain(new LiveSupervisor.Assessment("DRIFTING",LiveSupervisor.Concern.CONTRACT,"收據 A 與當輪契約不同"));
                return "DRIFTING";
            });
            assertThat(audit.toString()).contains("收據 A 與當輪契約不同","停止原重試路線").doesNotContain("已行動");
            assertThat(w.block()).isPresent();
        }
    }

    @Test void singleConflictingResultProbesAndCallsModelOnce() throws Exception {
        try (var w = monitor(true).prepare("42","deploy","codex")) {
            w.receipts(() -> List.of(new com.zipe.aiteam.flow.OperationJobs.Job("id","exec","sandbox","SUCCEEDED",
                    "head",Instant.now().getEpochSecond(),0,null,null,null,null)));
            w.verifyWith(() -> "Agent VM HTTP 200");
            w.events.read(Files.writeString(dir.resolve("failure"), event("probe",7)),Instant.EPOCH);
            w.check(3, facts -> { assertThat(facts).contains("HTTP 200"); return "ALIGNED"; });
            w.check(4, facts -> { throw new AssertionError(); });
            assertThat(audit).hasSize(4);
            assertThat(audit.toString()).contains("成功作業收據","HTTP 200");
        }
    }

    @Test void liveReviewSeparatesObserverToolsFromSubjectAndRunningOperations() throws Exception {
        var runtime=org.mockito.Mockito.mock(AgentRuntime.class);
        Files.createDirectories(dir.resolve("43"));
        var policy=new com.zipe.aiteam.sandbox.SandboxPolicy(List.of(dir),List.of(),4096,400,512,true);
        var main=new AgentRuntime.RuntimeRequest("43","compile",dir,dir.resolve("prompt"),"main",
                List.of("Write","Bash(npm *)"),null,null,50,java.time.Duration.ofMinutes(10),policy,"model");
        var result=monitor(true).assessLive(runtime,main,"build","進行中 web-build",req->{
            assertThat(req.role()).isEqualTo("compile.live");
            assertThat(req.allowedTools()).containsExactly("Read","Grep","Glob");
            assertThat(req.prompt()).contains("受監督的主呼叫","[Write, Bash]","進行中 web-build","完成事件的間隔");
            var output=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                    .put("verdict","ALIGNED").put("evidence","仍在執行");
            return new AgentRuntime.RuntimeResult(null,null,output,null,false,null,null,null);
        });
        assertThat(result.verdict()).isEqualTo("ALIGNED");
    }

    @Test void independentReviewHasFreshSessionReadOnlyPolicyAndBoundedContext() throws Exception {
        var runtime = org.mockito.Mockito.mock(AgentRuntime.class);
        var monitor = monitor(true);
        Files.createDirectories(dir.resolve("43"));
        var policy = new com.zipe.aiteam.sandbox.SandboxPolicy(List.of(dir),List.of(),4096,400,512,true);
        var main = new AgentRuntime.RuntimeRequest("43","compile",dir,dir.resolve("prompt"),"main",
                List.of("Write"),null,"existing",50,java.time.Duration.ofMinutes(10),policy,"model");
        var verdict = monitor.assess(runtime,main,"x".repeat(5000),"重複失敗", req -> {
            assertThat(req.sandboxPolicy().writablePaths()).doesNotContain(dir);
            assertThat(req.sandboxPolicy().localTestNetwork()).isFalse();
            assertThat(req.allowedTools()).containsExactly("Read","Grep","Glob");
            assertThat(req.resumeSessionId()).isNull();
            assertThat(req.maxTurns()).isEqualTo(2);
            assertThat(req.timeout().toSeconds()).isEqualTo(60);
            assertThat(req.prompt().length()).isLessThan(900);
            var output = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                    .put("verdict","DRIFTING").put("evidence","不可執行的模型文字");
            return new AgentRuntime.RuntimeResult(null,null,output,null,false,null,null,null);
        });
        assertThat(verdict).isEqualTo("DRIFTING");
    }

    @Test void undeclaredToolGetsAnEarlyReminderWithoutCallingAModel() throws Exception {
        try (var w=monitor(true).prepare("42","design","claude-code")) {
            w.tools(List.of("Read","Grep","Glob"));
            Path p=Files.writeString(dir.resolve("tool-events"),"""
                {"timestamp":"2026-01-01T00:00:00Z","message":{"content":[{"type":"tool_use","name":"Bash","id":"a","input":{"command":"private"}}]}}
                """);
            w.events.read(p,Instant.EPOCH);
            assertThat(w.events.alert()).contains("不在本輪宣告").doesNotContain("private");
            w.check(1, f -> {throw new AssertionError();});
        }
    }

    @Test void healthyShortJobIsFreeAndLongJobReviewedOnce() throws Exception {
        assertThat(LiveSupervisor.instructions(LiveSupervisor.OFF.prepare("2","test","codex"))).isEmpty();
        try (var w = monitor(true).prepare("2","test","codex")) {
            Path p = Files.writeString(dir.resolve("events"), "bad\n" + event("build",1) + event("build",0) + event("build",1));
            w.events.read(p,Instant.EPOCH);
            w.events.read(p,Instant.EPOCH);
            w.check(299, f -> {throw new AssertionError();});
            assertThat(audit).isEmpty();
            w.check(300, f -> "ALIGNED");
            w.check(600, f -> {throw new AssertionError();});
            assertThat(audit).hasSize(3);
            assertThat(Files.exists(dir.resolve("2/.live-review-used"))).isTrue();
        }
    }

    @Test void repeatedPollingCostsNothingAndReviewFailureDoesNotBreakSupervision() throws Exception {
        try (var w = monitor(true).prepare("9","check","codex")) {
            Path p = Files.writeString(dir.resolve("progress"),event("poll",0).repeat(5));
            w.events.read(p,Instant.EPOCH);
            w.check(10, facts -> { throw new AssertionError(); });
            assertThat(Files.exists(dir.resolve("9/.live-review-used"))).isFalse();
            Files.writeString(p,event("check",1).repeat(2),StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            w.check(135, facts -> { throw new IllegalStateException("private details"); });
            Files.writeString(p,event("check",1).repeat(2),StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            w.check(260, facts -> { throw new AssertionError(); });
            assertThat(audit.toString()).contains("複核失敗", "執行秒數 260").doesNotContain("private details");
        }
    }

    @Test void boundedInterventionWithoutModelAndHandlingPartialWrites() throws Exception {
        var w = monitor(false).prepare("3","build","codex");
        Path p = dir.resolve("events");
        for (int time : List.of(1,2,122,243,400)) {
            Files.writeString(p, event("a",1)+event("b",1)+event("c",1).strip(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            assertThat(w.events.alert()).isNull();
            Files.writeString(p,"\n", StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            w.check(time, f -> {throw new AssertionError();});
        }
        assertThat(audit).hasSize(3);
        w.close();
        w.check(601, f -> {throw new AssertionError();});
        assertThat(audit).hasSize(3);
    }

    @Test void acknowledgmentMustPrecedeDifferentSuccessfulTaggedAction() throws Exception {
        try (var w = monitor(true).prepare("77","verify","codex")) {
            Path p = dir.resolve("77/verify.codex.jsonl");
            w.events.read(Files.writeString(p,event("broken",7).repeat(2)),Instant.EPOCH);
            w.check(2, f -> "DRIFTING");
            Path file;
            try (var paths = Files.list(p.getParent())) {
                file = paths.filter(a -> a.toString().endsWith(".txt")).findFirst().orElseThrow();
            }
            String tag = Files.readString(file).split("# ")[1].split(" ")[0].substring(0,17);
            String cat = "cat " + file.toString().replace("\\","\\\\");
            String action = output("other # " + tag,0,"verified");
            Files.writeString(p,action + output(cat,0,"stale") + output("next # " + tag,0,"ok"),StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            assertThat(w.block()).get().asString().contains("缺少指示收訖");
            Files.writeString(p,output(cat,0,tag) + output("broken # "+tag,0,"ok")
                    + output("echo ok # "+tag,0,"ok") + output("bad # "+tag,1,"failure")
                    + output("other2",0,"ok") + action,StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            assertThat(w.block()).get().asString().contains("缺少收訖後");
            Files.writeString(p,output("alternate # "+tag,0,"proof"),StandardOpenOption.APPEND);
            w.events.read(p,Instant.EPOCH);
            assertThat(w.block()).isEmpty();
        }
        assertThat(audit.toString()).contains("已收訖","已行動");
    }

    private String output(String cmd,int exit,String body) {
        return event(cmd,exit).replace("\"exit_code\"", "\"aggregated_output\":\""+body+"\",\"exit_code\"");
    }

    @Test void routineFailureCannotStarveDispatchAndIncidentAcrossRestart() throws Exception {
        var routine = LiveSupervisor.Priority.ROUTINE;
        var dispatch = LiveSupervisor.Priority.DISPATCH;
        var incident = LiveSupervisor.Priority.INCIDENT;
        var m = monitor(true);
        LiveSupervisor.DecisionReview never = facts -> { throw new AssertionError(); };
        assertThat(m.decision("30","first",routine,"tokens", f -> {throw new Exception("private");})).isEmpty();
        try (var w = monitor(true).prepare("30","design","codex")) {
            w.check(300, facts -> { throw new AssertionError(); });
        }
        assertThat(m.decision("30","plan",dispatch,"role", f -> new LiveSupervisor.Assessment("DRIFTING", LiveSupervisor.Concern.REPEAT))).contains(LiveSupervisor.Concern.REPEAT);
        assertThat(m.decision("30","plan",dispatch,"different", never)).isEmpty();
        assertThat(monitor(true).decision("30","triage",incident,"blocked", f -> new LiveSupervisor.Assessment("DRIFTING", LiveSupervisor.Concern.REPEAT))).contains(LiveSupervisor.Concern.REPEAT);
        assertThat(m.decision("30","triage",incident,"more", never)).isEmpty();
        assertThat(audit.toString()).contains("複核失敗","DISPATCH DRIFTING","INCIDENT DRIFTING").doesNotContain("private");
        m.configure(null, "", "", 1, 100);
        assertThat(m.decision("31","plan",dispatch,"role", never)).isEmpty();
        assertThat(m.decision("31","triage",incident,"blocked", f -> new LiveSupervisor.Assessment("DRIFTING", LiveSupervisor.Concern.REPEAT))).contains(LiveSupervisor.Concern.REPEAT);
        Files.createFile(Files.createDirectories(dir.resolve("32")).resolve(".live-review-used"));
        assertThat(m.decision("32","triage",incident,"blocked", never)).isEmpty();
    }

    @Test void intakeHoldsLastSlotAcrossRestartsAndSharesTheTaskLimit() throws Exception {
        var m=monitor(true);
        var incident=LiveSupervisor.Priority.INCIDENT;
        LiveSupervisor.DecisionReview review=f -> new LiveSupervisor.Assessment("DRIFTING",LiveSupervisor.Concern.COVERAGE);
        LiveSupervisor.DecisionReview never=f -> { throw new AssertionError("budget exceeded"); };
        for (int i=0;i<2;i++) assertThat(m.decision("34","intake",incident,"attempt"+i,true,review)).isPresent();
        assertThat(m.decision("34","intake",incident,"again",true,never)).isEmpty();
        assertThat(monitor(true).decision("34","intake",LiveSupervisor.Priority.FINAL_DRAFT,"draft",true,review)).isPresent();
        assertThat(m.decision("34","other",incident,"again",never)).isEmpty();
    }

    @Test void onlySameTaskAndSameEvidenceCanReuseAnObjection() {
        var m = monitor(true);
        var escalation = LiveSupervisor.Priority.ESCALATION;
        var objection = LiveSupervisor.Concern.NEEDS_EVIDENCE;
        assertThat(m.decision("82","a",escalation,"proof",true,true,
                f -> new LiveSupervisor.Assessment("NEEDS_EVIDENCE",objection))).contains(objection);
        assertThat(m.decision("82","a",escalation,"proof",true,true,f->{throw new AssertionError();})).contains(objection);
        LiveSupervisor.DecisionReview ok = f-> new LiveSupervisor.Assessment("ALIGNED",LiveSupervisor.Concern.OTHER);
        assertThat(m.decision("82","a",escalation,"changed",true,true,ok)).isEmpty();
        assertThat(m.decision("83","a",escalation,"proof",true,true,ok)).isEmpty();
    }

    @Test void escalationCanUseLastSlotWithoutIncreasingBudget() {
        var m = monitor(true);
        LiveSupervisor.DecisionReview aligned = f -> new LiveSupervisor.Assessment("ALIGNED",LiveSupervisor.Concern.OTHER,"已核對");
        LiveSupervisor.DecisionReview never = f -> {throw new AssertionError();};
        for (int i=0;i<2;i++)
            assertThat(m.decision("38","intake",LiveSupervisor.Priority.INCIDENT,"draft"+i,true,true,aligned)).isEmpty();
        assertThat(m.decision("38","intake",LiveSupervisor.Priority.INCIDENT,"other",true,true,never))
                .contains(LiveSupervisor.Concern.EXHAUSTED);
        assertThat(monitor(true).decision("38","intake",LiveSupervisor.Priority.ESCALATION,"resolve",true,true,aligned)).isEmpty();
        assertThat(m.decision("38","intake",LiveSupervisor.Priority.ESCALATION,"different",true,true,never))
                .contains(LiveSupervisor.Concern.EXHAUSTED);
    }

    @Test void threeDistinctSignalsShareTaskBudgetAcrossRestarts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        for (int i=0; i<4; i++) try (var w = monitor(true).prepare("88","probe","codex")) {
            w.events.read(Files.writeString(dir.resolve("p"),event("tool"+i,1).repeat(2)), Instant.EPOCH);
            w.check(5, f -> {calls.incrementAndGet(); return "ALIGNED";});
        }
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test void tokenThresholdExcludesCachedInputAndIdleUsesNewSuccess() throws Exception {
        try (var w = monitor(true).prepare("89","probe","codex")) {
            String data = "{\"timestamp\":\"2026-01-01T00:00:00Z\",\"payload\":{\"type\":\"token_count\","
                    + "\"info\":{\"last_token_usage\":{\"input_tokens\":40000,\"cached_input_tokens\":25000,\"output_tokens\":1000}}}}\n";
            Path path = Files.writeString(dir.resolve("usage"),data);
            w.events.read(path, Instant.EPOCH);
            w.check(1, f -> {throw new AssertionError();});
            w.events.read(Files.writeString(path,data,StandardOpenOption.APPEND), Instant.EPOCH);
            w.check(2, f -> {throw new AssertionError("單純用量不可耗用模型額度");});
            assertThat(audit.toString()).contains("32000","本機提醒").doesNotContain("1/3");
            w.events.read(Files.writeString(path,event("new",0),StandardOpenOption.APPEND),Instant.EPOCH);
            w.check(4, f -> {throw new AssertionError();});
            w.check(184, f -> "ALIGNED");
            assertThat(audit.toString()).contains("三分鐘");
        }
    }

    @Test void claudeOpenCodeAndRepeatedSuccessfulCommands() throws Exception {
        var events = new LiveSupervisor.Events();
        String claude = """
            {"timestamp":"2026-01-01T00:00:00Z","message":{"content":[{"type":"tool_use","id":"1","input":{"command":"build"}},{"type":"tool_result","tool_use_id":"1","is_error":true}]}}
            """;
        String open = """
            {"type":"tool_use","part":{"state":{"status":"error","input":{"command":"test"}}}}
            """;
        Path p=Files.writeString(dir.resolve("events"), claude.repeat(2) + open.repeat(2));
        events.read(p, Instant.parse("2026-01-02T00:00:00Z"));
        assertThat(events.alert()).contains("同一操作");
        events.resetWindow();
        Files.writeString(p, claude.repeat(2), StandardOpenOption.APPEND);
        events.read(p, Instant.EPOCH);
        assertThat(events.alert()).contains("同一操作");
        events.resetWindow();
        Files.writeString(p, event("poll",0).repeat(5), StandardOpenOption.APPEND);
        events.read(p, Instant.EPOCH);
        assertThat(events.alert()).contains("五次");
    }

    @Test void optionalUnavailableIsAuditedWithoutCallingReviewer() {
        assertThat(monitor(false).decision("91","stage",LiveSupervisor.Priority.INCIDENT,"facts",false,false,
                f->{throw new AssertionError("不能借用其他額度");})).isEmpty();
        assertThat(audit).singleElement().asString().contains("UNAVAILABLE","未複核");
    }

    @Test void strictReviewDoesNotTreatUnavailableAsApproval() {
        var m=monitor(true);
        var incident=LiveSupervisor.Priority.INCIDENT;
        assertThat(m.decision("91","stage",incident,"missing",false,true,
                f->new LiveSupervisor.Assessment("NEEDS_EVIDENCE",LiveSupervisor.Concern.NEEDS_EVIDENCE,"缺資料")))
                .contains(LiveSupervisor.Concern.NEEDS_EVIDENCE);
        assertThat(m.decision("92","stage",incident,"failure",false,true,
                f->{throw new IllegalStateException();})).contains(LiveSupervisor.Concern.UNAVAILABLE);
        assertThat(m.decision("93","stage",incident,"verified",false,true,
                f->new LiveSupervisor.Assessment("ALIGNED",LiveSupervisor.Concern.OTHER,"需本人"))).isEmpty();
        assertThat(m.decision("93","stage",incident,"verified",false,true,
                f->{throw new AssertionError();})).contains(LiveSupervisor.Concern.EXHAUSTED);
        assertThat(monitor(false).decision("94","stage",incident,"off",false,true,
                f->{throw new AssertionError();})).contains(LiveSupervisor.Concern.UNAVAILABLE);
    }
    @Test void finalReviewNeedsEveryFindingExactlyOnce() throws Exception {
        var findings=Set.of("d/Q1","d/Q2");
        var reply=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("verdict","ALIGNED");
        var checks=reply.putArray("checks");
        checks.addObject().put("finding","d/Q1").put("verdict","ALIGNED").put("reason","重驗甲");
        assertThat(LiveSupervisor.coverage(findings,reply).orElseThrow().evidence()).contains("Q2");
        var second=checks.addObject().put("finding","d/Q2").put("reason","缺乙");
        second.put("verdict","NEEDS_EVIDENCE");
        assertThat(LiveSupervisor.coverage(findings,reply).orElseThrow().concern()).isEqualTo(LiveSupervisor.Concern.NEEDS_EVIDENCE);
        second.put("verdict","ALIGNED");
        assertThat(LiveSupervisor.coverage(findings,reply)).isEmpty();
        checks.add(second);
        assertThat(LiveSupervisor.coverage(findings,reply)).isPresent();
    }
}
