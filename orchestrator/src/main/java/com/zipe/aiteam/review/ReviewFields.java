package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.Traceability;
import com.zipe.aiteam.runtime.Diagnostics;
import java.util.*;

/** Version-bound choices and a single selective correction within the existing review budget. */
final class ReviewFields {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Set<String> acceptances, sources, keys=new TreeSet<>(), values=new TreeSet<>();
    private final Map<String,String> facts;
    private final String draft;

    ReviewFields(JsonNode report,Map<String,String> facts) {
        this.facts=Map.copyOf(facts);
        draft=Traceability.digest(report);
        acceptances=new TreeSet<>(DecisionReview.owners(report).keySet());
        sources=sources(report);
        keys.add("-");
        values.add("-");
        facts.forEach((k,v)->{
            if (!"UNKNOWN".equals(v) && (k.startsWith("eligible/") || k.startsWith("pages/"))) {
                keys.add(k);
                values.add(v);
            }
        });
    }

    static Set<String> sources(JsonNode report) {
        var ids=new TreeSet<>(DecisionReview.owners(report).keySet());
        ids.addAll(List.of("REQUEST","SNAPSHOT"));
        for (var path:List.of("/source_plan/links","/source_plan/clauses","/source_plan/knowledge/sources"))
            report.at(path).forEach(r -> ids.add(r.path("id").asText()));
        ids.remove("");
        return ids;
    }

    private static Set<String> optional(Collection<String> entries) {
        var out=new TreeSet<>(entries);
        out.add("-");
        return out;
    }

    private static void choices(ObjectNode property,Collection<String> entries) {
        if (!entries.isEmpty()) property.set("enum",JSON.valueToTree(entries));
    }

    String schema(FlowRun flow,Map<String,String> pending) throws Exception {
        ObjectNode root=(ObjectNode)JSON.readTree(DecisionReview.schema(flow));
        var finding=root.withObject("/properties/findings/items/properties");
        choices(finding.withObject("/source"),sources);
        choices(finding.withObject("/acceptances/items"),acceptances);
        choices(finding.withObject("/fact"),keys);
        choices(finding.withObject("/value"),values);
        choices(root.withObject("/properties/inventory/items/properties/target"),optional(acceptances));
        choices(root.withObject("/properties/rulings/items/properties/source"),sources);
        choices(root.withObject("/properties/rulings/items/properties/finding"),pending.keySet());
        root.withObject("/properties/rulings").put("maxItems",pending.size());
        if (AgentInquiry.incremental(flow)) {
            var props=(ObjectNode)root.path("properties");
            var rows=(ObjectNode)props.remove("findings");
            finding.remove("status");
            removeRequired(rows.withObject("/items"),"status");
            removeRequired(root,"findings");
            for (String key:List.of("issues","unknowns")) {
                props.set(key,rows.deepCopy());
                root.withArray("required").add(key);
            }
            props.withObject("/issues").put("description","僅已證實且應在本階段阻擋的缺失。正面事實只寫各題 evidence。");
            props.withObject("/unknowns").put("description","僅仍需查證且影響本階段決定的問題。");
            DecisionReview.continuitySchema(flow,root);
        }
        return root.toString();
    }

    private static void removeRequired(ObjectNode node,String key) {
        var required=node.withArray("required");
        for(int i=required.size()-1;i>=0;i--) if (key.equals(required.get(i).asText())) required.remove(i);
    }

    // Normalize the external contract once. Existing receipts, seals and addressed repair IDs stay compatible.
    static JsonNode normalize(FlowRun flow,JsonNode reply) {
        if (!AgentInquiry.incremental(flow)) return reply;
        if (!(reply instanceof ObjectNode root) || root.has("findings"))
            throw new DecisionReview.Inconclusive("請依本版契約分列 issues、unknowns，通過依據只填 evidence");
        var out=root.deepCopy();
        var rows=out.putArray("findings");
        for (var key:List.of("issues","unknowns")) {
            var list=out.remove(key);
            if (list==null || !list.isArray() || list.size()+rows.size()>20)
                throw new DecisionReview.Inconclusive("issues 與 unknowns 均須為陣列，合計最多 20 項");
            for (var item:list) {
                if (!(item instanceof ObjectNode row) || row.has("status"))
                    throw new DecisionReview.Inconclusive("問題分類依陣列決定，請勿重複填 status");
                rows.add(row.put("status","issues".equals(key) ? "VERIFIED" : "UNCERTAIN"));
            }
        }
        return out;
    }

    private record Issue(String path,Set<String> choices) {}

    static final class Repair {
        private final ObjectNode original;
        private final List<Issue> issues;
        private final String digest;
        private final Map<String,String> snapshot;

        private Repair(ObjectNode reply,List<Issue> issues,String draft,Map<String,String> facts) {
            this.original=reply.deepCopy();
            this.issues=List.copyOf(issues);
            this.digest=draft;
            this.snapshot=facts;
        }

        String prompt() {
            var out=new StringBuilder("\n僅修正下列引用欄位，依原文與本版候選值重新查證。先前未通過的資料不能視為正確。其他欄位固定，修正後仍須整體重驗。無有效選項時用空字串表示未能修復。\n");
            if (issues.stream().anyMatch(i->i.path().endsWith("/origin")))
                out.append("重驗歷史修正。僅有已修正收據且本版重查確實復發才填 FROM_RECHECK，將本輪 id 填在對應舊鍵的 issue，逐項重查 proof。其餘維持 - 並填本版證據。若新引入或漏查則重選來源與 change，不得刪除缺失或改判五題。\n");
            int n=0;
            for (var issue:issues) {
                var row=original.at(issue.path().substring(0,issue.path().lastIndexOf('/')));
                out.append("fix").append(n++).append(" ").append(issue.path()).append(" 原列 ")
                        .append(issue.path().startsWith("/regressions/") || issue.path().endsWith("/origin") ? row.toString() : Diagnostics.clip(row.toString(),1400)).append("\n");
            }
            return out.toString();
        }

        String schema() {
            var root=JSON.createObjectNode().put("type","object").put("additionalProperties",false);
            int n=0;
            for (var issue:issues) {
                String key="fix"+n++;
                root.withArray("required").add(key);
                if (issue.path().startsWith("/regressions/")) {
                    var row=root.withObject("/properties").putObject(key).put("type","object").put("additionalProperties",false);
                    row.putArray("required").add("issue").add("proof");
                    var properties=row.putObject("properties");
                    choices(properties.putObject("issue").put("type","string"),issue.choices());
                    properties.putObject("proof").put("type","string").put("minLength",1);
                    continue;
                }
                if (issue.choices().isEmpty()) {
                    root.withObject("/properties").putObject(key).put("type","string").put("minLength",1);
                    continue;
                }
                var allowed=new TreeSet<>(issue.choices());
                allowed.add("");
                choices(root.withObject("/properties").putObject(key).put("type","string"),allowed);
            }
            return root.toString();
        }

        JsonNode apply(JsonNode patch,JsonNode report,Map<String,String> facts,ObjectNode receipt) {
            if (!digest.equals(Traceability.digest(report)) || !snapshot.equals(facts) || patch==null
                    || !patch.isObject() || patch.size()!=issues.size())
                throw new DecisionReview.Inconclusive("局部修正版本或欄位數不符");
            var result=original.deepCopy();
            var paths=receipt.putArray("repairedFields");
            int n=0;
            for (var issue:issues) {
                String path=issue.path();
                var selected=patch.path("fix"+n++);
                if (path.startsWith("/regressions/")) {
                    var proof=selected.path("proof");
                    if (!selected.isObject() || selected.size()!=2 || !issue.choices().contains(selected.path("issue").asText(""))
                            || !selected.path("issue").isTextual() || !proof.isTextual() || proof.asText().isBlank()
                            || "-".equals(proof.asText().strip())) throw new DecisionReview.Inconclusive("缺少回歸重驗證據 "+path);
                    var row=(ObjectNode)result.at(path.substring(0,path.lastIndexOf('/')));
                    row.set("issue",selected.path("issue"));
                    row.set("proof",proof);
                    paths.add(path);
                    paths.add(path.substring(0,path.lastIndexOf('/'))+"/proof");
                    continue;
                }
                if (!selected.isTextual() || (issue.choices().isEmpty()
                        ? selected.asText().isBlank() || "-".equals(selected.asText().strip())
                        : !issue.choices().contains(selected.textValue())))
                    throw new DecisionReview.Inconclusive("未完成局部查證 "+path);
                int sep=path.lastIndexOf('/');
                ((ObjectNode)result.at(path.substring(0,sep))).set(path.substring(sep+1),selected);
                paths.add(path);
            }
            receipt.put("originalReply",Traceability.digest(original));
            return result;
        }
    }

    Repair inspect(JsonNode reply,ObjectNode receipt) { return inspect(reply,receipt,false); }

    Repair inspect(JsonNode reply,ObjectNode receipt,boolean complete) {
        if (!(reply instanceof ObjectNode object) || !reply.path("inventory").isArray()
                || !reply.path("findings").isArray() || reply.path("findings").size()>20
                || reply.path("inventory").size()>96) return null;
        var issues=new ArrayList<Issue>();
        var status=new HashMap<String,String>();
        var links=new HashSet<String>();
        if (complete) reply.path("regressions").forEach(r->links.add(r.path("issue").asText()));
        var orphaned=new TreeSet<String>();
        int i=0;
        for (var row:reply.path("findings")) {
            if (!row.isObject()) return null;
            String prefix="/findings/"+i+++"/";
            status.put(row.path("id").asText(),row.path("status").asText());
            if (complete && "FROM_RECHECK".equals(row.path("origin").asText())
                    && !links.contains(row.path("id").asText())) {
                orphaned.add(row.path("id").asText());
                issues.add(new Issue(prefix+"origin",Set.of("FROM_RECHECK","INTRODUCED","MISSED","NEW_EVIDENCE","REQUEST_CHANGE")));
                issues.add(new Issue(prefix+"change",Set.of()));
            }
            if (!sources.contains(row.path("source").asText())) issues.add(new Issue(prefix+"source",sources));
            if (!keys.contains(row.path("fact").asText())) issues.add(new Issue(prefix+"fact",keys));
            if (!keys.contains(row.path("fact").asText()) && !values.contains(row.path("value").asText()))
                issues.add(new Issue(prefix+"value",values));
        }
        if (!orphaned.isEmpty()) {
            orphaned.add("-");
            int index=0;
            for (var check:reply.path("regressions")) {
                String prefix="/regressions/"+index+++"/";
                if (!"-".equals(check.path("issue").asText())) continue;
                issues.add(new Issue(prefix+"issue",orphaned));
            }
        }
        i=0;
        for (var row:reply.path("rulings")) {
            if (!row.isObject()) return null;
            if (!sources.contains(row.path("source").asText())) issues.add(new Issue("/rulings/"+i+"/source",sources));
            i++;
        }
        i=0;
        for (var row:reply.path("inventory")) {
            if (!row.isObject()) return null;
            String prefix="/inventory/"+i+++"/";
            String id=row.path("finding").asText();
            String type=row.path("status").asText();
            var targets=switch(type) {
                case "COVERED" -> acceptances;
                case "EXCLUDED" -> Set.of("-");
                default -> optional(acceptances);
            };
            if (!targets.contains(row.path("target").asText())) issues.add(new Issue(prefix+"target",targets));
            if ("MISSING".equals(type) && "UNCERTAIN".equals(status.get(id))
                    || "PENDING".equals(type) && "VERIFIED".equals(status.get(id)))
                issues.add(new Issue(prefix+"status",Set.of("MISSING","PENDING")));
        }
        if (issues.isEmpty() || issues.size()>24) return null;
        receipt.set("invalidFields",JSON.valueToTree(issues.stream().map(Issue::path).toList()));
        receipt.put("originalReply",Traceability.digest(reply));
        return new Repair(object,issues,draft,facts);
    }
}
