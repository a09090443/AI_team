package com.zipe.aiteam.publish;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.review.SourcePlan;
import com.zipe.aiteam.slack.InboundFiles;
import com.zipe.aiteam.task.Task;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;

/** Source and output disclosure are separate. Only the intersection of approved scopes can be released. */
public record DeliveryPolicy(String mode, List<String> allowedDestinations, String unknownClassification,
                             boolean requireClassificationEvidence, boolean requireIndependentReview,
                             boolean allowAutomaticRestriction, boolean allowAutomaticDeclassification) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> LEVELS = List.of("PUBLIC","INTERNAL","CONFIDENTIAL","UNKNOWN");
    private static final List<String> INTENTS = List.of("INTERNAL","PUBLIC","UNSPECIFIED");
    private static final List<String> ROUTES = List.of("INTERNAL","PULL_REQUEST");

    static DeliveryPolicy of(FlowRun f) {
        return Optional.ofNullable(f).map(x -> x.snapshot).map(TeamDefinition.Snapshot::definition)
                .map(InternalDelivery::policy).map(InternalDelivery.Policy::deliveryPolicy).orElse(null);
    }
    public static boolean active(FlowRun f) { return of(f) != null; }

    void validate(TeamDefinition team, boolean forceAttachments) {
        if (forceAttachments || !"AGENT_DECISION".equals(mode) || !"INTERNAL".equals(unknownClassification)
                || !requireClassificationEvidence || !requireIndependentReview || !allowAutomaticRestriction
                || allowAutomaticDeclassification || allowedDestinations == null || !allowedDestinations.contains("INTERNAL")
                || !ROUTES.containsAll(allowedDestinations) || new HashSet<>(allowedDestinations).size()!=allowedDestinations.size())
            throw new IllegalArgumentException("deliveryPolicy 須關閉附件強制分流、保留內部出口、必要證據、獨立審查及只許收緊的限制");
        var intake = new HashSet<String>();
        team.nodes().values().stream().filter(n -> n.gate()==TeamDefinition.Gate.REQUIREMENTS).forEach(n -> intake.addAll(AgentDispatch.roles(n)));
        if (team.nodes().values().stream().anyMatch(n -> n.gate()==TeamDefinition.Gate.REVIEW && !Collections.disjoint(intake,AgentDispatch.roles(n))))
            throw new IllegalArgumentException("交付審查角色必須獨立於需求判斷者");
    }

    static boolean canPlanPublic(FlowRun f) {
        return !f.internalOnly && (!active(f) || of(f).allowedDestinations.contains("PULL_REQUEST"));
    }

    private static ObjectNode object(ObjectNode parent, String field) {
        parent.withArray("required").add(field);
        var obj=parent.withObject("/properties").putObject(field).put("type","object").put("additionalProperties",false);
        obj.putArray("required");
        obj.putObject("properties");
        return obj;
    }
    private static void field(ObjectNode obj,String key,List<String> choices) {
        obj.withArray("required").add(key);
        var prop=obj.withObject("/properties").putObject(key).put("type","string").put("minLength",1);
        if (!choices.isEmpty()) choices.forEach(prop.putArray("enum")::add);
    }
    private static void assessment(ObjectNode obj) {
        field(obj,"classification",LEVELS);
        field(obj,"evidence",List.of());
        field(obj,"scope",List.of());
    }
    static void extend(FlowRun f,ObjectNode plan) {
        if (!active(f)) return;
        var decision=object(plan,"disclosure");
        field(decision,"intent",INTENTS);
        field(decision,"internal_use",List.of("AUTHORIZED","UNCONFIRMED"));
        field(decision,"internal_basis",List.of());
        assessment(object(decision,"output"));
        decision.withArray("required").add("inputs");
        var row=decision.withObject("/properties").putObject("inputs").put("type","array").put("minItems",1)
                .putObject("items").put("type","object").put("additionalProperties",false);
        field(row,"ref",List.of());
        field(row,"use",List.of("INCLUDED","EXCLUDED"));
        assessment(row);
    }

    static String notice(FlowRun f) {
        if (!active(f)) return "";
        return "\n【資料使用與交付】依內容及授權判斷，附件、訊息、連結、既有程式使用同一標準。"
                + "source_plan.disclosure.intent 依使用者要求選 INTERNAL、PUBLIC 或 UNSPECIFIED。要求公開本身不是授權。"
                + "internal_use 只有在內部處理環境、接收對象與使用範圍有依據時才填 AUTHORIZED，internal_basis 引用依據；否則 UNCONFIRMED 並先補查。"
                + "區分當步處理與後續交付，逐項核對用途、環境及接收者。不得把假設或監督意見當授權，也不得把當步依據延伸到未查證的操作。"
                + "inputs 逐項列 REQUEST（需求及有效補充）、每份原始附件的完整 ref、每個相異來源連結的 LINK:<id>。"
                + "每項及 output 分開填 classification（PUBLIC、INTERNAL、CONFIDENTIAL、UNKNOWN）、evidence（可重查的來源位置、適用授權及依據）與 scope（允許範圍）。"
                + "來源 use 為 INCLUDED 或 EXCLUDED。排除資料須說明如何隔離，不能以改名推定可公開。"
                + "只有使用範圍可公開、所有納入來源與成果都有公開依據，且未要求內部時才選 PULL_REQUEST。公開可讀不代表允許重製。"
                + "對外授權未知時，若內部使用獲准就選 INTERNAL 繼續。禁止憑證、個資或原始附件進入提交、報告與範例。"
                + "需要去除敏感內容時交回修正，重驗完整提交歷史、文件、測試和產物。不得自動解除已鎖定的限制。"
                + "本配置允許出口=" + of(f).allowedDestinations + "。\n";
    }

    private static boolean text(JsonNode item,String key) {
        return item.path(key).isTextual() && !item.path(key).asText().isBlank();
    }
    private static boolean valid(JsonNode item) {
        return LEVELS.contains(item.path("classification").asText()) && text(item,"evidence") && text(item,"scope");
    }
    static String problem(FlowRun f,JsonNode plan) {
        if (!active(f)) return null;
        var d=plan.path("disclosure");
        if (!INTENTS.contains(d.path("intent").asText()) || !valid(d.path("output")) || !d.path("inputs").isArray())
            return "請分別提供使用者交付意願、來源與成果分類、可重查依據及適用範圍";
        if (!"AUTHORIZED".equals(d.path("internal_use").asText()) || !text(d,"internal_basis"))
            return "尚未確認內部使用及接收範圍，先補查，不得直接交付";
        var expected=new HashSet<>(SourcePlan.originals(f));
        expected.add("REQUEST");
        plan.path("links").forEach(link -> expected.add("LINK:"+link.path("id").asText()));
        int index=0;
        for (var input:d.path("inputs")) {
            String path="source_plan.disclosure.inputs["+(index++)+"]";
            if (!expected.remove(input.path("ref").asText()))
                return path+".ref 重複或不在本版來源。需求和全部有效補充共用唯一 REQUEST，保留各自的依據及使用限制。"
                        +"其餘只填每份原始附件的完整 ref、每個相異 links.id 的 LINK:<id>，各一次。";
            if (!valid(input) || !Set.of("INCLUDED","EXCLUDED").contains(input.path("use").asText()))
                return path+" 請核對 classification、use，並填寫非空白 scope 及 evidence";
        }
        if (!expected.isEmpty()) return "請補齊需求、附件及來源連結的分類與依據：" + expected;
        return null;
    }

    static boolean restricted(FlowRun f,JsonNode plan) {
        if (!active(f)) return false;
        var d=plan.path("disclosure");
        if (!canPlanPublic(f) || "INTERNAL".equals(d.path("intent").asText())
                || !"PUBLIC".equals(d.at("/output/classification").asText())) return true;
        for (var input:d.path("inputs"))
            if (!"EXCLUDED".equals(input.path("use").asText()) && !"PUBLIC".equals(input.path("classification").asText())) return true;
        return false;
    }

    public static String reviewSchema(FlowRun f,TeamDefinition.Node node,String schema,StringBuilder context) throws Exception {
        if (!active(f) || node.gate()!=TeamDefinition.Gate.REVIEW || f.dialogue || f.pinReview!=null) return schema;
        var root=(ObjectNode)JSON.readTree(schema);
        var review=object(root,"disclosure_review");
        assessment(review);
        field(review,"decision",List.of("PULL_REQUEST","INTERNAL","BLOCKED"));
        review.withArray("required").add("verified_inputs");
        var row=review.withObject("/properties").putObject("verified_inputs").put("type","array").put("minItems",1)
                .putObject("items").put("type","object").put("additionalProperties",false);
        field(row,"ref",List.of());
        field(row,"finding",List.of("PUBLIC","EXCLUDED","INTERNAL","UNKNOWN"));
        field(row,"evidence",List.of());
        field(review,"baseline",List.of(Objects.requireNonNull(f.baselineRevision)));
        for (var key:List.of("sources","changes","artifacts","history")) field(review,key,List.of());
        context.append("\n交付獨立審查：逐項重新查證原始授權、使用者限制與排除資料（sources），核對實際程式、文件及範例（changes）、")
                .append("建置與驗收產物（artifacts）、全部待推送提交的內容與訊息（history），逐欄填位置與結果。")
                .append("verified_inputs 逐一對照需求基準的 inputs，填相同 ref、獨立查核位置和 finding。")
                .append("納入內容須有 PUBLIC 依據，EXCLUDED 必須證實完全未進入推送範圍；INTERNAL 或 UNKNOWN 不得對外。")
                .append("沒有產物也要說明依據。不可只轉述需求判斷。公開與內部使用均不明或包含憑證時選 BLOCKED 並列返工項目。")
                .append("只有公開依據不足但確定允許內部交付時，decision 選 INTERNAL，可照常完成技術審查；不可解除內部限制。")
                .append("填寫實際成果分類、evidence 與 scope。baseline=").append(f.baselineRevision).append('\n');
        return JSON.writeValueAsString(root);
    }

    private static String check(FlowRun f,JsonNode report) {
        var r=report.path("disclosure_review");
        if (!valid(r) || !ROUTES.contains(r.path("decision").asText()) || !r.path("baseline").asText().equals(f.baselineRevision)
                || !List.of("sources","changes","artifacts","history").stream().allMatch(k -> text(r,k)))
            return "獨立交付審查未通過，請核對同版來源授權、變更、產物及提交歷史，補證或退回修正";
        var required=new HashMap<String,String>();
        var baseline=Traceability.baseline(f);
        if (baseline==null || !r.path("verified_inputs").isArray()) return "缺少來源逐項獨立查核";
        baseline.at("/source_plan/disclosure/inputs").forEach(item -> required.put(item.path("ref").asText(),
                "EXCLUDED".equals(item.path("use").asText()) ? "EXCLUDED" : "PUBLIC"));
        for (var row:r.path("verified_inputs")) {
            var expected=required.remove(row.path("ref").asText());
            String finding=row.path("finding").asText();
            if (expected==null || !text(row,"evidence") || !Set.of("PUBLIC","EXCLUDED","INTERNAL","UNKNOWN").contains(finding))
                return "獨立查核引用不符、重複或缺少證據";
            if ("PULL_REQUEST".equals(r.path("decision").asText()) && !expected.equals(finding))
                return "無法證明納入內容可公開或排除資料已隔離，請改內部交付或返工";
        }
        if (!required.isEmpty()) return "漏查交付來源：" + required.keySet();
        if ("PULL_REQUEST".equals(r.path("decision").asText()) && !"PUBLIC".equals(r.path("classification").asText()))
            return "資料未證實可公開，請依授權改為內部交付或返工";
        return null;
    }

    public static String reviewProblem(FlowRun f,TeamDefinition.Node node,JsonNode report) {
        if (!active(f) || node.gate()!=TeamDefinition.Gate.REVIEW || report==null) return null;
        String problem=check(f,report);
        if (problem==null && "INTERNAL".equals(report.at("/disclosure_review/decision").asText())) f.internalOnly=true;
        return problem;
    }

    public static String publicationProblem(FlowRun f,String head,String previous) {
        if (previous!=null || !active(f)) return previous;
        var baseline=Traceability.baseline(f);
        if (baseline==null || SourcePlan.problem(f,baseline)!=null) return "交付分類與現有資料不符，請重新核對需求及授權";
        var plan=baseline.path("source_plan");
        f.internalOnly |= restricted(f,plan) || "INTERNAL".equals(plan.path("delivery").asText());
        var nodes=f.snapshot.definition().nodes();
        var approval=nodes.get(f.node);
        if (approval==null || approval.kind()!=TeamDefinition.Kind.APPROVAL || approval.requires()==null)
            return "未進入交付核對節點";
        var reviewers=approval.requires().stream().filter(id -> nodes.get(id).gate()==TeamDefinition.Gate.REVIEW).toList();
        if (reviewers.isEmpty()) return "缺少獨立交付審查節點";
        for (String id:reviewers) {
            var report=f.receipts.get(id);
            if (report==null || !head.equals(f.heads.get(id)) || check(f,report)!=null)
                return "缺少同版獨立交付審查收據，禁止發布";
            if ("INTERNAL".equals(report.at("/disclosure_review/decision").asText())) f.internalOnly=true;
        }
        if (f.internalOnly && f.prUrl!=null) return "已有對外 PR，禁止推送新內容，須先處理既有公開範圍";
        return null;
    }

    public static void verifyInputs(FlowRun f,Path home,Task task) throws java.io.IOException {
        if (active(f) && !InboundFiles.matchesReviewed(home,task.id(),task.slackChannel(),task.slackThreadTs(),f.attachments))
            throw new java.io.IOException("原始附件異動或不完整，禁止推送，請重新核對需求及交付範圍");
    }

    public static boolean suppressExternalQuestion(FlowRun f) { return f.internalOnly || active(f); }

    public static String publicText(FlowRun f,String safe,Supplier<String> legacy) {
        return active(f) ? safe : legacy.get();
    }
}
