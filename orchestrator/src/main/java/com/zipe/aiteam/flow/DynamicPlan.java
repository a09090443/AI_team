package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 任務導向動態拆解（Phase B）的 planner 輸出契約與驗證。
 *
 * <p>planner 分析一個已定下需求基準的任務，產出一份「工作計畫」：要由哪些工作項完成、各自由哪個角色負責、
 * 彼此的依賴關係，以及每項連結到需求基準的哪些驗收項目。這直接對應使用者要的「預先規劃由幾個角色、以什麼依賴執行」
 * （第 1 點）、「明確的最終目標」（第 2 點）與「要等哪一步完成才能進行」（第 4 點）。</p>
 *
 * <p>planner 是模型、輸出不可信，所以由本類別做結構驗證（沿用專案 {@code ...Reason} 慣例：不合法回原因字串、合法回 null）：
 * ID 合法且唯一、角色存在、依賴指向存在的工作項且整體無環、驗收連結都存在於需求基準且完整覆蓋。
 * 驗證通過後才由 {@link #toWorkGraph} 投影成可排程的 {@link WorkGraph}（多根、{@code entry=null}）。</p>
 *
 * <p>本類別<b>不讀寫 {@link FlowRun}、不呼叫 runtime、不改變任何既有行為</b>（B1）。把 planner 接成流程階段、
 * 加真人核准工作圖、以拓樸序驅動執行，是之後的 B2，另行處理。</p>
 */
public final class DynamicPlan {
    private DynamicPlan() {}

    /** 一份工作計畫的工作項數上限；與節點整輪上限同量級，避免 planner 產出失控的巨圖。 */
    static final int MAX_ITEMS = 32;

    /**
     * 工作項 ID 規則。工作項會實例化成流程節點（路線 1），所以必須符合節點 ID 規則
     * （{@code TeamCatalog.validate}：小寫開頭、小寫英數與底線），比 {@link Traceability#ID} 嚴格（不接受大寫與連字號）。
     */
    static final String ITEM_ID = "[a-z][a-z0-9_]{0,63}";

    /**
     * 驗證 planner 產出的工作計畫。
     *
     * @param plan       planner 的結構化輸出（物件）
     * @param definition 團隊配置，用來確認指派的角色存在
     * @param baseline   需求基準報告（{@link Traceability#baseline}），用來比對與覆蓋驗收項目
     * @return 不合法時回原因字串；合法回 null
     */
    /** 此配置是否啟用任務導向動態拆解（opt-in；未設定＝停用，舊快照一律如此）。 */
    public static boolean enabled(TeamDefinition d) { return d.project().dynamicPlan() != null; }

    static boolean hasTemplate(TeamDefinition definition, Gate gate) {
        var policy = definition.project().dynamicPlan();
        return policy != null && policy.templates() != null && policy.templates().values().stream()
                .anyMatch(node -> node != null && node.kind() == Kind.AGENT && node.gate() == gate);
    }

    /**
     * 啟動／載入時驗證 {@code project.dynamicPlan}（未設定時不做任何事，既有配置零影響）。
     * 檢查骨架節點（planner／triage／approval）存在且類型正確，以及範本調色盤合法。
     * 權限一律由範本宣告，planner 不能自訂 gate／scope（不自我擴權）。
     */
    public static void validatePolicy(TeamDefinition d) {
        var policy = d.project().dynamicPlan();
        if (policy == null) return;
        TeamCatalog.require(d.version() >= 2, "dynamicPlan 只支援 v2 流程");
        for (String id : List.of(nz(policy.planner()), nz(policy.triage()), nz(policy.approval())))
            TeamCatalog.require(!id.isBlank() && d.nodes().containsKey(id), "dynamicPlan 引用不存在的節點：" + id);
        Node planner = d.nodes().get(policy.planner());
        TeamCatalog.require(planner.kind() == Kind.AGENT && planner.scope() == Scope.READ_ONLY,
                "dynamicPlan.planner 必須是唯讀 AGENT 節點：" + policy.planner());
        TeamCatalog.require(d.nodes().get(policy.triage()).kind() == Kind.AGENT,
                "dynamicPlan.triage 必須是 AGENT 節點：" + policy.triage());
        TeamCatalog.require(d.nodes().get(policy.approval()).kind() == Kind.APPROVAL,
                "dynamicPlan.approval 必須是核准節點：" + policy.approval());
        TeamCatalog.require(policy.observeDriftBudget() >= 0 && policy.observeDriftBudget() <= 64,
                "dynamicPlan.observeDriftBudget 須為 0～64（0＝關閉語意偏離觀察）");
        if (policy.observerRole() != null) {
            Role observer = d.roles().get(policy.observerRole());
            TeamCatalog.require(observer != null
                            && observer.tools().stream().allMatch(Set.of("Read", "Grep", "Glob")::contains),
                    "dynamicPlan.observerRole 須指向唯讀角色");
        }
        TeamCatalog.require(policy.templates() != null && !policy.templates().isEmpty(), "dynamicPlan.templates 不能為空");
        policy.templates().forEach((id, t) -> {
            TeamCatalog.require(id != null && id.matches("[a-z][a-z0-9-]*"), "無效範本 ID：" + id);
            TeamCatalog.require(t != null && t.kind() == Kind.AGENT && t.gate() != null && t.scope() != null
                    && t.gate() != Gate.REQUIREMENTS, "範本必須是非需求基準的 AGENT 節點：" + id);
            TeamCatalog.require(t.role() != null && d.roles().containsKey(t.role()), "範本預設角色不存在：" + id);
            TeamCatalog.require(t.schema() != null && !t.schema().isBlank(), "範本缺 schema：" + id);
            if (t.scope() == Scope.LIMITED)
                TeamCatalog.require(t.writablePaths() != null && !t.writablePaths().isEmpty(), "LIMITED 範本缺 writablePaths：" + id);
        });
    }
    private static String nz(String s) { return s == null ? "" : s; }

    public static String reason(JsonNode plan, TeamDefinition definition, JsonNode baseline) {
        if (plan == null || !plan.isObject()) return "工作計畫必須是物件";
        if (!text(plan, "final_goal")) return "工作計畫缺少 final_goal（任務的最終目標）";
        JsonNode items = plan.path("items");
        if (!items.isArray() || items.isEmpty()) return "工作計畫缺少 items";
        if (items.size() > MAX_ITEMS) return "工作項過多（上限 " + MAX_ITEMS + "）：" + items.size();

        // 需求基準的驗收項目集合；覆蓋檢查要求每一項都被至少一個工作項認領。
        if (baseline == null) return "缺少需求基準，無法驗證工作計畫";
        Set<String> acceptanceIds = new HashSet<>();
        baseline.path("requirements").forEach(r -> r.path("acceptance_items").forEach(
                item -> acceptanceIds.add(item.path("id").asText())));

        Set<String> ids = new LinkedHashSet<>();
        Map<String, List<String>> dependsOn = new LinkedHashMap<>();
        Set<String> coveredAcceptance = new HashSet<>();
        for (JsonNode item : items) {
            String id = item.path("id").asText();
            if (!id.matches(ITEM_ID) || RESERVED_TARGET.contains(id) || !ids.add(id)) return "工作項 ID 無效或重複：" + id;
            if (!text(item, "role") || !definition.roles().containsKey(item.path("role").asText()))
                return "工作項 " + id + " 指派了不存在的角色：" + item.path("role").asText();
            var policy = definition.project().dynamicPlan();
            if (!com.zipe.aiteam.agents.AgentPolicy.projectCandidate(definition,item.path("template").asText(),item.path("role").asText()))
                return "工作項 "+id+" 不具備範本要求的專業資格";
            if (policy != null && item.path("role").asText().equals(policy.observerRole()))
                return "工作項 " + id + " 不可指派給專用觀察者";
            if (!text(item, "objective")) return "工作項 " + id + " 缺少 objective";
            for (String key : List.of("deliverables", "completion_criteria")) {
                JsonNode values = item.get(key);
                if (values != null && (!values.isArray() || values.isEmpty() || values.size() > (key.equals("deliverables") ? 8 : 12)
                        || java.util.stream.StreamSupport.stream(values.spliterator(), false)
                            .anyMatch(v -> !v.isTextual() || v.asText().isBlank() || v.asText().length() > 500 && !com.zipe.aiteam.review.ProjectUnderstanding.complete(definition))))
                    return "工作項 " + id + " 的 " + key + " 必須是有界非空文字清單";
            }
            List<String> deps = new ArrayList<>();
            JsonNode dependsNode = item.path("depends_on");
            if (!dependsNode.isMissingNode() && !dependsNode.isNull()) {
                if (!dependsNode.isArray()) return "工作項 " + id + " 的 depends_on 必須是陣列";
                Set<String> unique = new HashSet<>();
                for (JsonNode dep : dependsNode) {
                    if (!dep.isTextual() || !unique.add(dep.asText())) return "工作項 " + id + " 的 depends_on 重複或非字串";
                    if (dep.asText().equals(id)) return "工作項自依賴：" + id;
                    deps.add(dep.asText());
                }
            }
            dependsOn.put(id, deps);
            JsonNode refs = item.path("acceptance_ids");
            if (!refs.isArray() || refs.isEmpty()) return "工作項 " + id + " 未連結驗收項目 ID";
            Set<String> uniqueRefs = new HashSet<>();
            for (JsonNode ref : refs) {
                String ac = ref.asText();
                if (!ref.isTextual() || !acceptanceIds.contains(ac) || !uniqueRefs.add(ac))
                    return "工作項 " + id + " 引用未知或重複的驗收項目 ID：" + ref;
                coveredAcceptance.add(ac);
            }
        }
        // 依賴必須指向存在的工作項。
        for (var entry : dependsOn.entrySet())
            for (String dep : entry.getValue())
                if (!ids.contains(dep)) return "工作項 " + entry.getKey() + " 依賴不存在的 " + dep;
        // 整體無環：交給 WorkGraph 的依賴驗證（拓樸排序）統一判定。
        try { toWorkGraph(plan); }
        catch (IllegalArgumentException e) { return e.getMessage(); }
        // 覆蓋：需求基準的每個驗收項目都要被至少一個工作項認領。
        Set<String> missing = new TreeSet<>(acceptanceIds);
        missing.removeAll(coveredAcceptance);
        if (!missing.isEmpty()) return "工作計畫未覆蓋驗收項目：" + String.join("、", missing);
        return null;
    }

    /**
     * 把工作計畫投影成多根工作圖（{@code entry=null}）。呼叫前應先確認 {@link #reason} 回 null；
     * 這裡只做結構轉換與依賴驗證，不重跑語意檢查。工作項的 gate／scope 在 B1 留空，由 B2 綁定執行契約時填入。
     */
    public static WorkGraph toWorkGraph(JsonNode plan) {
        Map<String, WorkItem> items = new LinkedHashMap<>();
        for (JsonNode item : plan.path("items")) {
            String id = item.path("id").asText();
            List<String> deps = new ArrayList<>();
            item.path("depends_on").forEach(dep -> deps.add(dep.asText()));
            List<String> acceptance = new ArrayList<>();
            item.path("acceptance_ids").forEach(ref -> acceptance.add(ref.asText()));
            items.put(id, new WorkItem(id, TeamDefinition.Kind.AGENT, item.path("role").asText(),
                    null, null, false, List.copyOf(deps), null, null, null, null,
                    item.path("objective").asText(), List.copyOf(acceptance)));
        }
        WorkGraph graph = new WorkGraph(null, items);
        graph.validateDependencies();
        return graph;
    }

    /** 保留目標：流程終點，不是節點。 */
    private static final Set<String> RESERVED_TARGET = Set.of("human", "end");

    /**
     * 在 {@link #reason} 之外，額外驗證工作項對「管理者範本（templates）」的引用與角色能力。
     * 權限一律來自範本（管理者宣告），planner 只能選範本＋指派角色，不能自訂 gate／scope（不自我擴權）。
     *
     * @return 不合法回原因字串；合法回 null。呼叫前應先確認 {@link #reason} 回 null（ID／角色／依賴／覆蓋已驗證）。
     */
    public static String templateReason(JsonNode plan, TeamDefinition definition, Map<String, Node> templates) {
        for (JsonNode item : plan.path("items")) {
            String id = item.path("id").asText();
            String tmplId = item.path("template").asText();
            if (!text(item, "template")) return "工作項 " + id + " 未指定範本（template）";
            Node tmpl = templates.get(tmplId);
            if (tmpl == null) return "工作項 " + id + " 引用不存在的範本：" + tmplId;
            if (tmpl.kind() != Kind.AGENT || tmpl.gate() == Gate.REQUIREMENTS)
                return "範本 " + tmplId + " 不可作為工作項（需求基準與核准不由 planner 產生）：" + id;
            if (tmpl.gate() == Gate.SERVICE && !tmpl.role().equals(item.path("role").asText()))
                return "服務工作項 " + id + " 須使用範本配置的角色：" + tmpl.role();
            Role role = definition.roles().get(item.path("role").asText());
            if (role != null && tmpl.scope() != Scope.READ_ONLY
                    && !role.tools().contains("Write") && !role.tools().contains("Edit"))
                return "工作項 " + id + " 的角色 " + item.path("role").asText() + " 無寫入工具，不能執行可寫範本 " + tmplId;
        }
        return null;
    }

    /**
     * 把已核准的工作計畫實例化成一份全新的 v2 {@link TeamDefinition}（路線 1：核准時重生快照）。
     *
     * <p>每個工作項以其範本的 gate／scope／schema／權限等（管理者宣告，不由模型決定）＋工作項自己的 role／依賴，
     * 實例化成一個節點；節點以拓樸序串成 {@code next} 鏈（最後一項接核准），受阻去 triage。
     * intake（需求基準，保留原節點與其收據）、triage、approval 這三個骨架節點沿用 {@code base} 的，
     * 只重接它們指向新工作項的邊。沒有 item 依賴的根工作項補上 intake 進 requires，讓依賴鏈連回需求基準。</p>
     *
     * <p>產出<b>必須通過 {@link TeamCatalog#validate}</b>（由呼叫端執行）；planner 若產不出合法 pipeline，validate 會擋下。
     * 本方法只做結構轉換，不呼叫 runtime、不改變任何既有行為；接成流程階段與重生快照是 B2b。</p>
     */
    public static TeamDefinition instantiate(TeamDefinition base, Map<String, Node> templates, JsonNode plan,
                                             String intakeId, String triageId, String approvalId) {
        WorkGraph graph = toWorkGraph(plan);
        List<String> order = graph.topologicalOrder();
        Map<String, String> templateOf = new LinkedHashMap<>();
        Map<String, String> roleOf = new LinkedHashMap<>();
        Map<String, List<String>> depsOf = new LinkedHashMap<>();
        for (JsonNode item : plan.path("items")) {
            String id = item.path("id").asText();
            templateOf.put(id, item.path("template").asText());
            roleOf.put(id, item.path("role").asText());
            List<String> deps = new ArrayList<>();
            item.path("depends_on").forEach(d -> deps.add(d.asText()));
            depsOf.put(id, deps);
        }
        Node intake = base.nodes().get(intakeId);
        Map<String, Node> standalone = new LinkedHashMap<>();
        if (intake.routes() != null) for (String target : intake.routes().values()) {
            Node service = base.nodes().get(target);
            if (service == null || service.gate() != Gate.SERVICE || ServiceDelivery.postDevelopment(service)) continue;
            standalone.put(target, service);
            Node handler = service.blocked() == null ? null : base.nodes().get(service.blocked());
            if (handler != null && handler.gate() == Gate.REPORT && !service.blocked().equals(triageId))
                standalone.put(service.blocked(), handler);
        }
        Set<String> scaffoldNodes = new LinkedHashSet<>(List.of(intakeId, triageId, approvalId));
        scaffoldNodes.addAll(standalone.keySet());
        for (String scaffold : scaffoldNodes)
            if (templateOf.containsKey(scaffold)) throw new IllegalArgumentException("工作項 ID 不可與骨架節點相同：" + scaffold);
        Map<String, Node> nodes = new LinkedHashMap<>();
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            Node tmpl = templates.get(templateOf.get(id));
            String next = i + 1 < order.size() ? order.get(i + 1) : approvalId;
            List<String> deps = depsOf.get(id);
            // 根工作項（沒有 item 依賴）補 intake，讓依賴鏈連回需求基準（v2 validate 要求 TEST_PLAN 相依需求）。
            List<String> requires = new ArrayList<>(deps);
            if (deps.isEmpty() || tmpl.gate() == Gate.SERVICE) requires.addFirst(intakeId);
            String planRef = null;
            if (tmpl.gate() == Gate.VERIFICATION) {
                List<String> planDeps = deps.stream()
                        .filter(d -> templates.get(templateOf.get(d)).gate() == Gate.TEST_PLAN).toList();
                if (planDeps.size() != 1)
                    throw new IllegalArgumentException("驗收工作項 " + id + " 必須正好依賴一個測試計畫工作項");
                planRef = planDeps.get(0);
            }
            nodes.put(id, new Node(Kind.AGENT, roleOf.get(id), tmpl.schema(), tmpl.scope(), tmpl.gate(),
                    tmpl.workspace(), tmpl.writablePaths(), planRef, next, triageId, Map.of(),
                    List.copyOf(requires), tmpl.maxVisits(), tmpl.timeoutSeconds(), tmpl.maxTurns(), tmpl.instructions(),
                    tmpl.localTestNetwork(), tmpl.protectedPathFallback(), tmpl.candidateRoles(), tmpl.skills(),
                    tmpl.consultRoles(), tmpl.systemOperations(),
                    java.util.Objects.equals(tmpl.role(), roleOf.get(id)) ? tmpl.model() : null));
        }
        String firstItem = order.isEmpty() ? approvalId : order.getFirst();

        // intake 保留需求基準及獨立服務路線，開發主線接到動態工作項。
        Map<String, String> intakeRoutes = new LinkedHashMap<>();
        if (intake.routes() != null) intake.routes().forEach((route, target) -> {
            if (RESERVED_TARGET.contains(target) || standalone.containsKey(target)) intakeRoutes.put(route, target);
        });
        nodes.put(intakeId, rewire(intake, firstItem, intake.blocked(), intakeRoutes, intake.requires()));
        standalone.forEach((id, node) -> {
            Map<String, String> routes = new LinkedHashMap<>();
            if (node.routes() != null) node.routes().forEach((route, target) -> {
                if (RESERVED_TARGET.contains(target) || scaffoldNodes.contains(target)) routes.put(route, target);
                else if ("implementation".equals(route)) routes.put(route, firstItem);
            });
            nodes.put(id, rewire(node, node.next(), node.blocked(), routes, node.requires()));
        });

        // triage：受阻去處；routes 依路線語意重映射到新工作項（找不到對應就略過）。
        Node triage = base.nodes().get(triageId);
        var deployments = order.stream().filter(id -> ServiceDelivery.postDevelopment(nodes.get(id))).toList();
        Map<String, String> triageRoutes = new LinkedHashMap<>();
        if (triage.routes() != null) triage.routes().forEach((route, target) -> {
            if (RESERVED_TARGET.contains(target)) { triageRoutes.put(route, target); return; }
            // service 別名留給工作圖部署。總控可用明確的獨立服務路線發單；
            // 部署返工仍由 ServiceDelivery 檢查必須回到原工作項。
            if (!deployments.isEmpty() && standalone.containsKey(target)
                    && (base.coordination() == null || "service".equals(route))) return;
            String mapped = standalone.containsKey(target) ? target
                    : remapTriageTarget(route, intakeId, order, templateOf, templates);
            if (mapped != null && !deployments.contains(mapped)) triageRoutes.put(route, mapped);
        });
        if (base.coordination() != null) for (String id : order) triageRoutes.put(id, id);
        for (String deployment : deployments) triageRoutes.put(deployment, deployment);
        // 舊的 service 選項只有在部署目標明確唯一時才能作為原工作項的別名。
        if (deployments.size() == 1 && triage.routes() != null && triage.routes().containsKey("service"))
            triageRoutes.putIfAbsent("service", deployments.getFirst());
        nodes.put(triageId, rewire(triage, "human", "human", triageRoutes, triage.requires()));

        // approval：涵蓋需求基準與所有工作項。
        Node approval = base.nodes().get(approvalId);
        List<String> approvalRequires = new ArrayList<>();
        approvalRequires.add(intakeId);
        approvalRequires.addAll(order);
        nodes.put(approvalId, new Node(Kind.APPROVAL, null, null, null, null, false, null, null, null, null, null,
                List.copyOf(approvalRequires), Math.max(1, approval.maxVisits()), Math.max(1, approval.timeoutSeconds()),
                Math.max(1, approval.maxTurns()), null, false, null, null, null, null, null));

        // 重生定義清空 dynamicPlan：enabled(regenerated)=false 作為「已實例化」訊號，且使 validate 施以完整 v2 gate 覆蓋強制。
        TeamDefinition.Project pj = base.project();
        // 範本操作只映射到採用該範本的工作項，模型提供的工作項名稱不影響授權。
        Map<String, Operation> keptOps = pj.operations() == null ? null : new LinkedHashMap<>();
        if (pj.operations() != null) pj.operations().forEach((opId, op) -> {
            var targets = new LinkedHashSet<String>();
            boolean usesTemplates = op.nodes().stream().anyMatch(id -> id.startsWith(OperationContract.TEMPLATE_PREFIX));
            for (String target : op.nodes()) {
                if (target.startsWith(OperationContract.TEMPLATE_PREFIX)) {
                    String template = target.substring(OperationContract.TEMPLATE_PREFIX.length());
                    order.stream().filter(id -> template.equals(templateOf.get(id))).forEach(targets::add);
                } else {
                    if (scaffoldNodes.contains(target)) targets.add(target);
                    else if (!usesTemplates) return;
                }
            }
            if (!targets.isEmpty()) keptOps.put(opId, new Operation(List.copyOf(targets), op.directory(), op.argv(),
                    op.writes(), op.scriptSha256(), op.qaRehearsalOrder(), op.isolatedBuild()));
        });
        if (SandboxE2e.operation(base) != null)
            TeamCatalog.require(keptOps.containsKey(SandboxE2e.OPERATION)
                            && keptOps.get(SandboxE2e.OPERATION).nodes().size() == 1,
                    "沙箱 E2E 工作圖必須保留且只實例化一個配置的驗收工作項");
        TeamDefinition.Project cleared = new TeamDefinition.Project(pj.name(), pj.repositoryEnv(), pj.baseBranch(),
                pj.buildInstructions(), pj.testInstructions(), pj.protectedPaths(), pj.cachePaths(), pj.requiredTools(),
                pj.verification(), keptOps, pj.requirePlanApproval(), pj.autoApprovePlanWhenValid(), pj.serviceTarget(),
                pj.autonomy(), pj.jsonAdditionsComparison(), pj.focusedHandoffs(), pj.projectSkills(), pj.browserE2e());
        return new TeamDefinition(base.version(), base.id(), cleared, base.roles(), intakeId,
                base.maxTransitions(), nodes, base.collaboration(), base.sharedInstructions(), base.attachments(),
                base.githubIssues(), base.coordination(), base.experienceMemory(), com.zipe.aiteam.review.ResourcePolicy.bind(base,keptOps), com.zipe.aiteam.agents.AgentPolicy.materialize(base,templateOf));
    }

    /** 依路線名把 triage 的舊靜態目標映射到新工作項：requirements→intake、其餘→該 gate 的第一個工作項；無對應回 null。 */
    private static String remapTriageTarget(String route, String intakeId, List<String> order,
                                            Map<String, String> templateOf, Map<String, Node> templates) {
        Gate wanted = switch (route) {
            case "requirements" -> Gate.REQUIREMENTS;
            case "plan" -> Gate.TEST_PLAN;
            case "implementation", "design" -> Gate.IMPLEMENTATION;
            case "verification" -> Gate.VERIFICATION;
            case "service" -> Gate.SERVICE;
            default -> null;
        };
        if (wanted == Gate.REQUIREMENTS) return intakeId;
        if (wanted == null) return null;
        for (String id : order) if (templates.get(templateOf.get(id)).gate() == wanted) return id;
        return null;
    }

    /** 以來源節點為樣板，只改 next／blocked／routes／requires，其餘欄位原樣沿用。 */
    private static Node rewire(Node src, String next, String blocked, Map<String, String> routes, List<String> requires) {
        return new Node(src.kind(), src.role(), src.schema(), src.scope(), src.gate(), src.workspace(),
                src.writablePaths(), src.plan(), next, blocked, routes, requires, src.maxVisits(),
                src.timeoutSeconds(), src.maxTurns(), src.instructions(), src.localTestNetwork(),
                src.protectedPathFallback(), src.candidateRoles(), src.skills(), src.consultRoles(), src.systemOperations(), src.model());
    }

    /**
     * 核准後把工作計畫實例化成全新 v2 定義並包成新快照（路線 1 的重生）。先再驗證一次計畫（防核准後竄改），
     * {@link #instantiate} 的產出另經完整 {@link TeamCatalog#validate}；資產沿用舊快照（範本資產已於載入時併入）。
     * 這段是純計算、不碰 {@link FlowRun}；由 FlowEngine 負責更新流程狀態。
     */
    public static TeamDefinition.Snapshot regenerate(TeamDefinition base, JsonNode plan, JsonNode baseline,
                                                     String repository, Map<String, String> assets, String intakeId) throws Exception {
        TeamDefinition def = validatedDefinition(base, plan, baseline, intakeId);
        return new TeamDefinition.Snapshot(TeamCatalog.revision(def, repository, assets), def, repository, assets);
    }

    static String plannerReason(FlowRun flow, JsonNode report) {
        TeamDefinition base = flow.snapshot.definition();
        if (!enabled(base) || !flow.node.equals(base.project().dynamicPlan().planner())) return null;
        try {
            validatedDefinition(base, report, Traceability.baseline(flow), base.entry());
            return null;
        } catch (IllegalArgumentException e) {
            return "工作圖未通過執行契約驗證：" + e.getMessage();
        }
    }

    private static TeamDefinition validatedDefinition(TeamDefinition base, JsonNode plan, JsonNode baseline, String intakeId) {
        String invalid = reason(plan, base, baseline);
        if (invalid == null) invalid = templateReason(plan, base, base.project().dynamicPlan().templates());
        if (invalid != null) throw new IllegalArgumentException(invalid);
        var policy = base.project().dynamicPlan();
        TeamDefinition def = instantiate(base, policy.templates(), plan, intakeId, policy.triage(), policy.approval());
        TeamCatalog.validate(def);
        AutonomousResolution.validatePlan(def, plan);
        SandboxE2e.validateReceiptRoute(def);
        return def;
    }

    static SandboxE2e.ReceiptRoute draftReceiptRoute(FlowRun flow, JsonNode report) {
        var base = flow.snapshot.definition();
        if (!enabled(base) || !flow.node.equals(base.project().dynamicPlan().planner())
                || SandboxE2e.operation(base) == null) return null;
        var policy = base.project().dynamicPlan();
        var routes = base.nodes().get(policy.triage()).routes();
        if (policy.observerRole() == null || policy.observeDriftBudget() <= 0
                || routes == null || !policy.planner().equals(routes.get("plan"))) return null;
        return SandboxE2e.receiptRoute(validatedDefinition(base, report, Traceability.baseline(flow), base.entry()));
    }

    /**
     * planner 節點的脈絡：列出可引用的節點範本（id → gate／權限／預設角色）與團隊角色，讓 planner 能產出合法的
     * {@code template}／{@code role} 引用。非 planner 節點回空字串。由 {@code ConfiguredExecutor} 注入。
     */
    public static String plannerNotice(FlowRun flow, TeamDefinition.Node node) {
        var definition = flow.snapshot.definition();
        var policy = definition.project().dynamicPlan();
        if (policy == null || !flow.node.equals(policy.planner())) return "";
        StringBuilder out = new StringBuilder("\n【動態拆解：可用的節點範本與角色（工作項的 template 與 role 只能從這裡選）】\n");
        policy.templates().forEach((id, t) -> out.append("範本 ").append(id).append("：gate=").append(t.gate())
                .append("、權限=").append(t.scope()).append("、預設角色=").append(t.role())
                .append(t.scope() == Scope.READ_ONLY ? "（唯讀）" : "（可寫）").append('\n'));
        policy.templates().forEach((id, template) -> {
            if (template.gate() != Gate.VERIFICATION) return;
            var operations = OperationContract.forNode(definition, OperationContract.TEMPLATE_PREFIX + id);
            out.append("驗收範本 ").append(id).append(" 可綁定的固定操作：\n");
            operations.forEach((name, op) -> out.append("・").append(name).append(" 工作目錄=")
                    .append(op.directory()).append(" argv=").append(op.argv()).append('\n'));
            if (operations.isEmpty()) out.append("（此範本沒有另外配置固定操作）\n");
        });
        if (SandboxE2e.operation(flow.snapshot.definition()) != null)
            out.append("沙箱 E2E 驗收須採用 ")
                    .append(SandboxE2e.operation(flow.snapshot.definition()).nodes().getFirst())
                    .append(" 所指的唯一驗收範本。依序安排測試計畫、實作、服務部署、沙箱驗收、審查；")
                    .append("實作直接依賴測試計畫，部署直接依賴實作，沙箱驗收直接依賴部署與測試計畫，審查直接依賴沙箱驗收。")
                    .append("部署工作項執行服務檢查並產生收據；QA 使用 ")
                    .append(SandboxE2e.DEPLOYMENT_RECEIPTS)
                    .append(" 核對該前置節點的收據，再執行釘選 Runner。計畫與 QA 都不可把部署操作列為 QA 自己要執行的命令。\n");
        out.append("服務工作項須使用該範本的預設角色。驗收工作項須直接依賴一個測試計畫工作項。\n");
        out.append("角色：\n");
        flow.snapshot.definition().roles().forEach((id, r) -> {
            if (!id.equals(policy.observerRole()) && !com.zipe.aiteam.agents.AgentPolicy.system(flow.snapshot.definition(),id)) out.append("・").append(id).append("（").append(r.name()).append("）：")
                    .append(r.capabilities() == null || r.capabilities().isBlank() ? r.runtime() : r.capabilities()).append('\n');
        });
        out.append("規則：每個工作項選一個範本與一個角色（可寫範本的角色須有 Write／Edit 工具）；"
                + "depends_on 只引用其他工作項的 id、不得成環；全部工作項的 acceptance_ids 須涵蓋需求基準的每個驗收項目；"
                + "工作項 id 用小寫英數與底線、開頭為字母，且不可與 intake／triage／approval 相同；不要自訂權限或 gate，權限只來自範本。\n");
        return out.toString();
    }

    /** 工作圖核准卡的計畫摘要（最終目標＋各工作項的角色、目標與依賴）；按鈕與貼文由 FlowEngine 負責。 */
    public static String approvalSummary(JsonNode plan) {
        StringBuilder sb = new StringBuilder("最終目標：").append(clip(plan.path("final_goal").asText())).append('\n');
        for (JsonNode item : plan.path("items")) {
            sb.append("・").append(item.path("id").asText()).append("：")
              .append(clip(item.path("objective").asText()));
            if (item.path("depends_on").isArray() && !item.path("depends_on").isEmpty()) {
                List<String> deps = new ArrayList<>();
                item.path("depends_on").forEach(d -> deps.add(d.asText()));
                sb.append("　依賴 ").append(String.join("、", deps));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String clip(String s) { return s != null && s.length() > 200 ? s.substring(0, 200) + "…" : s; }

    private static boolean text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank();
    }
}
