package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 系統獨立驗證要跑哪些指令：依 git 實際變更與配置的 commandScopes／qaOnlyPaths 判定，不採信 agent 自陳。
 * #1044 只改文件、網站與設定範本，每輪仍跑 23～30 分鐘的後端與前端全套測試，同一個 commit 也重跑。
 *
 * 規則（任何不確定都全跑）：
 * - 沒設 commandScopes、查不到變更清單、清單為空：全跑。
 * - 每個變更檔案歸類：純文件（沿用 docOnlyPaths 與純文字規則）／QA 專屬（qaOnlyPaths，含其中的建置檔）／
 *   屬於某些指令範圍／都不屬於。只要有一個「都不屬於」就全跑。
 * - 其餘只跑範圍內有變更的指令。
 * 需要跑的指令若在同一任務、同一配置版本下以相同輸入指紋通過過，就重用那次結果（見 {@link #fingerprints}）。
 */
public final class VerificationPlan {
    private VerificationPlan() {}

    public enum Action { RUN, SKIP, REUSE }
    /**
     * 每個配置指令一筆。RUN／REUSE 帶紀錄路徑與雜湊；REUSE 另帶來源 commit。matched 最多列 20 個命中檔案。
     */
    public record Decision(int index, List<String> argv, Action action, String reason, List<String> matched,
                           String fingerprint, String log, String sha256, String sourceHead) {}
    /** 同一任務內通過過的指令結果，供相同輸入指紋時重用；FlowRun.verificationHistory 保存最多 20 筆。 */
    public record HistoryEntry(List<String> argv, String fingerprint, String configuration, String head, String log, String sha256,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String caseSummary) {
        public HistoryEntry(List<String> argv,String fingerprint,String configuration,String head,String log,String sha256) {
            this(argv,fingerprint,configuration,head,log,sha256,null);
        }
    }
    static final int HISTORY_LIMIT = 20;
    static final int MATCHED_LIMIT = 20;

    /** IDs are scoped to the snapshot and retain their configured positions when local E2E is excluded. */
    static Map<String, List<String>> projectCommands(TeamDefinition definition) {
        var configured = definition.project().verification();
        if (definition.version() < 2 || configured == null || configured.commands() == null) return Map.of();
        Map<String, List<String>> commands = new LinkedHashMap<>();
        for (int i : BrowserE2e.originalPositions(definition))
            commands.put("project-verification:" + (i + 1), configured.commands().get(i));
        return commands;
    }

    /** The independent executor owns exact root commands selected by the plan.
     * Separately required role checks, pinned scripts and differing flags stay distinct. */
    static void excludeDuplicates(FlowRun flow, Node node, Map<String,Operation> available) {
        var receipt=flow.independentEvidence;
        if (node==null || node.gate()!=Gate.VERIFICATION || node.plan()==null || receipt==null
                || receipt.decisions()==null || flow.dialogue || !flow.snapshot.revision().equals(receipt.configuration())
                || !Objects.equals(flow.baselineRevision,receipt.baseline())) return;
        var ids=new HashSet<String>();
        Optional.ofNullable(flow.receipts.get(node.plan())).ifPresent(plan -> plan.path("scenarios").forEach(
                scenario -> scenario.path("operation_ids").forEach(id -> ids.add(id.asText()))));
        var entries=projectCommands(flow.snapshot.definition());
        var owned=receipt.decisions().stream().filter(d -> d.action()==Action.RUN || d.action()==Action.REUSE)
                .filter(d -> d.log()!=null && d.sha256()!=null).map(Decision::argv)
                .filter(argv -> ids.stream().map(entries::get).anyMatch(argv::equals)).toList();
        available.entrySet().removeIf(e -> !ids.contains(e.getKey()) && e.getValue().atRepositoryRoot()
                && e.getValue().scriptSha256()==null && !e.getValue().isolatedBuild() && e.getValue().qaRehearsalOrder()==null
                && owned.contains(e.getValue().argv()));
    }

    static Set<List<String>> requiredProjectCommands(FlowRun flow) {
        var definition = flow.snapshot.definition();
        var commands = projectCommands(definition);
        if (commands.isEmpty()) return Set.of();
        Set<List<String>> required = new HashSet<>();
        for (String planId : definition.nodes().values().stream().filter(n -> n.gate() == Gate.VERIFICATION)
                .map(Node::plan).filter(Objects::nonNull).distinct().toList()) {
            JsonNode plan = flow.receipts.get(planId);
            if (plan == null) continue;
            for (JsonNode scenario : plan.path("scenarios")) for (JsonNode operation : scenario.path("operation_ids")) {
                var argv = commands.get(operation.asText());
                if (argv != null) required.add(argv);
            }
        }
        return required;
    }

    /** Same static node and template capabilities for planning and independent review. */
    public static Map<String,Object> routes(TeamDefinition d) {
        var routes = new TreeMap<String,Object>();
        d.nodes().forEach((id,n) -> routes.put(id,List.of(Objects.toString(n.gate(),""),Objects.toString(n.routes(),""),
                VerificationPlan.forVerification(d,id))));
        Optional.ofNullable(d.project().dynamicPlan()).ifPresent(plan -> plan.templates().forEach((name,target) -> {
            String id=OperationContract.TEMPLATE_PREFIX+name;
            routes.put(id,List.of(Objects.toString(target.gate(),""),VerificationPlan.forVerification(d,id,target)));
        }));
        return routes;
    }

    static Set<String> operationIds(TeamDefinition definition, Collection<String> plans) {
        Set<String> ids = new TreeSet<>();
        definition.nodes().forEach((id, node) -> {
            if (node.gate() != Gate.VERIFICATION || node.plan() == null || !plans.contains(node.plan())) return;
            ids.addAll(forVerification(definition,id));
        });
        return ids;
    }

    static Set<String> forVerification(TeamDefinition definition, String id) {
        return forVerification(definition,id,definition.nodes().get(id));
    }

    static Set<String> forVerification(TeamDefinition definition,String id,TeamDefinition.Node node) {
        Set<String> ids = new TreeSet<>(OperationContract.forNode(definition,id).keySet());
        if (node.gate() == Gate.VERIFICATION) {
            ids.addAll(projectCommands(definition).keySet());
            if (SandboxE2e.isQa(definition, id)) ids.add(SandboxE2e.DEPLOYMENT_RECEIPTS);
            if (OperationContract.inspectAvailable(definition)) {
                ids.add(OperationContract.INSPECT_CONTENT);
                ids.add(FileComparison.OPERATION);
            }
            if (JsonAdditionsComparison.enabled(definition)) ids.add(JsonAdditionsComparison.OPERATION);
        }
        ids.removeIf(op -> !SandboxE2e.compatible(definition,node,op));
        return ids;
    }

    /** fullRun 時 fullRunReason 說明原因；否則 matched.get(i) 非空的指令才需要跑。 */
    public record Selection(boolean fullRun, String fullRunReason, List<List<String>> matched) {
        public boolean needs(int index) { return fullRun || !matched.get(index).isEmpty(); }
    }

    public static boolean scoped(Verification spec) { return spec.commandScopes() != null; }

    public static Selection select(Verification spec, List<String> changed) {
        int n = spec.commands().size();
        List<List<String>> matched = new ArrayList<>();
        for (int i = 0; i < n; i++) matched.add(new ArrayList<>());
        if (!scoped(spec)) return new Selection(true, "未設定 commandScopes，依配置全跑", matched);
        if (changed == null) return new Selection(true, "查不到任務基準以來的變更檔案，全跑", matched);
        if (changed.isEmpty()) return new Selection(true, "沒有變更檔案，無法判定範圍，全跑", matched);
        for (String path : changed) {
            if (path == null || path.isBlank()) return new Selection(true, "變更清單含空白路徑，全跑", matched);
            if (qaOnly(spec, path) || docText(spec, path)) continue;
            boolean hit = false;
            for (int i = 0; i < n; i++) if (PathRules.allows(spec.commandScopes().get(i), path)) {
                hit = true;
                if (matched.get(i).size() < MATCHED_LIMIT) matched.get(i).add(path);
            }
            if (!hit) return new Selection(true, "檔案不屬於任何指令範圍，也不是純文件或 QA 專屬路徑：" + path + "，全跑", matched);
        }
        return new Selection(false, null, matched);
    }

    static boolean qaOnly(Verification spec, String path) { return spec.qaOnlyPaths() != null && PathRules.allows(spec.qaOnlyPaths(), path); }
    static boolean docText(Verification spec, String path) {
        return spec.docOnlyPaths() != null && !DocOnlyChanges.forcesFullRun(path) && PathRules.allows(spec.docOnlyPaths(), path);
    }

    /**
     * 每個指令的輸入指紋。tree 為 HEAD 的 `git ls-tree -r` 條目（「mode sha<TAB>path」）。
     * 有範圍時納入該指令範圍內的檔案，以及「共用檔」（不屬於任何範圍、也不是純文件或 QA 專屬）——共用檔一變，所有重用都失效；
     * 沒設範圍時納入整棵樹，所以只有同一份內容才會重用。
     */
    public static List<String> fingerprints(Verification spec, List<String> tree) {
        int n = spec.commands().size();
        List<StringBuilder> material = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            var key = new StringBuilder(String.join("\u0000", spec.commands().get(i))).append('\n');
            if (!spec.reports(i).isEmpty()) key.append("junit-v3\0").append(spec.reports(i)).append('\0')
                    .append(com.zipe.aiteam.review.CaseEvidence.runner()).append('\n');
            java.util.Optional.of(com.zipe.aiteam.sandbox.ExecutionSandbox.verificationRoots()).filter(s->!s.isEmpty())
                    .ifPresent(s->key.append("readonly\0").append(s).append('\0'));
            material.add(key);
        }
        for (String entry : tree) {
            int tab = entry.indexOf('\t');
            if (tab < 0) throw new IllegalStateException("無法解析 git ls-tree 條目");
            String path = entry.substring(tab + 1);
            if (!scoped(spec)) { material.forEach(m -> m.append(entry).append('\n')); continue; }
            boolean any = false;
            for (int i = 0; i < n; i++) if (PathRules.allows(spec.commandScopes().get(i), path)) { material.get(i).append(entry).append('\n'); any = true; }
            if (!any && !qaOnly(spec, path) && !docText(spec, path)) material.forEach(m -> m.append(entry).append('\n'));
        }
        return material.stream().map(m -> sha256(m.toString())).toList();
    }

    /** 載入配置時的檢查；qaOnlyPaths 與指令範圍的重疊用保守的固定前綴判斷，寧可拒絕也不放寬。 */
    static void validate(Verification v) {
        com.zipe.aiteam.review.CaseEvidence.validate(v);
        if (v.commandScopes() != null) {
            TeamCatalog.require(v.commandScopes().size() == v.commands().size(), "verification.commandScopes 須與 commands 一一對應");
            for (var scope : v.commandScopes()) {
                TeamCatalog.require(scope != null && !scope.isEmpty() && scope.size() <= 20, "每個指令的 commandScopes 須為 1～20 條");
                scope.forEach(DocOnlyChanges::validate);
            }
        }
        if (v.qaOnlyPaths() != null) {
            TeamCatalog.require(v.commandScopes() != null, "verification.qaOnlyPaths 須與 commandScopes 一起設定");
            TeamCatalog.require(!v.qaOnlyPaths().isEmpty() && v.qaOnlyPaths().size() <= 20, "verification.qaOnlyPaths 若有設定須為 1～20 條");
            v.qaOnlyPaths().forEach(DocOnlyChanges::validate);
            for (String qa : v.qaOnlyPaths()) for (var scope : v.commandScopes()) for (String s : scope)
                TeamCatalog.require(!mayOverlap(qa, s), "verification.qaOnlyPaths 不能與指令範圍重疊：" + qa + "／" + s);
        }
    }
    static boolean mayOverlap(String a, String b) {
        String x = base(a), y = base(b);
        return x.isEmpty() || y.isEmpty() || x.startsWith(y) || y.startsWith(x);
    }
    /** 萬用字元前的固定目錄（含結尾 /）；沒有萬用字元就是整個路徑。 */
    private static String base(String glob) {
        int star = glob.indexOf('*');
        if (star < 0) return glob;
        int slash = glob.lastIndexOf('/', star);
        return slash < 0 ? "" : glob.substring(0, slash + 1);
    }

    public static String summary(List<Decision> decisions) {
        long run = decisions.stream().filter(d -> d.action() == Action.RUN).count();
        long skip = decisions.stream().filter(d -> d.action() == Action.SKIP).count();
        long reuse = decisions.stream().filter(d -> d.action() == Action.REUSE).count();
        return "執行 " + run + "、略過 " + skip + "、重用 " + reuse;
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException("無法計算輸入指紋", e); }
    }
}
