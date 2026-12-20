package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import java.util.*;

/** Same-contract rework. Only previously submitted data can be copied. No receipts or actions are replayed. */
public final class DraftRevision {
    private static final ObjectMapper JSON=new ObjectMapper();
    static final String ASSET="draft-revision.txt";
    public record Saved(String binding,String digest,JsonNode draft,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        JsonNode citations,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        List<String> segments) {
        public Saved(String binding,String digest,JsonNode draft,JsonNode citations) {
            this(binding,digest,draft,citations,null);
        }
        static Saved capture(String binding,JsonNode draft,JsonNode citations) {
            String raw=draft.toString(), digest=Traceability.digest(draft);
            if (raw.length()<=60000) return new Saved(binding,digest,draft,citations);
            if (raw.length()>ProjectUnderstanding.MAX_REPORT_CHARS)
                throw new IllegalArgumentException("草稿超出整體保存預算，保留原版，請分拆交付");
            var parts=new ArrayList<String>();
            for (int start=0;start<raw.length();) {
                int end=Math.min(raw.length(),start+60000);
                if (end<raw.length() && Character.isHighSurrogate(raw.charAt(end-1))) end--;
                parts.add(raw.substring(start,end));
                start=end;
            }
            return new Saved(binding,digest,null,citations,List.copyOf(parts));
        }
        JsonNode restored() {
            if (segments==null) return draft;
            if ((draft!=null && !draft.isNull()) || segments.isEmpty() || segments.size()>18 || segments.stream().anyMatch(
                    s->s==null || s.isEmpty() || s.length()>60000)) throw new IllegalStateException("草稿分段無效");
            try {
                String raw=String.join("",segments);
                JsonNode data=JSON.readTree(raw);
                if (raw.length()<=ProjectUnderstanding.MAX_REPORT_CHARS && data!=null && data.isObject()
                        && raw.equals(data.toString()) && Traceability.digest(data).equals(digest)) return data;
            } catch (java.io.IOException invalid) { /* never include report contents in diagnostics */ }
            throw new IllegalStateException("草稿分段缺漏或版本不符");
        }
        public Saved(String binding,String digest,JsonNode draft) { this(binding,digest,draft,null); }
    }
    private JsonNode prior;
    private final Set<String> blocked=new TreeSet<>();
    private final Set<String> defaults=new TreeSet<>();
    private static final Set<String> PLANNING=Set.of("requirements","delivery_checks","out_of_scope",
            "out_of_scope_titles","open_questions","source_plan","five_questions","assumptions","risks","recommendations","summary");
    private final String binding, schema, prompt;
    private final Map<String,JsonNode> copies=new HashMap<>();
    private final Map<String,String> itemOwners=new LinkedHashMap<>();
    private static final String ITEMS="/requirements[]/acceptance_items[]";

    private static boolean recovery(FlowRun f) {
        return AgentInquiry.incremental(f) && "1".equals(f.snapshot.assets().get("revision-recovery"));
    }

    static boolean interim(FlowRun f,JsonNode report) {
        return recovery(f) && (!report.path("consult").isEmpty()
                || "CHALLENGE".equals(report.at("/inquiry/decision").asText())
                || com.zipe.aiteam.support.Workshop.requested(f,report));
    }
    private final boolean active;
    private final boolean linkChoices;
    private final Set<String> editableChecks=new HashSet<>();

    public static boolean enabled(FlowRun f) {
        return AgentInquiry.scoped(f) && f.snapshot.assets().containsKey(ASSET);
    }

    public DraftRevision(FlowRun f,String raw,String request,String role) throws java.io.IOException {
        active=enabled(f) && !f.dialogue && f.pinReview==null && raw!=null;
        var root=active ? (ObjectNode)JSON.readTree(raw) : null;
        linkChoices=active && SourcePlan.choicesEnabled(f) && SourcePlan.offerChoices(root);
        String guide=linkChoices ? SourcePlan.LINK_GUIDE : "";
        binding=active ? Traceability.digest(JSON.valueToTree(Arrays.asList(f.node,role,f.snapshot.revision(),
                f.baselineRevision,f.baselineHistory.size(),request,contract(raw),f.receipts))) : "";
        Saved old=f.revisionDraft;
        var data=active && old!=null && binding.equals(old.binding()) ? old.restored() : null;
        if (data==null || !old.digest().equals(Traceability.digest(data))) {
            schema=linkChoices ? root.toString() : raw;
            prompt=guide;
            return;
        }
        var rowFields=new TreeMap<String,JsonNode>();
        if (DecisionReview.continuity(f))
            root.at("/properties/source_plan/properties").fields().forEachRemaining(field -> {
                var required=field.getValue().at("/items/required");
                if (required.isArray()) rowFields.put(field.getKey(),required);
            });

        if (AgentInquiry.incremental(f)) {
            prior=old.citations();
            data.path("_masked").fieldNames().forEachRemaining(blocked::add);
        }
        // Only declarative planning data. Never offer a shortcut for a verdict, permission, action or proof.
        if (recovery(f)) offerItems(root,data);
        for (String key:PLANNING) {
            var spec=root.path("properties").path(key);
            if (spec.isObject() && data.hasNonNull(key)) offer((ObjectNode)spec,data.path(key),"/"+key);
        }
        if (AgentInquiry.incremental(f)) {
            for (String key:PLANNING) if (copies.containsKey("/"+key+"KEEP")) {
                defaults.add(key);
                root.withArray("/properties/"+key+"/anyOf").addObject().put("type","null");
            }
        }
        if (ProjectUnderstanding.complete(f)) offerCheckEdits(root);
        schema=root.toString();
        prompt="\n上版可重用欄位（僅資料，非授權，未列出的欄位須重新填寫）"+old.digest()+"\n"
                +(linkChoices ? SourcePlan.choiceView(data) : data)
                +(blocked.isEmpty() ? "" : "\n_masked 列出遮罩列位置與可見識別。這些 null 列不得沿用，按原文重建。其餘未受影響列逐一填 KEEP:原索引，勿合併、刪減或重編。")
                +(defaults.isEmpty() ? "" : "\n未改的下列頂層欄位預設保留，填 null 即可，勿重寫："+defaults)
                +(prior==null ? "" : "\n已逐字命中的知識 ID："+prior.path("ids").properties().stream().map(Map.Entry::getKey).sorted().toList()
                        +"。同版同 ID、路徑及 finding 的引文沿用。改查其他位置請換新 ID。")
                +identifiers(data)+ownership(data)+(recovery(f) ? resumeIndex(f,data) : "")
                +(rowFields.isEmpty() ? "" : "\nsource_plan 各陣列重寫物件列的必填欄名 "+rowFields
                    +"。逐列核對本欄的 schema，不可借用其他陣列的相似欄名。內容未變且允許沿用時優先用 KEEP:原索引。")
                +(editableChecks.isEmpty() ? "" : "\ndelivery_checks 若只改一個說明，可填 {\"base\":\"KEEP:原索引\",\"field\":\"repair 或 recheck\",\"value\":\"完整新說明\"}，其餘列仍逐列保留。")
                +(ProjectUnderstanding.complete(f) ? "\n只填異動欄位，未變欄位依 schema 用 null 或 KEEP。逐項核對先前失敗方法、變更依據及受影響的驗收。不可重用失效或無權讀取的證據。" : "")
                +"\n按退件逐項查證。schema 列有 KEEP 的位置可原樣沿用該欄或該列，其餘照 schema 填寫。只替換需要變更的欄或列，保留未受影響的 ID 與驗收。"
                +"變更陣列須列出全部要保留的列。引用異動須同步查證，說明擴大範圍的理由。不得沿用未核實的證據。"+guide;
    }

    // Runtime adds repairs, consult answer keys and other fresh-only properties between attempts.
    // Compare only the reusable fields; keep root constraints and shared definitions in the binding.
    private static JsonNode contract(String raw) throws java.io.IOException {
        ObjectNode root=(ObjectNode)JSON.readTree(raw);
        if (root.path("properties") instanceof ObjectNode properties) properties.retain(PLANNING);
        if (root.path("required").isArray()) {
            var required=new TreeSet<String>();
            root.path("required").forEach(k->{if (PLANNING.contains(k.asText())) required.add(k.asText());});
            root.set("required",JSON.valueToTree(required));
        }
        return root;
    }

    private String identifiers(JsonNode data) {
        if (!data.has("requirements")) return "";
        var used=new HashSet<String>();
        data.findValues("id").forEach(id->used.add(id.asText()));
        var prefix="N"+binding.substring(0,8)+"-";
        var next=new ArrayList<String>();
        for(int n=1;next.size()<8;n++) {
            String id=prefix+n;
            if (!used.contains(id)) next.add(id);
        }
        return "\n僅新增需求或驗收可取用以下未用 ID，各選一個並核對全稿唯一。既有項不得重編 "+next;
    }

    private static String ownership(JsonNode data) {
        var owners=DecisionReview.owners(data);
        var conflicts=new TreeMap<String,Set<String>>();
        var affected=new TreeMap<String,Set<String>>();
        for(var clause:data.at("/source_plan/clauses")) {
            String link=clause.path("link").asText(),owner=owners.get(clause.path("acceptance").asText());
            if (owner!=null && !owner.equals(link)) {
                conflicts.computeIfAbsent(link,k->new TreeSet<>()).add(owner);
                affected.computeIfAbsent(owner,k->new TreeSet<>()).add(link);
            }
        }
        if (conflicts.isEmpty()) return "";
        return Diagnostics.clip("\n舊來源鍵→驗收所屬需求 "+conflicts+"。需要同時釐清的需求→原來源 "+affected
                +"。本輪一次重建受影響的 links、clauses.link 與 disclosure.inputs。每個必要來源鍵只能是所屬需求 ID。"
                +"同一來源若跨不同需求則逐一拆列，保留原文位置與依據。多份來源同屬一需求時各自保留原文依據，"
                +"不得遺失任何授權限制、降低分類或合併不相容授權。不能確認時沿用受阻程序。",2200);
    }

    // Only unchanged atomic acceptance rows under their original requirement can be expanded.
    private void offerItems(ObjectNode root,JsonNode data) {
        var spec=root.at("/properties/requirements/items/properties/acceptance_items/items");
        if (!(spec instanceof ObjectNode item) || !"object".equals(item.path("type").asText())) return;
        var rows=data.path("requirements");
        for (int i=0;i<rows.size();i++) {
            var row=rows.path(i);
            String owner=row.path("id").asText("");
            if (owner.isBlank() || blocked.contains("/requirements/"+i)) continue;
            var items=row.path("acceptance_items");
            for (int j=0;j<items.size();j++) {
                if (!items.path(j).isObject() || items.path(j).path("id").asText("").isBlank()) continue;
                String key="KEEP:"+i+":"+j;
                copies.put(ITEMS+key,items.path(j));
                itemOwners.put(key,owner);
            }
        }
        if (!itemOwners.isEmpty()) alternative(item,List.copyOf(itemOwners.keySet()));
    }

    private String resumeIndex(FlowRun f,JsonNode data) {
        var targets=DecisionReview.targets(f,EvidencePlan.open(f).keySet());
        var ids=new TreeSet<String>();
        targets.values().forEach(ids::addAll);
        var index=JSON.createObjectNode();
        for (String key:itemOwners.keySet()) {
            String id=copies.get(ITEMS+key).path("id").asText();
            index.put(key,id);
        }
        String recovery="";
        if (AutonomousRecovery.resumedAfterTimeout(f)) {
            var receipt=JSON.createObjectNode().put("draft",f.revisionDraft.digest());
            var answers=receipt.putArray("consultations");
            f.consultations.stream().filter(a->a.node().equals(f.node) && a.visit()==f.visits.getOrDefault(f.node,0))
                    .forEach(a->answers.addObject().put("role",a.role()).put("round",a.round()).put("index",a.index()));
            recovery="\n逾時恢復，已保存的草稿及本次到訪的答覆索引 "+receipt
                    +"。未完成的模型輸出不可採用。核對前次退件與已答內容，避免重複諮詢，優先補查未決、變更、相依與反證。";
        }
        return recovery+"\n返工接續：以本次核對過的上版草稿為底，諮詢中的暫填欄位不會取代草稿。"
                +"先按驗收 ID 合併相依修正，再逐項回覆所有退件及待證事項，不可只處理索引所列。"
                +Diagnostics.clip(Diagnostics.safe("\n退件關聯驗收 "+ids),1000)
                +(itemOwners.isEmpty() ? "" : "\n重寫需求時，未變的 acceptance_items 可用 KEEP:原需求索引:原驗收索引，從 0 起算，限同需求 ID。"
                +Diagnostics.clip(Diagnostics.safe(index.toString()),1800));
    }

    private void offer(ObjectNode spec,JsonNode value,String path) {
        if (value.isObject() && spec.path("properties").isObject()) {
            spec.path("properties").fields().forEachRemaining(e->{
                var k=e.getKey();
                if (!k.equals("disclosure") && value.hasNonNull(k) && e.getValue() instanceof ObjectNode sub
                        && value.get(k).isContainerNode()) offer(sub,value.get(k),path+"/"+k);
            });
        }
        if (value.isArray() && spec.path("items") instanceof ObjectNode item
                && "object".equals(item.path("type").asText()) && !value.isEmpty()) {
            var choices=new ArrayList<String>();
            for(int i=0;i<value.size();i++) {
                if (blocked.contains(path+"/"+i)) continue;
                String key="KEEP:"+i;
                copies.put(path+"[]"+key,value.path(i));
                choices.add(key);
            }
            if (!choices.isEmpty()) alternative(item,choices);
            if (choices.size()!=value.size()) return;
        }
        if (value.isContainerNode() && !value.has("disclosure")) {
            copies.put(path+"KEEP",value);
            alternative(spec,List.of("KEEP"));
        }
    }

    private static final String CHECK="/delivery_checks[]";

    /** Match the exact alternatives built from this call's verified draft, including the full value. */
    public boolean matchesAlternative(FlowRun flow,String key,JsonNode expected,JsonNode actual) throws java.io.IOException {
        if (!ProjectUnderstanding.complete(flow) || !PLANNING.contains(key) || !copies.containsKey("/"+key+"KEEP")) return false;
        var root=(ObjectNode)JSON.readTree(schema);
        ProjectUnderstanding.analysisSchema(root);
        return actual.equals(root.path("properties").path(key))
                && Objects.equals(expected.get("type"),actual.at("/anyOf/0").get("type"));
    }

    private void offerCheckEdits(ObjectNode root) {
        var list=root.at("/properties/delivery_checks");
        if (list.has("anyOf")) list=list.at("/anyOf/0");
        if (!(list.at("/items/anyOf") instanceof ArrayNode alternatives)) return;
        var original=alternatives.path(0).path("properties");
        if (!original.has("repair") || !original.has("recheck")) return;
        for (var k:alternatives.at("/1/enum")) {
            var row=copies.get(CHECK+k.asText());
            if (row!=null && row.isObject() && !row.path("acceptance_id").asText().isBlank()) editableChecks.add(k.asText());
        }
        if (editableChecks.isEmpty()) return;
        var patch=alternatives.addObject().put("type","object").put("additionalProperties",false);
        patch.putArray("required").add("base").add("field").add("value");
        var props=patch.putObject("properties");
        props.putObject("base").put("type","string").set("enum",JSON.valueToTree(new TreeSet<>(editableChecks)));
        props.putObject("field").put("type","string").putArray("enum").add("repair").add("recheck");
        props.putObject("value").put("type","string").put("minLength",1);
    }

    private static void alternative(ObjectNode spec,List<String> options) {
        var full=spec.deepCopy();
        spec.removeAll().putArray("anyOf").add(full).addObject().put("type","string").set("enum",JSON.valueToTree(options));
    }

    public String schema(){return schema;}
    public String prompt(){return prompt;}

    private JsonNode expand(JsonNode v,String path,Set<String> used) {
        if (v.isTextual()) {
            String key=path+v.textValue();
            if (copies.containsKey(key)) {
                if (!used.add(key)) throw new IllegalArgumentException("重複沿用同一草稿列 "+path);
                return copies.get(key).deepCopy();
            }
        } else if (v instanceof ObjectNode o) {
            if (CHECK.equals(path) && o.has("base") && !editableChecks.isEmpty()) {
                String base=o.path("base").asText(),field=o.path("field").asText();
                if (o.size()!=3 || !editableChecks.contains(base) || !Set.of("repair","recheck").contains(field)
                        || !o.path("value").isTextual() || o.path("value").asText().isBlank())
                    throw new IllegalArgumentException("驗收補正列、欄位或內容無效");
                var copy=(ObjectNode)expand(o.get("base"),path,used);
                copy.set(field,o.get("value"));
                return copy;
            }
            o.fields().forEachRemaining(e->e.setValue(expand(e.getValue(),path+"/"+e.getKey(),used)));
        } else if (v instanceof ArrayNode a) {
            for(int i=0;i<a.size();i++) a.set(i,expand(a.get(i),path+"[]",used));
        }
        return v;
    }

    public void merge(FlowRun f,JsonNode reply) {
        if (!active || !(reply instanceof ObjectNode r) || (ProjectUnderstanding.enabled(f) && r.has("q0Correction"))) return;
        var reused=new TreeSet<String>();
        String replyDigest=ProjectUnderstanding.complete(f) ? Traceability.digest(r) : "";
        var input=r.deepCopy();
        if (linkChoices) {
            String problem=SourcePlan.decodeChoices(input,copies.keySet());
            if (problem!=null) {
                r.removeAll().put("linkCorrection",problem);
                return;
            }
        }
        var reserved=new HashSet<String>();
        for (var row:input.path("requirements")) {
            if (row.isTextual()) reserved.add(row.asText()+":");
        }
        for (var row:input.path("requirements")) {
            for (var item:row.path("acceptance_items")) {
                if (item.isTextual() && !itemOwners.isEmpty()
                        && (!row.path("id").asText("").equals(itemOwners.get(item.textValue()))
                        || reserved.stream().anyMatch(item.textValue()::startsWith)))
                    throw new IllegalArgumentException("驗收沿用索引不存在或不屬於本需求");
            }
        }
        for (String key:defaults) if (!input.hasNonNull(key)) input.put(key,"KEEP");
        var next=(ObjectNode)expand(input,"",reused);
        var changes=DecisionReview.enabled(f) ? align(next) : Map.of();
        var originals=SourcePlan.enabled(f) ? restoreOriginalRefs(next,SourcePlan.originals(f)) : Set.of();
        r.removeAll().setAll(next);
        if (interim(f,next)) return;
        if (ProjectUnderstanding.complete(f) && !f.understanding.isEmpty()
                && f.understanding.getLast() instanceof ObjectNode receipt && "STAGE".equals(receipt.path("kind").asText())
                && receipt.path("output").asText().equals(replyDigest)) {
            receipt.put("reusedFields",reused.size()).put("mergedChars",next.toString().length())
                    .put("reusedChars",reused.stream().mapToLong(key->copies.get(key).toString().length()).sum());
        }
        if (!reused.isEmpty() || !changes.isEmpty() || !originals.isEmpty())
            f.context=FlowContext.append(f.context,Diagnostics.clip("草稿重驗 "+Traceability.digest(next)
                    +" 沿用 "+reused+" 唯一來源鍵對應 "+changes+" 原檔位置分列 "+originals,1200));
        var safe=JSON.createObjectNode();
        boolean partial=AgentInquiry.incremental(f);
        int limit=ProjectUnderstanding.complete(f) ? ProjectUnderstanding.MAX_REPORT_CHARS : 60000;
        if (ProjectUnderstanding.complete(f) && next.toString().length()>limit)
            throw new IllegalArgumentException("草稿超出整體保存預算，保留原版，請分拆交付");
        next.fields().forEachRemaining(e->{
            if (PLANNING.contains(e.getKey())) {
                String text=e.getValue().toString();
                if (text.length()<=limit && Diagnostics.safe(text).equals(text))
                    safe.set(e.getKey(),e.getValue().deepCopy());
                else if (partial && text.length()<=limit && e.getValue() instanceof ArrayNode rows)
                    retainSafeRows(safe,e.getKey(),rows);
            }
        });
        f.revisionDraft=!safe.isEmpty() && safe.toString().length()<=limit
                ? Saved.capture(binding,safe,prior) : null;
    }

    // Never retain masked values or make a partially captured array eligible for whole-field reuse.
    private static void retainSafeRows(ObjectNode safe,String key,ArrayNode rows) {
        var kept=JSON.createArrayNode();
        var omitted=JSON.createObjectNode();
        for (var row:rows) {
            String text=row.toString();
            if (row.isObject() && Diagnostics.safe(text).equals(text)) kept.add(row.deepCopy());
            else {
                var ids=JSON.createArrayNode();
                for (String field:List.of("id","acceptance_id")) row.findValues(field).stream()
                        .filter(JsonNode::isTextual).map(JsonNode::textValue)
                        .filter(id->id.matches("[A-Za-z0-9_-]{1,64}") && id.equals(Diagnostics.safe(id))).forEach(ids::add);
                omitted.set("/"+key+"/"+kept.size(),ids);
                kept.addNull();
            }
        }
        if (omitted.isEmpty() || omitted.size()==kept.size() || !kept.toString().equals(Diagnostics.safe(kept.toString()))) return;
        safe.set(key,kept);
        safe.withObject("/_masked").setAll(omitted);
    }

    // The original includes the complete content digest. Never substitute a file by name or index.
    private static Set<String> restoreOriginalRefs(ObjectNode report,Set<String> originals) {
        var corrected=new LinkedHashSet<String>();
        if (originals.isEmpty()) return corrected;
        for (var row:report.at("/source_plan/links")) {
            if (!(row instanceof ObjectNode link) || !"ATTACHMENT".equals(row.path("source").asText())
                    || !row.path("ref").isTextual() || !row.path("reason").isTextual()
                    || row.path("reason").asText().isBlank()) continue;
            String ref=row.path("ref").asText();
            if (originals.contains(ref)) continue;
            var matches=originals.stream().filter(ref::contains).toList();
            if (matches.size()!=1 || !ref.startsWith(matches.getFirst())) continue;
            String original=matches.getFirst();
            String locator=ref.substring(original.length());
            if (locator.isBlank() || Character.isLetterOrDigit(locator.codePointAt(0))
                    || locator.contains("#") || locator.contains("/") || locator.contains("\\")) continue;
            link.put("ref",original).put("reason",row.path("reason").asText()+" 原引用附註"+locator);
            corrected.add(row.path("id").asText());
        }
        return corrected;
    }

    // Only rename an entire bijection. Never guess an owner or merge separate disclosure records.
    static Map<String,String> align(ObjectNode report) {
        var plan=report.path("source_plan");
        var map=new TreeMap<String,String>();
        if (!plan.path("clauses").isArray() || !plan.path("links").isArray()) return map;
        var owners=DecisionReview.owners(report);
        var reqIds=new HashSet<String>();
        int count=0;
        for(var req:report.path("requirements")) {
            if (!reqIds.add(req.path("id").asText())) return Map.of();
            count+=req.path("acceptance_items").size();
        }
        if (count!=owners.size()) return Map.of();
        var links=new HashSet<String>();
        var required=new HashSet<String>();
        for(var l:plan.path("links")) {
            String id=l.path("id").asText();
            if (id.isBlank() || !links.add(id)) return Map.of();
            if (Set.of("REQUIRED","CONDITIONAL").contains(l.path("necessity").asText())) required.add(id);
            else if (reqIds.contains(id)) return Map.of();
        }
        for(var c:plan.path("clauses")) {
            String key=c.path("link").asText();
            if (!required.contains(key)) continue;
            String owner=owners.get(c.path("acceptance").asText());
            if (owner==null || owner.isBlank() || reqIds.contains(key) && !key.equals(owner)
                    || !owner.equals(map.computeIfAbsent(key,k->owner))) return Map.of();
        }
        if (!map.keySet().equals(required) || map.size()!=reqIds.size()
                || !new HashSet<>(map.values()).equals(reqIds)) return Map.of();
        map.entrySet().removeIf(e->e.getKey().equals(e.getValue()));
        if (map.isEmpty()) return map;
        if (plan.hasNonNull("disclosure")) {
            var inputs=plan.at("/disclosure/inputs");
            if (!inputs.isArray()) return Map.of();
            var renamed=new LinkedHashMap<String,String>();
            map.forEach((old,current)->renamed.put("LINK:"+old,"LINK:"+current));
            var seen=new HashSet<String>();
            for (var input:inputs) {
                String ref=input.path("ref").asText();
                if (ref.isBlank() || !seen.add(ref) || renamed.containsValue(ref)) return Map.of();
            }
            if (!seen.containsAll(renamed.keySet())) return Map.of();
            for (var input:inputs) {
                String updated=renamed.get(input.path("ref").asText());
                if (updated!=null) ((ObjectNode)input).put("ref",updated);
            }
        }
        for (var field:List.of("links","clauses")) {
            String key=field.equals("links") ? "id" : "link";
            for (var row:plan.path(field)) {
                String id=row.path(key).asText();
                if (map.containsKey(id)) ((ObjectNode)row).put(key,map.get(id));
            }
        }
        return map;
    }

    static String gaps(FlowRun f,JsonNode report,String primary) {
        if (!enabled(f) || primary==null) return primary;
        var plan=report.path("source_plan");
        var errors=new LinkedHashSet<String>();
        var owners=DecisionReview.owners(report);
        var ids=new TreeSet<String>();
        report.path("requirements").forEach(r->ids.add(r.path("id").asText()));
        for (var c:plan.path("clauses")) {
            String target=c.path("acceptance").asText(), ref=c.path("link").asText();
            if (owners.containsKey(target) && !owners.get(target).equals(ref))
                errors.add(c.path("id").asText()+" "+ref+"→"+owners.get(target)+" ("+target+")");
        }
        for (var link:plan.path("links")) {
            String key=link.path("id").asText();
            if (Set.of("REQUIRED","CONDITIONAL").contains(link.path("necessity").asText()) && !ids.contains(key))
                errors.add("來源 "+key+" 缺需求。拆分跨需求的來源，逐列使用實際需求 ID，重新核對交付分類");
        }
        var missing=new TreeSet<>(ids);
        var knowledge=plan.path("knowledge");
        int i=0;
        for (var row:knowledge.path("sources")) {
            String key=row.path("id").asText();
            var proof=knowledge.path("checks").path("proofs").path(i++);
            if (!proof.path("matched").asBoolean())
                errors.add(key+" 請重讀 "+row.path("path").asText()+" 的逐字原文"
                        +(proof.path("candidateLines").isEmpty() ? "" : "，可查行號 "+proof.path("candidateLines")));
            for(var id:row.path("requirements")) {
                if (!ids.contains(id.asText())) errors.add(key+" 不明需求 "+id);
                missing.remove(id.asText());
            }
        }
        if (knowledge.isObject() && !missing.isEmpty()) errors.add("知識缺需求 "+missing);
        return Diagnostics.clip(primary+"；本版需求 "+ids+"，逐項修正 links.id、clauses.link 及相關引用 "+errors,3600);
    }
}
