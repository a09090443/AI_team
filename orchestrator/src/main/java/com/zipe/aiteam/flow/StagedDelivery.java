package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.stream.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 先做有獨立驗收的準備工作。未完成的終態屬於原計畫，不能轉成選配或抵銷正常驗收。 */
final class StagedDelivery {
    static final String FIELD = "remaining_delivery";
    private StagedDelivery() {}

    private static Stream<JsonNode> items(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }

    // 限可辨識的完整終態契約與單一靜態驗收鏈，不能把任意缺權的測試移出情境。
    static Set<String> ids(FlowRun f) {
        return Optional.ofNullable(f).filter(AutonomousResolution::capabilityPlanning)
                .filter(x -> x.snapshot.definition().version() >= 2 && x.snapshot.definition().project().requirePlanApproval()
                        && x.snapshot.definition().project().dynamicPlan() == null && !x.workGraphInstantiated
                        && x.snapshot.definition().coordination() == null)
                .filter(x -> unique(x, Gate.TEST_PLAN).isPresent() && unique(x, Gate.VERIFICATION).isPresent())
                .map(Traceability::baseline)
                .filter(b -> Optional.ofNullable(b.path("route").textValue())
                        .map(r -> unique(f,Gate.REQUIREMENTS).map(f.snapshot.definition().nodes()::get).map(Node::routes)
                                .map(routes -> routes.get(r)).map(f.snapshot.definition().nodes()::get)
                                .filter(n -> n.gate() != Gate.SERVICE).isPresent()).orElse(false))
                .filter(b -> items(b.path("delivery_checks")).anyMatch(c -> c.path("essential").asBoolean()
                        && items(c.path("operations")).map(o -> f.snapshot.definition().nodes().get(o.path("node").asText()))
                        .anyMatch(n -> n != null && n.gate() == Gate.VERIFICATION)))
                .stream().flatMap(b -> items(b.path("delivery_checks")))
                .filter(c -> c.path("essential").asBoolean() && ServiceDelivery.independentGoal(f,c.path("operations")))
                .map(c -> c.path("acceptance_id").asText()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    static Optional<String> unique(FlowRun f, Gate gate) {
        var matches = f.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == gate).map(Map.Entry::getKey).toList();
        return Optional.of(matches).filter(list -> list.size() == 1).map(List::getFirst);
    }

    static Optional<String> plan(FlowRun f) {
        return unique(f,Gate.TEST_PLAN).filter(id -> f.receipts.containsKey(id)
                && !f.receipts.get(id).path(FIELD).isEmpty() && !ids(f).isEmpty());
    }

    static void schema(ObjectNode root, Set<String> ids) {
        var value = root.withObject("/properties").putObject(FIELD).put("type","array")
                .put("description","完整列出保留給獨立驗收的 ID，不得列入準備情境或延後。其餘項目完整驗收，缺終態入口不妨礙準備。");
        var allowed = value.putObject("items").put("type","string").putArray("enum");
        ids.forEach(allowed::add);
        Traceability.requireField(root.withArray("required"),FIELD);
    }

    static Set<String> validate(FlowRun f, JsonNode plan, Set<String> covered) {
        var expected = ids(f);
        var actual = plan.path(FIELD);
        var listed = items(actual).map(JsonNode::asText).collect(Collectors.toSet());
        // 保留舊計畫的終態義務，於計畫核對時拒絕錯置，不能把錯置當成沒有待驗收項目。
        var destination = route(f);
        for (var check : items(Traceability.baseline(f).path("delivery_checks"))
                .filter(c -> expected.contains(c.path("acceptance_id").asText())).toList()) {
            var ops = check.path("operations");
            var target = destination.orElse(ops.path(0).path("node").asText());
            TeamCatalog.require(items(ops).allMatch(op -> target.equals(op.path("node").asText())),
                    "獨立驗收的操作必須同屬節點 " + target);
        }
        TeamCatalog.require(expected.equals(listed) && actual.size() == listed.size() && Collections.disjoint(covered,listed)
                        && (expected.isEmpty() || actual.isArray() && !covered.isEmpty() && items(actual).allMatch(JsonNode::isTextual)),
                "分階段計畫須完整列出 remaining_delivery=" + expected + "，不得重複、列入準備情境或延後；準備工作須有獨立驗收。" + AutonomousResolution.preparation(f));
        return expected;
    }

    static String notice(FlowRun f) {
        var remaining = ids(f);
        if (remaining.isEmpty() || f.finalDelivery != null) return "";
        var node = f.snapshot.definition().nodes().get(f.node);
        String scope = "\n【系統分階段交付】" + remaining + " 保留在計畫 remaining_delivery，由準備驗收通過後的獨立節點處理。本輪不執行、不計入通過，不得為此重送已成功操作。";
        if (node == null || node.gate() != Gate.REPORT) return scope + "\n";
        return scope + route(f).map(target -> {
            var ops = OperationContract.forNode(f.snapshot.definition(),target);
            var fixed = new TreeMap<String,List<String>>();
            ServiceDelivery.STOP_CHECKS.values().forEach(id -> Optional.ofNullable(ops.get(id))
                    .ifPresent(op -> fixed.put(id, op.argv())));
            return "獨立節點 " + target + " 的固定契約（僅供核對）" + fixed + "。依當前階段派工，後續操作未開放不構成本輪失敗。";
        }).orElse("尚缺獨立路線。保留準備工作，列出最小授權缺口。") + "\n";
    }

    static Optional<String> route(FlowRun f) {
        return unique(f, Gate.REQUIREMENTS).map(f.snapshot.definition().nodes()::get).map(Node::routes)
                .map(routes -> routes.get(ServiceDelivery.STOP));
    }

    static String missing(FlowRun f, String head) {
        return plan(f).filter(p -> !confirmed(f,p,head))
                .map(p -> "必要終態尚未驗收 " + ids(f) + "。保留準備成果；需獨立路線、已登錄且釘選的操作及本版本兩份有效收據，不能發布或結案。")
                .orElse(null);
    }

    static String approvalPlan(FlowRun f,Node node) {
        if (node.gate() == Gate.VERIFICATION) return node.plan();
        var team = f.snapshot.definition();
        if (ServiceDelivery.postDevelopment(node) && SandboxE2e.isQa(team, node.next()))
            return team.nodes().get(node.next()).plan();
        return Optional.of(node).filter(n -> n.gate() == Gate.IMPLEMENTATION)
                .flatMap(n -> plan(f).or(() -> Optional.ofNullable(n.next()).map(team.nodes()::get)
                        .filter(ServiceDelivery::postDevelopment)
                        .filter(deploy -> SandboxE2e.isQa(team, deploy.next()))
                        .map(deploy -> team.nodes().get(deploy.next()).plan()))
                        .filter(id -> n.requires() != null && n.requires().contains(id))).orElse(null);
    }

    static String journalReason(FlowRun f,String head,OperationJobs journal,String task) {
        var stage=f.finalDelivery;
        TeamCatalog.require(active(f,head) && f.receipts.containsKey(stage.node()), "缺少本版本獨立驗收紀錄");
        return ServiceDelivery.stopEvidence(f, f.receipts.get(stage.node()), journal.read(task,stage.node(),head),
                job -> journal.targetTouchedSince(job.target(),job.updated(),task,stage.node(),head));
    }

    static boolean confirmed(FlowRun f,String plan,String head) {
        return active(f,head) && PlanApproval.blockingReason(f,plan) == null
                && Objects.equals(head,f.heads.get(f.finalDelivery.node()))
                && Optional.ofNullable(f.receipts.get(f.finalDelivery.node()))
                    .filter(r -> ServiceDelivery.blockingReason(r,f,f.snapshot.definition().nodes().get(f.finalDelivery.node())) == null)
                    .isPresent();
    }

    static boolean active(FlowRun f,String head) {
        var ticket=f.finalDelivery;
        return ticket != null && head != null && head.equals(ticket.head()) && route(f).filter(ticket.node()::equals).isPresent()
                && plan(f).map(f.receipts::get).map(Traceability::digest).filter(ticket.planRevision()::equals).isPresent();
    }
}
