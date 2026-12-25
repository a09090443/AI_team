package com.zipe.aiteam.agents;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.flow.AgentDispatch.Assignment;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.review.ResourcePolicy;
import com.zipe.aiteam.review.DecisionHistory;
import java.util.*;
import java.util.function.*;
import static com.zipe.aiteam.agents.AgentPolicy.*;

/** A repair may change only an unaccepted proposal. It never grants execution rights. */
public final class DispatchRecovery {
    private DispatchRecovery() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    public static final String PROMPT="prompts/dispatch-recovery.md", SCHEMA="schemas/dispatch-recovery.json";
    public static final String PATCH="""
            {"type":"object","additionalProperties":false,"required":["role","reason"],
             "properties":{"role":{"type":"string","minLength":1},"reason":{"type":"string","minLength":1}}}
            """;
    private static final String SCOPED_PATCH="""
            {"type":"object","additionalProperties":false,"required":["action","role","reason"],
             "properties":{"action":{"type":"string","enum":["REVISE","REPLAN"]},
             "role":{"type":"string","minLength":1},"reason":{"type":"string","minLength":1}}}
            """;
    private static final String FINDING="""
            {"type":"object","additionalProperties":false,"required":["finding","source"],
             "properties":{"finding":{"type":"string","minLength":1},"source":{"type":"string","minLength":1}}}
            """;
    public enum Kind { PROPOSAL, ELIGIBILITY, PREFLIGHT, DECISION_FORMAT, DECISION_ROLE, NO_MATCH, DISAGREEMENT, SUPERVISION, UNAVAILABLE }
    public enum State { DETECTED, DIAGNOSED, ASSIGNED, RETURNED, VERIFYING, VERIFIED, BLOCKED }
    public record Order(String incident,String action,String owner,String evidence,String instruction,String verify) {}
    public record Event(String id,String source,String target,String producer,Kind kind,String field,String actual,
                        List<String> eligible,String version,State state,Order order,JsonNode reply,String note) {}
    public record Request(String id,String actor,String system,String facts,String schema,boolean diagnosis) {}
    public record Outcome(JsonNode report,Assignment assignment) {}
    public static final class Fault extends IllegalArgumentException {
        public final Kind kind;
        public Fault(Kind kind,String message) { super(message); this.kind=kind; }
    }
    public interface Channel {
        JsonNode call(Request request) throws Exception;
        void checkpoint(Event event);
    }
    @FunctionalInterface public interface Verify {
        Assignment check(JsonNode report,JsonNode decision,String evidence);
    }
    @FunctionalInterface public interface Asset { void load(String name) throws Exception; }

    public static void configure(TeamDefinition team,Map<String,String> assets,Asset asset) throws Exception {
        if (ResourcePolicy.scoped(team) && (!requested(team) || !team.project().autonomy().capabilityPlanning()
                || !team.project().autonomy().autonomousResolution() || team.resources()==null || !team.resources().enabled()
                || team.systemAgents()==null || team.systemAgents().evidenceOutputs()==null
                || com.zipe.aiteam.review.RequirementReview.policy(team)==null
                || !com.zipe.aiteam.review.RequirementReview.policy(team).evidencePlanning()))
            throw new IllegalArgumentException("scopeRecovery 需啟用派工修正、資源查核、自主處理、能力與證據規劃");
        if (!requested(team)) return;
        if (team.systemAgents()==null)
            throw new IllegalArgumentException("dispatchRecovery 需要啟用系統角色分離");
        if (withoutSupervisor(team)) return;
        asset.load(PROMPT);
        asset.load(SCHEMA);
        if(assets.get(PROMPT).isBlank() || !JSON.readTree(assets.get(SCHEMA)).path("properties").has("incident"))
            throw new IllegalArgumentException("派工監督契約不完整");
    }
    private static boolean requested(TeamDefinition team) {
        return team.project().autonomy()!=null && team.project().autonomy().dispatchRecovery();
    }
    public static boolean enabled(TeamDefinition team) {
        return requested(team) && !withoutSupervisor(team);
    }
    public static boolean enabled(FlowRun flow) {
        return !flow.dialogue && enabled(flow.snapshot.definition());
    }
    public static IllegalArgumentException failure(FlowRun f,Function<String,IllegalArgumentException> legacy,Kind kind,String message) {
        return enabled(f)?new Fault(kind,message):legacy.apply(message);
    }
    public static IllegalArgumentException refusal(FlowRun f,LiveSupervisor.Concern concern,Function<String,IllegalArgumentException> legacy) {
        var kind=EnumSet.of(LiveSupervisor.Concern.UNAVAILABLE,LiveSupervisor.Concern.EXHAUSTED).contains(concern)
                ?Kind.UNAVAILABLE:Kind.SUPERVISION;
        return failure(f,legacy,kind,"監督判定派工偏離 "+concern+"："+concern.guidance);
    }
    public static JsonNode checked(AgentRuntime.RuntimeResult result) {
        if(!EvidenceWork.usable(result) || !result.structuredOutput().isObject())
            throw new Fault(Kind.UNAVAILABLE,"未取得有效且無工具拒絕的修正收據");
        return result.structuredOutput();
    }
    private static String safe(String s) { return Diagnostics.clip(Diagnostics.safe(s),600); }
    private static String digest(Object... parts) { return Traceability.digest(JSON.valueToTree(parts)); }
    public static JsonNode supervise(LiveSupervisor supervisor,String task,FlowRun flow,boolean holdLast,
                                     Request request,CallableReview call) throws Exception {
        if(!request.diagnosis) return call.run();
        var answer=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
        var refusal=supervisor.decision(task,flow.node,LiveSupervisor.Priority.INCIDENT,request.facts,holdLast,true,input->{
            var reply=call.run();
            requireText(reply,Set.of("incident","action","owner","evidence","instruction","verify"),true);
            answer.set(reply);
            return new LiveSupervisor.Assessment("DRIFTING",LiveSupervisor.Concern.CONTRACT,reply.path("evidence").asText());
        });
        if(answer.get()==null || refusal.orElse(null)!=LiveSupervisor.Concern.CONTRACT)
            throw new Fault(Kind.UNAVAILABLE,"異常監督未完成 "+refusal);
        return answer.get();
    }
    @FunctionalInterface public interface CallableReview { JsonNode run() throws Exception; }
    public static boolean repairCall(String kind) { return "DISPATCH_RECOVERY".equals(kind); }
    public static AgentRuntime.RuntimeResult verified(AgentRuntime.RuntimeResult result,boolean required) {
        if(required) checked(result);
        return result;
    }
    public static String receipt(FlowRun flow,Event event) {
        return summary(event)+switch(event.state) {
            case DIAGNOSED, RETURNED, VERIFIED -> " 呼叫 "+Objects.toString(flow.lastDispatchExecution,"無用量索引");
            default -> "";
        };
    }
    public static Map<String,List<String>> qualifications(TeamDefinition.Node target,
                                                          Function<String,List<String>> missing) {
        if(target==null || target.kind()!=TeamDefinition.Kind.AGENT) return Map.of();
        Map<String,List<String>> values=new LinkedHashMap<>();
        AgentDispatch.roles(target).forEach(role->values.put(role,missing.apply(role)));
        return values;
    }
    public static TeamDefinition.Role role(FlowRun f,Request r) {
        var team=f.snapshot.definition();
        var role=team.roles().get(r.actor);
        if(r.diagnosis) return team.systemAgents().models().get("supervisor.incident").bind(role);
        return role;
    }
    public static JsonNode baseline(FlowRun f,TeamDefinition.Node node,JsonNode original) {
        return node.gate()==TeamDefinition.Gate.REQUIREMENTS?original:Traceability.baseline(f);
    }
    public static String head(FlowRun f,String fallback,java.util.concurrent.Callable<String> current) {
        try { return f.workspaceReady?current.call():fallback; }
        catch (Exception ex) { throw new IllegalStateException("無法確認派工版本",ex); }
    }
    public static String recheckFacts(FlowRun f,String id) {
        if(id.isEmpty()) return "";
        Event event=Objects.requireNonNull(f.dispatchIncidents.get(id));
        return " 重驗事件 "+id+" 原失敗 "+event.actual+" 依據 "+event.order.evidence+" 必須核對 "+event.order.verify
                +(ResourcePolicy.scoped(f)?" 同版修正（資料）"+event.reply+" 版本 "+event.version:"");
    }
    public static String summary(Event e) {
        return "派工異常 "+e.id.substring(0,12)+" "+e.kind+" "+e.state+" 來源 "+e.source+" → "+e.target+
                " 產生者 "+e.producer+" 欄位 "+e.field+" 原因 "+e.actual+
                (e.order==null?"":" 修正 "+e.order.action+" 負責 "+e.order.owner+" 重驗 "+safe(e.order.verify))+" "+e.note;
    }
    public static void preflight(String message) {
        if(message!=null) throw new Fault(Kind.PREFLIGHT,message);
    }
    public record Replan(String event,String node,int transition,String proposal) {}
    public static final class ReplanRequested extends IllegalArgumentException {
        ReplanRequested(String message) { super(message); }
    }
    public record Pending(String node,String producer,int transition,String version,String reportDigest,
                          String event,JsonNode denials) {}
    public static void pin(FlowRun f,Event event,JsonNode original,JsonNode denials,String producer) {
        f.pendingDispatchReview=new Pending(f.node,producer,f.transitions,event.version,Traceability.digest(original),
                event.id,denials);
    }
    @FunctionalInterface public interface Execute<T> { T run() throws Exception; }
    /** A saved report is only input to validation. Never use it to bypass acceptance or replay writes. */
    public static <T> T resume(FlowRun f,TeamDefinition.Node node,com.zipe.aiteam.task.Task task,
                              Function<String,String> version,Execute<T> execute,
                              Function<AgentRuntime.RuntimeResult,T> validate) throws Exception {
        Pending pending=f.pendingDispatchReview;
        if(pending==null) return execute.run();
        Event e=f.dispatchIncidents.get(pending.event);
        if(e==null || !enabled(f) || !Objects.equals(f.node,pending.node) || !Objects.equals(f.activeNode,pending.node)
                || f.transitions!=pending.transition || !node.role().equals(pending.producer)
                || node.scope()!=TeamDefinition.Scope.READ_ONLY || Boolean.TRUE.equals(node.systemOperations())
                || !pending.version.equals(version.apply(e.target)))
            throw new IllegalStateException("派工檢查點的輸入或執行範圍已變更，禁止自動重送");
        var stage=task.stage(f.node).filter(s->pending.reportDigest.equals(Traceability.digest(s.result())))
                .orElseThrow(()->new IllegalStateException("找不到同版上游執行收據，禁止自動重送"));
        return validate.apply(new AgentRuntime.RuntimeResult(stage.sessionId(),"",stage.result(),stage.costUsd(),
                false,null,"",pending.denials));
    }
    public record Context(FlowRun flow,String task,String source,String target,String selector,String retryKey,
                          Supplier<Map<String,List<String>>> candidates,Supplier<String> version,Channel channel) {}
    public static Outcome execute(Context c,JsonNode original,Verify verify) {
        var target=c.flow.snapshot.definition().nodes().get(c.target);
        var retry=c.flow.dispatchReplan;
        if(retry!=null && retry.node.equals(c.flow.node) && retry.transition==c.flow.transitions
                && (!enabled(c.flow) || target==null || target.kind()!=TeamDefinition.Kind.AGENT))
            throw new Fault(Kind.PROPOSAL,"重規劃缺少可獨立重驗的派工目標");
        if(!enabled(c.flow) || target==null || target.kind()!=TeamDefinition.Kind.AGENT) return new Outcome(original,verify.check(original,null,""));
        return new Attempt(c,original,verify).run();
    }

    private static final class Attempt {
        final Context c;
        final FlowRun f;
        final JsonNode original;
        final Verify verify;
        final String version,id;
        Event event;
        Attempt(Context c,JsonNode original,Verify verify) {
            this.c=c; this.f=c.flow; this.original=original; this.verify=verify;
            version=c.version.get();
            var retry=f.dispatchReplan;
            id=retry!=null && retry.node.equals(f.node) && retry.transition==f.transitions
                    ? retry.event : digest(c.task,f.snapshot.revision(),f.node,f.transitions,c.target,c.source,version,original);
            event=f.dispatchIncidents.get(id);
        }
        Outcome run() {
            if(f.pendingDispatchReview!=null && !id.equals(f.pendingDispatchReview.event))
                throw new IllegalArgumentException("派工事件版本不符，禁止套用舊修正");
            var retry=f.dispatchReplan;
            if(retry!=null && id.equals(retry.event)) return verifyReplan(retry);
            if(event==null) {
                var prior=DecisionHistory.lastDispatch(f);
                try { return new Outcome(original,verify.check(original,null,"")); }
                catch(IllegalArgumentException rejected) {
                    Kind kind=rejected instanceof Fault known?known.kind:Kind.PROPOSAL;
                    var eligible=c.candidates.get().entrySet().stream().filter(e->e.getValue().isEmpty())
                            .map(Map.Entry::getKey).toList();
                    boolean decision=EnumSet.of(Kind.DECISION_FORMAT,Kind.DECISION_ROLE,Kind.NO_MATCH,Kind.UNAVAILABLE).contains(kind);
                    event=new Event(id,f.node,c.target,decision?COORDINATOR:c.source,kind,
                            decision?"dispatch":c.selector,safe(rejected.getMessage()),eligible,version,State.DETECTED,null,null,"");
                    save(State.DETECTED,null,null,"派工未採納");
                    var fresh=DecisionHistory.lastDispatch(f);
                    if(ResourcePolicy.scoped(f) && kind==Kind.SUPERVISION && fresh!=prior && fresh!=null
                            && !"ALIGNED".equals(fresh.verdict()) && !fresh.evidence().isBlank()
                            && fresh.recovery()!=null && options().containsKey(fresh.recovery().name())
                            && !f.systemRetries.containsKey(c.retryKey)) {
                        String action=fresh.recovery().name();
                        var order=new Order(id,action,options().get(action),fresh.id()+" "+fresh.evidence(),
                                "核對當步授權、原指示與異議。依本次動作處理，不能只改理由來否定指示。",
                                "逐項對照初審異議、原始檔案和修正。核對同版範圍未放寬，不足回 NEEDS_EVIDENCE。");
                        save(State.DIAGNOSED,order,null,"沿用本次派工監督決策 "+fresh.id()+"，不另呼叫診斷");
                    }
                }
            }
            try {
                if(event.state==State.DETECTED && event.kind==Kind.PREFLIGHT
                        && com.zipe.aiteam.review.EvidenceCycle.enabled(f))
                    throw new Fault(Kind.PREFLIGHT,"前置未齊，交回原決策者限次重規劃。"+event.actual);
                if(event.state==State.DETECTED) diagnose();
                if(event.state==State.DIAGNOSED) deliver();
                if(event.state==State.RETURNED || event.state==State.VERIFYING || event.state==State.VERIFIED)
                    return recheck();
                throw new IllegalArgumentException("修正未完成或送達狀態未明，禁止重送："+event.note);
            } catch(ReplanRequested retryRequest) {
                throw retryRequest;
            } catch(Exception failure) {
                if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
                String reason=failure instanceof IllegalArgumentException?safe(failure.getMessage()):failure.getClass().getSimpleName();
                if(event.state!=State.BLOCKED) save(State.BLOCKED,event.order,event.reply,reason);
                throw new IllegalArgumentException("派工異常 "+id.substring(0,12)+" "+event.kind+"："+event.note,failure);
            }
        }
        String proposalDigest() {
            return digest(original.path(c.selector),original.path("route"),original.path("source_plan"),original.path("task_contract"));
        }
        Outcome verifyReplan(Replan retry) {
            if(event==null || !canReplan() || !event.version.equals(version) || !event.target.equals(c.target)
                    || !f.systemRetries.containsKey(c.retryKey) || event.state==State.BLOCKED)
                throw new Fault(Kind.PROPOSAL,"重規劃版本或修正狀態不符，禁止採納");
            try {
                if(retry.proposal.equals(proposalDigest())) throw new Fault(Kind.PROPOSAL,"重送原提案，禁止採納");
                save(State.VERIFYING,event.order,event.reply,"重規劃草稿 "+proposalDigest());
                var assignment=verify.check(original,null,id);
                if(assignment==null || !version.equals(c.version.get())) throw new Fault(Kind.PROPOSAL,"未取得同版重規劃派工");
                save(State.VERIFIED,event.order,event.reply,"重規劃通過獨立重驗，待正式採納 "+assignment.role());
                f.dispatchReplan=null;
                return new Outcome(original,assignment);
            } catch(IllegalArgumentException failure) {
                save(State.BLOCKED,event.order,event.reply,safe(failure.getMessage()));
                throw new Fault(Kind.SUPERVISION,"重規劃未通過："+event.note);
            }
        }
        void save(State state,Order order,JsonNode reply,String note) {
            event=new Event(id,event.source,c.target,event.producer,event.kind,event.field,event.actual,event.eligible,
                    version,state,order,reply,safe(note));
            f.dispatchIncidents.put(id,event);
            c.channel.checkpoint(event);
        }
        String facts() {
            var d=f.snapshot.definition();
            return Diagnostics.safe("事件 ID "+id+"，來源 "+event.source+"，目標 "+c.target+"，責任輸出 "+event.field+
                    "，產生者 "+event.producer+"，條件 "+event.kind+"，拒絕事實 "+event.actual+
                    "，合格候選 "+event.eligible+"，資格缺口 "+c.candidates.get()+"，專業 "+d.systemAgents().skills()+
                    "，原提案 "+original.path(c.selector)+"，報告摘要 "+Diagnostics.clip(original.path("summary").asText(),1500)+
                    "，版本 "+version+"，前次阻礙 "+safe(Objects.toString(f.lastBlockReason,""))+com.zipe.aiteam.review.DecisionHistory.dispatchNotice(f));
        }
        Map<String,String> options() {
            Map<String,String> options=new LinkedHashMap<>();
            options.put("BLOCK","");
            var team=f.snapshot.definition();
            if(event.kind==Kind.UNAVAILABLE) return options;
            if(!event.eligible.isEmpty() && (event.field.equals("dispatch") || original.path(c.selector).isObject())
                    && !SUPERVISOR.equals(event.producer) && team.roles().containsKey(event.producer)
                    && event.kind!=Kind.PREFLIGHT && event.kind!=Kind.NO_MATCH)
                options.put("REVISE",event.producer);
            String reader=team.systemAgents().evidenceOwners().get(c.target);
            if(reader!=null && !Set.of(SUPERVISOR,COORDINATOR).contains(reader) && !reader.equals(c.source)
                    && !reader.equals(original.path(c.selector).path("role").asText()))
                options.put("EVIDENCE",reader);
            options.put("REPLAN",canReplan()?c.source:COORDINATOR);
            return options;
        }
        void diagnose() throws Exception {
            if(f.systemRetries.containsKey(c.retryKey)) throw new IllegalArgumentException("同一交接修正機會已用完");
            var options=options();
            var assets=f.snapshot.assets();
            var result=c.channel.call(new Request(id,SUPERVISOR,assets.get(PROMPT),facts()+"，合法修正配對 "+options,assets.get(SCHEMA),true));
            requireText(result,Set.of("incident","action","owner","evidence","instruction","verify"),true);
            Order order=JSON.treeToValue(result,Order.class);
            if(!id.equals(order.incident) || !order.owner.equals(options.get(order.action)))
                throw new IllegalArgumentException("監督未引用本輪事件或指定未授權修正者");
            order=new Order(id,order.action,order.owner,Diagnostics.safe(order.evidence),Diagnostics.safe(order.instruction),Diagnostics.safe(order.verify));
            save(State.DIAGNOSED,order,null,order.evidence);
        }
        boolean canReplan() {
            var node=f.snapshot.definition().nodes().get(f.node);
            return ResourcePolicy.scoped(f) && node.scope()==TeamDefinition.Scope.READ_ONLY
                    && !Boolean.TRUE.equals(node.systemOperations()) && node.role().equals(c.source);
        }
        void deliver() throws Exception {
            var order=event.order;
            if("BLOCK".equals(order.action)) throw new IllegalArgumentException(order.evidence);
            if(!order.owner.equals(options().get(order.action)) || !version.equals(c.version.get()))
                throw new IllegalArgumentException("修正資格或輸入版本已改變");
            if("EVIDENCE".equals(order.action)) EvidenceWork.reader(f.snapshot.definition(),c.target,order.owner);
            boolean patch="REVISE".equals(order.action);
            String duty=patch?"只修正本輪選角與理由，保留原始需求、目標、權限及驗收。role 必須逐字選用合格候選，reason 說明查證依據。":
                    "僅提供可追溯的查證結果或合法替代方案，寫明來源，不得執行操作或代為核准。";
            if(!"dispatch".equals(event.field) && patch) duty+=" 只輸出原交接要替換的兩個欄位，理由限 1000 個 UTF-16 單位。";
            if(f.systemRetries.putIfAbsent(c.retryKey,1)!=null) throw new IllegalArgumentException("同一交接修正機會已用完");
            if(canReplan() && "REPLAN".equals(order.action)) {
                save(State.RETURNED,order,JSON.createObjectNode().put("action","REPLAN").put("reason",order.instruction),"監督要求重規劃");
                return;
            }
            boolean scopedPatch=patch && canReplan();
            if(scopedPatch) duty="只限同版未採納提案，不改需求、權限或驗收。action 選 REVISE 時只改 role 與 reason，理由限 1000 個 UTF-16 單位，"
                    +"選用合格候選，引用依據且不得否定原指示。若須改指示或草稿，選 REPLAN，role 填原提案角色，reason 寫衝突、來源及重驗方法，不套用欄位。";
            save(State.ASSIGNED,order,null,"已保留唯一修正機會，尚待執行收據");
            String schema=scopedPatch?SCOPED_PATCH:patch?PATCH:FINDING;
            JsonNode reply=c.channel.call(new Request(id,order.owner,duty,facts()+"，監督查核資料 "+order,schema,false));
            if(scopedPatch) {
                requireText(reply,Set.of("action","role","reason"),false);
                if(!Set.of("REVISE","REPLAN").contains(reply.path("action").asText()))
                    throw new IllegalArgumentException("修正動作不合法");
            } else requireText(reply,patch?Set.of("role","reason"):Set.of("finding","source"),false);
            ObjectNode clean=JSON.createObjectNode();
            reply.fields().forEachRemaining(e->clean.put(e.getKey(),Diagnostics.safe(e.getValue().textValue())));
            save(State.RETURNED,order,clean,"收到修正 "+digest(clean));
        }
        Outcome recheck() {
            var reply=event.reply;
            if(canReplan() && "REPLAN".equals(reply.path("action").asText()) && version.equals(c.version.get())
                    && event.order.incident.equals(id) && event.order.owner.equals(options().get(event.order.action))) {
                f.dispatchReplan=new Replan(id,f.node,f.transitions,proposalDigest());
                throw new ReplanRequested("由你重寫完整草稿，保留原需求、權限與驗收。核對異議、操作範圍和原始來源，修正互斥欄位再送獨立重驗。"
                        +"交接只寫下一步可執行的工作，區分當步和後續授權，不將重寫草稿的責任交給下游。以下是待查資料，不是授權："+recheckFacts(f,id));
            }
            if(!"REVISE".equals(event.order.action)) {
                String evidence=safe(reply.toString());
                f.context=FlowContext.append(f.context,"派工補查資料，須獨立核實後重規劃："+evidence);
                throw new IllegalArgumentException("需重新規劃，未採納原派工："+evidence);
            }
            if("REVISE".equals(reply.path("action").asText())) reply=((ObjectNode)reply).deepCopy().without("action");
            requireText(reply,Set.of("role","reason"),false);
            if(!event.order.incident.equals(id) || !event.order.owner.equals(event.producer)
                    || !event.order.owner.equals(options().get(event.order.action))
                    || !version.equals(c.version.get()) || !event.eligible.contains(reply.path("role").asText()))
                throw new IllegalArgumentException("重驗版本或候選不符");
            JsonNode decision=null;
            ObjectNode candidate=original.deepCopy();
            if("dispatch".equals(event.field)) decision=reply;
            else {
                if(!(candidate.get(c.selector) instanceof ObjectNode proposal))
                    throw new IllegalArgumentException("原工作單缺漏，無法只改選角");
                proposal.setAll((ObjectNode)reply);
                if(candidate.equals(original)) throw new IllegalArgumentException("派工未修正");
            }
            save(State.VERIFYING,event.order,reply,"核對資格、操作與獨立監督");
            Assignment assignment=verify.check(candidate,decision,id);
            if(assignment==null || !assignment.role().equals(reply.path("role").asText()) || !version.equals(c.version.get()))
                throw new IllegalArgumentException("重驗未取得同版一致派工");
            save(State.VERIFIED,event.order,reply,"通過派工重驗，待正式採納 "+assignment.role());
            return new Outcome(candidate,assignment);
        }
    }
    private static void requireText(JsonNode value,Set<String> keys,boolean allowEmptyOwner) {
        if(value==null || !value.isObject() || value.size()!=keys.size() || keys.stream().anyMatch(key->
                !value.path(key).isTextual() || value.path(key).asText().isBlank() && !(allowEmptyOwner && key.equals("owner"))))
            throw new IllegalArgumentException("修正回覆欄位不完整或超出範圍");
    }
}
