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
        return root.toString();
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
            int n=0;
            for (var issue:issues) {
                var row=original.at(issue.path().substring(0,issue.path().lastIndexOf('/')));
                out.append("fix").append(n++).append(" ").append(issue.path()).append(" 原列 ")
                        .append(Diagnostics.clip(row.toString(),1400)).append("\n");
            }
            return out.toString();
        }

        String schema() {
            var root=JSON.createObjectNode().put("type","object").put("additionalProperties",false);
            int n=0;
            for (var issue:issues) {
                String key="fix"+n++;
                root.withArray("required").add(key);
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
                if (!selected.isTextual() || !issue.choices().contains(selected.textValue()))
                    throw new DecisionReview.Inconclusive("未完成局部查證 "+path);
                int sep=path.lastIndexOf('/');
                ((ObjectNode)result.at(path.substring(0,sep))).set(path.substring(sep+1),selected);
                paths.add(path);
            }
            receipt.put("originalReply",Traceability.digest(original));
            return result;
        }
    }

    Repair inspect(JsonNode reply,ObjectNode receipt) {
        if (!(reply instanceof ObjectNode object) || !reply.path("inventory").isArray()
                || !reply.path("findings").isArray() || reply.path("findings").size()>20
                || reply.path("inventory").size()>96) return null;
        var issues=new ArrayList<Issue>();
        var status=new HashMap<String,String>();
        int i=0;
        for (var row:reply.path("findings")) {
            if (!row.isObject()) return null;
            String prefix="/findings/"+i+++"/";
            status.put(row.path("id").asText(),row.path("status").asText());
            if (!sources.contains(row.path("source").asText())) issues.add(new Issue(prefix+"source",sources));
            if (!keys.contains(row.path("fact").asText())) issues.add(new Issue(prefix+"fact",keys));
            if (!keys.contains(row.path("fact").asText()) && !values.contains(row.path("value").asText()))
                issues.add(new Issue(prefix+"value",values));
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
