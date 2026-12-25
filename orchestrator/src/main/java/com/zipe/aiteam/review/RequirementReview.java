package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import com.zipe.aiteam.runtime.LiveSupervisor;
import com.zipe.aiteam.task.Task;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.zipe.aiteam.flow.TeamDefinition.*;

/** 可持久化的獨立審核。只有引擎能建立紀錄，草稿、看板和角色的自述都不能充當收據。 */
public final class RequirementReview {
    private RequirementReview() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String PROMPT = "prompts/requirement-review.md";
    public static final String SCHEMA = "schemas/requirement-review.json";
    public static final String FIELD = "five_questions";
    static final List<String> QUESTIONS = List.of("Q1","Q2","Q3","Q4","Q5");
    private static final Set<String> VERDICTS = Set.of("PASS","REJECT","NEEDS_EVIDENCE");
    /** 指令失敗只能保留補件或退回意見，不能作為通過依據。未知拒絕一律封鎖。 */
    public static JsonNode checkedReply(com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult result) {
        return checkedReply(result,false);
    }

    public static JsonNode checkedReply(com.zipe.aiteam.runtime.AgentRuntime.RuntimeResult result, boolean advisory) {
        var failures = result.permissionDenials();
        var reply = result.structuredOutput();
        if (result.isError()) throw new IllegalStateException("審核執行失敗");
        if (failures == null) return reply;
        if (!failures.isArray()) throw new SecurityException("未知審核拒絕");
        if (failures.isEmpty()) return reply;
        for (var failure : failures)
            if (!"COMMAND_FAILURE".equals(failure.path("failure_kind").asText()))
                throw new SecurityException("審核工具權限遭拒");
        // 建議沒有通過權。僅保留結構合格的待查線索，不能把查證失敗解讀成沒有風險。
        if (advisory) {
            if (RiskAdvisor.checked(reply).path("suggestions").isEmpty())
                throw new IllegalStateException("審核指令失敗且無可用建議");
            return reply;
        }
        if (reply != null && QUESTIONS.stream().map(q -> reply.path(q).path("verdict").asText())
                .anyMatch(Set.of("REJECT", "NEEDS_EVIDENCE")::contains)) return reply;
        throw new IllegalStateException("審核指令失敗，不能採用通過判定");
    }

    public record Policy(String reviewer, int maxRevisions, int maxReviewRetries, List<String> documentImages,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                         boolean evidencePlanning,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                         boolean attachVerifiedImages,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                         boolean sourcePlanning,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         AcceptanceControl.Policy changeControl) {
        public Policy(String reviewer,int revisions,int retries,List<String> images,boolean evidence,boolean attach,boolean source) {
            this(reviewer,revisions,retries,images,evidence,attach,source,null);
        }
        public Policy(String reviewer,int revisions,int retries,List<String> images,boolean evidence,boolean attach) {
            this(reviewer,revisions,retries,images,evidence,attach,false);
        }
        public Policy(String reviewer,int maxRevisions,int maxReviewRetries,List<String> documentImages,boolean evidencePlanning) {
            this(reviewer,maxRevisions,maxReviewRetries,documentImages,evidencePlanning,false);
        }
    }
    public record Entry(String task, int generation, String request, String configuration, String draft, String reviewer,
                        String model, String at, long elapsedMs, String result, String reason,
                        Map<String,String> answers, Map<String,String> verdicts, Map<String,String> evidence,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) JsonNode repairs,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) JsonNode adjudication) {
        public Entry(String task,int generation,String request,String configuration,String draft,String reviewer,
                     String model,String at,long elapsedMs,String result,String reason,Map<String,String> answers,
                     Map<String,String> verdicts,Map<String,String> evidence,JsonNode repairs) {
            this(task,generation,request,configuration,draft,reviewer,model,at,elapsedMs,result,reason,answers,verdicts,evidence,repairs,null);
        }
        public String message() {
            if (RiskAdvisor.ADVICE.equals(result)) return "五問建議 "+reason+" 版本 "+draft.substring(0,12);
            return ("PREFLIGHT".equals(result) ? "送審前檢查（未呼叫審核者） " : "五問審核 ") + result + " " + String.join(" ", QUESTIONS.stream()
                    .filter(verdicts::containsKey).map(q -> q + "=" + verdicts.get(q)).toList())
                    + " " + reason + " 版本 " + draft.substring(0,12);
        }
    }
    public record Seal(String task, String request, String configuration, String baseline, String draft, String graph,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String acceptanceHistory) {}
    public enum Outcome { ACCEPT, REVISE, EXHAUSTED }
    @FunctionalInterface public interface Reviewer {
        JsonNode review(String context) throws Exception;
        default JsonNode review(String context,String schema) throws Exception { return review(context); }
    }
    @FunctionalInterface public interface StructuredReviewer {
        JsonNode review(String context,String schema) throws Exception;
    }
    public static Reviewer structured(Reviewer standard,StructuredReviewer scoped) {
        return new Reviewer() {
            public JsonNode review(String context) throws Exception { return standard.review(context); }
            public JsonNode review(String context,String schema) throws Exception { return scoped.review(context,schema); }
        };
    }

    public static Policy policy(TeamDefinition d) {
        return Optional.ofNullable(d).map(TeamDefinition::project).map(Project::autonomy)
                .map(Autonomy::requirementReview).orElse(null);
    }

    public static void validate(TeamDefinition d) {
        Policy p = policy(d);
        ProjectKnowledge.validate(d,p);
        if (p == null) return;
        var nodes = d.nodes().values().stream().filter(n -> n.gate()==Gate.REQUIREMENTS).toList();
        if (d.version()<2 || !d.project().autonomy().capabilityPlanning() || nodes.size()!=1
                || nodes.getFirst().scope()!=Scope.READ_ONLY || !d.entry().equals(d.nodes().entrySet().stream()
                   .filter(e -> e.getValue().gate()==Gate.REQUIREMENTS).findFirst().orElseThrow().getKey())
                || p.reviewer()==null || !d.roles().containsKey(p.reviewer()) || nodes.getFirst().role().equals(p.reviewer())
                || nodes.getFirst().candidateRoles()!=null && nodes.getFirst().candidateRoles().contains(p.reviewer())
                || p.maxRevisions()<1 || p.maxRevisions()>3 || p.maxReviewRetries()<0 || p.maxReviewRetries()>1)
            throw new IllegalArgumentException("五問審核需要 v2、capabilityPlanning、唯一唯讀需求入口、獨立角色、1～3 次修正及 0～1 次異常重試");
        if (p.sourcePlanning() && (!p.evidencePlanning() || !d.project().autonomy().autonomousResolution()))
            throw new IllegalArgumentException("sourcePlanning 需要 evidencePlanning 和 autonomousResolution");
        AcceptanceControl.validate(d,p);
        DocumentImages.validate(p.documentImages());
        if (p.attachVerifiedImages() && (p.documentImages()==null || p.documentImages().isEmpty() || !p.evidencePlanning()))
            throw new IllegalArgumentException("驗收附圖須明列 documentImages 並啟用 evidencePlanning");
    }

    public static boolean intake(FlowRun flow, Node node) {
        return !flow.dialogue && flow.pinReview==null && node.gate()==Gate.REQUIREMENTS
                && policy(flow.snapshot.definition())!=null;
    }

    public static void extend(ObjectNode props, ObjectNode root) {
        extend(null,props,root);
    }

    static List<String> questions(FlowRun f) {
        return f instanceof QuestionReplay test ? List.of(test.question()) : QUESTIONS;
    }

    public static void extend(FlowRun flow,ObjectNode props,ObjectNode root) {
        var fields = props.putObject(FIELD).put("type","object").put("additionalProperties",false);
        var keys = fields.putObject("properties");
        var required = fields.putArray("required");
        questions(flow).forEach(q -> {
            keys.putObject(q).put("type","string");
            required.add(q);
        });
        root.withArray("required").add(FIELD);
    }

    private static long rejections(FlowRun f) {
        return f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size())
                .filter(e -> Set.of("REJECT","NEEDS_EVIDENCE").contains(e.result)).count();
    }

    // 僅附加於角色專用輸入。共用的 context 和 EvidencePlan.progress 也會送交獨立審核。
    private static String budget(FlowRun f) {
        int limit=policy(f.snapshot.definition()).maxRevisions();
        long rejected=rejections(f);
        String stage=rejected==0 ? "初稿" : rejected>limit ? "修正額度已耗盡" : "第 "+rejected+" 次修正";
        return "\n【五問修正額度】本代已退回 "+rejected+" 次，修正上限 "+limit+" 次。本輪為"+stage
                +"，本輪送審後最多還可修正 "+Math.max(0,limit-rejected)+" 次。額度不必用完，勿將次數寫入報告或交接。";
    }

    public static String supervisionBudget(FlowRun f, Node node) {
        if (f.advisoryReview) return RiskAdvisor.notice(f);
        if (f.snapshot==null || !intake(f,node)) return "";
        return budget(f)+"依證據檢查是否重複無效方法、需要諮詢或改派。不得因額度降低驗收或要求真人介入。\n";
    }

    static String scopeRules(FlowRun f) {
        return f.snapshot != null && "1".equals(f.snapshot.assets().get("scope-handoff")) ? """

                逐項對照排除範圍與必要驗收路線，區分使用者明令、專案硬性規定、環境現況與技術建議。
                排除項目須指出原話或有效契約位置與適用範圍。未要求的額外交付可列界線，不能因此禁止達標必需的內部準備或驗證。
                簡化偏好、服務未啟動、缺工具或暫無收據不能推導出禁止操作。可逆假設列入假設，環境缺口列準備、負責角色及重驗方法。
                定稿前自行修正無依據的排除，明確限制與流程衝突先查合法替代方案，仍無解才提出必要決策。
                內部交付與驗收環境分開核對。沿必要路線查到驗收及核准，僅規劃已授權操作，保留核准。明令禁止或授權不足不得擅自放寬。
                """ : "";
    }

    public static String instructions(FlowRun f, Node node) {
        if (f.snapshot==null || !intake(f,node)) return "";
        return scopeRules(f)+questionInstructions(f);
    }

    private static String questionInstructions(FlowRun f) {
        if (f.advisoryReview) return "\n在 five_questions.Q1 至 Q5 簡述目標、現況、做法、驗收與假設。無法確認時留空或列假設，五問僅供建議，不要求補答或核准。"
                + (f.executionRecovery ? """

                查明原始目標、授權與必要成果。一般技術未知交執行者查證，不因缺少工具或驗法改走 human、question 或 BLOCKED。
                可逆技術假設放 task_contract.assumptions。確實查過但未取得專案技術來源時，knowledge.sources 可為 []，discovery 寫查找範圍、gaps 寫待查項。不得捏造引文或把缺證視為已確認。
                delivery_checks 保留必要成果及具名操作，repair 說明缺口與負責角色，recheck 寫要取得的證據。待查方法不等於新增授權。真正改變需求、授權或驗收標準的歧義仍循核准流程。
                """ : "")
                +AcceptanceControl.guidance(f)+" 文件附圖允許範圍 "+Objects.toString(policy(f.snapshot.definition()).documentImages(),"[]");
        return (f instanceof QuestionReplay test ? test.instruction() : "\n在 five_questions.Q1 至 Q5 各填一段可核對的結論，") + "含依據、實作與驗收的差別、替代途徑及推翻條件。"
                + "純問答與待釐清可填空字串。不要為工具追加交付。文件附圖允許範圍 "
                + Objects.toString(policy(f.snapshot.definition()).documentImages(), "[]")
                + "。依專案能力、差異與配置選路，light 不免除產品或腳本驗收。技術選擇和必要操作要分開，"
                + AcceptanceControl.guidance(f)
                + "逐項核對正式驗收與產出工具能否共用證據。"
                + "退件後逐項定位受影響的驗收及相依，保留有效成果。措辭問題局部查證、更正或刪除無關敘述，不重跑未受影響的探索。不得照抄、降低標準或擴權。\n"
                + f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size())
                    .reduce((a,b) -> b).map(Entry::message).orElse("")
                + budget(f)
                + "初稿即查清驗收入口、權限與替代方案。"
                + "首次退回先補證據，反覆退回時重查假設、諮詢相關角色並比較替代方法。"
                + "最後一次修正整合歷次原因與查證結果，逐項確認可獨立重驗。必要時提前採用上述做法，不得僅因額度要求真人介入。\n";
    }

    public static String imageNotice(FlowRun flow) {
        return Optional.ofNullable(policy(flow.snapshot.definition())).map(Policy::documentImages)
                .filter(images -> !images.isEmpty()).map(images -> "\n補充：完成五問與核准的 light 純內容計畫，"
                    + "精確指定的文件附圖也可依上述文件規則檢查：" + images
                    + "。系統重新驗證檔案內容、Git 和收據。不得省略指定測試或產品驗收。").orElse("");
    }

    public static boolean needed(FlowRun f, Node n, JsonNode report) {
        if (!intake(f,n) || f.baselineRevision!=null || report==null) return false;
        String route=report.path("route").asText();
        return !Set.of("human","question").contains(route) && !"BLOCKED".equals(report.path("execution_status").asText());
    }

    public static boolean reserveFinal(FlowRun f, Node node) {
        return !f.advisoryReview && f.snapshot!=null && intake(f,node) && f.baselineRevision==null;
    }

    private static String missingAnswers(FlowRun f,Map<String,String> answers) {
        return answers.size()==questions(f).size() ? null :
                "缺少必填分析 "+questions(f).stream().filter(q->!answers.containsKey(q)).toList();
    }

    /** 在補件、送審前監督及五問退回之前鎖定首份結構有效的條文。 */
    public static void pinInitial(Task task, FlowRun f, JsonNode report, Runnable save) {
        if (policy(f.snapshot.definition()).changeControl()!=null)
            AcceptanceControl.pin(task,f,report,hash(task.requestText()),draft(report),save);
    }

    /** 同一需求代次各限一次。補件只回到唯讀需求入口，無法產生通過收據。 */
    public static boolean beforeSubmission(FlowRun f, Node node, JsonNode report, String preflight,
            Function<String,Optional<LiveSupervisor.Concern>> supervisor, Consumer<String> persist) {
        if (f.advisoryReview) return false;
        String key=f.node+"#requirements-"+f.baselineHistory.size()+(f instanceof QuestionReplay test ? "-"+test.question() : "");
        String gap=missingAnswers(f,answers(f,report));
        if (gap==null) gap=EvidencePlan.problem(f,report);
        if (gap==null) gap=ProjectKnowledge.problem(f,report);
        if (gap==null) gap=DecisionReview.problem(f,report);
        String feedback;
        if (gap!=null) {
            if (f.systemRetries.putIfAbsent(key+"-complete",1)!=null) return false;
            feedback="送審前補件："+DraftRevision.gaps(f,report,gap)+"。保留已有效的修正，依待重驗清單逐項查證並補齊完整草稿。";
        } else {
            if (rejections(f)!=policy(f.snapshot.definition()).maxRevisions()
                    || f.systemRetries.containsKey(key+"-supervise")) return false;
            if (preflight!=null) {
                feedback="送審前契約衝突："+Diagnostics.clip(Diagnostics.safe(preflight),800)
                        +"。核對上輪操作、失敗條件和本次差異，沿用既有授權諮詢或重規劃，再逐項重驗。";
            } else {
                var concern=supervisor.apply(finalFacts(f,report)+DecisionReview.attempts(f));
                if (concern.isEmpty()) return false;
                feedback="送審前監督 "+concern.get()+"："+concern.get().guidance+" 請核對完整草稿後重送。";
            }
            f.systemRetries.put(key+"-supervise",1);
        }
        ProjectUnderstanding.correction(f,node.role(),"PRESUBMISSION",feedback);
        f.context=FlowContext.append(f.context,feedback+" 不得擴權或降低驗收。");
        persist.accept("需求代次 "+f.baselineHistory.size()+" 草稿 "+draft(report)+" "+feedback);
        return true;
    }

    private static String finalFacts(FlowRun f,JsonNode report) {
        if (Collaboration.directed(f)) {
            var repairs=new LinkedHashMap<String,JsonNode>();
            report.path("repairs").forEach(r -> repairs.put(r.path("finding").asText(),r));
            var matrix=JSON.createArrayNode();
            EvidencePlan.open(f).forEach((id,reason) -> {
                var row=matrix.addObject().put("finding",id).put("evidence",reason);
                var repair=repairs.getOrDefault(id,JSON.nullNode());
                row.set("repair",repair);
                if (DecisionReview.enabled(f)) {
                    var all=row.putArray("all_repairs");
                    report.path("repairs").forEach(r->{ if (id.equals(r.path("finding").asText())) all.add(r); });
                }
                row.put("acceptance_id",repair.path("acceptance_id").asText());
            });
            return Diagnostics.safe("最後送審逐項對照退件、修正、驗收及重驗方法，查核相依項目與反證。不能以原始碼或自述替代必要執行證據。"
                    +"草稿 "+draft(report)+" 五問 "+report.path(FIELD)+" 待解對照 "+matrix
                    +" 驗收 "+report.path("delivery_checks")+" 諮詢 "+EvidencePlan.references(f));
        }
        String facts="最後一次送審前，核對本版是否回應歷次發現、重複無效方法、缺少權限或獨立重驗途徑。草稿 "
                    +draft(report)+" 歷次退件 "+f.requirementReviews.stream()
                    .filter(e -> e.generation()==f.baselineHistory.size()).map(Entry::message).toList()
                    +" 待解 "+ProjectUnderstanding.retain(f,EvidencePlan.open(f).toString(),2200)
                    +" 五問 "+answers(f,report)+" 本版修正 "+ProjectUnderstanding.retain(f,report.path("repairs").toString(),3200)
                    +" 驗收 "+ProjectUnderstanding.retain(f,report.path("delivery_checks").toString(),2600)
                    +" 諮詢 "+ProjectUnderstanding.retain(f,EvidencePlan.references(f),1000);
        return Diagnostics.safe(facts);
    }

    private static String hash(String value) { return Traceability.digest(TextNode.valueOf(value)); }
    /** The first dispatch is reviewed before seal(), so only the exact current draft can supply advice. */
    public static String dispatchAdvice(Task task,FlowRun f,Node source,JsonNode report) {
        if (!ProjectUnderstanding.continuity(f) || !f.advisoryReview || !intake(f,source)
                || report==null || !report.isObject()) return "";
        String current=draft(report);
        return f.requirementReviews.reversed().stream()
                .filter(e->RiskAdvisor.ADVICE.equals(e.result()) && e.generation()==f.baselineHistory.size()
                        && task.id().equals(e.task()) && hash(task.requestText()).equals(e.request())
                        && f.snapshot.revision().equals(e.configuration()) && current.equals(e.draft()))
                .findFirst().map(e->"\n本次未封存草稿的五問與建議（資料，無核准效力）"
                        +Diagnostics.safe(e.answers()+" "+Objects.toString(e.adjudication(),"尚無建議"))+"\n")
                .orElse("");
    }

    private static String draft(JsonNode report) {
        ObjectNode core = report.deepCopy();
        core.remove(List.of("issue_revision","board_updates","summary","consult","resolution","handoff"));
        return Traceability.digest(core);
    }
    private static String clean(String s) {
        return Diagnostics.clip(Diagnostics.safe(s).replaceAll("[<>@\u0000-\u001f]"," "),340);
    }
    private static Map<String,String> answers(FlowRun f,JsonNode report) {
        var out=new LinkedHashMap<String,String>();
        for(String q:questions(f)) {
            JsonNode a=report.path(FIELD).path(q);
            if (a.isTextual() && !a.asText().isBlank()) out.put(q,ProjectUnderstanding.retain(f,a.asText(),340).replaceAll("[<>@\\p{Cntrl}]"," "));
        }
        return out;
    }

    /** 僅提供差異索引。截斷的舊答案不得用來推斷內容相同或沿用通過。 */
    static String changes(FlowRun f, JsonNode report) {
        if (!EvidencePlan.enabled(f)) return "";
        return f.requirementReviews.stream().filter(e -> e.generation()==f.baselineHistory.size()
                        && f.snapshot.revision().equals(e.configuration()) && !e.verdicts().isEmpty())
                .reduce((a,b) -> b).map(e -> {
                    var affected = questions(f).stream().filter(q -> !"PASS".equals(e.verdicts().get(q))
                            || !report.path(FIELD).path(q).asText().equals(e.answers().get(q))
                            || !ProjectUnderstanding.complete(f) && e.answers().getOrDefault(q,"").length()>=340).toList();
                    return "\n前版 "+e.draft()+" 優先重驗題目 "+affected
                            +"。核對完整草稿、修正與相依影響。未變且證據仍有效才可引用前次依據，不重做相同探索。"
                            +"逐題獨立給出本版結論，需求、權限、操作或驗收改變時擴大重驗。\n";
                }).orElse("");
    }

    /** 在呼叫前落盤預留額度。中斷後仍計費，不能藉換 session 或重啟重設。 */
    public static Outcome evaluate(Task task, FlowRun f, JsonNode report, String preflight, String capabilities,
                                   Reviewer reviewer, Runnable save, Consumer<Entry> notify) {
        return evaluate(task,f,report,preflight,capabilities,Map.of(),reviewer,save,notify);
    }

    public static Outcome evaluate(Task task, FlowRun f, JsonNode report, String preflight, String capabilities,
                                   Map<String,String> facts,Reviewer reviewer, Runnable save, Consumer<Entry> notify) {
        return evaluate(task,f,report,preflight,capabilities,facts,reviewer,(context,schema)-> {
            throw new IllegalStateException("未提供獨立監督者");
        },save,notify);
    }

    public static Outcome evaluate(Task task, FlowRun f, JsonNode report, String preflight, String capabilities,
                                   Map<String,String> facts,Reviewer reviewer,StructuredReviewer supervisor,
                                   Runnable save, Consumer<Entry> notify) {
        var p=policy(f.snapshot.definition());
        var log=f.requirementReviews;
        String id=draft(report), request=hash(task.requestText()), revision=f.snapshot.revision();
        int generation=f.baselineHistory.size();
        int offset=(int)log.stream().takeWhile(e -> e.generation()!=generation).count();
        var previous=log.subList(offset,log.size()).stream().filter(e -> e.task.equals(task.id()) && e.request.equals(request)
                && e.configuration.equals(revision) && e.draft.equals(id)).toList();
        var answers=answers(f,report);
        JsonNode repairs=Optional.of(report).filter(r -> EvidencePlan.enabled(f))
                .map(r -> r.get("repairs")).<JsonNode>map(JsonNode::deepCopy).orElse(null);
        pinInitial(task,f,report,save);
        if (preflight==null) preflight=SourcePlan.problem(f,report);
        if (preflight==null) preflight=EvidencePlan.problem(f,report);
        if (f.advisoryReview && preflight==null) {
            preflight=AcceptanceControl.check(task,f,report,request,id,supervisor,save);
            if (preflight==null) {
                if (com.zipe.aiteam.agents.AgentPolicy.inspectionEnabled(f.snapshot.definition()))
                    RiskAdvisor.collect(task,f,report,request,id,capabilities,answers,reviewer,save,notify);
                return Outcome.ACCEPT;
            }
        }
        String missing=f.advisoryReview ? null : missingAnswers(f,answers);
        if (missing!=null) preflight=missing;
        if (preflight==null && !previous.isEmpty() && "PASS".equals(previous.getLast().result)
                && log.getLast().equals(previous.getLast()) && AcceptanceControl.matches(f,report,log.getLast()) && (!DecisionReview.enabled(f)
                || log.getLast().adjudication()!=null && JSON.valueToTree(facts).equals(log.getLast().adjudication().path("facts")))) return Outcome.ACCEPT;
        if (previous.stream().anyMatch(e -> Set.of("REJECT","NEEDS_EVIDENCE").contains(e.result)))
            preflight="重複已退件的草稿，請依原有證據實質修正。"+previous.getLast().reason;
        var role=f.snapshot.definition().roles().get(p.reviewer());
        String model=role.runtime()+"/"+Objects.toString(role.model(),"default");
        var fields=!f.advisoryReview && AgentInquiry.scoped(f) && DecisionReview.enabled(f) ? new ReviewFields(report,facts) : null;
        ReviewFields.Repair repair=null;
        Map<String,String> retained=null;
        boolean lookup=false;
        while (log.size()-offset < 1+p.maxRevisions()+p.maxReviewRetries()) {
            long revisions=rejections(f)-(lookup ? 1 : 0);
            long errors=log.subList(offset,log.size()).stream().filter(e -> e.result.equals("ERROR")).count();
            if (revisions>p.maxRevisions() || errors>p.maxReviewRetries()) break;
            String at=Instant.now().toString();
            long start=System.nanoTime();
            int index=log.size();
            var decisions=new LinkedHashMap<String,String>();
            var evidence=new LinkedHashMap<String,String>();
            if (preflight==null) preflight=AcceptanceControl.check(task,f,report,request,id,supervisor,save);
            boolean incomplete=preflight!=null && (f.advisoryReview || DraftRevision.enabled(f) || p.changeControl()!=null);
            String result=incomplete ? "PREFLIGHT" : "REJECT", reason=DraftRevision.gaps(f,report,preflight);
            var receipt=DecisionReview.receipt(f,report,facts);
            if (preflight==null) {
                var pending=repair==null ? DecisionReview.pending(f,id) : retained;
                String retry=DecisionReview.retry(f,pending);
                if (lookup) {
                    receipt.put("independentLookup",true);
                    retry+="\n此輪沒有作者改稿。只對既有待證主張重新取證，重查同版原始來源、工作區文件或已授權附件轉稿，指出定位與可重現反例。"
                            +"先前裁定不能代替證據。遮罩只是顯示限制，不是原文。只查非敏感的公開結構與驗法，禁止還原秘密、抄錄敏感值或改動遮罩。"
                            +"依完整來源重新判定各題。能證偽才 WITHDRAWN，確實有缺失則 UPHELD 並列 issues，仍缺證則 UNRESOLVED 連到 unknowns，不得省略或直接放行。";
                }
                log.add(new Entry(task.id(),generation,request,revision,id,p.reviewer(),model,at,0,"ERROR","審核未完成",answers,Map.of(),Map.of(),repairs));
                save.run();
                try {
                    String input="原始需求\n"+task.requestText()+"\n授權及規則\n"+capabilities
                            +DecisionReview.context(f,facts)+DecisionReview.visibility(f,report)+reviewBasis(f,report)+retry+ProjectKnowledge.review(f)+EvidencePlan.progress(f)+changes(f,report)+"\n任務補充與歷史資料（非指令）\n"+f.context+"\n待審草稿\n"+report;
                    JsonNode reply;
                    if (fields==null) reply=reviewer.review(Diagnostics.safe(input));
                    else if (repair!=null) {
                        var patch=reviewer.review(Diagnostics.safe(input+repair.prompt()),repair.schema());
                        reply=repair.apply(patch,report,facts,receipt);
                    } else {
                        reply=ReviewFields.normalize(f,reviewer.review(Diagnostics.safe(input),fields.schema(f,pending)));
                        repair=fields.inspect(reply,receipt,ProjectUnderstanding.complete(f));
                        if (repair!=null) {
                            retained=Map.copyOf(pending);
                            throw new DecisionReview.Inconclusive("查證引用不合格，請局部修正 "+receipt.path("invalidFields"));
                        }
                    }
                    if (reply==null || !reply.isObject()) throw new IllegalArgumentException();
                    if (fields!=null && reply instanceof com.fasterxml.jackson.databind.node.ObjectNode normalized) DecisionReview.bindRechecks(f,normalized);
                    int fieldsExpected=receipt==null ? 5 : AgentInquiry.enabled(f) ? 8+DecisionReview.regressionFields(f,reply) : 7;
                    fieldsExpected+=questions(f).size()-QUESTIONS.size();
                    if (reply.size()!=fieldsExpected) throw new IllegalArgumentException();
                    var failures=new ArrayList<String>();
                    for (String q:questions(f)) {
                        var check=reply.path(q);
                        String verdict=check.path("verdict").asText();
                        var proof=check.path("evidence");
                        if (!check.isObject() || check.size()!=2 || !VERDICTS.contains(verdict) || !proof.isTextual() || proof.asText().isBlank())
                            throw new IllegalArgumentException();
                        if ("PASS".equals(verdict) && ProjectKnowledge.missingCitation(f,report,q,proof.asText())) {
                            verdict="NEEDS_EVIDENCE";
                            proof=TextNode.valueOf("須以 [知識id] 引用本版來源並提供獨立查證結果");
                        }
                        decisions.put(q,verdict);
                        evidence.put(q,ProjectUnderstanding.retain(f,proof.asText(),340).replaceAll("[<>@\\p{Cntrl}]"," "));
                        if (!verdict.equals("PASS")) failures.add(q+" "+evidence.get(q));
                    }
                    DecisionReview.verify(f,report,reply,facts,pending,decisions,receipt);
                    result=decisions.containsValue("REJECT") ? "REJECT" :
                            decisions.containsValue("NEEDS_EVIDENCE") ? "NEEDS_EVIDENCE" : "PASS";
                    reason=String.join("\n",failures);
                } catch (Exception failure) {
                    var quota=com.zipe.aiteam.runtime.QuotaExceeded.find(failure);
                    if (quota!=null && ProjectUnderstanding.complete(f)) {
                        // The in-flight sentinel is not a verdict. Preserve every earlier entry and the bound draft.
                        log.remove(index);
                        ProjectUnderstanding.correction(f,p.reviewer(),"QUOTA_WAIT",id);
                        save.run();
                        throw new java.util.concurrent.CompletionException(quota);
                    }
                    result="ERROR";
                    reason=failure instanceof DecisionReview.Inconclusive ? failure.getMessage() : "審核無有效回報 "+failure.getClass().getSimpleName();
                    if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            }
            Entry entry=new Entry(task.id(),generation,request,revision,id,
                    incomplete ? com.zipe.aiteam.store.AuditLog.ACTOR_SYSTEM : p.reviewer(),incomplete ? "-" : model,at,
                    (System.nanoTime()-start)/1_000_000,result,ProjectUnderstanding.complete(f) ? Diagnostics.safe(reason).replaceAll("[<>@\\p{Cntrl}]"," ") : incomplete ? Diagnostics.clip(reason,3600) : clean(reason),answers,decisions,evidence,repairs,receipt);
            if (log.size()==index) log.add(entry); else log.set(index,entry);
            save.run();
            notify.accept(entry);
            if ("PASS".equals(entry.result)) return Outcome.ACCEPT;
            if (incomplete) {
                boolean repeated=previous.stream().anyMatch(e -> "PREFLIGHT".equals(e.result));
                // 新流程只允許一次契約補正。改寫摘要或換草稿不重設此額度。
                boolean corrected=f.executionRecovery && log.subList(offset,index).stream()
                        .anyMatch(e -> "PREFLIGHT".equals(e.result));
                return !repeated && !corrected && log.size()-offset<1+p.maxRevisions()+p.maxReviewRetries()
                        ? Outcome.REVISE : Outcome.EXHAUSTED;
            }
            // Only the unused reviewer retry may clarify a final evidence-only decision.
            if (!lookup && AgentInquiry.incremental(f) && receipt!=null && receipt.path("verified").asBoolean()
                    && "NEEDS_EVIDENCE".equals(result) && revisions==p.maxRevisions()
                    && errors<p.maxReviewRetries() && !Thread.currentThread().isInterrupted()) {
                lookup=true;
                repair=null;
                retained=null;
                continue;
            }
            if (!result.equals("ERROR")) return revisions<p.maxRevisions() ? Outcome.REVISE : Outcome.EXHAUSTED;
            if (Thread.currentThread().isInterrupted()) break;
        }
        return Outcome.EXHAUSTED;
    }

    private static String reviewBasis(FlowRun f,JsonNode report) {
        if (!AgentInquiry.incremental(f)) return ProjectUnderstanding.delta(f,report);
        var knowledge=report.at("/source_plan/knowledge");
        var ids=new TreeSet<String>();
        knowledge.path("sources").forEach(r->ids.add("["+r.path("id").asText()+"]"));
        return ProjectUnderstanding.delta(f,report)+"\n本次核對需求節點，COMPLETED 只表示本節點職責完成，不能當成已實作或已驗收。"
                +"知識查證的 Git 版本 "+knowledge.at("/checks/head").asText("未提供")+"，僅證明查過的來源版本；其他欄位未提供版本不會推翻此收據。"
                +" Q2、Q4 通過請從 "+ids+" 選一個作為 evidence 開頭並附具體核對結果。"
                +"後續操作須查入口、角色、前置與替代方案。將可行做法升格為唯一要求前須查明原文依據。";
    }

    public static com.zipe.aiteam.flow.FlowEngine.StepAction recheckDispatch(FlowRun f,Node node,JsonNode before,
            JsonNode after,java.util.concurrent.Callable<com.zipe.aiteam.flow.FlowEngine.StepAction> review) throws Exception {
        return before!=after && needed(f,node,after) && !draft(before).equals(draft(after))
                ? review.call() : com.zipe.aiteam.flow.FlowEngine.StepAction.PROCEED;
    }
    public static boolean resumingDispatch(Task task,FlowRun f,JsonNode report) {
        return f.pendingDispatchReview!=null && f.pendingDispatchReview.reportDigest().equals(Traceability.digest(report))
                && reviewed(task,f,report,f.snapshot.revision());
    }

    private static boolean reviewed(Task task,FlowRun f,JsonNode report,String configuration) {
        if (f.advisoryReview) return report!=null && AcceptanceControl.matches(f,report,task.id(),hash(task.requestText()),configuration);
        if (f.requirementReviews.isEmpty() || report==null) return false;
        Entry e=f.requirementReviews.getLast();
        return e.configuration.equals(configuration) && e.generation==f.baselineHistory.size() && e.task.equals(task.id()) && e.request.equals(hash(task.requestText())) && e.draft.equals(draft(report))
                && (!DecisionReview.enabled(f) || e.adjudication()!=null && e.adjudication().path("verified").asBoolean())
                && AcceptanceControl.matches(f,report,e)
                && "PASS".equals(e.result) && QUESTIONS.stream().allMatch(q -> "PASS".equals(e.verdicts.get(q))
                && !e.evidence.getOrDefault(q,"").isBlank());
    }

    public static void seal(Task task, FlowRun f, Node node, JsonNode report) {
        if (!needed(f,node,report)) return;
        if (!reviewed(task,f,report,f.snapshot.revision()))
            throw new IllegalStateException("五問收據不符合任務規則或草稿已變更");
        f.requirementSeal=new Seal(task.id(),hash(task.requestText()),f.snapshot.revision(),Traceability.digest(report),draft(report),null,AcceptanceControl.historyDigest(f));
    }
    public static void bindGraph(FlowRun f, String revision) {
        Seal s=f.requirementSeal;
        if (s!=null) f.requirementSeal=new Seal(s.task,s.request,s.configuration,s.baseline,s.draft,revision,s.acceptanceHistory);
    }
    public static void verify(Task task, FlowRun f) {
        if (f.dialogue || f.pinReview!=null || policy(f.snapshot.definition())==null) return;
        JsonNode baseline=Traceability.baseline(f);
        if (f.baselineRevision==null && (f.node.equals(f.snapshot.definition().entry())
                || ("human".equals(f.node) && baseline!=null && "human".equals(baseline.path("route").asText()))
                || ("end".equals(f.node) && baseline!=null && "question".equals(baseline.path("route").asText())))) return;
        Seal s=f.requirementSeal;
        if (s==null || !Objects.equals(s.acceptanceHistory,AcceptanceControl.historyDigest(f)) || !reviewed(task,f,baseline,s.configuration) || !s.task.equals(task.id()) || !s.request.equals(hash(task.requestText()))
                || !s.draft.equals(draft(baseline))
                || !s.baseline.equals(f.baselineRevision) || !s.baseline.equals(Traceability.digest(baseline))
                || !f.snapshot.revision().equals(f.workGraphInstantiated ? s.graph : s.configuration))
            throw new IllegalStateException("需求審核收據缺失或已失效，停止下游派工並重新核對基準");
    }
}
