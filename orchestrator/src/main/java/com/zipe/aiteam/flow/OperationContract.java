package com.zipe.aiteam.flow;

import java.nio.file.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.zipe.aiteam.review.ResourcePolicy;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 技術棧無關的操作契約；宣告不等於授權，也不等於操作已成功。 */
public final class OperationContract {
    private OperationContract() {}
    /**
     * 系統內建、所有 v2 配置的測試計畫與驗收都可引用的唯讀驗收方式：以角色自己的 Read／Grep 讀已提交的檔案內容判定。
     * 它**不是指令**：不執行任何程式、不寫檔，所以不經派工前檢查或指令白名單。只適用於從檔案內容就能判斷的驗收項目；
     * 程式行為仍須引用真正的操作。#1010／#1011 純文件修改因任何配置都寫不出「讀某檔某行」的固定指令而永遠卡在測試計畫。
     */
    public static final String INSPECT_CONTENT = "inspect-content";
    static final String TEMPLATE_PREFIX = "template:";
    public static boolean inspectAvailable(TeamDefinition definition) { return definition.version() >= 2; }
    /** 無操作的舊快照共用唯讀空目錄。不得回填授權。 */
    static Map<String,Operation> declared(TeamDefinition definition) {
        return Objects.requireNonNullElse(definition.project().operations(),Map.of());
    }
    public static Map<String, Operation> forNode(TeamDefinition definition, String node) {
        Map<String, Operation> selected = new LinkedHashMap<>();
        declared(definition).forEach((id, operation) -> {
            if (operation.nodes().contains(node)) selected.put(id, operation);
        });
        return selected;
    }
    /** 給規劃、諮詢和審核的路線視圖，不修改快照或擴充實際授權。 */
    public static Map<String, Operation> planning(TeamDefinition d) {
        var result = new LinkedHashMap<String,Operation>();
        declared(d).forEach((id,op) -> {
            var nodes = op.nodes().stream().filter(n -> compatible(d,n,id)).toList();
            result.put(id,new Operation(nodes,op.directory(),op.argv(),op.writes(),op.scriptSha256(),
                    op.qaRehearsalOrder(),op.isolatedBuild()));
        });
        return result;
    }

    static boolean compatible(TeamDefinition d,String node,String operation) {
        return Optional.ofNullable(d.nodes().get(node))
                .or(() -> Optional.ofNullable(d.project().dynamicPlan())
                        .filter(plan -> node.startsWith(TEMPLATE_PREFIX))
                        .map(plan -> plan.templates().get(node.substring(TEMPLATE_PREFIX.length()))))
                .filter(target -> SandboxE2e.compatible(d,target,operation)).isPresent();
    }

    /** 只縮小實作節點的固定操作集合。舊版、未定義或無法解析之範圍保留全節點檢查。 */
    public static Map<String,Operation> scoped(FlowRun flow,String id,JsonNode baseline) {
        var d=flow.snapshot.definition();
        var all=forNode(d,id);
        if (!Collaboration.directed(flow) || baseline==null || !d.nodes().containsKey(id)
                || d.nodes().get(id).gate()!=Gate.IMPLEMENTATION) return all;
        var names=new LinkedHashSet<String>();
        for (var check:baseline.path("delivery_checks"))
            for (var op:check.path("operations"))
                if (AutonomousResolution.targets(flow,check.path("acceptance_id").asText(),
                        op.path("node").asText()).contains(id)) names.add(op.path("operation").asText());
        var preparations=ResourcePolicy.preparations(flow);
        new ArrayList<>(names).stream().map(preparations::get).filter(Objects::nonNull)
                .forEach(p -> names.addAll(List.of(p.probe(),p.install())));
        if (!names.isEmpty() && all.keySet().containsAll(names)) all.keySet().retainAll(names);
        return all;
    }

    /** 執行期沿用固定執行器的服務目標。規劃、配置驗證仍可檢視完整宣告。 */
    static Map<String, Operation> forExecution(FlowRun flow) {
        var team = flow.snapshot.definition();
        var selected = scoped(flow,flow.node,Traceability.baseline(flow));
        var node = team.nodes().get(flow.node);
        VerificationPlan.excludeDuplicates(flow,node,selected);
        if (node != null && node.gate() == Gate.SERVICE) {
            boolean stopping = ServiceDelivery.stopping(flow, node);
            selected.entrySet().removeIf(e -> stopping != (ServiceDelivery.STOP_CHECKS.containsValue(e.getKey())
                    && pinnedSandboxScript(e.getValue())));
        }
        return selected;
    }
    /** 所有固定操作宣告的輸出目錄（writes）；舊快照沒有操作時為空。 */
    public static Set<String> outputDirs(TeamDefinition definition) {
        Set<String> dirs = new TreeSet<>();
        declared(definition).values().forEach(op -> { if (op.writes() != null) dirs.addAll(op.writes()); });
        return dirs;
    }
    public static void validate(TeamDefinition definition) {
        var operations = declared(definition);
        TeamCatalog.require(operations.size() <= 30, "操作契約數量超過上限");
        Map<String, Set<Integer>> rehearsalOrders = new HashMap<>();
        operations.forEach((id, op) -> {
            TeamCatalog.require(id.matches("[a-z][a-z0-9_-]*") && op != null, "無效操作 ID");
            TeamCatalog.require(!INSPECT_CONTENT.equals(id), "操作 ID " + INSPECT_CONTENT + " 為系統保留的內容檢視，不能宣告成指令");
            TeamCatalog.require(!FileComparison.OPERATION.equals(id), "操作 ID " + FileComparison.OPERATION + " 為系統保留的檔案比對");
            TeamCatalog.require(!SandboxE2e.DEPLOYMENT_RECEIPTS.equals(id), "操作 ID " + id + " 為系統保留的唯讀收據核對");
            TeamCatalog.require(!JsonAdditionsComparison.OPERATION.equals(id), "操作 ID " + JsonAdditionsComparison.OPERATION + " 為系統保留的 JSON 比對");
            relative(op.directory());
            TeamCatalog.require(op.argv() != null && !op.argv().isEmpty() && op.argv().size() <= 32
                    // ${teams} 在 TeamCatalog.load 展開成實際路徑；未展開的範本也要能通過靜態驗證。
                    && op.argv().stream().allMatch(s -> s != null && s.replace(TeamCatalog.TEAMS_DIR, "/teams").matches("[A-Za-z0-9_./:=+@,-]{1,200}")), "操作 argv 僅允許明確參數，不支援 shell 表達式：" + id);
            // #1043：Codex CLI（0.156.1 實測）在啟動前拒絕 rm -f 類指令，任務跑到這步才失敗；載入配置時就擋。
            TeamCatalog.require(!"rm".equals(op.argv().getFirst()),
                    "操作不可使用 rm（Codex 會拒絕執行）：" + id + "；清空目錄請改用 find <目錄> -mindepth 1 -delete");
            TeamCatalog.require(definition.project().requiredTools().contains(op.argv().getFirst())
                    && (!Set.of("sh", "bash", "cmd", "powershell", "pwsh", "zsh").contains(op.argv().getFirst())
                        || pinnedScript(op)), "操作執行檔未宣告或為未釘選的 shell：" + id);
            TeamCatalog.require(op.scriptSha256() == null || pinnedScript(op) || (sandboxScript(id) && pinnedSandboxScript(op)),
                    "scriptSha256 只支援固定的 bash 相對腳本或沙箱執行腳本：" + id);
            TeamCatalog.require(op.nodes() != null && !op.nodes().isEmpty() && op.writes() != null, "操作缺 nodes/writes：" + id);
            op.writes().forEach(OperationContract::relative);
            for (String nodeId : op.nodes()) {
                Node node = definition.nodes().get(nodeId);
                if (nodeId != null && nodeId.startsWith(TEMPLATE_PREFIX)) {
                    var policy = definition.project().dynamicPlan();
                    node = policy == null || policy.templates() == null ? null
                            : policy.templates().get(nodeId.substring(TEMPLATE_PREFIX.length()));
                    TeamCatalog.require(node != null && node.workspace() &&
                                    (node.gate() == Gate.IMPLEMENTATION && node.scope() != Scope.READ_ONLY
                                    || (node.gate() == Gate.VERIFICATION || node.gate() == Gate.SERVICE)
                                    && node.scope() == Scope.LIMITED),
                            "動態操作須引用有工作區的實作、限寫服務或限寫驗收範本：" + id + "／" + nodeId);
                    TeamCatalog.require(!SandboxE2e.OPERATION.equals(id) || node.gate() == Gate.VERIFICATION,
                            "sandbox-e2e 只能引用驗收範本：" + nodeId);
                }
                TeamCatalog.require(node != null && node.kind() == Kind.AGENT, "操作引用不存在的 agent 節點：" + id);
                TeamCatalog.require(!op.isolatedBuild() || (node.runsSystemOperations() && node.workspace()
                                && node.gate() == Gate.IMPLEMENTATION && node.scope() == Scope.WORKSPACE
                                && op.scriptSha256() == null),
                        "隔離建置只允許系統代跑的工作區實作節點，且不可使用釘選腳本：" + id);
                if (op.qaRehearsalOrder() != null) {
                    int order = op.qaRehearsalOrder();
                    TeamCatalog.require(definition.version() >= 2 && node.gate() == Gate.VERIFICATION && node.workspace()
                                    && node.scope() == Scope.LIMITED && order >= 1 && order <= 8
                                    && !SandboxE2e.OPERATION.equals(id)
                                    && op.argv().stream().noneMatch(arg -> arg.endsWith("/service-build/scripts/client.py")),
                            "QA 試跑只允許限寫驗收節點的本機操作，順序須為 1–8：" + id);
                    TeamCatalog.require(rehearsalOrders.computeIfAbsent(nodeId, ignored -> new HashSet<>()).add(order),
                            "同一 QA 節點的試跑順序不可重複：" + id);
                }
                TeamCatalog.require(node.scope() != Scope.READ_ONLY || op.writes().isEmpty(), "唯讀節點不能宣告寫入操作：" + id);
                if (node.scope() == Scope.LIMITED) for (String path : op.writes()) {
                    TeamCatalog.require(PathRules.allows(node.writablePaths(), path + "/")
                            && !PathRules.allows(definition.project().protectedPaths(), path), "操作寫入超出節點政策：" + id + "／" + path);
                }
            }
        });
    }
    static List<Map.Entry<String, Operation>> rehearsal(TeamDefinition team, String node) {
        return forNode(team, node).entrySet().stream()
                .filter(entry -> entry.getValue().qaRehearsalOrder() != null)
                .sorted(Comparator.comparingInt(entry -> entry.getValue().qaRehearsalOrder())).toList();
    }
    static boolean pinnedScript(Operation op) {
        return op.scriptSha256() != null && op.scriptSha256().matches("[0-9a-f]{64}")
                && op.argv() != null && op.argv().size() == 2 && "bash".equals(op.argv().getFirst())
                && op.argv().get(1).matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)+\\.sh")
                && Arrays.stream(op.argv().get(1).split("/")).noneMatch(s -> s.equals("..") || s.equals("."));
    }
    static List<Path> scriptPins(TeamDefinition definition, String node, Path cwd) throws Exception {
        return scriptPins(forNode(definition, node), cwd);
    }
    static List<Path> scriptPins(Map<String, Operation> operations, Path cwd) throws Exception {
        List<Path> pins = new ArrayList<>();
        for (var entry : operations.entrySet()) if (entry.getValue().scriptSha256() != null) {
            pins.add(scriptPin(entry.getKey(), entry.getValue(), cwd));
        }
        return pins;
    }
    /** 非本輪的腳本仍釘選唯讀，避免擴大角色可寫範圍，但不以其內容作為另一條路線的門檻。 */
    static List<Path> sandboxPins(FlowRun flow, Path cwd) throws Exception {
        var active = forExecution(flow);
        var pins = scriptPins(active, cwd);
        var inactive = forNode(flow.snapshot.definition(), flow.node);
        inactive.keySet().removeAll(active.keySet());
        for (var entry : inactive.entrySet()) {
            var op = entry.getValue();
            if (op.scriptSha256() == null) continue;
            Path file = scriptPath(entry.getKey(), op, cwd);
            if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) pins.add(file);
        }
        return pins;
    }
    static boolean pinnedSandboxScript(Operation operation) {
        return operation.nodes() != null && operation.nodes().size() == 1 && operation.atRepositoryRoot()
                && operation.argv().size() == 4 && "python3".equals(operation.argv().getFirst())
                && operation.argv().get(1).endsWith("/skills/service-build/scripts/client.py")
                && "exec".equals(operation.argv().get(2))
                && operation.scriptSha256() != null && operation.scriptSha256().matches("[0-9a-f]{64}")
                && operation.argv().get(3).matches("[a-zA-Z0-9_-]+(/[a-zA-Z0-9_.-]+)+\\.sh")
                && java.util.Arrays.stream(operation.argv().get(3).split("/")).noneMatch(p -> p.startsWith("."));
    }
    static boolean sandboxScript(String id) {
        return SandboxE2e.OPERATION.equals(id) || ServiceDelivery.STOP_CHECKS.containsValue(id);
    }
    static String scriptRelative(Operation op) {
        return Path.of(op.directory()).resolve(op.argv().getLast()).normalize().toString().replace('\\', '/');
    }
    private static Path scriptPath(String id, Operation op, Path cwd) throws Exception {
        boolean sandboxE2e = sandboxScript(id) && pinnedSandboxScript(op);
        if (!sandboxE2e && !pinnedScript(op)) throw new IllegalStateException("未核准的腳本操作");
        String relative = sandboxE2e ? op.argv().get(3) : op.argv().get(1);
        return resolve(resolve(cwd, op.directory()), relative);
    }
    static Path scriptPin(String id, Operation op, Path cwd) throws Exception {
        Path script = scriptPath(id, op, cwd);
        if (!Files.isRegularFile(script, LinkOption.NOFOLLOW_LINKS)
                || !IndependentVerifier.hash(script).equals(op.scriptSha256()))
            throw new IllegalStateException("腳本內容與核准版本不符，禁止執行：" + script);
        return script;
    }
    static void relative(String value) {
        TeamCatalog.require(value != null && (value.equals(".") || value.matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*"))
                && Arrays.stream(value.split("/")).noneMatch(".."::equals), "操作路徑須為安全相對路徑");
    }
    static Path resolve(Path root, String relative) throws Exception {
        relative(relative);
        Path canonical = root.toRealPath();
        Path target = canonical.resolve(relative).normalize();
        Path existing = target;
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (!target.startsWith(canonical) || !existing.toRealPath().equals(existing))
            throw new IllegalStateException("操作路徑含 symlink 或越界：" + relative);
        return target;
    }
}
