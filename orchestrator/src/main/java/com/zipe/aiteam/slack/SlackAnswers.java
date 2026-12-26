package com.zipe.aiteam.slack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition.Role;
import com.zipe.aiteam.task.Task;
import java.net.URI;
import java.nio.file.*;
import java.util.*;

/** Only operator-pinned user endpoints may cross the ordinary URL filter. */
public final class SlackAnswers {
    private SlackAnswers() {}
    private static final ObjectMapper JSON=new ObjectMapper();

    static JsonNode read(Path file) throws Exception {
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>32768
                || !file.toRealPath().equals(file.toAbsolutePath().normalize())) return JSON.missingNode();
        return JSON.readTree(file.toFile());
    }

    static Optional<String> lookup(Path home,String target,String channel,String question) {
        return question==null ? Optional.empty() : endpoint(home,target,channel,question);
    }

    static Optional<String> endpoint(Path home,String target,String channel,String question) {
        if (home==null || target==null || !target.matches("[a-z0-9][a-z0-9-]{0,63}")) return Optional.empty();
        try {
            Path dir=home.resolve("service-context");
            var policy=read(dir.resolve(target+".slack.json"));
            if (!target.equals(policy.path("target").asText()) || !listed(policy.path("channels"),channel)
                    || question!=null && !listed(policy.path("queries"),question.strip())) return Optional.empty();
            var registration=read(dir.resolve(target+".json"));
            if (!target.equals(registration.path("target").asText())) return Optional.empty();
            String url=policy.path("url").asText();
            URI uri=URI.create(url);
            if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null
                    || uri.getUserInfo()!=null || uri.getRawQuery()!=null || uri.getFragment()!=null
                    || !url.matches("[a-zA-Z0-9./:_~-]{1,512}") || !uri.normalize().equals(uri)) return Optional.empty();
            for (var endpoint:registration.path("access_endpoints"))
                if (url.equals(endpoint.path("url").asText())) return Optional.of(url);
        } catch (Exception ignored) { /* Missing, malformed or stale registrations confer no permission. */ }
        return Optional.empty();
    }

    static boolean listed(JsonNode array,String value) {
        if (!array.isArray() || value==null || value.isBlank()) return false;
        for (var item:array) if (item.isTextual() && value.equals(item.textValue())) return true;
        return false;
    }

    static Optional<String> registered(Path home,Task task,FlowRun flow) {
        var target=flow.snapshot.definition().project().serviceTarget();
        if (target==null || !fresh(flow)) return Optional.empty();
        return lookup(home,target.name(),task.slackChannel(),task.requestText());
    }

    static boolean fresh(FlowRun flow) {
        return flow.attachments==null && flow.changeTarget==null && flow.successor==null && flow.parentId==null
                && flow.spinoffOf==null && flow.continuationOf==null && flow.transitions==0
                && flow.visits.isEmpty() && flow.receipts.isEmpty() && flow.activeNode==null;
    }

    public static JsonNode questionReport(FlowRun flow) {
        return flow.receipts.values().stream().reduce((a,b)->b)
                .filter(SlackAnswers::question).orElse(null);
    }

    public static boolean question(JsonNode report) {
        return report!=null && "question".equals(report.path("route").asText());
    }

    public static boolean question(FlowRun flow) {
        return questionReport(flow)!=null;
    }

    public static String correction(String answer) {
        return visible(answer).isBlank() || answer.length()>35000
                ? "回答無可傳送的內容。請依原問題及已核對證據，另寫可直接提供的答案，保留有用事實及限制，勿含內部資訊或憑證，勿規避顯示限制。"
                : null;
    }

    /** Preserve independent safe lines. Never expose the original restricted line. */
    static String visible(String answer) {
        if (answer==null || answer.isBlank()) return "";
        String safe=com.zipe.aiteam.runtime.Diagnostics.safe(answer);
        if (safe.contains("[REDACTED]")) return "";
        if (!SlackAudience.restricted(safe)) return safe;
        if (safe.matches("(?is).*(?:BEGIN .*KEY|password|secret|token|bearer|密碼|私鑰|密鑰|憑證|authorization|cookie).*")) return "";
        var lines=new ArrayList<String>();
        for (var line:safe.lines().toList()) {
            String part=SlackAudience.prose(line.strip());
            if (!part.isBlank() && part.length()>=4 && !part.endsWith("…") && !part.endsWith("：")) lines.add(part);
        }
        return lines.isEmpty() ? "" : String.join("\n",lines)+"\n部分內容限內部查閱。";
    }

    public static boolean deliver(SlackNotifier slack,Task task,Role role,String answer) {
        String text=visible(answer);
        if (text.isBlank() || text.length()>35000 || SlackAudience.restricted(text)) return false;
        String result="任務 #"+task.id()+"｜回答\n"+text;
        for (int attempt=0;attempt<2;attempt++) {
            String ts=role==null ? slack.post(SlackNotifier.Identity.SYSTEM,task.slackChannel(),task.slackThreadTs(),result)
                    : slack.postConfigured(role,task.slackChannel(),task.slackThreadTs(),result);
            if (ts!=null && !ts.isBlank()) return true;
        }
        return false;
    }

    public static String preview(JsonNode plan) {
        var body=new StringBuilder("測試計畫安全預覽（僅供檢視，不能核准）\n");
        int i=0;
        for (var s:plan.path("scenarios")) {
            String criterion=SlackAudience.prose(s.path("criterion").asText());
            String expected=SlackAudience.prose(s.path("expected_result").asText());
            String line=(++i)+"、"+(criterion.isBlank()?"本項限內部查閱":criterion)
                    +(expected.isBlank()?"":"\n預期結果："+expected)+"\n";
            if (body.length()+line.length()>3000) { body.append("其餘情境請在受限環境查閱。\n"); break; }
            body.append(line);
        }
        return body.append("完整原文請在受限環境審閱。").toString();
    }

    public static String completion(Task task,FlowRun flow,String delivery) {
        var elapsed=java.time.Duration.between(task.createdAt(),java.time.Instant.now());
        StringBuilder body=new StringBuilder("✅ 任務 #").append(task.id()).append(" 已完成｜").append(delivery);
        for (var report:flow.receipts.values()) {
            var results=report.path("scenario_results");
            if (results.isArray() && !results.isEmpty()) {
                int passed=0;
                for(var scenario:results) if ("PASS".equals(scenario.path("status").asText())) passed++;
                body.append("\n驗收通過 ").append(passed).append("／").append(results.size()).append(" 項");
            }
        }
        return body.append("\n耗時 ").append(elapsed.toMinutes()).append(" 分 ").append(elapsed.toSecondsPart()).append(" 秒").toString();
    }
}
