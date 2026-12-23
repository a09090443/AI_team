package com.zipe.aiteam.agents;

import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.TeamDefinition;
import com.zipe.aiteam.flow.TeamDefinition.*;
import java.util.*;
import static com.zipe.aiteam.agents.AgentPolicy.*;

/** 選擇已固定的工作模型，永遠不讀模型回覆中的模型名或指令。 */
public final class AgentRouting {
    private AgentRouting() {}
    public record Selection(String job,String basis,ModelPolicy model) {}
    public static Role stage(FlowRun flow,Node node,Role base) {
        var p=flow.snapshot.definition().systemAgents();
        if(p==null || flow.dialogue) return base;
        if(!COORDINATOR.equals(node.role())) return project(flow,node,base,p);
        String key=key(flow,node.role());
        var decision=flow.modelSelections.computeIfAbsent(key,k->{
            boolean dispute=!flow.pendingInterventions.isEmpty();
            boolean unresolved=!flow.pendingCompletionBases.isEmpty() && !flow.blockedFindings.isEmpty();
            boolean deep=p.routing() && p.maxEscalations()>0 && (dispute || unresolved);
            String job=deep ? (dispute?"coordinator.incident":"coordinator.replanning"):"coordinator.dispatch";
            return new Selection(job,deep?(dispute?"監督介入待重判":"同版完工查核仍有未解缺口"):"一般派工",p.models().get(job));
        });
        return decision.model().bind(base);
    }

    private static String key(FlowRun flow,String id) {
        return flow.snapshot.revision()+"/"+flow.node+"/"+flow.visits.getOrDefault(flow.node,0)+"/"+id;
    }

    private static Role project(FlowRun f,Node node,Role base,AgentPolicy policy) {
        String prefix="project."+node.role()+".";
        if(!policy.routing() || policy.models().keySet().stream().noneMatch(k->k.startsWith(prefix))) return base;
        var decision=f.modelSelections.computeIfAbsent(key(f,node.role()),k->{
            var baseline=com.zipe.aiteam.flow.Traceability.baseline(f);
            var assessment=baseline==null?null:baseline.path("task_assessment");
            String level=assessment==null?"":assessment.path("level").asText();
            boolean conflict=f.pendingInterventions.containsKey(f.node);
            boolean supported=assessment!=null && !assessment.path("evidence_refs").asText().isBlank();
            boolean risky=supported && ("HIGH".equals(assessment.path("risk").asText())
                    || "HIGH".equals(assessment.path("uncertainty").asText()));
            String tier="standard";
            if(policy.maxEscalations()>0 && (conflict || risky || supported && Set.of("L3","L4").contains(level)))
                tier=policy.maxEscalations()>1 && conflict && risky && policy.models().containsKey(prefix+"critical")?"critical":"deep";
            else if(supported && Set.of("L0","L1").contains(level) && "LOW".equals(assessment.path("risk").asText())
                    && "LOW".equals(assessment.path("uncertainty").asText())) tier="fast";
            if(!policy.models().containsKey(prefix+tier)) tier="standard";
            var selected=policy.models().get(prefix+tier);
            return new Selection(prefix+tier,"需求評估 "+level+"，高風險或高不確定性 "+risky+"，監督異議 "+conflict,selected);
        });
        return decision.model()==null?base:decision.model().bind(base);
    }

    public static Role specialist(TeamDefinition team,String id,String phase) {
        Role r=team.roles().get(id);
        if(team.systemAgents()==null || !TOOLSMITH.equals(id)) return r;
        String job="v1".equals(phase)?"toolsmith.implementation":"toolsmith.repair";
        return team.systemAgents().models().get(job).bind(r);
    }

    public static String supervisorJob(String priority) {
        return switch(priority) {
            case "ROUTINE" -> "supervisor.live";
            case "DISPATCH" -> "supervisor.dispatch";
            case "ESCALATION" -> "supervisor.dispute";
            default -> "supervisor.incident";
        };
    }

    public static Role inspect(FlowRun f,String actor) {
        var team=f.snapshot.definition();
        var role=team.roles().get(actor);
        var p=team.systemAgents();
        if(p==null || !INSPECTOR.equals(actor)) return role;
        boolean dispute=f.pendingInterventions.containsKey(f.node) || f.pendingInterventions.containsKey(f.node+"#delegated");
        boolean repeat=f.pendingCompletionBases.containsKey(f.node) || f.pendingCompletionBases.containsKey(f.node+"#delegated");
        String job="inspector.completion";
        if(p.routing() && p.maxEscalations()>0 && dispute)
            job=repeat && p.maxEscalations()>1?"inspector.critical":"inspector.deep";
        else if(repeat) job="inspector.evidence";
        return p.models().get(job).bind(role);
    }

    public static String audit(FlowRun f,String role,String kind,String runtime,String model,String effort) {
        var d=f.snapshot.definition();
        if(d.systemAgents()==null) return "";
        var decision=f.modelSelections.get(key(f,role));
        if(!system(d,role) && (decision==null || !"STAGE".equals(kind))) return "";
        String reason=decision!=null?decision.job()+" "+decision.basis():kind;
        if(INSPECTOR.equals(role)) reason=kind.equals("LIVE_REVIEW")?"五問建議":
                (f.pendingInterventions.containsKey(f.node)?"介入爭議重判":"完工證據核對");
        return "選模 "+reason+"，方案 "+d.systemAgents().profile()+"，請求 "+runtime+"/"+model+" "+Objects.toString(effort,"");
    }
}
