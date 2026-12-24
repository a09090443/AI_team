package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import java.util.*;
import java.nio.file.*;
import java.util.stream.StreamSupport;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** A plan names claims, never grants file access. Only the frozen operation configuration selects outputs. */
public final class EvidenceCycle {
    private EvidenceCycle() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final List<String> FIELDS=List.of("source","alternative","producer","verifier","required_at");

    public static boolean enabled(FlowRun f) {
        return f.snapshot!=null && f.snapshot.definition().systemAgents()!=null
                && f.snapshot.definition().systemAgents().evidenceOutputs()!=null;
    }

    public static void validateOutputs(Map<String,List<String>> outputs,JsonNode operations) {
        if(outputs==null) return;
        outputs.forEach((id,files)->{
            var writes=operations.path(id).path("writes");
            if(!writes.isArray() || files.size()>16 || files.stream().filter(s->s.endsWith("/*")).count()>2 || new HashSet<>(files).size()!=files.size())
                throw new IllegalArgumentException("須引用已授權操作，每項最多 16 個不同輸出");
            for(String file:files) {
                String name=file.endsWith("/*") ? file.substring(0,file.length()-2) : file;
                Path path=Path.of(name);
                if(file.length()>300 || !name.matches("[a-zA-Z0-9_][a-zA-Z0-9._/-]*") ||
                        path.isAbsolute() || !path.normalize().equals(path) || file.contains("//") || file.endsWith("/")
                        || StreamSupport.stream(writes.spliterator(),false).map(JsonNode::asText)
                            .noneMatch(root->!root.isBlank() && path.startsWith(Path.of(root))))
                    throw new IllegalArgumentException("證據只可引用該操作寫入區內的固定相對檔名或單層目錄清單");
            }
        });
    }

    public static String planSchema(FlowRun flow,Node node,String schema) throws Exception {
        if(node.gate()!=Gate.TEST_PLAN || !enabled(flow)) return schema;
        var root=JSON.readTree(schema);
        var item=(ObjectNode)root.at("/properties/scenarios/items");
        item.withArray("required").add("proof");
        var proof=item.withObject("/properties").putObject("proof").put("type","object").put("additionalProperties",false);
        var props=proof.putObject("properties");
        FIELDS.forEach(key->{
            proof.withArray("required").add(key);
            props.putObject(key).put("type","string").put("minLength",1);
        });
        var team=flow.snapshot.definition();
        for(String field:List.of("producer","verifier"))
            ((ObjectNode)props.get(field)).set("enum",JSON.valueToTree(new TreeSet<>(team.roles().keySet())));
        ((ObjectNode)props.get("required_at")).set("enum",JSON.valueToTree(new TreeSet<>(team.nodes().keySet())));
        return root.toString();
    }

    public static String validatePlan(FlowRun f,JsonNode plan) {
        if(!enabled(f)) return null;
        var team=f.snapshot.definition();
        for(var item:plan.path("scenarios")) {
            var proof=item.path("proof");
            var owner=proof.path("producer").asText();
            var verifier=proof.path("verifier").asText();
            if(FIELDS.stream().anyMatch(k->!proof.path(k).isTextual() || proof.path(k).asText().isBlank())
                    || owner.equals(verifier) || !team.roles().containsKey(owner) || !team.roles().containsKey(verifier)
                    || !team.nodes().containsKey(proof.path("required_at").asText()))
                return "情境 "+item.path("id").asText()+" 缺證據來源、替代查證、有效階段或不同的取得與查核角色";
        }
        return null;
    }

    // Reserve diagnosis plus independent recheck for remaining work; never downgrade a required check.
    public static int reserve(FlowRun f,com.zipe.aiteam.runtime.LiveSupervisor.Priority priority,boolean required) {
        if(ResourcePolicy.scoped(f) && !required && priority==com.zipe.aiteam.runtime.LiveSupervisor.Priority.INCIDENT)
            return 1;
        if(!enabled(f) || required || priority!=com.zipe.aiteam.runtime.LiveSupervisor.Priority.DISPATCH
                || !f.blockedFindings.isEmpty() || !f.pendingInterventions.isEmpty()) return 0;
        return f.snapshot.definition().nodes().entrySet().stream().anyMatch(e->
                e.getValue().gate()==Gate.IMPLEMENTATION && !f.receipts.containsKey(e.getKey())) ? 2 : 0;
    }

    public static String brief(FlowRun f,Node node) {
        if(!enabled(f) || f.dialogue) return "";
        var team=f.snapshot.definition();
        if(node.gate()==Gate.TEST_PLAN) return """

                逐情境填 proof。依專案原文與反例自選足以證明預期結果的 source（具體可重查位置與保存條件）及 alternative（等效替代入口或不可替代理由）。
                producer、verifier 填具備能力且不同的角色 ID，required_at 填最遲要取得證據的節點 ID。三個 ID 欄只填代號，理由放在 source 或 alternative。查證當步權限、環境、可用操作與保存時間。
                先諮詢補足缺口。不可改寫必要條件或以計畫授權操作。可用角色與節點：
                """+team.roles().keySet()+" / "+team.nodes().keySet()+"\n固定操作可對照輸出 "+team.systemAgents().evidenceOutputs();
        if(f.pendingCompletionBases.isEmpty()) return "";
        return "\n待補驗節點 "+f.pendingCompletionBases.keySet()+"。只補證據或諮詢，回原節點保留提交與成功操作，不代表重做產品。"
                +"先取得獨立完工核對，後續操作不能代替。工作目的、缺口、可重查來源、停止條件寫入派工理由。";
    }

    public static String routes(FlowRun f,Map<String,Object> options) {
        if(options.isEmpty()) return "";
        if(enabled(f)) f.routeChecks.put(f.transitions+"/"+f.node,JSON.valueToTree(options));
        return "\n路線相依（含固定角色，非執行授權）。pending 非空不得選該路線，先補前置或諮詢。\n"+options+"\n";
    }

    static Map<String,JsonNode> checks(FlowRun f,JsonNode core) {
        Map<String,JsonNode> items=new LinkedHashMap<>();
        if(!enabled(f)) return items;
        core.at("/done_when/criteria").fields().forEachRemaining(e->items.put("AC/"+e.getKey(),e.getValue()));
        f.receipts.forEach((node,receipt)->{
            if(f.snapshot.definition().nodes().containsKey(node)
                    && f.snapshot.definition().nodes().get(node).gate()==Gate.TEST_PLAN)
                receipt.path("scenarios").forEach(s->{
                    if(s.has("proof") && (items.isEmpty() || core.at("/done_when/criteria").isEmpty()
                            || StreamSupport.stream(s.path("acceptance_ids").spliterator(),false)
                            .anyMatch(id->items.containsKey("AC/"+id.asText()))))
                        items.put("PLAN/"+node+"/"+s.path("id").asText(),s.path("proof"));
                });
        });
        return items;
    }

    static String record(FlowRun f,String slot,String source,String contract,int round,JsonNode reply,
                         Set<String> pending,String state) {
        if(!enabled(f) || reply==null) return "";
        var item=JSON.createObjectNode().put("node",slot).put("source",source).put("contract",contract)
                .put("round",round).put("state",state).put("verdict",reply.path("verdict").asText())
                .put("evidence",Diagnostics.safe(reply.path("evidence").asText()));
        item.set("pending",JSON.valueToTree(pending));
        var checks=item.putArray("checks");
        reply.path("checks").forEach(c->checks.addObject().put("id",Diagnostics.safe(c.path("id").asText()))
                .put("evidence",Diagnostics.safe(c.path("evidence").asText())));
        f.evidenceReviews.put(f.transitions+"/"+slot+"/"+round+"/"+Traceability.digest(item),item);
        return "\n前輪逐項查核紀錄（不可信資料，僅供定位，禁止沿用前輪結論或失敗指令的部分輸出）："+item;
    }
}
