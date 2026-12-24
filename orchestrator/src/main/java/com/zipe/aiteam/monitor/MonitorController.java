package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.ConfiguredExecutor;
import com.zipe.aiteam.flow.TeamCatalog;
import com.zipe.aiteam.flow.Traceability;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.store.TaskStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;
import java.nio.file.NoSuchFileException;
import java.util.*;

/**
 * 唯讀監控 API。只有 GET；不寫資料庫、不改快照、不呼叫 runtime，也不提供任何核准或操作。
 * 欄位定義與資料來源見 docs-site/docs/monitor-dashboard.md。
 */
@RestController
@ConditionalOnWebApplication
public class MonitorController {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final MonitorQueries queries;
    private final TaskStore store;
    private final AiTeamProperties props;
    private final MonitorStream stream;
    @Autowired(required = false)
    private TeamCatalog catalog;
    @Autowired(required = false)
    private ConfiguredExecutor executor;
    @Autowired(required=false)
    private com.zipe.aiteam.runtime.LiveSupervisor supervisor;

    public record Agent(String id, String name, String runtime, String model) {}
    public record Agents(String project, List<Agent> roles, List<ConfiguredExecutor.ActiveCall> active) {}

    @GetMapping("/monitor/api/agents")
    public Agents agents() {
        var active = executor == null ? List.<ConfiguredExecutor.ActiveCall>of() : executor.activeCalls();
        if (catalog == null || !catalog.enabled()) return new Agents(null, List.of(), active);
        var definition = catalog.snapshot().definition();
        var roles = definition.roles().entrySet().stream().map(e -> {
            var r = e.getValue();
            return new Agent(e.getKey(), r.name(), r.runtime(), r.model());
        }).toList();
        return new Agents(definition.project().name(), roles, active);
    }

    public MonitorController(MonitorQueries queries, TaskStore store, AiTeamProperties props, MonitorStream stream) {
        this.queries = queries;
        this.store = store;
        this.props = props;
        this.stream = stream;
    }

    @GetMapping({"/monitor", "/monitor/"})
    public ResponseEntity<Void> page() {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("/monitor/index.html")).build();
    }

    @GetMapping("/monitor/api/overview")
    public List<MonitorQueries.StateCount> overview() {
        return queries.overview();
    }

    @GetMapping("/monitor/api/tasks")
    public List<MonitorQueries.TaskRow> tasks(@RequestParam(required = false) String state,
                                             @RequestParam(required = false) Long before,
                                             @RequestParam(defaultValue = "50") int limit) {
        if (state != null && (state.isBlank() || !state.matches("[A-Z_]{1,40}"))) state = null;
        return queries.tasks(state, before, limit).stream().map(t -> new MonitorQueries.TaskRow(
                t.id(), t.state(), t.requester(), redact(t.request()), t.createdAt(), t.updatedAt(),
                t.node(), t.activeNode(), t.dialogue(), t.continuationOf(), t.successor(), t.blocked())).toList();
    }

    @GetMapping("/monitor/api/tasks/{id}")
    public Map<String, Object> summary(@PathVariable String id) {
        MonitorQueries.TaskDetail task = task(id);
        JsonNode tree = tree(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task", redactTask(task));
        if (tree != null) {
            JsonNode definition = tree.path("snapshot").path("definition");
            Map<String, Object> flow = new LinkedHashMap<>();
            flow.put("revision", text(tree.path("snapshot").path("revision")));
            flow.put("project", text(definition.path("project").path("name")));
            flow.put("team", text(definition.path("id")));
            flow.put("node", text(tree.path("node")));
            flow.put("activeNode", text(tree.path("activeNode")));
            flow.put("transitions", tree.path("transitions").asInt());
            flow.put("maxTransitions", definition.path("maxTransitions").asInt());
            flow.put("lastBlockReason", redact(text(tree.path("lastBlockReason"))));
            flow.put("pendingDispatch", text(tree.path("pendingDispatch")));
            flow.put("dialogue", tree.path("dialogue").asBoolean());
            flow.put("continuationOf", text(tree.path("continuationOf")));
            flow.put("successor", text(tree.path("successor")));
            flow.put("prUrl", text(tree.path("prUrl")));
            flow.put("dynamicPlan", tree.path("workGraphInstantiated").asBoolean() || tree.hasNonNull("workPlan"));
            result.put("flow", flow);
        }
        return result;
    }

    @GetMapping("/monitor/api/tasks/{id}/history")
    public JsonNode history(@PathVariable String id) {
        var t = task(id);
        var result = JSON.createObjectNode();
        result.put("id",id).put("state",t.state()).put("request",t.request()).put("failure",t.failureReason())
                .put("created",t.createdAt()).put("updated",t.updatedAt()).put("captured",java.time.Instant.now().toString());
        result.set("bounds",JSON.valueToTree(queries.historyBounds(id)));
        var gaps = result.putArray("gaps");
        var snapshot = result.putObject("evidence");
        try {
            var flow = tree(id);
            if (flow == null) gaps.add("沒有流程快照，僅列留存紀錄。");
            else {
                result.put("project",flow.at("/snapshot/definition/project/name").asText(""));
                result.put("revision",flow.at("/snapshot/revision").asText(""));
                for (String key : List.of("node","activeNode","lastBlockReason","baselineRevision","comparisonBase",
                        "requirementReviews","requirementSeal","assignmentHistory","automaticHandoffs","workOrders",
                        "consultations","planApprovals","issueInventory","issueEvidence","blockedFindings","heads",
                        "verificationHistory","independentEvidence","receipts","escalationHistory","visits",
                        "approvalHead","publishedHead","prUrl","continuationOf","successor","workPlan","documentReviewTrace"))
                    if (flow.hasNonNull(key)) snapshot.set(key,flow.get(key));
            }
        } catch (IllegalStateException invalid) { gaps.add("快照無法解析，無法核對當前收據。"); }
        try {
            var calls = queries.inputs.calls(props.homePath(),id);
            result.set("calls",JSON.valueToTree(calls));
            if (calls.isEmpty()) gaps.add("沒有可查閱的派工輸入檔。");
            if (calls.size()==PromptFiles.MAX_CALLS) gaps.add("已達 500 組輸入上限，較早資料可能未列入。");
        } catch (java.io.IOException unavailable) { gaps.add("無法讀取派工輸入目錄。"); }
        return historySafe(result);
    }

    @GetMapping("/monitor/api/tasks/{id}/history/{source}")
    public JsonNode historyPage(@PathVariable String id,@PathVariable String source,
                                @RequestParam long after,@RequestParam long until) {
        task(id);
        var rows = JSON.createArrayNode();
        for (var row : queries.historyRows(id,source,after,until)) {
            var item = JSON.valueToTree(row);
            var object = (com.fasterxml.jackson.databind.node.ObjectNode)item;
            for (String key : List.of("report","usage")) {
                if (!object.hasNonNull(key)) continue;
                try { object.set(key,JSON.readTree(object.get(key).asText())); }
                catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                    object.remove(key);
                    object.put("gap","資料格式無法解析");
                }
            }
            if (object.has("report") && !object.hasNonNull("report")) object.put("gap","回報不存在或超過 524288 字元");
            rows.add(object);
        }
        return historySafe(rows);
    }

    @GetMapping("/monitor/api/tasks/{id}/history/input/{revision}/{call}")
    public JsonNode historyInput(@PathVariable String id,@PathVariable String revision,@PathVariable String call)
            throws java.io.IOException {
        task(id);
        var result = JSON.createObjectNode();
        var gaps = result.putArray("gaps");
        var files = result.putObject("files");
        for (String name : PromptFiles.historyNames(call)) {
            try {
                var file = queries.inputs.read(props.homePath(),id,revision,call,name,secrets());
                if (file.truncated()) gaps.add(name+" 超過 256 KiB，未收錄");
                else if (name.endsWith(".json")) files.set(name,JSON.readTree(file.text()));
                else files.put(name,file.text());
            } catch (NoSuchFileException missing) {
                if (!name.endsWith("-handoff-reports.json")) gaps.add(name+" 缺少");
            } catch (java.io.IOException invalid) { gaps.add(name+" 無法解析"); }
        }
        return historySafe(result);
    }

    private JsonNode historySafe(JsonNode value) {
        return Redaction.history(value,secrets());
    }

    @GetMapping("/monitor/api/tasks/{id}/timeline")
    public List<MonitorQueries.AuditRow> timeline(@PathVariable String id, @RequestParam(defaultValue = "0") long after,
                                                  @RequestParam(defaultValue = "500") int limit) {
        task(id);
        List<MonitorQueries.AuditRow> rows = new ArrayList<>();
        for (MonitorQueries.AuditRow row : queries.audit(id, after, limit))
            rows.add(new MonitorQueries.AuditRow(row.id(), row.at(), row.actor(), row.action(), redact(row.detail()), row.costUsd(), row.sessionId()));
        return rows;
    }

    @GetMapping("/monitor/api/tasks/{id}/recovery")
    public JsonNode recovery(@PathVariable String id) {
        task(id);
        var result = JSON.createObjectNode();
        var events = result.putArray("events");
        var attempts = result.putArray("attempts");
        for (var a : queries.recentReports(id)) {
            var attempt = attempts.addObject().put("id", a.id()).put("node", a.node()).put("at", a.at());
            if (a.report() != null) {
                try { attempt.set("report", JSON.readTree(a.report())); }
                catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { /* 保留無法解析的執行紀錄 */ }
            }
        }
        for (var e : queries.recovery(id))
            events.addObject().put("id", e.id()).put("at", e.at()).put("actor", e.actor())
                    .put("action", e.action()).put("detail", e.detail());
        JsonNode tree = tree(id);
        if (tree != null) {
            for (String key : List.of("lastBlockReason", "blockedFindings", "issueInventory", "issueEvidence",
                    "automaticHandoffs", "assignmentHistory", "workOrders", "visits", "heads", "consultations",
                    "requirementReviews", "requirementSeal", "executionRecovery", "consultUsed", "automaticHandoffHops"))
                result.set(key, tree.get(key));
            if(supervisor!=null) result.set("supervisionBudget",JSON.valueToTree(supervisor.budget(id)));
            for(String field:List.of("evidenceReviews","routeChecks","operationHistory","evidenceWork"))
                if(tree.has(field)) result.set(field,tree.get(field));
            var plans=result.putObject("proofPlans");
            tree.path("receipts").fields().forEachRemaining(entry->entry.getValue().path("scenarios").forEach(s->{
                if(s.has("proof")) plans.set(entry.getKey()+"/"+s.path("id").asText(),s);
            }));
            var incidents = result.putObject("dispatchIncidents");
            tree.path("dispatchIncidents").fields().forEachRemaining(entry -> {
                var incident=entry.getValue();
                var view=incidents.putObject(entry.getKey());
                for (String field : List.of("source","target","producer","kind","field","actual","eligible","state","note"))
                    if (incident.hasNonNull(field)) view.set(field, incident.get(field));
                var order=incident.path("order");
                for (String field : List.of("action","owner","evidence","verify"))
                    if (order.hasNonNull(field)) view.set(field,order.get(field));
                if (incident.at("/reply/role").isTextual()) view.put("selected",incident.at("/reply/role").asText());
            });
            var reports = result.putObject("reports");
            tree.path("receipts").fields().forEachRemaining(e -> {
                var report = reports.putObject(e.getKey());
                for (String field : List.of("summary", "status", "verdict", "owner_waiver"))
                    if (e.getValue().hasNonNull(field)) report.set(field, e.getValue().get(field));
            });
        }
        return redactTree(result);
    }

    @GetMapping("/monitor/api/tasks/{id}/acceptance")
    public JsonNode acceptance(@PathVariable String id) {
        task(id);
        var result = JSON.createObjectNode();
        JsonNode tree = tree(id);
        if (tree == null) return result;
        String baseline = text(tree.get("baselineRevision"));
        result.put("baseline", baseline);
        for (String key : List.of("workOrders", "issueInventory", "heads"))
            result.set(key, tree.get(key));
        JsonNode independent = tree.path("independentEvidence");
        if (independent.isObject()) {
            var evidence = result.putObject("independent");
            for (String key : List.of("taskId", "baseline", "head", "completedAt", "changedFiles"))
                evidence.set(key, independent.get(key));
        }
        var nodes = tree.path("snapshot").path("definition").path("nodes");
        var receipts = tree.path("receipts");
        var plans = result.putObject("plans");
        var checks = result.putArray("checks");
        nodes.fields().forEachRemaining(entry -> {
            String node = entry.getKey();
            JsonNode receipt = receipts.path(node);
            switch (entry.getValue().path("gate").asText()) {
                case "REQUIREMENTS" -> {
                    if (receipt.has("requirements") && !result.has("requirements"))
                        result.set("requirements", receipt.get("requirements"));
                }
                case "TEST_PLAN" -> {
                    if (receipt.has("scenarios") && baseline != null && !baseline.isBlank()
                            && baseline.equals(text(receipt.get("baseline_revision"))))
                        plans.set(node, receipt.get("scenarios"));
                }
                case "VERIFICATION" -> {
                    String planId = entry.getValue().path("plan").asText("");
                    JsonNode plan = receipts.path(planId);
                    if (!receipt.isObject()) return;
                    var check = checks.addObject().put("node", node).put("plan", planId);
                    // 在遮蔽前比對原始計畫，舊版本只列警示，不傳回可混用的結果。
                    if (baseline != null && !baseline.isBlank() && baseline.equals(text(plan.get("baseline_revision")))
                            && baseline.equals(text(receipt.get("baseline_revision")))
                            && Traceability.digest(plan).equals(text(receipt.get("plan_revision"))))
                        check.set("results", receipt.get("scenario_results"));
                }
                default -> { }
            }
        });
        return redactTree(result);
    }

    @GetMapping("/monitor/api/tasks/{id}/graph")
    public WorkGraphView.Result graph(@PathVariable String id, @RequestParam(required = false) Integer history) {
        task(id);
        FlowRun flow = store.flow(id).orElseThrow(() -> new NoSuchElementException("此任務沒有 v2 流程快照（legacy 任務）"));
        JsonNode tree = tree(id);
        return history == null ? WorkGraphView.current(flow, tree) : WorkGraphView.history(flow, tree, history);
    }

    @GetMapping("/monitor/api/tasks/{id}/brief")
    public Map<String, Object> brief(@PathVariable String id) {
        MonitorQueries.TaskDetail task = task(id);
        JsonNode tree = tree(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("request", redact(task.request()));
        result.put("requester", task.requester());
        result.put("createdAt", task.createdAt());
        if (tree != null) {
            for (String key : List.of("workPlan", "workOrders", "assignments", "assignmentHistory", "baselineRevision",
                    "supplements", "issueContext", "pendingDispatch"))
                result.put(key, redactTree(tree.get(key)));
        }
        return result;
    }

    @GetMapping("/monitor/api/tasks/{id}/prompts")
    public Map<String, Object> prompts(@PathVariable String id) throws Exception {
        task(id);
        Map<String, Object> result = new LinkedHashMap<>();
        Optional<FlowRun> flow = store.flow(id);
        Map<String, String> current = catalog != null && catalog.enabled() ? catalog.snapshot().assets() : Map.of();
        result.put("frozen", flow.map(f -> PromptFiles.frozen(f.snapshot, current, secrets())).orElse(null));
        result.put("calls", queries.inputs.calls(props.homePath(), id));
        return result;
    }

    @GetMapping("/monitor/api/tasks/{id}/prompts/{revision}/{call}/{file}")
    public PromptFiles.Content promptFile(@PathVariable String id, @PathVariable String revision,
                                          @PathVariable String call, @PathVariable String file) throws Exception {
        task(id);
        return queries.inputs.read(props.homePath(), id, revision, call, file, secrets());
    }

    @GetMapping("/monitor/api/tasks/{id}/knowledge")
    public JsonNode knowledge(@PathVariable String id) {
        task(id);
        var result=JSON.createObjectNode();
        var attempts=result.putArray("attempts");
        for (var row:queries.knowledgeReports(id)) {
            try {
                var knowledge=JSON.readTree(row.report());
                if (!knowledge.isObject()) continue;
                for (var source:knowledge.path("sources"))
                    if (source instanceof com.fasterxml.jackson.databind.node.ObjectNode object) object.remove("anchor");
                attempts.addObject().put("id",row.id()).put("node",row.node()).put("at",row.at())
                        .set("knowledge",knowledge);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { /* older free-form report */ }
        }
        var flow=tree(id);
        if (flow!=null) {
            result.set("understanding",flow.path("understanding"));
            var reviews=result.putArray("reviews");
            for (var entry:flow.path("requirementReviews")) {
                var summary=reviews.addObject();
                for (String field:List.of("at","result","draft","elapsedMs","evidence","verdicts","adjudication","reason"))
                    summary.set(field,entry.path(field));
            }
            result.put("baseline",flow.path("requirementSeal").path("draft").asText());
        }
        return Redaction.history(result,secrets());
    }

    @GetMapping("/monitor/api/tasks/{id}/memory")
    public MemoryLayers.Result memory(@PathVariable String id) {
        task(id);
        Optional<FlowRun> flow = store.flow(id);
        JsonNode tree = tree(id);
        if (tree instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
            // 配置與歷史快照不屬於任務記憶，先去掉再遮蔽，避免整份配置重複序列化。
            object.remove("snapshot");
            object.remove("migrationHistory");
        }
        tree = redactTree(tree);
        return MemoryLayers.compute(tree, flow.map(f -> f.snapshot.definition()).orElse(null),
                queries.attempts(id), store.checkpoint(id).orElse(null));
    }

    @GetMapping("/monitor/api/tasks/{id}/roundtrips")
    public RoundTripMetrics.Result roundTrips(@PathVariable String id) {
        task(id);
        JsonNode tree = tree(id);
        Integer limit = null;
        if (tree != null) {
            JsonNode value = tree.path("snapshot").path("definition").path("collaboration").path("consultPerTask");
            if (value.isInt()) limit = value.asInt();
        }
        return RoundTripMetrics.compute(queries.auditOf(id, List.of(AuditLog.ACTION_RUNTIME, AuditLog.ACTION_DISPATCH)), tree, limit);
    }

    @GetMapping(value = "/monitor/api/stream", produces = "text/event-stream")
    public SseEmitter events() { return stream.open(); }

    @ExceptionHandler({IllegalArgumentException.class, org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, String>> badRequest(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", Objects.toString(e.getMessage(), "參數錯誤")));
    }

    @ExceptionHandler({NoSuchElementException.class, NoSuchFileException.class})
    public ResponseEntity<Map<String, String>> notFound(Exception e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", Objects.toString(e.getMessage(), "找不到")));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> broken(IllegalStateException e) {
        // 例如流程快照無法解析：如實回報，不猜測內容。
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", Objects.toString(e.getMessage(), "讀取失敗")));
    }

    private MonitorQueries.TaskDetail task(String id) {
        if (id == null || !id.matches("[0-9]{1,12}")) throw new IllegalArgumentException("任務編號必須是數字");
        return queries.task(id).orElseThrow(() -> new NoSuchElementException("找不到任務 " + id));
    }

    private JsonNode tree(String id) {
        String raw = queries.flowJson(id);
        if (raw == null) return null;
        try { return JSON.readTree(raw); }
        catch (Exception e) { throw new IllegalStateException("流程快照無法解析", e); }
    }

    private MonitorQueries.TaskDetail redactTask(MonitorQueries.TaskDetail t) {
        return new MonitorQueries.TaskDetail(t.id(), t.state(), t.channel(), t.requester(), redact(t.request()), t.redoCount(),
                redact(t.failureReason()), t.createdAt(), t.updatedAt());
    }

    private JsonNode redactTree(JsonNode node) {
        if (node == null || node.isNull()) return node;
        try { return JSON.readTree(redact(JSON.writeValueAsString(node))); }
        catch (Exception e) { throw new IllegalStateException("遮蔽後無法解析", e); }
    }

    private String redact(String text) { return Redaction.apply(text, secrets()); }

    private List<String> secrets() {
        List<String> values = new ArrayList<>();
        values.add(props.githubToken());
        values.add(props.slackBotToken());
        values.add(props.slackAppToken());
        return values;
    }

    private static String text(JsonNode node) { return node == null || node.isNull() || node.isMissingNode() ? null : node.asText(); }
}
