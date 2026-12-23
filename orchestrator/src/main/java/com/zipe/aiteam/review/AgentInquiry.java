package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** A role-neutral evidence contract. All authorization and execution stay with existing gates. */
public final class AgentInquiry {
    private AgentInquiry() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String ASSET="agent-inquiry.txt";
    private static final String PREFIX="inquiry/";
    private static final List<String> KINDS=List.of("OUTCOME","CONSTRAINT","GATE","STRATEGY","VERIFICATION","ASSUMPTION");
    private static final List<String> RESOLUTIONS=List.of("ADOPT","CORRECT","REPLAN");
    private static final List<String> TEXT=List.of("claim","basis","assumptions","counter","capability","alternative","impact","recheck","method","peer","question");

    private static final String PURPOSE="task-purpose.txt";
    private static final List<String> PURPOSE_FIELDS=List.of("project","outcome","scope","sources","challenge");

    public record Policy(boolean enabled,String pool,Map<String,String> methods,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                         boolean purposeReview) {
        public Policy(boolean enabled,String pool,Map<String,String> methods) {
            this(enabled,pool,methods,false);
        }
        public Policy {
            methods=methods==null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(methods));
            if (pool!=null && !id(pool) || methods.size()>12 || methods.entrySet().stream()
                    .anyMatch(e->!id(e.getKey()) || e.getValue()==null || e.getValue().isBlank() || e.getValue().length()>240))
                throw new IllegalArgumentException("inquiry 共用範圍與方法代碼限 1–48 英數、底線、連字號，最多 12 筆，各 240 字");
        }
        private static boolean id(String value) { return value.matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,47}"); }
    }

    public static Policy policy(TeamDefinition team) {
        return Optional.ofNullable(team).map(TeamDefinition::collaboration).map(Collaboration::inquiry)
                .filter(Policy::enabled).orElse(null);
    }

    public static void pin(TeamDefinition d,Map<String,String> assets) throws IOException {
        if (policy(d)==null) return;
        if (policy(d).purposeReview()) {
            assets.put("revision-contract","2");
            assets.put("review-continuity","1");
            assets.put("link-choices","1");
        }
        if (d.version()<2) throw new IllegalArgumentException("inquiry 需要 v2 團隊");
        for (String asset:policy(d).purposeReview() ? List.of(ASSET,PURPOSE,DraftRevision.ASSET) : List.of(ASSET))
        try (var stream=AgentInquiry.class.getResourceAsStream("/"+asset)) {
            assets.put(asset,new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8));
        }
    }

    public static boolean enabled(FlowRun f) {
        return f!=null && f.snapshot!=null && policy(f.snapshot.definition())!=null;
    }
    private static boolean stage(FlowRun f) { return enabled(f) && !f.dialogue && f.pinReview==null; }

    public static boolean scoped(FlowRun f) {
        return enabled(f) && policy(f.snapshot.definition()).purposeReview();
    }

    static boolean incremental(FlowRun f) {
        return DraftRevision.enabled(f) && "2".equals(f.snapshot.assets().get("revision-contract"));
    }

    private static boolean definesPurpose(FlowRun f) {
        if (!stage(f) || !scoped(f)) return false;
        var d=f.snapshot.definition();
        var n=d.nodes().get(f.node);
        return n!=null && (n.gate()==Gate.REQUIREMENTS || Objects.equals(f.node,d.entry())
                || purpose(f).isMissingNode());
    }

    private static JsonNode purpose(FlowRun f) {
        var baseline=Traceability.baseline(f);
        if (baseline!=null && baseline.at("/inquiry/purpose").isObject()) return baseline.at("/inquiry/purpose");
        return f.receipts.values().stream().map(r->r.at("/inquiry/purpose")).filter(JsonNode::isObject)
                .findFirst().orElse(MissingNode.getInstance());
    }

    public static String rules(FlowRun f) {
        if (!enabled(f)) return "";
        return "\n"+Objects.requireNonNull(f.snapshot.assets().get(ASSET),"缺少快照查證規則")+"\n"
                +(scoped(f) ? Objects.requireNonNull(f.snapshot.assets().get(PURPOSE),"缺少任務理解規則")+"\n" : "")
                +(DraftRevision.enabled(f) ? f.snapshot.assets().get(DraftRevision.ASSET)+"\n" : "");
    }

    private static void strings(ObjectNode item,List<String> keys) {
        for (String key:keys) {
            item.withArray("required").add(key);
            item.withObject("/properties").putObject(key).put("type","string").put("minLength",1).put("maxLength",700);
        }
    }

    public static String schema(FlowRun f,String raw) throws IOException {
        if (!stage(f)) return raw;
        ObjectNode root=(ObjectNode)JSON.readTree(raw);
        if (root.path("properties").has("inquiry")) throw new IllegalArgumentException("inquiry 欄位已使用");
        root.withArray("required").add("inquiry");
        var q=root.withObject("/properties").putObject("inquiry").put("type","object").put("additionalProperties",false);
        if (definesPurpose(f)) {
            q.withArray("required").add("purpose");
            var info=q.withObject("/properties").putObject("purpose").put("type","object").put("additionalProperties",false);
            strings(info,PURPOSE_FIELDS);
        } else if (scoped(f)) {
            strings(q,List.of("purposeRevision"));
            q.withObject("/properties/purposeRevision").putArray("enum").add(hash(purpose(f)));
        }
        strings(q,TEXT);
        strings(q,List.of("kind","decision"));
        q.withObject("/properties/kind").set("enum",JSON.valueToTree(KINDS));
        q.withObject("/properties/decision").putArray("enum").add("SUBMIT").add("CHALLENGE");
        q.withArray("required").add("sources");
        q.withObject("/properties").putObject("sources").put("type","array").put("minItems",1).put("maxItems",32)
                .putObject("items").put("type","string");
        if (DraftRevision.enabled(f))
            q.withObject("/properties/sources/items").set("enum",JSON.valueToTree(sources(f).keySet()));
        SourcePlan.record(q,"coverage","locator","condition","target","reason");
        q.withObject("/properties/coverage").put("minItems",1).put("maxItems",64);
        SourcePlan.record(q,"resolutions","ref","decision","proof","recheck").withObject("/decision")
                .set("enum",JSON.valueToTree(RESOLUTIONS));
        if (DraftRevision.enabled(f)) {
            var refs=answers(f).keySet();
            q.withObject("/properties/resolutions").put("maxItems",refs.size());
            if (!refs.isEmpty()) q.withObject("/properties/resolutions/items/properties/ref")
                    .set("enum",JSON.valueToTree(refs));
        }
        return root.toString();
    }

    static void inventorySchema(FlowRun f,ObjectNode root) {
        if (!stage(f)) return;
        SourcePlan.record(root,"inventory","locator","condition","target","reason","status","finding")
                .withObject("/status").putArray("enum").add("COVERED").add("MISSING").add("EXCLUDED");
        if (scoped(f)) root.withArray("/properties/inventory/items/properties/status/enum").add("PENDING");
        root.withObject("/properties/inventory").put("minItems",1).put("maxItems",96);
    }

    static void inventory(FlowRun f,JsonNode report,JsonNode reply,Set<String> confirmed,ObjectNode receipt) {
        if (!stage(f)) return;
        var rows=reply.path("inventory");
        var ac=DecisionReview.owners(report).keySet();
        var uncertain=new HashSet<String>();
        if (scoped(f)) for (var finding:reply.path("findings"))
            if ("UNCERTAIN".equals(finding.path("status").asText())) uncertain.add(finding.path("id").asText());
        var uncovered=new TreeSet<>(ac);
        if (!rows.isArray() || rows.isEmpty() || rows.size()>96)
            throw new DecisionReview.Inconclusive("缺少獨立來源清單");
        receipt.set("inventory",rows.deepCopy());
        for (var row:rows) {
            String target=row.path("target").asText(),finding=row.path("finding").asText();
            boolean valid=switch(row.path("status").asText()) {
                case "COVERED" -> ac.contains(target) && finding.equals("-");
                case "EXCLUDED" -> target.equals("-") && finding.equals("-");
                case "PENDING" -> uncertain.contains(finding) && (target.equals("-") || ac.contains(target));
                case "MISSING" -> confirmed.contains(finding) && (target.equals("-") || ac.contains(target));
                default -> false;
            };
            if (valid) uncovered.remove(target);
            if (!valid || !filled(row,"locator","condition","reason"))
                throw new DecisionReview.Inconclusive("獨立來源清單須對應驗收、已確認缺口或附理由的排除項");
        }
        if (confirmed.isEmpty() && !uncovered.isEmpty())
            throw new DecisionReview.Inconclusive("獨立來源未涵蓋驗收 "+uncovered);
    }

    private static String hash(Object value) { return Traceability.digest(JSON.valueToTree(value)); }
    private static Map<String,Consultation.Answer> answers(FlowRun f) {
        var out=new LinkedHashMap<String,Consultation.Answer>();
        for (var a:f.consultations)
            if (Objects.equals(f.node,a.node()) && a.visit()==f.visits.getOrDefault(f.node,0)
                    && a.why().startsWith(PREFIX))
                out.put("peer/"+hash(List.of(f.snapshot.revision(),f.baselineHistory.size(),a)),a);
        return out;
    }

    private static Map<String,String> sources(FlowRun f) {
        var out=new LinkedHashMap<String,String>();
        out.put("goal","原始需求及有效補充");
        out.put("config/"+f.snapshot.revision(),"本版角色、授權及工程規則");
        if (f.baselineRevision!=null) out.put("baseline/"+f.baselineRevision,"需求基準");
        f.receipts.forEach((node,receipt)->out.put("report/"+node+"/"+hash(receipt),"歷次回報，需核對版本"));
        answers(f).forEach((key,a)->out.put(key,a.role()+" "+a.confidence()+" "+Diagnostics.clip(a.evidence(),180)));
        return out;
    }

    /** Compare opaque evidence IDs and revisions, including additions and removals. */
    public static Set<String> changed(Map<String,String> before,Map<String,String> after) {
        var out=new TreeSet<>(before.keySet());
        out.addAll(after.keySet());
        out.removeIf(k->Objects.equals(before.get(k),after.get(k)));
        return out;
    }

    private static Map<String,String> versions(Iterable<JsonNode> keys) {
        var out=new TreeMap<String,String>();
        for (var value:keys) {
            String key=value.asText();
            int pos=key.lastIndexOf('/');
            if (pos>0 && !key.startsWith("peer/")) out.put(key.substring(0,pos),key.substring(pos+1));
        }
        return out;
    }

    /** Additional citations may bind results outside the configured predecessor list. */
    public static boolean reusable(FlowRun f,JsonNode report) {
        if (!stage(f)) return true;
        if (scoped(f) && !matchesPurpose(f,report.path("inquiry"))) return false;
        var citations=report.at("/inquiry/sources");
        if (!citations.isArray() || citations.isEmpty() || !"SUBMIT".equals(report.at("/inquiry/decision").asText())) return false;
        var available=sources(f);
        for (var ref:citations)
            if (!available.containsKey(ref.asText())) return false;
        return true;
    }

    /** 放在本次凍結輸入的開頭，與其他角色的能力目錄隔開。 */
    public static String brief(FlowRun f,String role,com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest req) {
        if (!f.evidenceRecovery) return "";
        return brief(f,role,req,f.snapshot.definition().roles().get(role).runtime());
    }
    public static String brief(FlowRun f,String role,com.zipe.aiteam.runtime.AgentRuntime.RuntimeRequest req,String runtime) {
        if (!f.evidenceRecovery) return "";
        var tools=req.allowedTools();
        var policy=req.sandboxPolicy();
        boolean filesOnly="claude-code".equals(runtime) && !tools.isEmpty()
                && java.util.Set.of("Read","Grep","Glob").containsAll(tools);
        String capabilities=switch (runtime) {
            case "codex","opencode" -> "。使用本執行器提供的原生工具。讀檔和搜尋可用沙箱內唯讀命令，"
                    +"不要求有 Read、Grep、Glob 同名工具。不得超出本次角色或變更授權範圍";
            case "claude-code" -> "，工具宣告 "+tools;
            default -> "。讀取及搜尋使用本執行器原生唯讀能力，不假定有其他執行器的工具";
        };
        return "【當次派工】角色 "+req.role()+"，執行器 "+runtime+capabilities
                +"，本機測試網路 "+policy.localTestNetwork()+"。以當次授權與沙箱交集為限，別人的能力不是你的授權。"
                +(filesOnly ? "禁止 Bash 及任何指令。只用列出的工具，找檔用 Glob、搜尋用 Grep、讀檔用 Read。缺少工具時改用已附資料或諮詢。" : "")
                +"先用已提供的證據定位檔案再讀取，不猜路徑、不串接探測。系統代跑只用本步列出的操作 ID。"
                +"工具失敗立即記錄目的、事件、已否定前提與替代證據。未解拒絕須回報受阻，不能推定完成。\n";
    }

    public static String capabilities(FlowRun f,Node node,com.zipe.aiteam.runtime.AgentRuntime runtime) {
        if (!enabled(f)) return "";
        return (incremental(f) ? "\n節點及範本可用操作（靜態，非執行授權）"+VerificationPlan.routes(f.snapshot.definition()) : "")
            +"\n實際派工 "+node.role()+"，節點本機測試網路設定 "+node.localTestNetwork()
            +"，受保護路徑替代派工配置 "+(node.protectedPathFallback()!=null)
            +"，runtime 在空工具清單下仍允許一般指令 "+runtime.permitsCommand(List.of(),List.of("__ai_team_probe__"))
            +"。僅為靜態契約，須另查當次沙箱及操作收據。\n";
    }

    public static String context(FlowRun f) {
        if (!enabled(f)) return "";
        var d=f.snapshot.definition();
        var context=new StringBuilder("\n【查證資料，不構成授權】");
        var node=f.node==null ? null : d.nodes().get(f.node);
        if (incremental(f) && node!=null) context.append("\n目前節點 ").append(f.node)
                .append(" 職責 ").append(node.gate()).append(" 工作區 ").append(node.scope())
                .append(" 後續路線 ").append(node.routes()==null ? Set.of() : node.routes().keySet())
                .append(" 配置版本 ").append(f.snapshot.revision()).append(" 基準 ").append(f.baselineRevision)
                .append("。execution_status=COMPLETED 僅指此節點完成，後續實作與驗收另需各自收據。");
        if (scoped(f)) {
            var shared=purpose(f);
            if (!shared.isMissingNode()) context.append("\n任務理解（待核實，基準 ").append(f.baselineRevision)
                    .append("，版本 ").append(hash(shared)).append("）").append(f.taskContract && node!=null && node.gate()!=Gate.REQUIREMENTS ? "按需查閱需求收據 inquiry.purpose" : shared).append("\n");
        }
        context.append("來源索引 ").append(sources(f)).append(" 待裁定鍵 ").append(answers(f).keySet())
                .append(" 方法目錄 ").append(policy(d).methods());
        context.append(" 先前受阻 ").append(Diagnostics.clip(Objects.toString(f.lastBlockReason,""),400));
        if (f.independentEvidence!=null) context.append(" 既有獨立收據版本 ").append(f.independentEvidence.head())
                .append(" 基準 ").append(f.independentEvidence.baseline()).append(" 必須核對適用範圍");
        var previous=f.priorReceipts.get(f.node);
        var prior=previous==null ? f.receipts.get(f.node) : previous.path("report");
        if (prior!=null) context.append(" 上版查證 ").append(Diagnostics.clip(prior.path("inquiry").toString(),1200));
        var current=versions(JSON.valueToTree(sources(f).keySet()));
        var reports=new TreeMap<>(f.receipts);
        if (prior!=null && f.node!=null) reports.put(f.node,prior);
        reports.forEach((id,row)->{
            var refs=versions(row.at("/inquiry/sources"));
            var stale=changed(refs,current);
            stale.retainAll(refs.keySet());
            if (!stale.isEmpty()) context.append(" 需重驗 ").append(id).append(" 變更來源 ").append(stale);
        });
        if (node!=null && node.role()!=null) {
            context.append(" 本節點範圍 ").append(node.scope()).append(" 固定操作由系統代跑 ").append(node.runsSystemOperations());
            for (var role:AgentDispatch.roles(node)) {
                var r=d.roles().get(role);
                if (r!=null) context.append(" ").append(role).append(" runtime=").append(r.runtime());
            }
        }
        if (node!=null && node.gate()==Gate.REQUIREMENTS && DecisionReview.enabled(f)) {
            var pending=DecisionReview.pending(f,"");
            pending.forEach((id,row)->{
                if (id.startsWith("RECHECK/")) context.append("\n審核方保留的待查事項，請主動補查或撤回無據備案，不列為退件修正 ")
                    .append(id).append(" ").append(Diagnostics.clip(row,1050));
            });
        }
        return Diagnostics.safe(context.toString())+"\n";
    }

    private static boolean filled(JsonNode row,String... fields) {
        return Arrays.stream(fields).allMatch(k->row.path(k).isTextual() && !row.path(k).asText().isBlank());
    }

    private static boolean matchesPurpose(FlowRun f,JsonNode q) {
        var current=purpose(f);
        return current.isObject() && (current.equals(q.path("purpose"))
                || hash(current).equals(q.path("purposeRevision").asText()));
    }

    public static String problem(FlowRun f,JsonNode report) {
        if (!stage(f)) return null;
        if (SourcePlan.choicesEnabled(f) && report.has("linkCorrection"))
            return Diagnostics.clip(report.path("linkCorrection").asText(),240);
        if (ProjectUnderstanding.enabled(f) && report.has("q0Correction"))
            return "Q0 "+Diagnostics.clip(report.path("q0Correction").asText(),160)+"，重查專案原文並補正來源";
        var q=report.path("inquiry");
        if (!q.isObject() || !KINDS.contains(q.path("kind").asText()) || !filled(q,TEXT.toArray(String[]::new))
                || !Set.of("SUBMIT","CHALLENGE").contains(q.path("decision").asText()))
            return "缺少查證、反例、能力或影響資料";
        if (definesPurpose(f) && !filled(q.path("purpose"),PURPOSE_FIELDS.toArray(String[]::new)))
            return "請附專案目的、交付、範圍、來源用途及反證";
        if (scoped(f) && !definesPurpose(f) && !hash(purpose(f)).equals(q.path("purposeRevision").asText()))
            return "任務理解版本已變更，請依本版重新查證";
        var method=q.path("method").asText();
        if (!"-".equals(method) && !policy(f.snapshot.definition()).methods().containsKey(method))
            return "方法代碼未配置";
        var keys=sources(f).keySet();
        var used=new HashSet<String>();
        if (!q.path("sources").isArray() || q.path("sources").isEmpty() || q.path("sources").size()>32)
            return "需引用本版來源索引";
        for (var s:q.path("sources"))
            if (!s.isTextual() || !keys.contains(s.asText()) || !used.add(s.asText())) return "來源失效或重複，請重新核對";
        if (!q.path("coverage").isArray() || q.path("coverage").isEmpty() || q.path("coverage").size()>64)
            return "需從來源逐項核對重要條件";
        for (var c:q.path("coverage"))
            if (!filled(c,"locator","condition","target","reason")) return "來源位置、條件、影響目標或理由缺漏";
        if ("CHALLENGE".equals(q.path("decision").asText())) {
            if ("-".equals(q.path("peer").asText()) || "-".equals(q.path("question").asText()))
                return "異議需指定合法同事及具體問題";
            return null;
        }
        var pending=answers(f);
        if (!q.path("resolutions").isArray()) return "缺少異議裁定清單";
        for (var r:q.path("resolutions")) {
            var a=pending.remove(r.path("ref").asText());
            if (a==null || !used.contains(r.path("ref").asText()) || !filled(r,"proof","recheck") || !RESOLUTIONS.contains(r.path("decision").asText()))
                return "inquiry.resolutions 只能填同次到訪的 peer 回覆且列入 sources；無待裁定鍵時填空陣列。五問退件填 repairs。不可重複，附獨立查核及重驗";
            if ("ADOPT".equals(r.path("decision").asText()) && (a.evidence().isBlank()
                    || !Set.of("HIGH","MEDIUM").contains(a.confidence())))
                return "低信心或缺證回覆不得直接採納，補查或重規劃";
        }
        return pending.isEmpty() ? null : "需回應未處理異議 "+pending.keySet();
    }

    public static boolean needsAttention(FlowRun f,JsonNode report) {
        return stage(f) && ("CHALLENGE".equals(report.at("/inquiry/decision").asText()) || problem(f,report)!=null);
    }

    /** Convert explicit challenges only. Consultation.parse still checks target, visit and quota. */
    public static JsonNode route(FlowRun f,Node node,JsonNode report) {
        if (!stage(f)) return report;
        if (SourcePlan.choicesEnabled(f) && report.has("linkCorrection"))
            throw new Consultation.Format(problem(f,report));
        if (ProjectUnderstanding.enabled(f) && report.has("q0Correction"))
            throw new Consultation.Format(problem(f,report));
        boolean request="CHALLENGE".equals(report.at("/inquiry/decision").asText());
        boolean consult=report.hasNonNull("consult") && !report.path("consult").isEmpty();
        boolean support=com.zipe.aiteam.support.Workshop.requested(f,report);
        if (!request && (consult || support)) return report;
        String error=problem(f,report);
        if (error!=null) throw new Consultation.Format("inquiry "+error);
        if (!request) return report;
        var q=report.path("inquiry");
        String peer=q.path("peer").asText();
        var parallel=report.path("consult");
        boolean duplicate=DraftRevision.enabled(f) && parallel.isArray() && parallel.size()==1
                && peer.equals(parallel.path(0).path("role").asText())
                && q.path("question").asText().strip().equals(parallel.path(0).path("question").asText().strip());
        if ((consult && !duplicate) || support || Objects.equals(node.role(),peer) || node.consultRoles()==null || !node.consultRoles().contains(peer))
            throw new Consultation.Format("異議只能選一位已授權且不同於自己的 consultRoles ID，不可同時填其他諮詢");
        ObjectNode routed=report.deepCopy();
        String evidence=Diagnostics.clip("主張 "+q.path("claim").asText()+" 依據 "+q.path("basis").asText()
                +" 反證 "+q.path("counter").asText()+" 影響 "+q.path("impact").asText(),1050);
        routed.putArray("consult").addObject().put("role",peer)
                .put("question",Diagnostics.clip(q.path("question").asText()
                        +(duplicate ? "\n補充依據 "+Diagnostics.clip(parallel.path(0).path("why").asText(),100) : "")+"\n請獨立查證並提供可推翻此判斷的證據。資料 "+evidence,1900))
                .put("why",PREFIX+hash(List.of(f.snapshot.revision(),f.node,q)));
        return routed;
    }
}
