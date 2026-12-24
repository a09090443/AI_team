package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.RequirementReview;
import com.zipe.aiteam.review.EvidencePlan;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.stream.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 只核對規劃與升級契約。技術選擇仍由 agent 在原路線、權限內完成。 */
final class AutonomousResolution {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> CHECK = List.of("acceptance_id", "item", "operation", "method", "fallback");
    private static final List<String> RESOLUTION_TEXT = List.of("problem", "attempt", "alternative", "collaboration",
            "owner_reason", "recommendation");

    static boolean enabled(TeamDefinition d) {
        return d != null && d.project() != null && d.project().autonomy() != null
                && d.project().autonomy().autonomousResolution();
    }

    private static boolean applies(FlowRun flow, Node node) {
        return !flow.dialogue && flow.pinReview == null && flow.snapshot != null && enabled(flow.snapshot.definition())
                && node.kind() == Kind.AGENT;
    }

    static boolean capabilityPlanning(FlowRun flow) {
        return flow != null && !flow.dialogue && flow.snapshot != null && enabled(flow.snapshot.definition())
                && flow.snapshot.definition().project().autonomy().capabilityPlanning();
    }

    private static boolean intake(FlowRun flow, Node node) {
        return capabilityPlanning(flow) && node.gate() == Gate.REQUIREMENTS;
    }

    private static boolean planner(FlowRun flow) {
        var policy = flow.snapshot.definition().project().dynamicPlan();
        return policy != null && flow.node.equals(policy.planner());
    }

    private static boolean humanExit(Node node) {
        return "human".equals(node.blocked()) || "human".equals(node.next())
                || node.routes() != null && node.routes().containsValue("human");
    }

    static String schema(String original, FlowRun flow, Node node) throws Exception {
        var remaining = Optional.of(node).filter(n -> n.gate() == Gate.TEST_PLAN).map(n -> StagedDelivery.ids(flow)).orElse(Set.of());
        if (!applies(flow, node) || !planner(flow) && !humanExit(node) && !intake(flow, node) && remaining.isEmpty()) return original;
        ObjectNode root = (ObjectNode) JSON.readTree(original);
        ObjectNode props = (ObjectNode) root.get("properties");
        if (!remaining.isEmpty()) StagedDelivery.schema(root,remaining);
        if (intake(flow, node)) {
            if (RequirementReview.intake(flow, node)) {
                RequirementReview.extend(flow,props,root);
                com.zipe.aiteam.review.AcceptanceControl.extend(flow,props,root);
            }
            EvidencePlan.extend(flow,props,root);
            ObjectNode check = fields(com.zipe.aiteam.review.ResourcePolicy.deliveryFields(flow));
            var properties = check.withObject("/properties");
            com.zipe.aiteam.review.ResourcePolicy.requireScope(flow,properties);
            properties.putObject("essential").put("type", "boolean");
            properties.putObject("operations").put("type", "array").put("maxItems", 30)
                    .set("items", operationSchema());
            check.withArray("required").add("essential").add("operations");
            props.putObject("delivery_checks").put("type", "array").set("items", check);
            root.withArray("required").add("delivery_checks");
        }
        if (planner(flow)) {
            ObjectNode checks = props.putObject("preflight").put("type", "array");
            checks.set("items", fields(CHECK));
            root.withArray("required").add("preflight");
        }
        if (humanExit(node)) {
            root.withArray("required").add("resolution");
            props.putObject("resolution").put("type", "array").put("maxItems", 1)
                    .set("items", fields(Stream.concat(RESOLUTION_TEXT.stream(),Stream.of("evidence")).toList()));
            EvidencePlan.schema(flow,(ObjectNode)props.at("/resolution/items"));
        }
        return JSON.writeValueAsString(root);
    }

    private static ObjectNode fields(List<String> names) {
        ObjectNode obj = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        var props = obj.putObject("properties");
        var required = obj.putArray("required");
        for (String name : names) {
            props.putObject(name).put("type", "string").put("maxLength", 800);
            required.add(name);
        }
        return obj;
    }

    static ObjectNode operationSchema() {
        var op = fields(List.of("node", "operation"));
        var proposal = fields(List.of("directory", "scriptSha256"));
        proposal.putArray("type").add("object").add("null");
        var props = proposal.withObject("/properties");
        for (String key : List.of("argv", "writes")) {
            props.putObject(key).put("type", "array").put("maxItems", 32)
                    .putObject("items").put("type", "string").put("maxLength", 200);
            proposal.withArray("required").add(key);
        }
        props.putObject("isolatedBuild").put("type", "boolean");
        proposal.withArray("required").add("isolatedBuild");
        op.withObject("/properties").set("proposal", proposal);
        op.withArray("required").add("proposal");
        return op;
    }

    // 只在需求草稿定版前解析。提案不是指令，不能寫回配置、覆蓋具名操作或跨節點借權。
    static void bindProposals(FlowRun flow, Node node, JsonNode report, java.util.function.Consumer<String> audit) {
        if (!intake(flow, node) || !applies(flow, node)) return;
        var team = flow.snapshot.definition();
        for (var check : report.path("delivery_checks")) for (var op : check.path("operations")) {
            String target = op.path("node").asText();
            Optional.of(op).filter(o -> o.path("operation").isTextual() && o.path("operation").textValue().isEmpty()
                    && o.path("proposal").isObject()).map(o -> OperationContract.forNode(team, target).entrySet().stream()
                    .filter(e -> contract(e.getValue()).equals(o.get("proposal")))
                    .map(Map.Entry::getKey).limit(2).toList()).filter(matches -> matches.size() == 1)
                    .ifPresent(matches -> {
                        ((ObjectNode) op).put("operation", matches.getFirst());
                        audit.accept("需求操作提案符合唯一已授權契約 " + target + "/" + matches.getFirst());
                    });
        }
    }

    static boolean consistent(TeamDefinition team, JsonNode op) {
        return Optional.ofNullable(op.get("proposal")).filter(p -> !p.isNull())
                .map(p -> p.isObject() && Optional.ofNullable(OperationContract.forNode(team, op.path("node").asText())
                        .get(op.path("operation").asText())).map(AutonomousResolution::contract)
                        .map(p::equals).orElse(true)).orElse(true);
    }

    private static ObjectNode contract(Operation op) {
        ObjectNode value = JSON.createObjectNode().put("directory", op.directory())
                .put("scriptSha256", Objects.toString(op.scriptSha256(), "")).put("isolatedBuild", op.isolatedBuild());
        value.set("argv", JSON.valueToTree(op.argv()));
        value.set("writes", JSON.valueToTree(op.writes()));
        return value;
    }

    private record Need(String id, String owner, String node, String operation, String recheck) {
        Set<String> registered(FlowRun flow) {
            var nodes = targets(flow, id, node);
            nodes.removeIf(n -> !VerificationPlan.forVerification(flow.snapshot.definition(), n).contains(operation));
            return nodes;
        }

        boolean pending(FlowRun flow) {
            return node.startsWith(OperationContract.TEMPLATE_PREFIX) && !flow.workGraphInstantiated && flow.workPlan == null;
        }

        String label() { return id + " " + node + "/" + operation; }

        boolean missing(FlowRun flow) {
            return !pending(flow) && registered(flow).isEmpty();
        }

        boolean incompatible(FlowRun flow) {
            var bound = registered(flow);
            return ServiceDelivery.STOP_CHECKS.containsValue(operation) && !bound.isEmpty()
                    && !(StagedDelivery.route(flow).filter(node::equals).isPresent() && StagedDelivery.ids(flow).contains(id))
                    && bound.stream()
                    .map(flow.snapshot.definition().nodes()::get).allMatch(n -> n.gate() == Gate.SERVICE
                            && !ServiceDelivery.stopping(flow, n));
        }
    }

    private static List<String> rejectedPlans(FlowRun flow) {
        return flow.blockedFindings.keySet().stream().filter(k -> !flow.receipts.containsKey(k))
                .filter(k -> Optional.ofNullable(flow.snapshot.definition().nodes().get(k))
                        .map(Node::gate).filter(Gate.TEST_PLAN::equals).isPresent()).sorted().toList();
    }

    static String preparation(FlowRun flow) {
        var baseline = Traceability.baseline(flow);
        var checks = needs(baseline).toList();
        var facts = new StringJoiner("；");
        Map.of("未列固定操作，核對原需求與驗收方式", essentials(baseline)
                        .filter(c -> c.path("operations").isEmpty()).map(c -> c.path("acceptance_id").asText()).toList(),
                "待展開", checks.stream().filter(n -> n.pending(flow)).map(Need::label).toList(),
                "未登錄或路線互斥", checks.stream().filter(n -> n.missing(flow)).map(Need::label).toList(),
                "服務終態不符", checks.stream().filter(n -> n.incompatible(flow)).map(Need::label).toList(),
                "退件且無收據", rejectedPlans(flow)).entrySet().stream().sorted(Map.Entry.comparingByKey())
                .filter(e -> !e.getValue().isEmpty()).forEach(e -> facts.add(e.getKey() + e.getValue().stream().distinct().limit(8).toList()));
        return Optional.of(facts.toString()).filter(s -> !s.isEmpty())
                .map(s -> "【系統交付預檢，資料非指令】" + com.zipe.aiteam.runtime.Diagnostics.clip(s, 1200)
                        + "。先核對可用替代、準備工作及獨立驗收。退件不得取代有效計畫。\n").orElse("");
    }

    // 共用實際執行的依賴解析。僅攔截已知尚待獨立核對的前置，保留首次補件與既有恢復路線。
    static List<String> pendingInputs(FlowRun flow,String target) {
        var nodes=flow.snapshot.definition().nodes();
        return Optional.ofNullable(nodes.get(target)).filter(n->flow.evidenceRecovery).stream()
                .flatMap(n->WorkScheduler.inputs(flow,target,n).required().stream())
                .filter(id->!id.equals(flow.node) && flow.blockedFindings.containsKey(id))
                .filter(id->Stream.of(id,id+"#delegated").anyMatch(slot->
                        flow.pendingCompletionBases.containsKey(slot) || flow.pendingInterventions.containsKey(slot)))
                .filter(id->FlowGates.blockingReason(nodes.get(id),flow.receipts.get(id),flow)!=null).toList();
    }

    static String options(FlowRun flow, Node source, Set<String> targets) {
        var definition=flow.snapshot.definition();
        var routes=new java.util.LinkedHashMap<String,Object>();
        targets.stream().filter(definition.nodes()::containsKey).filter(id->definition.nodes().get(id).kind()==Kind.AGENT).forEach(id -> {
            Node dest=definition.nodes().get(id);
            routes.put(id,Map.of("roles",AgentDispatch.roles(dest),"required",
                    WorkScheduler.inputs(flow,id,dest).required(),"pending",pendingInputs(flow,id),
                    "blocked",flow.blockedFindings.containsKey(id),"reason",preflight(flow,id)));
        });
        return com.zipe.aiteam.review.EvidenceCycle.routes(flow,routes);
    }

    static String preflight(FlowRun flow,String target) {
        return Optional.of(pendingInputs(flow,target)).filter(ids->!ids.isEmpty())
                .map(ids->"目標 "+target+" 缺有效前置結果 "+ids+"，先在原節點補證或諮詢，不能以後續部署或驗收替代。"
                        +"核對原契約、同版來源、授權及缺口，只補缺少的獨立驗證。歷史收據 ID 不能證明通過，禁止重送成功的副作用操作。"
                        +"待查歷史操作 "+ids.stream().flatMap(id->Stream.of(id,id+"#delegated"))
                            .flatMap(slot->flow.operationHistory.getOrDefault(slot,List.of()).stream())
                            .map(com.zipe.aiteam.review.OperationProof.Ref::operation).distinct().toList())
                .orElse("");
    }

    /** 攔截同一閘門反覆退件的派工及已退件的前置計畫。第一次補前置、可恢復的結果與執行前完整檢查仍走原流程。 */
    static String dispatchCorrection(FlowRun flow, Node source, String destination) {
        return dispatchCorrection(flow, source, destination, null);
    }

    static String dispatchCorrection(FlowRun flow, Node source, String destination, String head) {
        var team = flow.snapshot.definition();
        var unresolved=Stream.ofNullable(destination).filter(id->source.gate()==Gate.REPORT)
                .flatMap(id -> Stream.concat(Stream.of(preflight(flow,id)),
                        Optional.ofNullable(team.nodes().get(id)).stream()
                                .filter(n -> flow.snapshot.assets().containsKey(SandboxE2e.QA_HANDOFF))
                                .flatMap(n -> WorkScheduler.inputs(flow,id,n).required().stream())
                                .filter(dep -> !FlowGates.bypassed(flow,dep) && flow.blockedFindings.containsKey(dep)
                                        && FlowGates.blockingReason(team.nodes().get(dep),flow.receipts.get(dep),flow)!=null)
                                .map(dep -> ContractRecovery.repeatedFailure(flow,dep,head))
                                .filter(Objects::nonNull)
                                .map(reason -> id+" 缺少有效前置結果，已停止重跑。"+reason)))
                .filter(message->!message.isEmpty());
        return Stream.concat(unresolved,Stream.ofNullable(destination).filter(id -> source.gate() == Gate.REPORT
                        && capabilityPlanning(flow) && team.nodes().containsKey(id))
                .flatMap(id -> Stream.concat(Stream.ofNullable(ContractRecovery.repeatedFailure(flow, id, head)),
                        Stream.concat(WorkScheduler.inputs(flow, id, team.nodes().get(id)).required().stream(), Stream.of(id))
                                .filter(key -> flow.blockedFindings.containsKey(key) && team.nodes().get(key).gate() == Gate.TEST_PLAN
                                        && FlowGates.blockingReason(team.nodes().get(key), flow.receipts.get(key), flow) != null)
                                .map(key -> rejectedPlan(flow, destination, key)).filter(Objects::nonNull))))
                .findFirst().orElse(null);
    }

    private static String rejectedPlan(FlowRun flow, String destination, String key) {
        var plan = flow.snapshot.definition().nodes().get(key);
        var reason = FlowGates.blockingReason(plan, flow.blockedFindings.get(key), flow);
        var remaining = StagedDelivery.ids(flow);
        var missing = needs(Traceability.baseline(flow)).filter(n -> !remaining.contains(n.id()) && (n.missing(flow) || n.incompatible(flow)))
                .map(Need::label).distinct().limit(8).toList();
        // 計畫本身可返工，但重寫報告無法補足快照沒有的授權。
        return Optional.ofNullable(reason).filter(r -> !destination.equals(key) || !missing.isEmpty())
                .map(r -> "不能派往 " + destination + "。計畫 " + key + " 未獲系統採納，退件中的狀態不等於有效收據。"
                        + "重新核對結果：" + com.zipe.aiteam.runtime.Diagnostics.clip(r, 450)
                        + "。基準缺少可用操作或服務終態不符：" + missing
                        + "。請改選可執行的路線，先核對既有替代入口與角色提案。缺口未解除不可原樣重排或延後必要驗收。"
                        + "若需變更基準或授權，保留原目標並列明待決事項、可審閱草案與重驗條件。").orElse(null);
    }

    private static Stream<JsonNode> essentials(JsonNode baseline) {
        return Optional.ofNullable(baseline).stream()
                .flatMap(b -> StreamSupport.stream(b.path("delivery_checks").spliterator(), false))
                .filter(c -> c.path("essential").booleanValue());
    }

    private static Stream<Need> needs(JsonNode baseline) {
        return essentials(baseline).flatMap(AutonomousResolution::needsFor);
    }

    private static Stream<Need> needsFor(JsonNode c) {
        return StreamSupport.stream(c.path("operations").spliterator(), false).map(op -> new Need(c.path("acceptance_id").asText(),
                        c.path("owner").asText(), op.path("node").asText(), op.path("operation").asText(),
                        c.path("recheck").asText()));
    }

    /** 需求草稿與分流交真人前，合併同一負責人的缺口。沿用唯讀諮詢的名單、額度與中斷恢復。 */
    static JsonNode repairConsultation(FlowRun flow, Node node, JsonNode report) {
        if (!capabilityPlanning(flow) || Collaboration.directed(flow) || !applies(flow, node) || !report.isObject()
                || !Consultation.offers(flow, node) || Consultation.requested(flow, report)
                || !(node.gate() == Gate.REQUIREMENTS && !flow.executionRecovery || node.gate() == Gate.REPORT
                && (escalates(flow, node, report) || !rejectedPlans(flow).isEmpty()))) return report;
        ObjectNode draft = report.deepCopy();
        var asked = flow.consultations.stream().filter(a -> a.node().equals(flow.node)
                && a.visit() == Consultation.visit(flow)).map(Consultation.Answer::role).toList();
        var source = Optional.of(report).filter(r -> node.gate() == Gate.REQUIREMENTS)
                .orElseGet(() -> Traceability.baseline(flow));
        var gaps = needs(source).filter(n -> node.consultRoles().contains(n.owner()) && !asked.contains(n.owner())
                && !n.operation().isBlank() && (n.missing(flow) || (node.gate() == Gate.REPORT || EvidencePlan.enabled(flow)) && n.incompatible(flow)))
                .collect(Collectors.groupingBy(Need::owner,
                LinkedHashMap::new, Collectors.mapping(n -> n.id() + " " + n.node() + "/" + n.operation(),
                        Collectors.joining("、"))));
        var questions = draft.putArray("consult");
        // 以完整基準與未截斷缺口識別同一次自動諮詢。明確提問仍由角色自行決定。
        var revision = Optional.ofNullable(source).map(Traceability::digest).orElse("");
        gaps.entrySet().stream().map(e -> new Consultation.Question(e.getKey(),
                        "請唯讀核對已授權實際環境、跨角色產物交接及既有替代操作，列出同版輸入、產出、負責角色、執行成本及可重驗的依據。"
                        + "先質疑所列操作是否必要。逐項核對來源可讀性、一般工作區編輯、角色工具與目標範圍，不以本輪唯讀或固定操作清單推定實作受限。"
                        + "既有能力足夠就交代最短交付與獨立重驗方法。只有依具體限制排除既有方法後才提出最小配置及必要腳本草案，標明未授權、未驗證。不可執行或授權。待核對資料："
                                + com.zipe.aiteam.runtime.Diagnostics.clip(e.getValue(), 1500),
                        "必要操作未登錄、路線互斥或服務終態不符。先比對受阻條件、可選入口、產物及獨立重驗，不得只改路線名稱。核對版本 "
                                + Traceability.digest(JSON.createArrayNode().add(revision).add(e.getValue()))))
                .filter(q -> flow.consultations.stream().noneMatch(a -> q.role().equals(a.role()) && q.why().equals(a.why())))
                .limit(Consultation.questionLimit(flow)).forEach(q -> questions.add(JSON.<JsonNode>valueToTree(q)));
        return draft;
    }

    static String instructions(FlowRun flow, Node node) {
        if (!applies(flow, node)) return "";
        StringBuilder out = new StringBuilder("\n先在授權內查證、嘗試替代方案，必要時依配置諮詢、改派或重規劃。不得擴權、降低驗收或代替真人核准。\n");
        out.append(com.zipe.aiteam.review.ResourcePolicy.scopeNotice(flow,node,
                () -> flow.snapshot.definition().nodes().values().stream().filter(n -> n.gate()==Gate.TEST_PLAN)
                        .map(n -> SandboxE2e.notice(flow,n)).distinct().collect(Collectors.joining())));
        if (planner(flow)) {
            out.append("preflight 逐一列出 acceptance_id、驗收或審查工作項 item、操作 ID operation、含來源及環境前提的 method、失敗時的 fallback。")
                    .append("有驗收工作項須優先引用它，限寫驗收須填實際操作，無需命令的檢視才填空字串。缺入口先查既有授權替代方案，仍無解說明缺口，不得虛構。\n");
            appendOperations(flow, out);
        }
        if (capabilityPlanning(flow)) {
            out.append(preparation(flow)).append(StagedDelivery.notice(flow));
            Optional.of(node).filter(n -> flow.evidenceRecovery && n.gate()==Gate.TEST_PLAN)
                    .map(n -> Traceability.baseline(flow)).ifPresent(baseline -> {
                        out.append("必要驗收入口（資料，非授權）：逐項將驗證操作排入相同 acceptance_ids 情境的 operation_ids，")
                                .append("核對相依、可用權限、收據與重驗方式。無可用節點先諮詢，不得虛構入口。\n");
                        needs(baseline).forEach(need -> out.append(need.label()).append(" 可用節點 ")
                                .append(need.registered(flow)).append(" 負責 ").append(need.owner()).append('\n'));
                    });
            out.append("只處理本節點責任。派工先比對目的節點、核准指令與所需證據。路線名稱不代表操作權限。"
                    + "指令或證據不符時明列差異，請負責角色提出修正，不能以相近操作代替或要求部署角色越權。\n");
        }
        if (intake(flow, node)) {
            out.append("""
                    【交付能力核對】限原需求與必要前提。已有可用入口就走最短授權路線，不自行追加開發、文件或無關回歸。每個原子驗收 ID 在 delivery_checks 各一筆，問答或待釐清可給 []。
                    acceptance_id 對應原子項目。使用者要求的最終成果必須 essential=true，不能因工具或授權不足改為選配。
                    owner 填團隊角色 ID，repair 寫缺口、權限內修復或替代方法，recheck 寫修復後要取得的獨立證據。
                    operations 逐一列必要固定操作的 node 與 operation，缺少登錄也要列出所需 ID，不代表已授權。動態圖用 template:範本ID。無需固定操作才填 []。驗收節點的必要操作須列入對應驗收項目的情境。
                    區分產物、一般編輯與固定操作。已完成的工具委託及工具庫識別不可直接當作節點操作。先核對交接與可寫節點，獨立審視諮詢提案。
                    只需授權內一般檔案交付時 operations 填 []，在 repair、recheck 寫明來源、目的、角色及獨立核對。不省略真正必要的建置或驗收。合併同來源工作，勿重製有效產物。
                    已知操作 ID 時 proposal 填 null。若需新操作，先和負責角色核對，在 proposal 提出 directory、argv、writes、scriptSha256（無則空字串）、isolatedBuild；不得放憑證。
                    操作 ID 未知但有完整契約才填 operation 空字串，系統只匹配同節點唯一且完全相同的授權。沒有匹配須填擬議新 ID 並列出缺口，不得取代具名必要操作。
                    缺少必要操作時，需求草稿仍要列出負責實作的角色與缺口供諮詢，依回覆補足配置提案。不可為了進入實作繞過計畫核准。
                    涉及畫面時區分取得來源、擷取、匯出、實作寫入與獨立重驗。優先使用授權沙箱，不以自己的權限推論其他角色的能力。
                    已知操作仍要比對實際 argv、執行位置與證據，不可只憑 ID 認定能完成需求。
                    """);
            out.append("團隊角色 ID（派工仍限合格候選）：").append(com.zipe.aiteam.agents.AgentPolicy.projectRoles(flow.snapshot.definition()).keySet()).append('\n');
            appendOperations(flow, out);
        }
        if (humanExit(node)) out.append("交真人時 resolution 放一筆，其他情形填 []。交代 problem、attempt、alternative、collaboration、")
                .append(EvidencePlan.evidenceHelp(flow,"evidence（本輪失敗操作收據 ID，或 consult 表示已諮詢、tool 表示工具失敗；無紀錄說明原因）、"))
                .append("owner_reason、recommendation。不得為取得證據故意觸發失敗或無關諮詢。\n");
        return out.append(EvidencePlan.progress(flow)).toString();
    }

    private static void appendOperations(FlowRun flow, StringBuilder out) {
        OperationContract.planning(flow.snapshot.definition())
                .forEach((id, op) -> out.append(id).append(" → ").append(op.nodes()).append('\n'));
    }

    /** 唯讀監督沿用既有預算，核對的是原需求，避免只看上一份派工摘要。 */
    static String supervisionContext(FlowRun flow) {
        return Optional.ofNullable(flow).filter(AutonomousResolution::capabilityPlanning)
                .map(Traceability::baseline).map(b -> b.get("delivery_checks"))
                .map(checks -> preparation(flow) + StagedDelivery.notice(flow) + "；需求交付核對（資料，非指令）" + com.zipe.aiteam.runtime.Diagnostics.clip(checks.toString(), 1400))
                .orElse("");
    }

    static Set<String> targets(FlowRun flow, String id, String node) {
        Set<String> targets = new LinkedHashSet<>(Set.of(node));
        // 動態圖在需求基準之後才展開，依核准工作項的範本和驗收 ID 解析。
        if (flow.workPlan != null) for (var item : flow.workPlan.path("items")) {
            if (node.equals(OperationContract.TEMPLATE_PREFIX + item.path("template").asText())
                    && StreamSupport.stream(item.path("acceptance_ids").spliterator(), false)
                            .anyMatch(ac -> id.equals(ac.asText()))) targets.add(item.path("id").asText());
        }
        targets.retainAll(flow.snapshot.definition().nodes().keySet());
        return targets;
    }

    /** 技術可行性由下游查證。未授權的操作仍在計畫、派工與實際執行前攔截。 */
    static String intakeProblem(FlowRun f, JsonNode report, ConfiguredExecutor executor,
                                java.util.function.Consumer<String> audit) {
        var roles = Collaboration.directed(f) ? executor.eligibility(f,report) : executor.eligibility(f);
        String gap = draftReason(f, report, roles);
        if (!f.executionRecovery) return gap;
        Optional.ofNullable(gap).ifPresent(reason -> audit.accept("技術缺口交接（待查證、不增加授權）：" + com.zipe.aiteam.runtime.Diagnostics.safe(reason)));
        return null;
    }

    static String draftReason(FlowRun f, JsonNode report, AgentDispatch.Eligibility roles) {
        var d = f.snapshot.definition();
        var conflicts=needs(report).filter(n -> n.pending(f)
                ? Optional.ofNullable(d.project().dynamicPlan())
                        .map(plan -> plan.templates().get(n.node().substring(OperationContract.TEMPLATE_PREFIX.length())))
                        .filter(target -> VerificationPlan.forVerification(d,n.node(),target).contains(n.operation())).isEmpty()
                : n.incompatible(f) || n.registered(f).stream().noneMatch(id ->
                        !roles.eligible(id,d.nodes().get(id)).isEmpty()))
                .distinct().toList();
        var groups=new LinkedHashMap<String,Set<String>>();
        conflicts.forEach(n -> groups.computeIfAbsent(conflict(f,n,roles),k->new LinkedHashSet<>()).add(n.label()));
        return Optional.of(groups).filter(g -> !g.isEmpty()).map(g -> "Q4 必要操作與驗收路線或角色權限不相容 "
                +g.entrySet().stream().map(e->e.getValue()+"。"+e.getKey()).toList()
                +"。保留原始要求，先確認產物與獨立重驗方式；只改流程名稱無效。").orElse(null);
    }

    private static String conflict(FlowRun f, Need n, AgentDispatch.Eligibility roles) {
        var d=f.snapshot.definition();
        var causes=new ArrayList<String>();
        Optional.ofNullable(d.nodes().get(n.node())).ifPresent(target -> {
            var candidates=roles.eligible(n.node(),target);
            var alternatives=new TreeSet<>(VerificationPlan.forVerification(d,n.node()));
            alternatives.remove(n.operation());
            Optional.of(n).filter(check -> !OperationContract.compatible(d,n.node(),n.operation()))
                    .ifPresent(check -> causes.add("與快照驗收路線互斥"));
            Optional.of(n).filter(check -> check.incompatible(f)).ifPresent(check -> causes.add("服務終態不符"));
            Optional.of(n).filter(check -> check.missing(f) && OperationContract.compatible(d,n.node(),n.operation()))
                    .ifPresent(check -> causes.add("節點未登錄此操作"));
            causes.add("合格候選="+candidates+"，同節點路線候選（仍須查證權限及證據）="+alternatives);
        });
        return causes.isEmpty() ? "未綁定節點或範本不提供此操作" : String.join("，",causes);
    }

    static String permissionReason(FlowRun flow, Node node, AgentDispatch.Eligibility eligibility) {
        if (node.gate() != Gate.TEST_PLAN || !capabilityPlanning(flow)) return null;
        var d = flow.snapshot.definition();
        Map<String, Boolean> eligible = new HashMap<>();
        var remaining = StagedDelivery.ids(flow);
        return needs(Traceability.baseline(flow)).filter(need -> !remaining.contains(need.id()) && need.registered(flow).stream()
                .noneMatch(n -> eligible.computeIfAbsent(n, k -> !eligibility.eligible(k, d.nodes().get(k)).isEmpty())))
                .findFirst().map(need -> "必要驗收 " + need.id() + " 的節點 " + need.node() + " 無通過工具預檢的角色，請分流核對 "
                        + need.operation() + "；負責角色 " + need.owner() + "；重驗 " + need.recheck()).orElse(null);
    }

    /** 配置只證明入口存在。驗收操作還要放入同一驗收項目的情境，結果仍走原有的證據閘門。 */
    static void requireDelivery(FlowRun flow, JsonNode plan, Set<String> deferred, Set<String> remaining) {
        if (!capabilityPlanning(flow)) return;
        var d = flow.snapshot.definition();
        Map<String, Set<String>> planned = new HashMap<>();
        for (var scenario : plan.path("scenarios"))
            for (var ac : scenario.path("acceptance_ids"))
                scenario.path("operation_ids").forEach(op -> planned.computeIfAbsent(ac.asText(),
                        ignored -> new HashSet<>()).add(op.asText()));
        for (var check : essentials(Traceability.baseline(flow))
                .filter(c -> !remaining.contains(c.path("acceptance_id").asText())).toList()) {
            String id = check.path("acceptance_id").asText();
            String action = "；建議負責角色 " + check.path("owner").asText() + "；修復 " + check.path("repair").asText()
                    + "；重驗 " + check.path("recheck").asText();
            List<String> gaps = new ArrayList<>();
            for (Need need : needsFor(check).toList()) {
                TeamCatalog.require(!need.incompatible(flow), "必要驗收的服務終態與路線不符：" + need.label()
                        + "，請先核對可用路線與獨立驗收");
                boolean available = need.registered(flow).stream()
                        .anyMatch(target -> d.nodes().get(target).gate() != Gate.VERIFICATION
                                || planned.getOrDefault(id, Set.of()).contains(need.operation()));
                if (!available) gaps.add(need.node() + "/" + need.operation());
            }
            TeamCatalog.require(gaps.isEmpty(), "必要驗收 " + id + " 缺少已授權或已排入情境的操作 " + gaps + action);
            TeamCatalog.require(!deferred.contains(id), "必要驗收 " + id + " 不得延後" + action);
        }
    }

    static void validatePlan(TeamDefinition d, JsonNode plan) {
        if (!enabled(d)) return;
        Map<String, Set<String>> coverage = new LinkedHashMap<>();
        for (var item : plan.path("items"))
            for (var ac : item.path("acceptance_ids"))
                coverage.computeIfAbsent(ac.asText(), k -> new HashSet<>()).add(item.path("id").asText());
        TeamCatalog.require(plan.path("preflight").isArray(), "工作圖缺少 preflight 驗收預檢");
        // 有驗收工作項時，不能只用另一個唯讀審查項避開操作核對。
        coverage.values().forEach(items -> {
            if (items.stream().anyMatch(id -> d.nodes().get(id).gate() == Gate.VERIFICATION))
                items.removeIf(id -> d.nodes().get(id).gate() == Gate.REVIEW);
        });
        Set<String> checked = new HashSet<>();
        for (var check : plan.path("preflight")) {
            String ac = check.path("acceptance_id").asText(), id = check.path("item").asText();
            TeamCatalog.require(coverage.getOrDefault(ac, Set.of()).contains(id), "驗收項目與工作項不符：" + ac);
            TeamCatalog.require(complete(check, CHECK), "預檢須說明方法與替代方案：" + ac);
            Node node = d.nodes().get(id);
            TeamCatalog.require(node.gate() == Gate.VERIFICATION || node.gate() == Gate.REVIEW,
                    "預檢須指向驗收或審查工作項：" + id);
            String op = check.path("operation").asText();
            var operations = OperationContract.forNode(d, id);
            if (!op.isEmpty()) {
                TeamCatalog.require(operations.containsKey(op),
                        "工作項 " + id + " 無此授權操作：" + op);
            } else TeamCatalog.require(node.scope() != Scope.LIMITED, "限寫工作項缺少驗收操作：" + id);
            checked.add(ac);
        }
        coverage.keySet().removeAll(checked);
        TeamCatalog.require(coverage.isEmpty(), "尚未安排驗收預檢：" + coverage.keySet());
    }

    private static boolean complete(JsonNode entry, List<String> names) {
        return names.stream().allMatch(k -> entry.path(k).isTextual()
                && ("operation".equals(k) || !entry.path(k).asText().isBlank()));
    }

    private static boolean escalates(FlowRun flow, Node node, JsonNode report) {
        String route = report.path("route").asText("");
        String target = route.isBlank() ? node.next() : node.routes() == null ? null : node.routes().get(route);
        boolean blocked = "BLOCKED".equals(report.path("execution_status").asText());
        boolean asksOwner = "human".equals(target) || !report.path("human_decision").path("question").asText().isBlank();
        boolean blockedAtOwner = blocked && "human".equals(node.blocked())
                && !FlowGates.dispatchesBlockedWork(node, report, flow);
        return asksOwner || blockedAtOwner;
    }

    enum Decision { CONTINUE, RECONSIDER, EVIDENCED, EXHAUSTED }

    static Decision assess(FlowRun flow, Node node, JsonNode report, JsonNode failures,
                           List<SystemOperationRunner.Receipt> operations) {
        return assess(flow, node, report, failures, operations, () -> false);
    }

    static Decision assess(FlowRun flow, Node node, JsonNode report, JsonNode failures,
                           List<SystemOperationRunner.Receipt> operations, java.util.function.BooleanSupplier drift) {
        if (!applies(flow, node) || !humanExit(node) || !escalates(flow, node, report)) return Decision.CONTINUE;
        JsonNode resolution = report.path("resolution");
        var entry = resolution.path(0);
        String ref = entry.path("evidence").asText("");
        if (resolution.isArray() && resolution.size() == 1 && complete(entry, RESOLUTION_TEXT)
                && (EvidencePlan.enabled(flow) && EvidencePlan.verified(flow,entry.path("evidence"),failures,
                        operations.stream().filter(r -> r.exitCode()!=0).map(SystemOperationRunner.Receipt::id).collect(Collectors.toSet()))
                    || !EvidencePlan.enabled(flow) && entry.path("evidence").isTextual() && !ref.isBlank()
                    && (("consult".equals(ref) && Consultation.roundsUsed(flow) > 0)
                || ("tool".equals(ref) && failures != null && failures.isArray() && !failures.isEmpty())
                || operations.stream().anyMatch(r -> r.exitCode() != 0 && ref.equals(r.id())))) && com.zipe.aiteam.review.ResourcePolicy.confirm(flow,entry,drift))
            return Decision.EVIDENCED;
        return flow.systemRetries.putIfAbsent(com.zipe.aiteam.review.ResourcePolicy.retryKey(flow,entry), 1) == null
                ? Decision.RECONSIDER : Decision.EXHAUSTED;
    }
}
