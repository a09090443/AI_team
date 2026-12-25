package com.zipe.aiteam.task;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.Set;

/** 核對情境完整性；證據內容仍需 QA 執行與 Reviewer 獨立查核。 */
public final class QaGate {
    private QaGate() {}
    public static String planReason(JsonNode plan) {
        if (plan == null || !"READY".equals(plan.path("status").asText())) return "QA 測試計畫缺少或尚未就緒，須先完成規劃。";
        JsonNode scenarios = plan.path("scenarios");
        if (!scenarios.isArray() || scenarios.isEmpty()) return "QA 測試計畫沒有情境。";
        Set<String> ids = new HashSet<>();
        for (JsonNode s : scenarios) {
            for (String field : new String[]{"id", "criterion", "preconditions", "test_data", "method", "steps", "expected_result", "environment"}) {
                if (!s.path(field).isTextual() || s.path(field).asText().isBlank()) return "QA 情境缺少非空欄位：" + field;
            }
            if (!ids.add(s.path("id").asText())) return "QA 情境 ID 重複。";
        }
        return null;
    }

    /** 只列核准情境中的結構缺口，保留原報告供獨立重判，不以此摘要認定通過。 */
    public static String coverageHandoff(JsonNode plan, JsonNode report, JsonNode previous) {
        if (plan == null || !report.path("scenario_results").isArray()) return "";
        var current = gaps(plan, report);
        if (current.isEmpty()) return "";
        var repeated = new LinkedHashSet<>(current);
        if (previous == null || !previous.path("scenario_results").isArray()
                || report.path("plan_revision").asText("").isBlank() || report.path("baseline_revision").asText("").isBlank()
                || !previous.path("plan_revision").equals(report.path("plan_revision"))
                || !previous.path("baseline_revision").equals(report.path("baseline_revision"))) repeated.clear();
        else repeated.retainAll(gaps(plan, previous));
        return "待核對情境 " + current + (repeated.isEmpty() ? "" : "，同版計畫重複受阻 " + repeated
                + "，先比對歷輪反例與遺漏分支") + "，合併同類修復並逐項重驗。\n";
    }

    private static Set<String> gaps(JsonNode plan, JsonNode report) {
        Set<String> pending = new LinkedHashSet<>(), seen = new HashSet<>();
        plan.path("scenarios").forEach(s -> pending.add(s.path("id").asText()));
        for (JsonNode row : report.path("scenario_results")) {
            String id = row.path("scenario_id").asText();
            if (!seen.add(id)) pending.add(id);
            else if ("PASS".equals(row.path("status").asText()) && missingEvidence(row).isEmpty()) pending.remove(id);
        }
        return pending;
    }

    private static java.util.List<String> missingEvidence(JsonNode row) {
        return java.util.stream.Stream.of("actual_result", "evidence", "command")
                .filter(field -> !row.path(field).isTextual() || row.path(field).asText().isBlank()).toList();
    }

    public static String executionReason(JsonNode plan, JsonNode report) {
        String invalid = planReason(plan);
        if (invalid != null) return invalid;
        if (report == null || !report.path("scenario_results").isArray()) return "QA 缺少逐情境執行結果，禁止發布。";
        Set<String> expected = new LinkedHashSet<>();
        var problems = new ArrayList<String>();
        plan.path("scenarios").forEach(s -> expected.add(s.path("id").asText()));
        Set<String> actual = new HashSet<>();
        for (JsonNode result : report.path("scenario_results")) {
            String id = result.path("scenario_id").asText();
            if (!expected.contains(id) || !actual.add(id)) problems.add("QA 結果包含未知或重複情境 ID：" + id);
            if (!"PASS".equals(result.path("status").asText())) problems.add("QA 情境 " + id + " 未通過或無法驗證");
            var missing = missingEvidence(result);
            if (!missing.isEmpty()) problems.add("QA 情境 " + id + " 缺少 " + String.join("、", missing));
        }
        expected.removeAll(actual);
        if (!expected.isEmpty()) problems.add("QA 執行結果遺漏測試計畫情境：" + expected);
        for (JsonNode f : report.path("findings")) {
            if ("HIGH".equals(f.path("severity").asText())) problems.add("QA 仍有 HIGH 問題，禁止發布。");
        }
        if (report.path("uncertainties").isArray() && !report.path("uncertainties").isEmpty()) problems.add("QA 仍有未核實事項，禁止發布。");
        return problems.isEmpty() ? null : String.join("；", problems);
    }
}
