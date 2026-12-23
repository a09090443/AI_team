package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import com.zipe.aiteam.task.Task;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/** 同一快照的規劃資料。查證資料只能用於調查，不能代替操作、核准或驗收收據。 */
public final class EvidencePlan {
    private static final ObjectMapper JSON = new ObjectMapper();
    private EvidencePlan() {}

    public static boolean enabled(FlowRun f) {
        return f != null && f.snapshot != null && !f.dialogue && f.pinReview == null
                && Optional.ofNullable(RequirementReview.policy(f.snapshot.definition()))
                .map(RequirementReview.Policy::evidencePlanning).orElse(false);
    }

    private static boolean transferable(FlowRun f) {
        return enabled(f) && RequirementMemory.active(f) && ResourcePolicy.active(f)
                && "1".equals(f.snapshot.assets().get("scope-handoff")) && f.baselineRevision!=null;
    }

    private static String reference(FlowRun f, Consultation.Answer a) {
        return Traceability.digest(JSON.valueToTree(List.of(f.snapshot.revision(),f.baselineHistory.size(),a)));
    }

    // Preserve the original version at receipt time. Never infer it from historical answers.
    static void stamp(Task task, FlowRun f, Consultation.Answer a, RequirementMemory.Reply reply) {
        if (!transferable(f) || reply.source()!=null || a.evidence().isBlank() || a.answer().isBlank()) return;
        var result=reply.result();
        if (result.permissionDenials()!=null && !result.permissionDenials().isEmpty()
                || !result.structuredOutput().path("operation_proposals").isEmpty()
                || result.structuredOutput().path("answer").asText().isBlank()
                || !a.answer().endsWith(result.structuredOutput().path("answer").asText())
                || !a.evidence().equals(result.structuredOutput().path("evidence").asText())) return;
        f.requirementMemory.consultationVersions.put(reference(f,a),RequirementMemory.version(task,f));
    }

    public static void transfer(Task task,FlowRun f,String next) {
        if (!transferable(f)) return;
        var memory=f.requirementMemory;
        memory.transfer=null;
        var target=f.snapshot.definition().nodes().get(next);
        if (target==null || target.gate()!=TeamDefinition.Gate.REPORT || next.equals(f.node)
                || f.automaticHandoff==null || memory.consultationVersions.isEmpty()) return;
        var version=RequirementMemory.version(task,f);
        var refs=localAnswers(f).keySet().stream()
                .filter(key -> version.equals(memory.consultationVersions.get(key))).toList();
        if (!refs.isEmpty()) memory.transfer=new RequirementMemory.Transfer(
                f.automaticHandoff,next,RequirementMemory.epoch(f),refs);
    }

    private static Map<String,Consultation.Answer> answers(FlowRun f) {
        var answers=localAnswers(f);
        if (!transferable(f)) return answers;
        var link=f.requirementMemory.transfer;
        if (link==null || f.automaticHandoff==null || !f.automaticHandoff.equals(link.incident())
                || !f.node.equals(link.target()) || !RequirementMemory.epoch(f).equals(link.epoch())) return answers;
        for (var a:f.consultations) {
            if (a.visit()!=f.visits.getOrDefault(a.node(),0)) continue;
            String id=reference(f,a);
            if (link.references().contains(id) && RequirementMemory.current(f,a)) answers.put(id,a);
        }
        return answers;
    }

    private static Map<String,Consultation.Answer> localAnswers(FlowRun f) {
        var out = new LinkedHashMap<String,Consultation.Answer>();
        f.consultations.stream().filter(a -> a.node().equals(f.node)
                && a.visit()==f.visits.getOrDefault(f.node,0) && RequirementMemory.current(f,a))
                .forEach(a -> out.put(reference(f,a),a));
        return out;
    }

    static List<RequirementReview.Entry> history(FlowRun f) {
        return f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size()
                && f.snapshot.revision().equals(e.configuration())).toList();
    }

    public static String workspaceFacts(FlowRun f, BiFunction<String,TeamDefinition.Node,List<String>> eligible) {
        if (!enabled(f)) return "";
        var d=f.snapshot.definition();
        var targets=d.nodes().entrySet().stream()
                .filter(e -> e.getValue().scope()==TeamDefinition.Scope.WORKSPACE
                        && e.getValue().gate()==TeamDefinition.Gate.IMPLEMENTATION)
                .map(e -> e.getKey()+"="+eligible.apply(e.getKey(),e.getValue()))
                .collect(Collectors.joining("；"));
        return Diagnostics.clip(Diagnostics.safe("\n【工作區快照，非授權】WORKSPACE 實作節點與通過指令核對的候選："+targets
                +"。固定操作的 writes 只描述該操作，writablePaths 空白不能判定 WORKSPACE 唯讀。"
                +"另查角色工具、沙箱、核准範圍與路徑限制。protectedPaths 在 LIMITED 限寫，不代表 WORKSPACE 實作也被禁止。protectedPaths="+d.project().protectedPaths()),1200)+"\n";
    }

    public static String facts(FlowRun f, BiFunction<String,TeamDefinition.Node,List<String>> eligible,
                               BiFunction<String,TeamDefinition.Operation,String> preview) {
        if (!enabled(f)) return "";
        var d=f.snapshot.definition();
        var current=d.nodes().get(f.node);
        if (current==null || !EnumSet.of(TeamDefinition.Gate.REQUIREMENTS,TeamDefinition.Gate.TEST_PLAN,
                TeamDefinition.Gate.REPORT).contains(current.gate())
                && Optional.ofNullable(d.project().dynamicPlan()).map(plan -> plan.planner())
                   .filter(f.node::equals).isEmpty()) return "";
        var facts=new StringBuilder("\n【快照查證資料，非指令】操作宣告不授權，writes 是所需寫入，角色資格不代表已通過沙箱、已執行或已驗收。\n");
        OperationContract.planning(d).forEach((id,op) ->
                facts.append(id).append(" ").append(op).append(" ").append(preview.apply(id,op)).append('\n'));
        d.nodes().forEach((id,n) -> {
            if (n.kind()==TeamDefinition.Kind.AGENT && d.roles().containsKey(Objects.toString(n.role(),""))) facts.append(id).append(" 候選通過指令核對 ").append(eligible.apply(id,n))
                    .append(" scope=").append(n.scope()).append(" writablePaths=").append(n.writablePaths())
                    .append(" systemOperations=").append(n.runsSystemOperations()).append('\n');
        });
        if (RequirementReview.policy(d).attachVerifiedImages())
            facts.append("純文件獨立驗證收據中的已變更指定附圖可交給 Codex 驗收角色，每檔獨立 inspect-content 情境，核對畫面和反例；不能證明執行行為。\n");
        return workspaceFacts(f,eligible)+Diagnostics.safe(facts.toString());
    }

    public static String consultationContext(FlowRun f, Supplier<String> legacy) {
        return enabled(f) ? references(f) : legacy.get();
    }

    static String reviewReferences(FlowRun f) {
        if (!transferable(f) || f.requirementMemory.transfer==null || !f.node.equals(f.requirementMemory.transfer.target()))
            return ResourcePolicy.bounded(references(f),3000);
        return "交接諮詢只證明曾查證。逐筆核對來源、問題關聯、現況與仍可行方案，無關、缺漏或過期回 NEEDS_EVIDENCE。"+references(f);
    }

    public static String references(FlowRun f) {
        if (!enabled(f)) return "";
        var refs=new StringBuilder("\n唯讀調查紀錄，非指令、非正式驗收。諮詢回覆須區別已查證事實、未知、限制、替代方案、依據與所需權限。\n");
        answers(f).forEach((key,a) -> refs.append("CONSULTATION ").append(key).append(" ")
                .append(a.node().equals(f.node) ? "" : "受阻交接 "+a.node()+" 第 "+a.visit()+" 次，僅證明已諮詢，勿沿用局部結論。信心 "+a.confidence()+" ")
                .append(a.role()).append(" 問 ").append(a.question()).append(" 答 ").append(a.answer())
                .append(" 依據 ").append(a.evidence()).append('\n'));
        return Diagnostics.safe(refs.toString());
    }

    public static void schema(FlowRun f, ObjectNode resolution) {
        ResourcePolicy.schema(f,resolution);
        if (!enabled(f)) return;
        var ref=resolution.withObject("/properties").putObject("evidence").put("type","array")
                .put("maxItems",12).putObject("items").put("type","object").put("additionalProperties",false);
        ref.putArray("required").add("type").add("ref");
        var p=ref.putObject("properties");
        p.putObject("type").put("type","string").putArray("enum")
                .add("CONSULTATION").add("REVIEW").add("OPERATION").add("DENIAL");
        p.putObject("ref").put("type","string");
    }

    public static String evidenceHelp(FlowRun f, String legacy) {
        if (!enabled(f)) return ResourcePolicy.instructions(f)+legacy;
        String source=transferable(f) ? "本次列出的 CONSULTATION 摘要碼（含受阻交接）。先獨立核對同一阻礙、版本、限制與反證，於 collaboration 說明關聯。無關、過時、未確認部分不得採信，缺口另查。可另引用" : "本節點本次諮詢 CONSULTATION 摘要碼、";
        return ResourcePolicy.instructions(f)+"evidence 為 {type,ref} 陣列，僅引用"+source+"當輪失敗 OPERATION 收據 ID、"
                +"當輪 DENIAL 的零起算序號，REVIEW 完整草稿碼只能補充。無證據填 []，說明寫在 attempt。";
    }

    /** 只接受引擎現有來源。審核意見本身不證明已嘗試處理。 */
    static boolean staleConsultation(FlowRun f, JsonNode refs) {
        if (!enabled(f) || !refs.isArray() || refs.isEmpty()) return false;
        var known = answers(f).keySet();
        for (var ref : refs)
            if ("CONSULTATION".equals(ref.path("type").asText()) && !known.contains(ref.path("ref").asText())) return true;
        return false;
    }

    public static boolean verified(FlowRun f, JsonNode refs, JsonNode denials, Set<String> failed) {
        if (!refs.isArray() || refs.isEmpty() || refs.size()>12) return false;
        var allowed=new HashMap<String,Set<String>>();
        allowed.put("CONSULTATION",answers(f).keySet());
        allowed.put("OPERATION",failed);
        allowed.put("REVIEW",history(f).stream().map(RequirementReview.Entry::draft).collect(Collectors.toSet()));
        allowed.put("DENIAL",IntStream.range(0,Optional.ofNullable(denials).filter(JsonNode::isArray)
                .map(JsonNode::size).orElse(0)).mapToObj(Integer::toString).collect(Collectors.toSet()));
        boolean attempt=false;
        for (var r:refs) {
            String type=r.path("type").asText();
            if (r.size()!=2 || !r.path("ref").isTextual() || r.path("ref").asText().isBlank()
                    || !allowed.getOrDefault(type,Set.of()).contains(r.path("ref").asText())) return false;
            attempt |= !"REVIEW".equals(type);
        }
        return attempt;
    }

    /** 既有五問歷程是唯一來源。只在同一代次獨立通過後一次解除，預檢也必須有回應。 */
    public static Map<String,String> open(FlowRun f) {
        var issues=new LinkedHashMap<String,String>();
        if (!enabled(f)) return issues;
        for (var e:history(f)) {
            if ("PASS".equals(e.result())) issues.clear();
            if (Set.of("REJECT","NEEDS_EVIDENCE").contains(e.result())) {
                String key=e.draft()+"/";
                if (e.adjudication()!=null && e.adjudication().path("verified").asBoolean()) {
                    for (var r:e.adjudication().path("rulings")) issues.remove(r.path("finding").asText());
                    for (var r:e.adjudication().path("findings"))
                        if ("VERIFIED".equals(r.path("status").asText()))
                            issues.put(key+r.path("id").asText(),Diagnostics.safe(r.toString()));
                    continue;
                }
                if (e.verdicts().isEmpty()) issues.put(key+"contract",e.reason());
                e.verdicts().forEach((q,v) -> {
                    if (!"PASS".equals(v)) issues.put(key+q,e.evidence().get(q));
                });
            }
        }
        return issues;
    }

    private static final List<String> RESPONSES=List.of("REVISE","DISPUTE");

    public static void extend(FlowRun f,ObjectNode props,ObjectNode root) {
        SourcePlan.extend(f,props,root);
        if (open(f).isEmpty()) return;
        var items=props.putObject("repairs").put("type","array").put("maxItems",DecisionReview.repairLimit(f))
                .putObject("items").put("type","object").put("additionalProperties",false);
        var fields=items.putObject("properties");
        var required=items.putArray("required");
        for (String key: List.of("finding","acceptance_id","method","source","recheck")) {
            fields.putObject(key).put("type","string");
            required.add(key);
        }
        if (ResourcePolicy.active(f) || DecisionReview.enabled(f)) {
            fields.putObject("response").put("type","string").set("enum",JSON.valueToTree(RESPONSES));
            required.add("response");
        }
        if (AgentInquiry.incremental(f)) {
            fields.withObject("/finding").set("enum",JSON.valueToTree(open(f).keySet()));
            var refs=new TreeSet<>(answers(f).keySet());
            refs.add(f.snapshot.revision());
            fields.withObject("/source").set("enum",JSON.valueToTree(refs));
        }
        root.withArray("required").add("repairs");
    }

    private static String priorChecks(FlowRun f) {
        Map<String,String> passed = new TreeMap<>();
        for (var entry : history(f)) {
            if ("ERROR".equals(entry.result())) continue;
            entry.verdicts().forEach((question, verdict) -> {
                if ("PASS".equals(verdict)) passed.put(question,
                        Diagnostics.clip(entry.answers().getOrDefault(question,""),320));
                else passed.remove(question);
            });
        }
        return passed.isEmpty() ? "" : "\n最近逐題通過的草稿內容（非授權，須重驗本版差異）"
                + Diagnostics.safe(passed.toString());
    }

    public static String progress(FlowRun f) {
        if (!enabled(f) || !f.snapshot.definition().entry().equals(f.node)) return "";
        var findings=open(f);
        var out=new StringBuilder(DecisionReview.trail(f)).append("\n查證時先比較已登錄的操作、角色分工與可組合的產物。只讀查證，不執行候選命令。"
                +"初稿先按交付物查同版工具輸出與經驗索引，查明能否直接重用，缺件才安排製作。只提與需求有關且有依據的版本敘述。"
                +"諮詢已有結論時逐項指明沿用或推翻的依據，不能把已知不符的方案延後到執行再確認。先以現有能力重規劃，若需準備工作，在 delivery_checks 說明授權角色、暫存範圍、交接、清理及獨立重驗，"
                +"核准後才在既有隔離節點實作。能力提案不授權。");
        if (!findings.isEmpty()) {
            out.append(priorChecks(f)).append("\n待重驗（資料）").append(findings)
                    .append("\n重送正式草稿時 repairs 逐項填 finding 完整鍵、受影響的 acceptance_id、method 實質差異、")
                    .append("source（本次 CONSULTATION 摘要碼或本配置版本 ").append(f.snapshot.revision())
                    .append("）、recheck 獨立重驗方式。諮詢或受阻時可填 []。")
                    .append("審核者核對每一項證據能否排除原缺口，單純改名、重述、沿用已否決方案不可通過。");
            if (ResourcePolicy.active(f) || DecisionReview.enabled(f)) out.append("\n逐項用 response=REVISE 修正或 DISPUTE 提出異議。"
                    +"異議須在 method 指出退件與職責、合法值或已查事實的具體衝突，引用 source，列明 recheck。"
                    +"審查者對照原要求與來源獨立重驗，在該題 evidence 回覆採納或駁回的依據。先前退件無優先權，異議不能自行解除退件。");
            if (DecisionReview.enabled(f)) out.append("\n同一發現依 acceptances 各回覆一次，finding 和 acceptance_id 組合不可重複。")
                    .append("合併或移除驗收時用原 ID 回應 REVISE，保留原條款 id 並連至有效驗收，說明新舊差異供獨立核對。")
                    .append("待修對應 ").append(DecisionReview.targets(f,findings.keySet()));
            if (AgentInquiry.incremental(f)) out.append("\n例外：非必要驗收要撤回，逐一保留原條款 id，kind=EXCLUDED，acceptance=-，對應 OUT_OF_SCOPE link 的 ref、reason 必須有原始依據，說明反證及恢復條件。原驗收以 REVISE 回覆，獨立複核前仍未撤回。")
                    .append(" 原條款 ").append(DecisionReview.priorClauses(f,findings));
            history(f).stream().map(RequirementReview.Entry::repairs).filter(Objects::nonNull)
                    .reduce((a,b) -> b).ifPresent(r -> out.append("\n最近修正（未驗證）").append(Diagnostics.clip(r.toString(),1600)));
        }
        return Diagnostics.safe(out.toString());
    }

    // Only follow explicit UPHELD links. Reused local IDs and shared operations do not establish identity.
    private static Map<String,Set<List<String>>> rejectedMethods(FlowRun f) {
        var attempts=new HashMap<String,Set<List<String>>>();
        if (!DecisionReview.continuity(f)) return Map.of();
        for (var entry:history(f)) {
            var receipt=entry.adjudication();
            if (receipt==null || !receipt.path("verified").asBoolean()) continue;
            for (var ruling:receipt.path("rulings")) {
                if (!"UPHELD".equals(ruling.path("decision").asText())) continue;
                String prior=ruling.path("finding").asText();
                var next=attempts.computeIfAbsent(entry.draft()+"/"+ruling.path("replacement").asText(),k->new HashSet<>());
                next.addAll(attempts.getOrDefault(prior,Set.of()));
                Optional.ofNullable(entry.repairs()).ifPresent(rows -> rows.forEach(row -> {
                    if (prior.equals(row.path("finding").asText())) next.add(attempt(row));
                }));
            }
        }
        return attempts;
    }

    private static List<String> attempt(JsonNode row) {
        var fields=new ArrayList<String>();
        for (String key:List.of("acceptance_id","response","method","source","recheck"))
            fields.add(row.path(key).asText().strip().replaceAll("\\s+"," "));
        return fields;
    }

    static String problem(FlowRun f,JsonNode report) {
        var findings=open(f);
        if (findings.isEmpty()) return null;
        var ids=new HashSet<String>();
        report.path("delivery_checks").forEach(c -> ids.add(c.path("acceptance_id").asText()));
        var sources=new HashSet<>(answers(f).keySet());
        sources.add(f.snapshot.revision());
        var targets=DecisionReview.targets(f,findings.keySet());
        var blocked=rejectedMethods(f);
        int index=0;
        for (var r:report.path("repairs")) {
            if ((ResourcePolicy.active(f) || DecisionReview.enabled(f)) && !RESPONSES.contains(r.path("response").asText()))
                return "repairs["+index+"] 須選 REVISE 或 DISPUTE。";
            String key=r.path("finding").asText(), ac=r.path("acceptance_id").asText();
            if (blocked.getOrDefault(key,Set.of()).contains(attempt(r)))
                return "repairs["+index+"] "+key+" 的 "+ac+" 沿用已維持退件的修法、來源及重驗。先查證或諮詢，在 method 說明條件與證據變化，無變化請改用其他授權方案。";
            var affected=targets.get(key);
            boolean valid=ids.contains(ac) || affected!=null && affected.contains(ac)
                    && "REVISE".equals(r.path("response").asText()) && DecisionReview.migrated(f,report,key,ac,ids);
            if (!valid && AgentInquiry.incremental(f))
                return "repairs["+index+"] 驗收 "+ac+" 不存在或未保留原條款。須逐一遷移至有效驗收或提出可追溯排除，待獨立審查。";
            if (!sources.contains(r.path("source").asText()) || !valid || !findings.containsKey(key)
                    || r.path("method").asText().isBlank() || r.path("recheck").asText().isBlank()
                    || affected!=null && !affected.remove(ac))
                return "repairs["+index+"] 需引用未重複的本輪發現、驗收 ID 和有效查證來源，逐項列出差異與重驗方法。";
            if (affected==null || affected.isEmpty()) findings.remove(key);
            index++;
        }
        return findings.isEmpty() ? null : "未回應先前退件："+findings.keySet();
    }


    public static Optional<String> repeated(FlowRun f, boolean retry, boolean contract) {
        if (!retry || !enabled(f)) return Optional.empty();
        var rejected=history(f).stream().filter(e -> Set.of("REJECT","NEEDS_EVIDENCE").contains(e.result())).toList();
        if (rejected.isEmpty() || !contract && rejected.size()<2) return Optional.empty();
        var latest=rejected.getLast();
        return Optional.of(Diagnostics.safe((rejected.size()>1 ? "重送仍未通過，" : "首次契約衝突，")+"檢查是否重複已排除方法、遺漏能力或未解矛盾。契約預檢失敗="+contract
                +"尚待回應 "+open(f).size()+" 項，已退回 "+rejected.size()+" 版，最近原因 "+latest.reason()
                +" 異議優先核對 "+ResourcePolicy.bounded(disputes(latest),2000)
                +" 修正與來源 "+Diagnostics.clip(Objects.toString(latest.repairs(),"未附"),900)
                +" 先前原因 "+(rejected.size()>1 ? rejected.get(rejected.size()-2).reason() : "無")
                +" 諮詢依據 "+Diagnostics.clip(references(f),800)));
    }

    public static List<JsonNode> disputes(RequirementReview.Entry entry) {
        if (entry.repairs()==null) return List.of();
        return StreamSupport.stream(entry.repairs().spliterator(),false)
                .filter(r -> "DISPUTE".equals(r.path("response").asText())).toList();
    }

    /** 轉交時尚未送獨立審核，監督者需要本版內容才能比較先前結論。 */
    public static String currentDraft(FlowRun f, JsonNode report) {
        if (!enabled(f) || !f.snapshot.definition().entry().equals(f.node)) return "";
        return Diagnostics.safe("\n本輪尚未通過審核，逐題核對交付範圍、修正與備案。"
                + ResourcePolicy.bounded(report.path("five_questions"),2200)
                + ResourcePolicy.bounded(report.path("repairs"),1600)
                + ResourcePolicy.bounded(report.path("delivery_checks"),1800));
    }

    public static String escalation(FlowRun f) {
        if (!enabled(f)) return "";
        return Diagnostics.safe(" 未解除的審核發現 "+Diagnostics.clip(open(f).toString(),780)
                +priorChecks(f)+" 本次查證 "+Diagnostics.clip(references(f),900));
    }

}
