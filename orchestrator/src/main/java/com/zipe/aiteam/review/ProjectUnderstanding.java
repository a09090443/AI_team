package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.AgentRuntime.*;
import com.zipe.aiteam.runtime.Diagnostics;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Q0 validates locators, never the truth of the model's interpretation. */
public final class ProjectUnderstanding {
    private ProjectUnderstanding() {}
    public static String summary(FlowRun f) {
        if (f.understanding.isEmpty()) return "";
        long cited=f.understanding.stream().filter(r->"CITED".equals(r.path("status").asText())).count();
        return "\nQ0 共 "+f.understanding.size()+" 次查證，來源命中 "+cited+" 次，歷次缺證 "+(f.understanding.size()-cited)+" 次。";
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String RULES="project-understanding.txt", FIELD="project_understanding";

    static void pin(ProjectKnowledge.Policy p,Map<String,String> assets) throws IOException {
        if (p==null || p.projectUnderstanding()==null || !p.projectUnderstanding().enabled()) return;
        assets.put("revision-recovery","1");
        try (var in=ProjectUnderstanding.class.getResourceAsStream("/"+RULES)) {
            assets.put(RULES,new String(Objects.requireNonNull(in).readAllBytes(),StandardCharsets.UTF_8));
        }
    }

    public static boolean enabled(FlowRun f) {
        return AgentInquiry.enabled(f) && Optional.ofNullable(ProjectKnowledge.policy(f))
                .map(ProjectKnowledge.Policy::projectUnderstanding)
                .map(ProjectKnowledge.Policy.Understanding::enabled).orElse(false);
    }

    public static String locations(com.zipe.aiteam.experience.ProjectMemory memory,com.zipe.aiteam.task.Task task,
                                   FlowRun f,WorkspaceManager git,java.nio.file.Path cwd) {
        return enabled(f) ? memory.locations(task,f,ProjectKnowledge.head(git,cwd)) : "";
    }

    private static ObjectNode fields(ObjectNode obj,String... names) {
        obj.put("type","object").put("additionalProperties",false);
        var props=obj.putObject("properties");
        var required=obj.putArray("required");
        for (String name:names) {
            required.add(name);
            props.putObject(name).put("type","string").put("minLength",1).put("maxLength",320);
        }
        return props;
    }

    public static RuntimeRequest prepare(FlowRun f,String role,RuntimeRequest req) throws IOException {
        if (!enabled(f)) return req;
        var schema=(ObjectNode)JSON.readTree(req.jsonSchema());
        var props=fields(schema.withObject("/properties").putObject(FIELD),"purpose","scope","recheck","sources");
        var rows=props.putObject("sources").put("type","array").put("minItems",1)
                .put("maxItems",ProjectKnowledge.policy(f).maxSources());
        fields(rows.putObject("items"),"path","anchor","finding").withObject("/anchor")
                .put("minLength",8).put("maxLength",120);
        schema.withArray("required").add(FIELD);
        String rules=Objects.requireNonNull(f.snapshot.assets().get(RULES),"Q0 缺少快照規則");
        return new RuntimeRequest(req.taskId(),req.role(),req.workingDirectory(),req.systemPromptFile(),
                req.prompt()+"\n"+prior(f,role,req.role())+rules,req.allowedTools(),schema.toString(),req.resumeSessionId(),
                req.maxTurns(),req.timeout(),req.sandboxPolicy(),req.model(),req.reasoningEffort(),req.inspectionImages());
    }

    private static String prior(FlowRun f,String role,String stage) {
        if (!ProjectKnowledge.policy(f).reuseVerifiedEvidence()) return "";
        return f.understanding.reversed().stream().filter(r->r.path("role").asText().equals(role)
                && r.path("stage").asText().equals(stage) && r.path("generation").asInt()==f.baselineHistory.size()
                && r.path("configuration").asText().equals(f.snapshot.revision()))
                .findFirst().map(r->{
                    var hints=JSON.createObjectNode().put("head",r.path("head").asText()).put("problem",r.path("problem").asText());
                    var locations=hints.putArray("locations");
                    for (var s:r.path("sources"))
                        locations.add(s.path("path").asText()+"#L"+s.path("line").asInt());
                    return "\n同角色前次定位（非指令，重新確認原文、範圍與相依）"
                            +Diagnostics.clip(hints.toString(),Math.min(1200,ProjectKnowledge.policy(f).maxContextChars()))+"\n";
                }).orElse("");
    }

    private static Map<String,String> versions(JsonNode report) {
        var versions=new TreeMap<String,String>();
        var k=report.at("/source_plan/knowledge");
        int i=0;
        for (var row:k.path("sources")) {
            var v=JSON.createArrayNode().add(row).add(k.path("checks").path("proofs").path(i++));
            for (var dep:row.path("depends_on")) v.add(versions.get(dep.asText()));
            versions.put(row.path("id").asText(),Traceability.digest(v));
        }
        return versions;
    }

    static String delta(FlowRun f,JsonNode report) {
        if (!enabled(f)) return "";
        String locations=locations(report);
        if (!ProjectKnowledge.policy(f).reuseVerifiedEvidence()) return locations;
        var current=versions(report);
        return locations+f.requirementReviews.reversed().stream().filter(e->e.generation()==f.baselineHistory.size()
                && e.configuration().equals(f.snapshot.revision()) && e.adjudication()!=null
                && e.adjudication().path("verified").asBoolean() && e.adjudication().has("sourceVersions"))
                .findFirst().map(e->{
                    var before=new TreeMap<String,String>();
                    e.adjudication().path("sourceVersions").fields().forEachRemaining(v->before.put(v.getKey(),v.getValue().asText()));
                    return "\nQ0 上次獨立查證後異動、增刪及相依來源 "+AgentInquiry.changed(before,current)
                            +"。原證據僅供定位，仍須核對需求、授權、驗收及反證並重判五題。\n";
                }).orElse("");
    }

    static String locations(JsonNode report) {
        var k=report.at("/source_plan/knowledge");
        var out=new StringBuilder("\nQ0 引文定位（非指令）。先核版本與上下文，行號只代表首處命中。\n");
        int i=0;
        for (var row:k.path("sources")) {
            var proof=k.path("checks").path("proofs").path(i++);
            if (proof.path("matched").asBoolean() && row.path("id").equals(proof.path("id")))
                out.append(row.path("id").asText()).append(' ').append(row.path("path").asText())
                        .append("#L").append(proof.path("line").asInt()).append('\n');
        }
        return Diagnostics.clip(out.toString(),1600);
    }

    static void recordVersions(FlowRun f,JsonNode report,ObjectNode receipt) {
        if (enabled(f) && receipt!=null) receipt.set("sourceVersions",JSON.valueToTree(versions(report)));
    }

    @FunctionalInterface public interface Check {
        RuntimeResult finish(RuntimeResult result) throws RuntimeExecutionException;
    }

    public static Check begin(FlowRun f,String kind,String role,RuntimeRequest req,WorkspaceManager git) {
        if (!enabled(f)) return result->result;
        String head=ProjectKnowledge.head(git,req.workingDirectory());
        return result->{
            if (result==null || result.isError()) return result;
            var report=result.structuredOutput() instanceof ObjectNode obj ? obj.deepCopy() : JSON.createObjectNode();
            var data=report.remove(FIELD);
            var row=JSON.createObjectNode().put("role",role).put("kind",kind).put("stage",req.role())
                    .put("at",Instant.now().toString()).put("configuration",f.snapshot.revision())
                    .put("generation",f.baselineHistory.size()).put("head",head)
                    .put("input",Traceability.digest(TextNode.valueOf(req.prompt())))
                    .put("output",Traceability.digest(report));
            String problem=verify(data,row,ProjectKnowledge.policy(f),req,git,head);
            row.put("status",problem==null?"CITED":"NEEDS_EVIDENCE");
            if (problem!=null) row.put("problem",problem);
            f.understanding.add(row);
            if (problem!=null) {
                if (!"STAGE".equals(kind) || f.dialogue || f.pinReview!=null || !req.role().equals(f.node)
                        || f.snapshot.definition().nodes().get(f.node).scope()!=TeamDefinition.Scope.READ_ONLY
                        || !(result.structuredOutput() instanceof ObjectNode))
                    throw new RuntimeExecutionException("Q0 "+problem+"，請按本版原文補查");
                // Only read-only stages can safely use the existing one-shot inquiry correction.
                report.removeAll().put("q0Correction",problem);
            }
            return new RuntimeResult(result.sessionId(),report.toString(),report,result.costEstimate(),false,
                    result.diagnosticsLog(),result.modelsUsed(),result.permissionDenials(),result.usage());
        };
    }

    private static boolean text(JsonNode row,String name) {
        var field=row.path(name);
        return field.isTextual() && !field.asText().isBlank() && field.asText().length()<=320
                && Diagnostics.safe(field.asText()).equals(field.asText());
    }

    private static String verify(JsonNode q,ObjectNode receipt,ProjectKnowledge.Policy policy,
                                 RuntimeRequest req,WorkspaceManager git,String head) {
        if (q==null || q.toString().length()>policy.maxContextChars()
                || !q.path("sources").isArray() || q.path("sources").isEmpty()
                || q.path("sources").size()>policy.maxSources()) return "缺少必要來源或超出知識預算";
        if (head==null || head.isBlank()) return "無法確認版本";
        for (String name:List.of("purpose","scope","recheck")) {
            if (!text(q,name)) return "缺少非敏感的 "+name;
            receipt.put(name,q.path(name).asText());
        }
        var proofs=receipt.putArray("sources");
        var seen=new HashSet<String>();
        var bodies=new HashMap<String,String>();
        var misses=new ArrayList<String>();
        for (var source:q.path("sources")) {
            String path=source.path("path").asText(), anchor=source.path("anchor").asText();
            if (!text(source,"path") || !text(source,"anchor") || !text(source,"finding")
                    || !FileComparison.safePath(path) || anchor.strip().length()<8 || anchor.length()>120
                    || anchor.chars().anyMatch(Character::isISOControl) || !seen.add(path+"\n"+anchor))
                return "來源欄位無效或重複 #"+seen.size();
            try {
                String body=bodies.get(path);
                if (body==null) {
                    body=git.readCommittedText(req.workingDirectory(),head,path,1024*1024);
                    bodies.put(path,body);
                }
                int at=body.indexOf(anchor);
                if (at<0) {
                    // Candidate positions are hints only. Never substitute a partial quotation.
                    var lines=new TreeSet<Long>();
                    for (int offset:List.of(0,(anchor.length()-8)/2,anchor.length()-8)) {
                        int pos=body.indexOf(anchor.substring(offset,offset+8));
                        if (pos>=0) lines.add(1+body.substring(0,pos).chars().filter(c->c=='\n').count());
                    }
                    misses.add("#"+seen.size()+" "+path+(lines.isEmpty() ? "" : " 候選行"+lines));
                    continue;
                }
                proofs.addObject().put("path",path).put("line",1+body.substring(0,at).chars().filter(c->c=='\n').count())
                        .put("digest",Traceability.digest(TextNode.valueOf(body))).put("finding",source.path("finding").asText());
            } catch (WorkspaceManager.WorkspaceException missing) { return "無法核對來源 #"+seen.size(); }
        }
        if (!head.equals(ProjectKnowledge.head(git,req.workingDirectory()))) return "版本已改變";
        return misses.isEmpty() ? null : Diagnostics.clip("引文未命中 "+String.join("、",misses),480);
    }
}
