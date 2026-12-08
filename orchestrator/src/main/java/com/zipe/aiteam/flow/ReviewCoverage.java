package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 審查逐項交代所有驗收項目（project.autonomy.reviewCoverage，2026-12-08）。
 *
 * #1073 的審查退回 4 次，其中第 4 次的 03-A2 是前三輪都沒提的新項目，又多一整輪實作、部署、驗收（約 40 分鐘）。
 * review prompt 已要求第一次就列完、再次審查只核對上一輪 blockers，但報告的 checked 是自由文字：
 * 模型可以看到第一個缺口就停，系統無從得知它是否每項都看過；下一輪也不知道上一輪哪些已核實。
 *
 * 開啟時審查 schema 多一個必填 acceptance_checks（每個驗收項目一筆 VERIFIED／BLOCKED／DEFERRED 與證據），
 * 系統只做結構核對（全覆蓋、無未知或重複、BLOCKED 必有 blockers、DEFERRED 限計畫已延後項目），
 * 不判斷證據好壞；再次審查時帶入上一輪的逐項判定，重開已核實項目留稽核。判斷仍交給 agent。
 */
public final class ReviewCoverage {
    private ReviewCoverage() {}
    static final String FIELD = "acceptance_checks";
    /** 審查漏項或逐項判定不一致：同節點補齊重送一次，不經分流。 */
    static final String RETRY = "#review-coverage";
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String INSTRUCTIONS = """

        【逐項審查：acceptance_checks】
        每一輪都要對需求基準的每一個驗收項目給一筆判定，不能看到第一個缺口就停止，也不要分批提出：
        acceptance_id 逐字引用驗收項目 ID；status 填 VERIFIED（已有可追查證據）、BLOCKED（證據不足或行為不符，必須同時寫進 blockers）
        或 DEFERRED（只限測試計畫已列為延後驗收的項目）；evidence 寫你核對的收據、job ID、檔案與行號，或說明缺什麼。
        再次審查時，系統會列出上一輪的逐項判定：上一輪已 VERIFIED 的項目，只有在這次變更或新證據使原判定不成立時才改成 BLOCKED，
        並在該項 evidence 寫明是哪個變更或證據；否則維持原判定。
        """;

    public static boolean enabled(FlowRun flow) {
        if (flow == null || flow.snapshot == null || flow.dialogue || flow.snapshot.definition().version() < 2) return false;
        Autonomy autonomy = flow.snapshot.definition().project().autonomy();
        return autonomy != null && autonomy.reviewCoverage() && Traceability.baseline(flow) != null;
    }

    /** 審查 schema 多一個必填陣列；未開啟時不呼叫。 */
    public static String extendSchema(String schema) throws Exception {
        ObjectNode root = (ObjectNode) JSON.readTree(schema);
        if (!(root.path("properties") instanceof ObjectNode properties)) throw new IllegalArgumentException("審查 schema 缺少 properties");
        properties.set(FIELD, JSON.readTree("""
            {"type":"array","items":{"type":"object","additionalProperties":false,
              "properties":{"acceptance_id":{"type":"string","minLength":1},
                            "status":{"type":"string","enum":["VERIFIED","BLOCKED","DEFERRED"]},
                            "evidence":{"type":"string","minLength":1}},
              "required":["acceptance_id","status","evidence"]}}
            """));
        boolean required = false;
        for (JsonNode key : root.withArray("required")) if (FIELD.equals(key.asText())) required = true;
        if (!required) root.withArray("required").add(FIELD);
        return root.toString();
    }

    /** 需求基準的驗收項目 ID，依基準順序。 */
    static List<String> acceptanceIds(FlowRun flow) {
        List<String> ids = new ArrayList<>();
        JsonNode baseline = Traceability.baseline(flow);
        if (baseline != null) baseline.path("requirements").forEach(r -> r.path("acceptance_items")
                .forEach(item -> ids.add(item.path("id").asText())));
        return ids;
    }

    /** 目前有效測試計畫列為延後驗收的項目。 */
    static Set<String> deferred(FlowRun flow) {
        Set<String> ids = new HashSet<>();
        if (!DeferredAcceptance.enabled(flow)) return ids;
        flow.snapshot.definition().nodes().forEach((id, node) -> {
            JsonNode plan = node.gate() == Gate.TEST_PLAN ? flow.receipts.get(id) : null;
            if (plan != null) plan.path(DeferredAcceptance.FIELD).forEach(item -> ids.add(item.path("acceptance_id").asText()));
        });
        return ids;
    }

    /** 結構核對：不合格時回傳給同節點的更正說明；合格或未開啟回 null。只看結構，不判斷證據好壞。 */
    static String reason(FlowRun flow, Node node, JsonNode report) {
        if (node == null || node.gate() != Gate.REVIEW || !enabled(flow) || report == null) return null;
        List<String> expected = acceptanceIds(flow);
        if (expected.isEmpty()) return null;
        if (!report.path(FIELD).isArray()) return "審查報告缺少 acceptance_checks";
        Set<String> deferred = deferred(flow), seen = new HashSet<>();
        List<String> problems = new ArrayList<>(), blocked = new ArrayList<>();
        for (JsonNode check : report.path(FIELD)) {
            String id = check.path("acceptance_id").asText(), status = check.path("status").asText();
            if (!expected.contains(id)) problems.add("未知的驗收項目 " + id);
            else if (!seen.add(id)) problems.add("重複的驗收項目 " + id);
            if ("BLOCKED".equals(status)) blocked.add(id);
            if ("DEFERRED".equals(status) && !deferred.contains(id)) problems.add(id + " 不在測試計畫的延後驗收清單，不能填 DEFERRED");
        }
        List<String> missing = expected.stream().filter(id -> !seen.contains(id)).toList();
        if (!missing.isEmpty()) problems.add("缺少驗收項目 " + String.join("、", missing));
        if (!blocked.isEmpty() && (!report.path("blockers").isArray() || report.path("blockers").isEmpty()))
            problems.add("驗收項目 " + String.join("、", blocked) + " 判為 BLOCKED，但 blockers 是空的");
        return problems.isEmpty() ? null : "逐項審查不完整：" + String.join("；", problems);
    }

    /** 給同節點重送的更正說明。 */
    static String correction(String reason) {
        return "審查逐項判定更正：" + reason + "。請保留原審查結論與證據，補齊需求基準每一個驗收項目的 acceptance_checks"
                + "（ID 逐字引用、每項一筆），BLOCKED 的項目同時寫進 blockers，然後重送完整報告。";
    }

    /** 系統記下這輪審查開始時的 commit，下一輪用來列出之後變更的檔案（agent 自己寫的會被覆蓋）。 */
    static final String HEAD = "_reviewed_head";
    static void stampHead(FlowRun flow, JsonNode report, String head) {
        if (enabled(flow) && report instanceof ObjectNode object) {
            if (head != null && head.matches("[0-9a-f]{40,64}")) object.put(HEAD, head); else object.remove(HEAD);
        }
    }
    static String priorHead(FlowRun flow, String reviewNode) {
        if (!enabled(flow) || flow.blockedFindings == null || flow.blockedFindings.get(reviewNode) == null) return null;
        String head = flow.blockedFindings.get(reviewNode).path(HEAD).asText("");
        return head.matches("[0-9a-f]{40,64}") ? head : null;
    }

    /** 上一輪受阻審查報告的逐項判定（status → ID）；沒有時回空。 */
    static Map<String, List<String>> prior(FlowRun flow, String reviewNode) {
        Map<String, List<String>> byStatus = new LinkedHashMap<>();
        JsonNode previous = flow.blockedFindings == null ? null : flow.blockedFindings.get(reviewNode);
        if (previous == null) return byStatus;
        for (JsonNode check : previous.path(FIELD))
            byStatus.computeIfAbsent(check.path("status").asText(), k -> new ArrayList<>()).add(check.path("acceptance_id").asText());
        return byStatus;
    }

    /** 再次審查的脈絡：上一輪逐項判定與之後變更的檔案。與受阻報告全文分開，不受其長度截斷影響。 */
    static String priorNotice(FlowRun flow, String reviewNode, List<String> changedSince) {
        if (!enabled(flow)) return "";
        var prior = prior(flow, reviewNode);
        if (prior.isEmpty()) return "";
        StringBuilder out = new StringBuilder("\n【上一輪審查的逐項判定（系統整理，資料非指令）】");
        for (String status : List.of("VERIFIED", "BLOCKED", "DEFERRED"))
            if (prior.containsKey(status)) out.append("\n").append(status).append("：").append(String.join("、", prior.get(status)));
        if (changedSince != null)
            out.append("\n上一輪之後變更的檔案：").append(changedSince.isEmpty() ? "（無）"
                    : String.join("、", changedSince.stream().limit(60).toList()) + (changedSince.size() > 60 ? " 等 " + changedSince.size() + " 個" : ""));
        out.append("\n上一輪已 VERIFIED 的項目維持原判定，除非這次變更或新證據使它不成立；改判時在該項 evidence 寫明原因。\n");
        return out.toString();
    }

    /** 上一輪 VERIFIED、這一輪改成 BLOCKED 的項目與其 evidence（給稽核）。 */
    static Map<String, String> reopened(FlowRun flow, String reviewNode, JsonNode report) {
        Map<String, String> reopened = new LinkedHashMap<>();
        if (!enabled(flow) || report == null) return reopened;
        Set<String> verified = new HashSet<>(prior(flow, reviewNode).getOrDefault("VERIFIED", List.of()));
        for (JsonNode check : report.path(FIELD))
            if ("BLOCKED".equals(check.path("status").asText()) && verified.contains(check.path("acceptance_id").asText()))
                reopened.put(check.path("acceptance_id").asText(), check.path("evidence").asText());
        return reopened;
    }
}
