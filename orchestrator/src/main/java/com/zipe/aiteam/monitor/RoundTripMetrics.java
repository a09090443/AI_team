package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.store.AuditLog;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 任務在 agent 間來回的三種指標（定義見 docs-site/docs/monitor-dashboard.md）：
 * <ol>
 *   <li>角色切換：RUNTIME_CALL（actor＝角色、detail 以「節點=」開頭）依稽核順序排列，相鄰兩次角色不同算一次交接。
 *       「回答節點」開頭是諮詢、其他開頭（預審、提案等）是輔助呼叫，都不列入交接鏈。</li>
 *   <li>返工：各節點 visits−1、自動受阻交接次數、工作單 rework 非「首次執行」的張數。</li>
 *   <li>諮詢／總控派工：consultUsed 與答覆筆數；DISPATCH 稽核筆數，舊任務沒有時以 assignmentHistory 推估。</li>
 * </ol>
 */
public final class RoundTripMetrics {
    static final int BASE_AUTOMATIC_HANDOFFS = 6;
    static final int MAX_SEQUENCE = 500;
    private static final Pattern NODE = Pattern.compile("^節點=([^；;（(\\s]+)");
    private static final String FIRST_RUN = "首次執行";

    private RoundTripMetrics() {}

    public record Call(long auditId, String at, String role, String node) {}
    public record Edge(String from, String to, int count) {}
    public record Pair(String a, String b, int count) {}
    public record Switches(int total, List<Edge> directed, List<Pair> pairs, List<Call> sequence, boolean truncated, int auxiliaryCalls) {}
    public record Rework(int total, Map<String, Integer> byNode, int automaticHandoffs, int automaticHandoffLimit, int reworkOrders) {}
    public record Consult(int used, int answers, Integer limit) {}
    public record Dispatch(int count, boolean estimated) {}
    public record Result(Switches switches, Rework rework, Consult consult, Dispatch dispatch) {}

    /**
     * @param audit       此任務的 RUNTIME_CALL 與 DISPATCH 稽核（舊到新）
     * @param flow        flow_run 快照的 JSON（可為 null：legacy 任務）
     * @param consultLimit 配置的每任務諮詢上限（未設定為 null）
     */
    public static Result compute(List<MonitorQueries.AuditRow> audit, JsonNode flow, Integer consultLimit) {
        List<Call> calls = new ArrayList<>();
        int auxiliary = 0, dispatches = 0;
        for (MonitorQueries.AuditRow row : audit) {
            if (AuditLog.ACTION_DISPATCH.equals(row.action())) { dispatches++; continue; }
            if (!AuditLog.ACTION_RUNTIME.equals(row.action()) || AuditLog.ACTOR_SYSTEM.equals(row.actor())) continue;
            String node = node(row.detail());
            if (node == null) { auxiliary++; continue; }
            calls.add(new Call(row.id(), row.at(), row.actor(), node));
        }
        return new Result(switches(calls, auxiliary), rework(flow), consult(flow, consultLimit), dispatch(flow, dispatches));
    }

    static String node(String detail) {
        if (detail == null) return null;
        Matcher m = NODE.matcher(detail);
        return m.find() ? m.group(1) : null;
    }

    private static Switches switches(List<Call> calls, int auxiliary) {
        Map<String, Integer> directed = new LinkedHashMap<>();
        Map<String, Integer> pairs = new LinkedHashMap<>();
        int total = 0;
        for (int i = 1; i < calls.size(); i++) {
            String from = calls.get(i - 1).role(), to = calls.get(i).role();
            if (Objects.equals(from, to)) continue;
            total++;
            directed.merge(from + "\u0000" + to, 1, Integer::sum);
            String a = from.compareTo(to) <= 0 ? from : to, b = a.equals(from) ? to : from;
            pairs.merge(a + "\u0000" + b, 1, Integer::sum);
        }
        List<Edge> edges = new ArrayList<>();
        directed.forEach((k, v) -> { String[] p = k.split("\u0000"); edges.add(new Edge(p[0], p[1], v)); });
        List<Pair> pairList = new ArrayList<>();
        pairs.forEach((k, v) -> { String[] p = k.split("\u0000"); pairList.add(new Pair(p[0], p[1], v)); });
        pairList.sort(Comparator.comparingInt(Pair::count).reversed());
        boolean truncated = calls.size() > MAX_SEQUENCE;
        List<Call> sequence = truncated ? calls.subList(calls.size() - MAX_SEQUENCE, calls.size()) : calls;
        return new Switches(total, edges, pairList, List.copyOf(sequence), truncated, auxiliary);
    }

    private static Rework rework(JsonNode flow) {
        Map<String, Integer> byNode = new LinkedHashMap<>();
        int total = 0;
        if (flow != null) {
            for (Iterator<Map.Entry<String, JsonNode>> it = flow.path("visits").fields(); it.hasNext(); ) {
                var e = it.next();
                int extra = Math.max(e.getValue().asInt() - 1, 0);
                if (extra > 0) { byNode.put(e.getKey(), extra); total += extra; }
            }
        }
        int handoffs = flow == null ? 0 : flow.path("automaticHandoffs").asInt();
        int limit = BASE_AUTOMATIC_HANDOFFS + (flow == null ? 0 : flow.path("automaticHandoffExtraBudget").asInt());
        int orders = 0;
        if (flow != null)
            for (JsonNode order : flow.path("workOrders")) {
                String rework = order.path("rework").asText("");
                if (!rework.isBlank() && !FIRST_RUN.equals(rework)) orders++;
            }
        return new Rework(total, byNode, handoffs, limit, orders);
    }

    private static Consult consult(JsonNode flow, Integer limit) {
        if (flow == null) return new Consult(0, 0, limit);
        return new Consult(flow.path("consultUsed").asInt(), flow.path("consultations").size(), limit);
    }

    private static Dispatch dispatch(JsonNode flow, int audited) {
        if (audited > 0 || flow == null) return new Dispatch(audited, false);
        int history = flow.path("assignmentHistory").size();
        return new Dispatch(history, history > 0);
    }
}
