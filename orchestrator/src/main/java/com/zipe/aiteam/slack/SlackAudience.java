package com.zipe.aiteam.slack;

import com.fasterxml.jackson.databind.JsonNode;
import com.slack.api.model.block.*;
import com.slack.api.model.block.element.ButtonElement;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition.*;
import com.zipe.aiteam.task.Task;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Slack 顯示層。不參與派工、核准或驗收判定。 */
public final class SlackAudience {
    private SlackAudience() {}
    static final String PRIVATE = "詳細內容請在受限環境查閱。";
    private static final Pattern INTERNAL = Pattern.compile(
            "五問|[QＱ][1-5]\\s*[=:]|逐題判定|審核額度|諮詢紀錄|監督者|內部角色|角色 token|配置版本|工作區[=:]|(?:commit|sha256|配置|需求基準)\\s*[=:]|[a-f0-9]{40}|"
            + "runtime[=:]|reasoning.?effort|session[_ ]?id|stack.?trace|exception\\b|\\bat [\\w.$]+\\(.*\\.java:|"
            + "資安|安全性|安全問題|安全風險|驗證碼|密鑰|秘密|未授權存取|風險等級|提權|個資|身分證|加密金鑰|網段|主機位址|安全審查|弱點|漏洞|攻擊|注入|越權|權限|密碼|金鑰|密鑰|私鑰|憑證|機密|敏感|授權標頭|"
            + "沙箱|內網|防火牆|帳密|登入資訊|連接埠|環境變數|遮蔽|已隱藏|"
            + "security|vulnerab|exploit|sandbox|token|password|passwd|secret|credential|authorization|bearer|cookie|"
            + "bwrap|chmod|sudo|private.key|api.?key|access.?key|oauth|ssh|localhost|\\binternal\\b|\\.local\\b|\\.env\\b|redacted|"
            + "CVE-\\d|\\b(?:XSS|CSRF|SSRF|SQLi|RCE|JWT|PKI|TLS)\\b|xox[a-z]-|sk-[a-z0-9_-]{8}|gh[pousr]_|"
            + "(?:\\d{1,3}\\.){3}\\d{1,3}|(?:[\\da-f]{0,4}:){2,}[\\da-f]*:|(?:^|\\s)::1\\b|"
            + "(?:[a-z]:\\\\|/(?:home|root|etc|var|opt|usr|tmp|Users|mnt)/)|"
            + "https?://(?!github\\.com/[\\w.-]+/[\\w.-]+/(?:pull|issues)/\\d+(?=[>\\s，。；）)]|$))|"
            + "<!|[\\p{Cf}]|[A-Za-z0-9_+/=-]{44,}", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

    static String outbound(String text) {
        if (!restricted(text)) return text;
        var task = Pattern.compile("任務 #[0-9]+").matcher(Objects.toString(text, ""));
        return (task.find() ? task.group() + "｜" : "") + PRIVATE;
    }

    public static boolean restricted(String text) {
        return text == null || INTERNAL.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).find();
    }

    // 只接受短句，排除原始報告、程式、路徑、連結、提及與內部識別碼。
    private static final Pattern PROSE = Pattern.compile("[\\p{L}\\p{N}\\p{Zs}，。、！？：；「」『』（）【】…·,.!?()、%+\\-]+");
    public static String prose(String value) {
        if (value == null || value.length() > 1200 || restricted(value)) return "";
        String normalized = value.strip().replaceAll("\\s+", " ");
        if (!PROSE.matcher(normalized).matches() || normalized.matches(".*[a-zA-Z0-9]{20,}.*")) return "";
        return normalized.length() > 180 ? normalized.substring(0, 180) + "…" : normalized;
    }
    public static String decision(JsonNode report) {
        var d = report.path("human_decision");
        return restricted(d.toString()) ? PRIVATE : answer(SlackReport.decision(report));
    }
    public static String answer(String text) {
        return restricted(text) || text.isBlank() ? PRIVATE : text;
    }
    public static String summary(JsonNode report) {
        if (report==null || report.isNull()) return "尚無可顯示的結果。";
        if (SlackReport.hasDecision(report)) {
            String choice=decision(report);
            return PRIVATE.equals(choice) ? "有待確認的決策，選項與依據限內部查閱。" : choice;
        }
        String text=prose(report.path("summary").asText(""));
        if (!text.isEmpty()) return text;
        // A rejected free-text field stays private in its entirety. Render only bounded, typed facts.
        var scenarios=report.path("scenario_results");
        if (scenarios.isArray() && !scenarios.isEmpty()) {
            int passed=0,failed=0;
            for (var item:scenarios) {
                switch (item.path("status").asText()) {
                    case "PASS" -> passed++;
                    case "FAIL" -> failed++;
                }
            }
            return "驗收回報共 "+scenarios.size()+" 項，通過 "+passed+" 項，失敗 "+failed
                    +" 項，其他 "+(scenarios.size()-passed-failed)+" 項。詳細內容限內部查閱。";
        }
        if (SlackAnswers.question(report)) return "已產生回答草稿，原文限內部查閱。";
        return switch (report.path("execution_status").asText()) {
            case "BLOCKED" -> "角色回報本階段受阻，詳細原因限內部查閱。";
            case "COMPLETED" -> "角色已交回本階段結果，詳細內容限內部查閱。";
            default -> "已保存階段回報，沒有可直接顯示的文字。";
        };
    }

    /** Read-only report view. A stage's own COMPLETED flag does not establish task completion. */
    public static String resultView(Task task,FlowRun flow,String id,JsonNode report) {
        var state=switch (task.state()) {
            case AWAIT_HUMAN -> "已暫停";
            case AWAIT_PR_APPROVAL -> "等待核准";
            case WAITING_QUOTA -> "等待額度";
            case COMPLETED -> "已完成";
            case FAILED -> "執行失敗";
            case ABORTED -> "已中止";
            case PR_CREATED -> "已建立 PR";
            case QUEUED, RESUME_QUEUED, TRIAGE_QUEUED -> "排隊中";
            default -> "執行中";
        };
        String stage=SlackAnswers.question(report) ? "問答" : stageName(flow.snapshot.definition().nodes().get(id),"階段回報");
        String header="任務 #"+task.id()+"｜"+state+"｜"+stage;
        if (report==null) return header+"\n尚無可顯示的結果。";
        String detail=summary(report);
        if (task.state()==Task.State.AWAIT_HUMAN && id.equals(flow.node) && SlackAnswers.question(report)
                && !flow.receipts.containsKey(id)) {
            int retries=flow.systemRetries.getOrDefault(id+":answer-rewrite",0);
            if (retries>0) return header+"\n回答已要求改寫 "+retries+" 次，仍未取得通過紀錄。"
                    +"\n尚未確認答案交付。查看摘要不會重新執行任務。";
        }
        return header+"\n"+detail;
    }

    // 每個討論串只記最近一次成功通知的摘要碼。不同結果或完成後可以再次通知。
    private static final Map<List<String>,Integer> recent = Collections.synchronizedMap(
            new LinkedHashMap<>() {
                @Override protected boolean removeEldestEntry(Map.Entry<List<String>,Integer> eldest) {
                    return size() > 1024;
                }
            });
    static String stageName(Node node) {
        return stageName(node,"處理");
    }
    public static String stageName(Node node,String fallback) {
        return node==null || node.gate()==null ? fallback : switch (node.gate()) {
            case REPORT -> "彙整";
            case REQUIREMENTS -> "需求整理";
            case IMPLEMENTATION -> "實作";
            case TEST_PLAN -> "測試計畫";
            case VERIFICATION -> "驗收";
            case REVIEW -> "審查";
            case SERVICE -> "服務建置";
            default -> fallback;
        };
    }

    public static void milestone(SlackNotifier slack, Task task, FlowRun flow, Node node, JsonNode report,
                                 String block, String next, boolean resend) {
        if (SlackAnswers.question(flow) && block==null) return;
        String stage = stageName(node);
        String counts = "";
        if (node.gate() == Gate.VERIFICATION && report.path("scenario_results").isArray()) {
            var scenarios = report.path("scenario_results");
            int passed = 0, failed = 0;
            for (var scenario : scenarios) {
                switch (scenario.path("status").asText()) {
                    case "PASS" -> passed++;
                    case "FAIL" -> failed++;
                }
            }
            counts = "回報通過 " + passed + " 項，失敗 " + failed + " 項，其他 "
                    + (scenarios.size() - passed - failed) + " 項。";
        }
        String scenarios = counts;
        slack.developerProgress(task.slackChannel(), task.slackThreadTs(), () ->
                "任務 #" + task.id() + "｜" + stage
                + (resend ? "重送" : "human".equals(next) ? "等待確認" : block != null ? "退回" : "回報")
                + "｜流程累計 " + flow.transitions + " 步，本階段第 " + flow.visits.getOrDefault(flow.node, 0)
                + " 次，同輸入重試 " + Math.max(0, flow.repeats.getOrDefault(flow.node, 0) - 1)
                + " 次，已保存 " + flow.receipts.size() + " 份收據。" + scenarios);
        if (resend || "human".equals(next) || node.gate() == null || node.gate() == Gate.REPORT) return;
        String verdict = report.path("verdict").asText(report.path("execution_status").asText());
        boolean returned = block != null || Set.of("FAIL", "FAILED", "REJECT", "REVISE", "CHANGES_REQUESTED", "BLOCKED", "REQUEST_CHANGES").contains(verdict);
        String detail = prose(block == null ? report.path("summary").asText("") : block);
        var roles = flow.snapshot.definition().roles();
        for (var entry : roles.entrySet()) {
            if (detail.contains(entry.getKey()) || detail.contains(Objects.toString(entry.getValue().name(), ""))) detail = "";
        }
        detail = counts + detail;
        String result = returned ? "退回" : switch (verdict) {
            case "PASS", "APPROVE" -> "通過";
            case "COMPLETED" -> "階段已完成";
            default -> "階段結束";
        };
        String text = "任務 #" + task.id() + "｜" + stage + result
                + (detail.isBlank() ? "" : "\n" + detail)
                + (returned ? "\n尚未通過，將重新確認並修正。" : "");
        var key = Arrays.asList(task.slackChannel(), task.slackThreadTs(), task.id());
        if (Objects.equals(recent.get(key), text.hashCode())) return;
        if (slack.postConfigured(roles.get(node.role()), task.slackChannel(), task.slackThreadTs(), text) != null)
            recent.put(key, text.hashCode());
    }

    // 既有的版本綁定指令必須完整送回 Listener。只接受結構固定的識別碼與摘要。
    private static boolean restrictedValue(String value) {
        if (value == null) return true;
        if (value.matches("[0-9]+[|]核准驗收腳本 [A-Za-z0-9_.-]{1,100} [a-f0-9]{64} [a-f0-9]{40,64}")) return false;
        return restricted(value.replaceAll("(?<![a-fA-F0-9])[a-fA-F0-9]{64}(?![a-fA-F0-9])", ""));
    }

    // 同時檢查通知預覽與實際版面。不可在說明被隱藏時送出核准按鈕。
    static boolean visible(List<LayoutBlock> blocks) {
        if (blocks == null) return true;
        for (var block : blocks) {
            if (block == null || block.getBlockId() != null && restricted(block.getBlockId())) return false;
            if (block instanceof SectionBlock s) {
                if (s.getAccessory() != null || s.getFields() != null || s.getText() == null || restricted(s.getText().getText())) return false;
            } else if (block instanceof ActionsBlock a) {
                for (var element : a.getElements()) {
                    if (!(element instanceof ButtonElement b) || b.getUrl() != null || b.getConfirm() != null || b.getText() == null
                            || restrictedValue(b.getValue())
                            || restricted(b.getText().getText()) || restricted(b.getActionId())) return false;
                }
            } else if (!(block instanceof DividerBlock)) return false;
        }
        return true;
    }
}
