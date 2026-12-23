package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Collection;
import java.util.stream.Stream;
import java.util.function.Consumer;
import com.zipe.aiteam.runtime.Diagnostics;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 把「被系統規則錯誤否決、但本身合格」的前置報告恢復成有效契約。
 *
 * 起因是 #1014：implementation 已經 SUCCESS、verify 通過、commit 乾淨，卻因為中途一個
 * `for ... mvn` 迴圈不符合白名單，被 ToolTrust 改判受阻。它的報告只進了 blockedFindings，
 * 沒進 receipts；而 verification 啟動前要求 implementation 的 receipt，於是每次續跑都在
 * 任何 agent 啟動前報錯，現有的人工指令也都排在那個檢查之後，沒有任何一條救得回來。
 *
 * 這裡不重跑、不偽造：只有同時滿足下列條件才恢復，而且一定要驗收負責人明確授權。
 * - 節點是目前節點的前置依賴，而且目前確實缺少它的 receipt
 * - blockedFindings 裡有它的原始報告，並且現在重新通過該節點真正的閘門
 * - 節點不是 READ_ONLY：唯讀節點的產出是主張，工具遭拒會直接動搖它；
 *   產物型節點的成果可以由 Git 與下游驗收獨立核實
 * - 產物型節點的工作區乾淨，且 HEAD 等於授權時指定的 commit
 *
 * 例外（#1072，2026-12-07）：報告當時「只」被節點閘門否決（{@link #GATE_ONLY}，其後的系統核對如指令紀錄、
 * 交付網址實測都還沒跑過的情況不算），而現在同一份報告重新通過同一道閘門、commit 與當時執行時相同，
 * 否決原因已由流程排除（例如待決問題已結案），系統沒有比人少的資訊，直接自動恢復並記稽核。
 */
final class ContractRecovery {
    private ContractRecovery() {}
    // 同一個系統閘門的退回按輸入計數。換人或改寫摘要不會產生新證據。
    static String failureKey(FlowRun f, String id, String reason) {
        var key = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode()
                .add(id).add(f.snapshot.revision()).add(f.baselineRevision).add(f.attemptHeads.get(id))
                .add(f.supplements).add(IssueTracker.revision(f)).add(reason);
        StagedDelivery.unique(f, TeamDefinition.Gate.TEST_PLAN).map(f.receipts::get).ifPresent(key::add);
        return id + "#rejected:" + Traceability.digest(key);
    }

    // 以實際派工內容及輸入版本識別方法。角色、理由、回報摘要、session 和重試次數都不算新證據。
    static String methodKey(FlowRun f, AgentDispatch.Assignment job, CentralDispatch.Order order, String head) {
        var id=job.node();
        var node=f.snapshot.definition().nodes().get(id);
        var key=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode()
                .add(id).add(f.snapshot.revision()).add(f.baselineRevision).add(f.supplements)
                .add(head).add(IssueTracker.revision(f));
        Stream.concat(Stream.ofNullable(node.plan()), Stream.ofNullable(node.requires()).flatMap(Collection::stream))
                .distinct().sorted().forEach(dep -> key.add(dep).add(f.receipts.get(dep)));
        var method=Optional.ofNullable(order);
        method.map(CentralDispatch.Order::acceptanceIds).stream().flatMap(Collection::stream)
                .sorted().forEach(key::add);
        key.add(method.map(CentralDispatch.Order::rework).orElse(job.instruction()).strip().replaceAll("\\s+", " "));
        return id+"#failed-method:"+Traceability.digest(key);
    }

    static void rememberMethod(FlowRun f, Consumer<String> audit) {
        Optional.ofNullable(f.assignments.get(f.node)).filter(job -> f.executionRecovery)
                .map(job -> methodKey(f,job,f.workOrders.get(f.node),f.attemptHeads.get(f.node)))
                .ifPresent(key -> {
                    f.systemRetries.merge(key,1,Integer::sum);
                    audit.accept("受阻方法已記錄 "+key+"，下次請核對前次證據及重驗條件");
                });
    }

    static void requireProgress(FlowRun f, AgentDispatch.Assignment job, CentralDispatch.Order order, String head) {
        Optional.ofNullable(job).filter(j -> f.executionRecovery && f.blockedFindings.containsKey(j.node()))
                .map(j -> methodKey(f,j,order,head)).filter(f.systemRetries::containsKey)
                .ifPresent(key -> { throw new AgentDispatch.HandoffFormat("已受阻方法 "+key+
                        "，同條件不得只換人或理由。請查前次證據，改派前置修復、諮詢或提出不同方法及重驗條件。"); });
    }

    static String repeatedFailure(FlowRun f, String id, String head) {
        var target = f.snapshot.definition().nodes().get(id);
        return java.util.Optional.ofNullable(f.blockedFindings.get(id))
                .filter(report -> f.systemRetries.containsKey(id + GATE_ONLY) && target.workspace()
                        && target.gate() != TeamDefinition.Gate.REPORT && f.node.equals(target.blocked())
                        && Objects.equals(f.attemptHeads.get(id), head)
                        && f.attemptHeads.get(id) != null)
                .map(report -> FlowGates.blockingReason(target, report, f))
                .filter(reason -> f.systemRetries.getOrDefault(failureKey(f,id,reason), 0) >= 2)
                .map(reason -> "派工監督：同版本、計畫與問題清單下「" + id + "」已重複受阻：" + Diagnostics.clip(reason, 300)
                        + "。請改派修正前置條件或重訂計畫，不能原樣派回或重做已成功操作。")
                .orElse(null);
    }

    /** systemRetries 鍵尾碼：節點最近一次受阻只因節點閘門（FlowGates）不通過。 */
    static final String GATE_ONLY = "#gate-block";
    static final String DEPLOY_RETRY_STOP = "分流後仍無法交部署，系統已停止重跑相同的驗收。";

    static boolean resumeDeploy(FlowRun flow, String dependency, String head) {
        Node verification = flow.snapshot.definition().nodes().get(dependency);
        return verification != null && verification.gate() == Gate.VERIFICATION
                && flow.lastBlockReason != null && flow.lastBlockReason.startsWith(DEPLOY_RETRY_STOP)
                && head != null && head.equals(flow.attemptHeads.get(dependency))
                && flow.node.equals(IssueTracker.deferredDeploy(flow, verification, flow.blockedFindings.get(dependency)));
    }

    /** 回傳 null 表示可以恢復；否則說明為什麼不行。 */
    static String blockingReason(FlowRun flow, String dependency, String head, boolean clean) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null || current.requires() == null || !current.requires().contains(dependency))
            return "節點 " + dependency + " 不是目前節點 " + flow.node + " 的前置依賴";
        Node node = flow.snapshot.definition().nodes().get(dependency);
        if (node == null) return "快照中沒有節點 " + dependency;
        if (FlowGates.blockingReason(node, flow.receipts.get(dependency), flow) == null)
            return "節點 " + dependency + " 已經有有效的前置契約，不需要恢復";
        if (node.scope() == Scope.READ_ONLY)
            return "唯讀節點的產出是主張而非產物，工具遭拒會直接動搖其結論，不提供恢復；請重跑該節點";
        JsonNode report = flow.blockedFindings == null ? null : flow.blockedFindings.get(dependency);
        if (report == null) return "沒有節點 " + dependency + " 被否決的原始報告可以恢復；請重跑該節點";
        String gate = FlowGates.blockingReason(node, report, flow);
        if (gate != null) return "原始報告本身沒有通過節點閘門，不是被誤判：" + gate;
        if (node.workspace()) {
            if (!clean) return "工作區有未提交修改，不能綁定到指定 commit";
            if (head == null || head.isBlank()) return "無法取得工作區 HEAD";
        }
        return null;
    }

    /** 目前卡住、而且可以恢復的前置依賴；沒有就回傳 null。 */
    static String candidate(FlowRun flow, String head, boolean clean) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null || current.requires() == null) return null;
        for (String dependency : current.requires())
            if (blockingReason(flow, dependency, head, clean) == null) return dependency;
        return null;
    }

    /** 已通過 {@link #blockingReason} 後，判斷能否不經真人直接恢復。 */
    static boolean automatic(FlowRun flow, String dependency, Node node, String head) {
        if (node == null || !flow.systemRetries.containsKey(dependency + GATE_ONLY)
                || Stream.of(dependency,dependency+"#delegated").anyMatch(flow.pendingInterventions::containsKey)) return false;
        return !node.workspace() || (head != null && head.equals(flow.attemptHeads.get(dependency)));
    }

    static void restore(FlowRun flow, String dependency, String head) {
        Node node = flow.snapshot.definition().nodes().get(dependency);
        flow.systemRetries.remove(dependency + GATE_ONLY);
        flow.receipts.put(dependency, flow.blockedFindings.remove(dependency));
        if (node.workspace()) flow.heads.put(dependency, head);
    }

    record ConfirmedReview(String verification, String review, String checkedRevision) {}
    private static final String CONFIRMED_ISSUE_REVISION = "owner-confirmed-issue-revision:";

    static void rememberConfirmedIssues(FlowRun flow, Map<String, JsonNode> previous, String checked) {
        for (var entry : flow.snapshot.definition().nodes().entrySet()) {
            JsonNode report = flow.blockedFindings.get(entry.getKey());
            if (entry.getValue().gate() == Gate.VERIFICATION && report != null
                    && flow.systemRetries.containsKey(entry.getKey() + GATE_ONLY)
                    && checked.equals(report.path("issue_revision").asText())
                    && confirmedInScope(flow, previous, report)) {
                flow.issueEvidence.put(CONFIRMED_ISSUE_REVISION + entry.getKey(),
                        new ObjectMapper().createObjectNode().put("before", checked)
                                .put("after", IssueTracker.revision(flow)).put("supplements", flow.supplements));
            }
        }
    }

    static ConfirmedReview confirmedReview(FlowRun flow, String head) {
        Node current = flow.snapshot.definition().nodes().get(flow.node);
        if (current == null || current.gate() != Gate.REQUIREMENTS || flow.dialogue || flow.successor != null
                || flow.changeTarget != null || flow.changeAuthorized || flow.issueScopeChangeAuthorized
                || flow.supplements < 1 || flow.baselineRevision == null || head == null
                || FlowLimits.transitionsExhausted(flow)) return null;
        JsonNode baseline = Traceability.baseline(flow);
        if (baseline == null || !flow.baselineRevision.equals(Traceability.digest(baseline))) return null;
        var nodes = flow.snapshot.definition().nodes();
        ConfirmedReview result = null;
        for (var entry : nodes.entrySet()) {
            String id = entry.getKey();
            Node qa = entry.getValue(), review = qa.next() == null ? null : nodes.get(qa.next());
            if (qa.gate() != Gate.VERIFICATION || !qa.workspace() || review == null || review.gate() != Gate.REVIEW
                    || review.requires() == null || !review.requires().contains(id) || flow.receipts.containsKey(id)
                    || SandboxE2e.isQa(flow.snapshot.definition(), id) || !automatic(flow, id, qa, head)) continue;
            JsonNode report = flow.blockedFindings.get(id);
            if (report == null || (!rememberedConfirmation(flow, id, report)
                    && !confirmedIssueRevision(flow, baseline, report))) continue;
            if (result != null) return null;
            result = new ConfirmedReview(id, qa.next(), report.path("issue_revision").asText());
        }
        return result;
    }

    private static boolean rememberedConfirmation(FlowRun flow, String verification, JsonNode report) {
        JsonNode saved = flow.issueEvidence.get(CONFIRMED_ISSUE_REVISION + verification);
        return saved != null && saved.path("before").equals(report.path("issue_revision"))
                && IssueTracker.revision(flow).equals(saved.path("after").asText())
                && flow.supplements == saved.path("supplements").asInt(-1);
    }

    /** Reconstruct only a previously saved inventory whose complete digest matches the QA report. */
    private static boolean confirmedIssueRevision(FlowRun flow, JsonNode baseline, JsonNode report) {
        String checked = report.path("issue_revision").asText();
        if (!checked.equals(baseline.path("issue_revision").asText()) || checked.isBlank()) return false;
        Map<String, JsonNode> previous = new LinkedHashMap<>();
        for (JsonNode saved : baseline.path("issue_updates")) {
            String id = saved.path("id").asText();
            JsonNode item = flow.issueInventory.get(id);
            if (!(saved instanceof ObjectNode original) || item == null) return false;
            ObjectNode restored = original.deepCopy();
            restored.set("source_task", item.path("source_task"));
            restored.set("source_node", item.path("source_node"));
            if ("DECISION".equals(saved.path("scope").asText()))
                restored.put("decision_supplements", flow.supplements - 1);
            previous.put(id, restored);
        }
        return checked.equals(Traceability.digest(new ObjectMapper().valueToTree(previous)))
                && confirmedInScope(flow, previous, report);
    }

    private static boolean confirmedInScope(FlowRun flow, Map<String, JsonNode> previous, JsonNode report) {
        if (!previous.keySet().equals(flow.issueInventory.keySet())) return false;
        boolean confirmed = false;
        for (var entry : previous.entrySet()) {
            JsonNode old = entry.getValue(), item = flow.issueInventory.get(entry.getKey());
            for (String field : java.util.List.of("description", "requirement_ids"))
                if (!Objects.equals(old.get(field), item.get(field))) return false;
            if ("DECISION".equals(old.path("scope").asText())) {
                if (!"REPAIR".equals(item.path("scope").asText()) || !passedIssue(report, entry.getKey())
                        || flow.supplements <= old.path("decision_supplements").asInt()) return false;
                confirmed = true;
            } else if (!old.path("scope").equals(item.path("scope"))) return false;
        }
        return confirmed;
    }

    private static boolean passedIssue(JsonNode report, String issue) {
        for (JsonNode check : report.path("issue_checks"))
            if (issue.equals(check.path("id").asText()) && "PASS".equals(check.path("status").asText())) return true;
        return false;
    }
}
