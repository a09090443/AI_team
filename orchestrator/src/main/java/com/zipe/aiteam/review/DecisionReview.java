package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import java.util.*;
import java.util.function.BiFunction;

/** Planning evidence never grants permissions or constitutes execution. */
public final class DecisionReview {
    private DecisionReview() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final List<String> KINDS=List.of("REQUIREMENT","CONSTRAINT","STRATEGY","ASSUMPTION","EXCLUDED");
    private static final String[] CLAUSE={"id","link","locator","kind","condition","expected","counterexample","verification","fallback","acceptance"};

    public static boolean enabled(FlowRun f) {
        return SourcePlan.enabled(f) && ProjectKnowledge.policy(f)!=null && ProjectKnowledge.policy(f).decisionReview();
    }

    static void extend(FlowRun f,ObjectNode plan) {
        if (!enabled(f)) return;
        var fields=SourcePlan.record(plan,"clauses",CLAUSE);
        fields.withObject("/kind").set("enum",JSON.valueToTree(KINDS));
    }

    static String instructions(FlowRun f) {
        if (!enabled(f)) return "";
        return """
                source_plan.clauses 先逐條對照原文再寫驗收，短句填寫。id 唯一，link 填 links.id，locator 填原文位置。
                kind 區分 REQUIREMENT、CONSTRAINT、STRATEGY、ASSUMPTION，選用未採或排除的 link 用 EXCLUDED 並寫排除理由，acceptance 填 -。
                其餘每列 acceptance 填一個所屬需求的 acceptance_items.id，覆蓋所有驗收。可多列對同一項。
                condition、expected、counterexample 明列觸發條件、預期及所有負例結果，無反例須說明。不可縮小錯誤情境。
                verification、fallback 寫可觀察行為、入口、權限與替代驗法，區分建置、行為、整合及部署。方法不是必要需求。
                查專案強制檢查清單及影響，不預設全改。未執行只記計畫。正式送審前逐條反查，缺項先補。
                """;
    }

    private static boolean filled(JsonNode row,String... fields) {
        return Arrays.stream(fields).allMatch(k -> row.path(k).isTextual() && !row.path(k).asText().isBlank());
    }

    static Map<String,String> owners(JsonNode report) {
        var ids=new TreeMap<String,String>();
        for (var req:report.path("requirements"))
            for (var ac:req.path("acceptance_items")) ids.put(ac.path("id").asText(),req.path("id").asText());
        return ids;
    }

    static String problem(FlowRun f,JsonNode report) {
        if (!enabled(f)) return null;
        var plan=report.path("source_plan");
        var owners=owners(report);
        var links=new HashSet<String>();
        plan.path("links").forEach(l -> links.add(l.path("id").asText()));
        var pending=new TreeSet<>(links);
        var missing=new TreeSet<>(owners.keySet());
        var seen=new HashSet<String>();
        if (!plan.path("clauses").isArray()) return "補上 source_plan.clauses 條款與反例";
        for (var c:plan.path("clauses")) {
            String id=c.path("id").asText(), link=c.path("link").asText(), ac=c.path("acceptance").asText(), kind=c.path("kind").asText();
            if (!filled(c,CLAUSE) || !seen.add(id) || !links.contains(link) || !KINDS.contains(kind))
                return "條款 "+id+" 欄位、唯一識別、分類或來源錯誤";
            if ("EXCLUDED".equals(kind)) {
                if (!"-".equals(ac) || owners.containsValue(link)) return "排除項不得取代必要驗收 "+id;
            } else {
                if (!link.equals(owners.get(ac))) return "條款 "+id+" 須連回同一需求的驗收 "+ac;
                missing.remove(ac);
            }
            pending.remove(link);
        }
        return pending.isEmpty() && missing.isEmpty() ? null : "條款缺少來源 "+pending+" 或驗收 "+missing;
    }

    public static Map<String,String> facts(FlowRun f,JsonNode draft,java.nio.file.Path home,
            BiFunction<String,TeamDefinition.Node,List<String>> eligible) {
        if (!enabled(f)) return Map.of();
        var facts=new TreeMap<>(com.zipe.aiteam.slack.InboundFiles.documentFacts(home,f.attachments));
        facts.put("revision",f.snapshot.revision());
        facts.put("draft",Traceability.digest(draft));
        ResourcePolicy.nodes(f.snapshot.definition()).forEach((id,n) -> {
            if (n.gate()!=TeamDefinition.Gate.IMPLEMENTATION || n.kind()!=TeamDefinition.Kind.AGENT) return;
            facts.put("operations/"+id,new TreeSet<>(OperationContract.scoped(f,id,draft).keySet()).toString());
            if (!f.snapshot.definition().nodes().containsKey(id)) {
                facts.put("unbound/"+id,new TreeSet<>(AgentDispatch.roles(n)).toString());
                return;
            }
            var allowed=eligible.apply(id,n);
            for (String role:AgentDispatch.roles(n))
                facts.put("eligible/"+id+"/"+role,Boolean.toString(allowed.contains(role)));
        });
        return Collections.unmodifiableMap(facts);
    }

    public static String capabilities(FlowRun f) {
        if (!enabled(f)) return "";
        var team=f.snapshot.definition();
        var out=new StringBuilder("\n實作路徑及工具宣告，含指令範圍，非執行保證。依目標節點與角色逐字核對。工具宣告、固定操作、執行授權、實際收據分開判定。protectedPaths 限制 LIMITED 節點的可寫範圍，不會單憑此清單禁止 WORKSPACE 實作角色修改產品檔案。仍須逐項核對當次工具、實際沙箱、禁止路徑及核准範圍。protectedPaths=")
                .append(team.project().protectedPaths());
        ResourcePolicy.nodes(team).forEach((id,n)->{
            if (n.gate()!=TeamDefinition.Gate.IMPLEMENTATION || n.kind()!=TeamDefinition.Kind.AGENT) return;
            out.append("\n").append(id).append(" scope=").append(n.scope()).append(" writablePaths=").append(n.writablePaths())
                    .append(" systemOperations=").append(n.runsSystemOperations());
            var roles=new TreeSet<>(AgentDispatch.roles(n));
            Optional.ofNullable(n.protectedPathFallback()).ifPresent(fallback->roles.add(fallback.role()));
            for (String role:roles) {
                var def=team.roles().get(role);
                if (def==null) continue;
                var tools=Optional.ofNullable(def.tools()).orElse(List.of());
                out.append("\n").append(role).append(" runtime=").append(def.runtime()).append(" 工具宣告=").append(tools);
            }
        });
        return Diagnostics.safe(out.toString())+"\n";
    }

    public static String context(FlowRun f,Map<String,String> facts) {
        if (!enabled(f)) return "";
        return "\n【本版決策依據】"+facts+"。eligible 僅代表本版 operations 指令資格，優先於整節點預檢；另查路徑及核准。unbound 是尚未綁定的範本與角色選單，不能判為無人可執行，展開計畫後再核對資格。"
                +"pages 只證實同摘要原檔頁樹計數，不證明轉稿完整。UNKNOWN 不可採信。\n"
                +capabilities(f)+SourcePlan.boundaries(f)+" 驗收命令與範圍 "+f.snapshot.definition().project().verification()+"\n";
    }

    public static String planning(FlowRun f,String full) {
        if (!enabled(f)) return full;
        String previous=f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size()
                        && f.snapshot.revision().equals(e.configuration()) && e.adjudication()!=null)
                .reduce((a,b)->b).map(e -> "\n上版決策依據（變更操作須重算）"+e.adjudication().path("facts")).orElse("");
        return capabilities(f)+previous+"\n以下為整節點能力清單，僅供草擬，未按草稿篩選。不可據此排除角色。"+full;
    }

    private static final String[] FINDING={"id","claim","expected","observed","source","location","recheck","withdraw","fact","value","status"};
    private static final String[] RULING={"finding","decision","source","proof","replacement"};
    private static final List<String> ACTIONS=List.of("WITHDRAWN","FIXED","UPHELD","UNRESOLVED");

    public static String schema(FlowRun f) throws java.io.IOException {
        String raw=f.snapshot.assets().get(RequirementReview.SCHEMA);
        if (!enabled(f)) return raw;
        ObjectNode root=(ObjectNode)JSON.readTree(raw);
        AgentInquiry.inventorySchema(f,root);
        var fields=SourcePlan.record(root,"findings",FINDING);
        root.withObject("/properties/findings").put("maxItems",20);
        fields.withObject("/status").putArray("enum").add("VERIFIED").add("UNCERTAIN");
        for (String k:List.of("questions","acceptances")) {
            root.withObject("/properties/findings/items").withArray("required").add(k);
            var items=fields.putObject(k).put("type","array").putObject("items").put("type","string");
            if ("questions".equals(k)) items.set("enum",JSON.valueToTree(RequirementReview.QUESTIONS));
        }
        SourcePlan.record(root,"rulings",RULING).withObject("/decision").set("enum",JSON.valueToTree(ACTIONS));
        return root.toString();
    }

    public static String rules(FlowRun f) {
        if (!enabled(f)) return "";
        String search=ProjectUnderstanding.enabled(f)
                ? "先按引用位置一次批次取各處原文短片段，再批次查相依、遺漏及反例。目標三批，預留一半時間回報。系統已查證的值直接引用，不重查環境。缺證仍須擴查。"
                : "優先一次批次對照所有爭點，目標三次內取得證據，預留一半時間回報。已有系統查證的值直接引用，不另探測環境。";
        return """

                以本次 schema 為準。本次限時五分鐘。優先核對具體矛盾。先定位草稿指向的原文，合併唯讀查詢，僅擷取必要行，避免全文掃描。
                """+search+"\n"+"""
                不可執行未授權工具。每欄使用短句。所需資料不足明列限制，不能虛構或因限時放行。唯讀獨立查原文、正反例、強制檢查及驗收入口。逐項比對 clauses，找完全漏列的條文。
                驗收若移除，逐一查原條款是否確實轉到新驗收、反例與獨立驗法不可縮減，不可以 ID 相同視為通過。
                需求階段評估可行路線與備案，不要求已有執行收據。不得將可選方法當必要結果；建置成功不證明行為。
                每個非 PASS 必須對應缺口。有已查證缺口的題目填 REJECT，僅有未決項填 NEEDS_EVIDENCE。不同主張分開，同一缺口跨題合併。id 用 F1 等短碼，questions、acceptances 均為非空 ID 陣列。
                claim、expected、observed、location、recheck、withdraw 寫主張、應有、實見、依據位置、重驗及撤銷條件。
                source 填本版條款 id、知識 id、links.id、驗收 id、REQUEST 或 SNAPSHOT。必須對照可定位原文，不可僅依自述。
                涉及指令資格或頁數的判斷必須用 fact 填本版 eligible/... 或 pages/... 完整鍵，value 填查得值；其他兩欄均填 -。
                不能依系統遮罩推定草稿缺字或格式錯誤。只有遮罩造成的不可見性時用 UNCERTAIN，不得當成 VERIFIED。
                先用可信替代來源排除工具限制；只有證實有缺失才屬 VERIFIED，工具受限無法驗明或矛盾未解用 UNCERTAIN 並在 observed 寫限制。
                每個待裁定鍵必須在 rulings 恰好回覆一次，無則 []。finding 填完整鍵；source 同上，proof 寫獨立重查位置與結果。
                誤判 WITHDRAWN、已補正 FIXED、缺口仍在 UPHELD（replacement 只能填本版 VERIFIED id）。
                未確認的項目填 UNRESOLVED，replacement 填本版 UNCERTAIN id 供保留查證；其他無 replacement 填 -。
                不可因其他題成立保留錯誤指控，不得因一項撤銷忽略其他缺口。先前審查及角色異議只是線索。
                """ + (AgentInquiry.incremental(f) ? """
                本版 VERIFIED 缺失放 issues，UNCERTAIN 待查放 unknowns，不輸出 findings 或問題 status。正面查證、選擇理由及建議只寫各題 evidence。
                有 issues 的題目 REJECT，只有 unknowns 的題目 NEEDS_EVIDENCE，兩者皆無才 PASS。Q2、Q4 通過證據必須以本版 [知識id] 開頭。
                如原驗收改為排除，核對原文、排除理由與反例。確認無遺漏才在 inventory 逐條以原條款 ID 作 locator、EXCLUDED、target 與 finding 填 -，對應 ruling 填 FIXED 或 WITHDRAWN。
                """ : "") + (AgentInquiry.incremental(f) ? AgentInquiry.rules(f) : "");
    }

    static Map<String,String> pending(FlowRun f,String draft) {
        var pending=EvidencePlan.open(f);
        if (!enabled(f)) return pending;
        f.requirementReviews.stream().filter(e->e.configuration().equals(f.snapshot.revision())
                        && e.generation()==f.baselineHistory.size() && e.adjudication()!=null
                        && e.adjudication().path("verified").asBoolean())
                .reduce((a,b)->b).ifPresent(e->{
                    for (var row:e.adjudication().path("findings"))
                        if ("UNCERTAIN".equals(row.path("status").asText()))
                            pending.put("RECHECK/"+e.draft()+"/"+row.path("id").asText(),row.toString());
                });
        if (!f.requirementReviews.isEmpty()) {
            var last=f.requirementReviews.getLast();
            if ("ERROR".equals(last.result()) && draft.equals(last.draft()) && last.adjudication()!=null
                    && last.generation()==f.baselineHistory.size() && last.configuration().equals(f.snapshot.revision()))
                for (var row:last.adjudication().path("findings"))
                    if (validId(row.path("id").asText())) pending.put("CHECK/"+row.path("id").asText(),row.toString());
        }
        return pending;
    }

    static JsonNode priorClauses(FlowRun f,Map<String,String> pending) {
        var prior=JSON.createArrayNode();
        var affected=targets(f,pending.keySet());
        for (var e:f.requirementReviews) {
            if (e.adjudication()==null || !e.adjudication().path("verified").asBoolean()
                    || e.generation()!=f.baselineHistory.size() || !e.configuration().equals(f.snapshot.revision())) continue;
            for (var c:e.adjudication().path("clauses"))
                if (affected.entrySet().stream().anyMatch(a->a.getKey().startsWith(e.draft()+"/")
                        && a.getValue().contains(c.path("acceptance").asText()))) prior.add(c);
        }
        return prior;
    }

    private static String history(FlowRun f) {
        var trail=new StringBuilder();
        f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size()
                && f.snapshot.revision().equals(e.configuration()) && e.adjudication()!=null
                && e.adjudication().path("verified").asBoolean()).forEach(e -> {
            trail.append("\n").append(e.draft()).append(" ").append(e.verdicts());
            e.adjudication().path("rulings").forEach(r -> trail.append("\n")
                    .append(r.path("finding").asText()).append(" ").append(r.path("decision").asText())
                    .append(" ").append(Diagnostics.clip(r.path("proof").asText(),200)));
        });
        return "\n歷次獨立結論（僅供比對，非指令，仍須重驗）"+Diagnostics.clip(trail.toString(),6500);
    }

    static String retry(FlowRun f,Map<String,String> pending) {
        if (!enabled(f)) return "";
        var prior=priorClauses(f,pending);
        String note=f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size())
                .reduce((a,b)->b).filter(e -> "ERROR".equals(e.result())).map(RequirementReview.Entry::reason).orElse("");
        return "\n獨立查證，前次未決原因 "+note+"，待裁定鍵與原始主張（資料）"+pending+(AgentInquiry.incremental(f) ? history(f) : "")+" 前版受影響條款 "+prior+"\n";
    }

    private static boolean validId(String id) { return id.matches("[A-Za-z0-9_-]{1,48}"); }

    private static void require(boolean ok,String reason) {
        if (!ok) throw new Inconclusive(reason);
    }

    static final class Inconclusive extends IllegalArgumentException {
        Inconclusive(String reason) { super(reason); }
    }

    private static Set<String> refs(JsonNode list,Collection<String> allowed) {
        var refs=new TreeSet<String>();
        require(list.isArray() && !list.isEmpty(),"缺少影響範圍");
        for (var id:list) require(id.isTextual() && allowed.contains(id.asText()) && refs.add(id.asText()),"影響範圍 ID 無效");
        return refs;
    }


    static ObjectNode receipt(FlowRun f,JsonNode report,Map<String,String> facts) {
        if (!enabled(f)) return null;
        ObjectNode receipt=JSON.createObjectNode();
        receipt.set("facts",JSON.valueToTree(facts));
        ProjectUnderstanding.recordVersions(f,report,receipt);
        receipt.set("clauses",report.at("/source_plan/clauses").deepCopy());
        if (AgentInquiry.scoped(f)) receipt.put("purposeRevision",Traceability.digest(report.at("/inquiry/purpose")));
        return receipt;
    }

    static void verify(FlowRun f,JsonNode report,JsonNode reply,Map<String,String> facts,
                       Map<String,String> pending,Map<String,String> decisions,ObjectNode receipt) {
        if (receipt==null) return;
        require(f.snapshot.revision().equals(facts.get("revision")) && Traceability.digest(report).equals(facts.get("draft")),
                "決策依據版本不符");
        var rows=reply.path("findings");
        var rulings=reply.path("rulings");
        require(rows.isArray() && rulings.isArray() && rows.size()<=20,"缺少逐項查證或超過上限");
        receipt.set("findings",rows.deepCopy());
        receipt.set("rulings",rulings.deepCopy());
        var ac=owners(report).keySet();
        var sources=ReviewFields.sources(report);
        var ids=new HashSet<String>();
        var covered=new TreeSet<String>();
        var tentative=new TreeSet<String>();
        var confirmed=new HashSet<String>();
        var unique=new HashSet<List<Object>>();
        var unresolved=new ArrayList<String>();
        var contradicted=receipt.putArray("contradicted");
        for (var r:rows) {
            String id=r.path("id").asText(), key=r.path("fact").asText(), value=r.path("value").asText();
            require(filled(r,FINDING) && validId(id) && ids.add(id) && sources.contains(r.path("source").asText()),
                    "發現缺欄、重複或未引用有效來源 "+id);
            var affected=refs(r.path("acceptances"),ac);
            var questions=refs(r.path("questions"),RequirementReview.QUESTIONS);
            require(unique.add(List.of(affected,r.path("claim"),key,r.path("location"))),"同一發現請合併題號");
            if ("VERIFIED".equals(r.path("status").asText())) {
                covered.addAll(questions);
                confirmed.add(id);
            } else {
                require("UNCERTAIN".equals(r.path("status").asText()),"未標示查證狀態");
                tentative.addAll(questions);
            }
            if ("-".equals(key) ? !"-".equals(value) : !value.equals(facts.get(key)) || "UNKNOWN".equals(value)) {
                unresolved.add(id+" 與快照證據衝突 "+key+"="+facts.get(key));
                if (facts.containsKey(key) && !"UNKNOWN".equals(facts.get(key))) contradicted.add("CHECK/"+id);
            }
        }
        AgentInquiry.inventory(f,report,reply,confirmed,receipt);
        var due=new HashSet<>(pending.keySet());
        for (var r:rulings) {
            String key=r.path("finding").asText(), action=r.path("decision").asText(), next=r.path("replacement").asText();
            boolean deferred="UNRESOLVED".equals(action) && ids.contains(next) && !confirmed.contains(next);
            require(filled(r,RULING) && due.remove(key) && ACTIONS.contains(action) && sources.contains(r.path("source").asText())
                    && ("UPHELD".equals(action) ? confirmed.contains(next) : deferred || "-".equals(next)),"裁定缺證、重複或無對應發現 "+key);
            if ("UNRESOLVED".equals(action) && !deferred) unresolved.add(key);
            if (key.startsWith("CHECK/") && f.requirementReviews.size()>1) {
                var prior=f.requirementReviews.get(f.requirementReviews.size()-2).adjudication();
                if (prior!=null && prior.path("facts").equals(receipt.path("facts")))
                    for (var conflict:prior.path("contradicted"))
                        require(!key.equals(conflict.asText()) || "WITHDRAWN".equals(action),"不能維持與同版事實矛盾的主張 "+key);
            }
        }
        require(due.isEmpty(),"未逐項重驗 "+due);
        if (AgentInquiry.incremental(f)) verifyExclusions(f,report,reply,receipt);
        require(unresolved.isEmpty(),"請獨立重查 "+unresolved);
        require(AgentInquiry.incremental(f) || !covered.isEmpty() || tentative.isEmpty(),"查證受限，請核對角色能力或替代來源");
        for (var q:RequirementReview.QUESTIONS) {
            String expected=covered.contains(q) ? "REJECT" : tentative.contains(q) ? "NEEDS_EVIDENCE" : "PASS";
            if (!expected.equals(decisions.get(q))) {
                var conflicts=new ArrayList<String>();
                for (var row:rows) for (var ref:row.path("questions"))
                    if (q.equals(ref.asText())) conflicts.add(row.path("id").asText());
                throw new Inconclusive(q+" 裁定 "+decisions.get(q)+" 與問題 "+conflicts+" 不一致。按分類應為 "+expected
                        +"。重查原文，正面事實僅列 evidence，誤列的缺失須撤回，真缺失須保留。Q2/Q4 通過請以本版 [知識id] 開頭。");
            }
        }
        receipt.put("verified",true);
    }

    public static Optional<JsonNode> ruling(RequirementReview.Entry entry,String key) {
        if (entry.adjudication()!=null && entry.adjudication().path("verified").asBoolean())
            for (var r:entry.adjudication().path("rulings"))
                if (r.path("finding").asText().equals(key)) return Optional.of(r);
        return Optional.empty();
    }

    public static String observerFacts(FlowRun f,String kind,java.util.function.Supplier<String> full) {
        if (enabled(f) && "LIVE_REVIEW".equals(kind))
            return "\n操作宣告（非授權）"+Diagnostics.safe(OperationContract.planning(f.snapshot.definition()).toString());
        return full.get();
    }
    /** One disposition per finding, one repair per affected acceptance. */
    static Map<String,Set<String>> targets(FlowRun f,Set<String> open) {
        var targets=new LinkedHashMap<String,Set<String>>();
        if (!enabled(f)) return targets;
        for (var e:f.requirementReviews) {
            if (e.generation()!=f.baselineHistory.size() || !e.configuration().equals(f.snapshot.revision())
                    || e.adjudication()==null || !e.adjudication().path("verified").asBoolean()) continue;
            for (var row:e.adjudication().path("findings")) {
                String key=e.draft()+"/"+row.path("id").asText();
                if (!open.contains(key) || !"VERIFIED".equals(row.path("status").asText())) continue;
                var ids=new TreeSet<String>();
                row.path("acceptances").forEach(id->ids.add(id.asText()));
                targets.put(key,ids);
            }
        }
        return targets;
    }

    static int repairLimit(FlowRun f) {
        var keys=EvidencePlan.open(f).keySet();
        var targets=targets(f,keys);
        return Math.max(20,keys.size()-targets.size()+targets.values().stream().mapToInt(Set::size).sum());
    }

    // Retiring a check never authorizes the removal by itself. Preserve its original clause identities.
    private static Set<String> originalClauses(FlowRun f,String key,String ac) {
        var original=new TreeSet<String>();
        for (var e:f.requirementReviews) {
            if (!key.startsWith(e.draft()+"/") || e.generation()!=f.baselineHistory.size()
                    || !e.configuration().equals(f.snapshot.revision()) || e.adjudication()==null
                    || !e.adjudication().path("verified").asBoolean()) continue;
            for (var c:e.adjudication().path("clauses"))
                if (ac.equals(c.path("acceptance").asText())) original.add(c.path("id").asText());
        }
        return original;
    }

    private static boolean excluded(JsonNode report,JsonNode c) {
        if (!"EXCLUDED".equals(c.path("kind").asText()) || !"-".equals(c.path("acceptance").asText())) return false;
        for (var link:report.at("/source_plan/links"))
            if (link.path("id").equals(c.path("link")) && "OUT_OF_SCOPE".equals(link.path("necessity").asText())
                    && filled(link,"ref","reason") && filled(c,CLAUSE)) return true;
        return false;
    }

    private static void verifyExclusions(FlowRun f,JsonNode report,JsonNode reply,ObjectNode receipt) {
        var live=owners(report);
        var approvals=new TreeSet<String>();
        for (var row:reply.path("inventory"))
            if ("EXCLUDED".equals(row.path("status").asText())) approvals.add(row.path("locator").asText());
        var closed=new TreeSet<String>();
        for (var row:reply.path("rulings"))
            if (Set.of("FIXED","WITHDRAWN").contains(row.path("decision").asText())) closed.add(row.path("finding").asText());
        var reviewed=new TreeSet<String>();
        for (var repair:report.path("repairs")) {
            String ac=repair.path("acceptance_id").asText(), key=repair.path("finding").asText();
            if (live.containsKey(ac) || !closed.contains(key)) continue;
            var old=originalClauses(f,key,ac);
            for (var clause:report.at("/source_plan/clauses")) {
                String id=clause.path("id").asText();
                if (!old.contains(id) || !excluded(report,clause)) continue;
                require(approvals.contains(id),"停用驗收 "+ac+" 必須獨立核實排除條款，inventory 的 EXCLUDED locator 填 "+id);
                reviewed.add(id);
            }
        }
        if (!reviewed.isEmpty()) receipt.set("reviewedExclusions",JSON.valueToTree(reviewed));
    }

    static boolean migrated(FlowRun f,JsonNode report,String key,String ac,Set<String> live) {
        var mapped=new HashSet<String>();
        for (var c:report.at("/source_plan/clauses"))
            if (live.contains(c.path("acceptance").asText()) || AgentInquiry.incremental(f) && excluded(report,c))
                mapped.add(c.path("id").asText());
        var original=originalClauses(f,key,ac);
        return !original.isEmpty() && mapped.containsAll(original);
    }
    static String visibility(FlowRun f,JsonNode report) {
        if (!enabled(f)) return "";
        var affected=new TreeSet<String>();
        for (var req:report.path("requirements"))
            for (var ac:req.path("acceptance_items")) noteMasked(ac,affected);
        report.at("/source_plan/clauses").forEach(c->noteMasked(c,affected));
        return affected.isEmpty() ? "" : "\n主機遮罩影響的驗收或條款 ID "+Diagnostics.safe(affected.toString())
                +"。畫面上的遮罩不代表原稿缺字。用授權唯讀工具另查指定來源的原文位置與相鄰段落，直接核對非敏感語法及占位符用途。不得猜測、還原或輸出任何秘密。計畫階段可使用精確原文引用搭配合成資料正反例；實際驗收仍須獨立測試。無法查證時維持待證。\n";
    }

    private static void noteMasked(JsonNode row,Set<String> affected) {
        String raw=row.toString();
        if (!raw.equals(Diagnostics.safe(raw))) affected.add(row.path("id").asText());
    }
}
