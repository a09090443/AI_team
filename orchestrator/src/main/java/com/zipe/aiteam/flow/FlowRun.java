package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.RequirementReview;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** 每次狀態變更整份保存；快照不隨磁碟上配置更動。 */
public class FlowRun {
    /** Telemetry correlation only. Never restore a pending call from a task snapshot. */
    @com.fasterxml.jackson.annotation.JsonIgnore public transient String metricExecution;
    @com.fasterxml.jackson.annotation.JsonIgnore public transient String lastDispatchExecution;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.zipe.aiteam.review.DraftRevision.Saved revisionDraft;
    public TeamDefinition.Snapshot snapshot;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,com.zipe.aiteam.agents.AgentRouting.Selection> modelSelections = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,JsonNode> evidenceReviews = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,JsonNode> routeChecks = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,com.zipe.aiteam.agents.EvidenceWork> evidenceWork = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.zipe.aiteam.slack.InboundFiles.Index attachments;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,com.zipe.aiteam.agents.DispatchRecovery.Event> dispatchIncidents = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.zipe.aiteam.agents.DispatchRecovery.Pending pendingDispatchReview;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.zipe.aiteam.agents.DispatchRecovery.Replan dispatchReplan;
    public String node;
    /** 由引擎在準備工作驗收後綁定，舊快照無此欄位。 */
    public record FinalDelivery(String node, String review, String head, String planRevision) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FinalDelivery finalDelivery;
    public int transitions;
    public boolean workspaceReady;
    public String workspacePath;
    public String context = "";
    public String lastBlockReason;
    /** 目前受阻鏈的證據摘要；只允許配置內既有節點使用有界自動交接。 */
    public String automaticHandoff;
    /** 任務生命週期內已使用的自動交接額度，不因新錯誤文字或 commit 重設。 */
    public int automaticHandoffs;
    /** 真人針對當前受阻證據核准的額外事件額度；不重設既有事件或節點計數。 */
    public int automaticHandoffExtraBudget;
    /** 同一受阻事件已通過的節點數；另設上限，避免同一證據在節點間無限循環。 */
    public int automaticHandoffHops;
    public Set<String> automaticHandoffKeys = new LinkedHashSet<>();
    /** 已使用的額度延長授權 token，永久保留以防相同現場重放。 */
    public Set<String> automaticHandoffExtensionKeys = new LinkedHashSet<>();
    public Map<String,String> recoveryGrants = new LinkedHashMap<>();
    public Set<String> recoveryRevisions = new LinkedHashSet<>();
    /** 人工修復後的重驗授權綁定節點與實際 commit；已使用 key 永久保留以防重放。 */
    public Map<String,String> remediationRecoveryGrants = new LinkedHashMap<>();
    public Set<String> remediationRecoveryKeys = new LinkedHashSet<>();
    public String approvalHead;
    public String origin;
    public String branch;
    public String beforeHead;
    @com.fasterxml.jackson.annotation.JsonIgnore
    CentralDispatch.Segment dispatchSegment;
    @com.fasterxml.jackson.annotation.JsonIgnore
    transient com.zipe.aiteam.review.CompletionReview.Start completionStart;
    @com.fasterxml.jackson.annotation.JsonIgnore
    transient String segmentDrift;
    public void rejectRecheck(String reason) { segmentDrift = reason; }
    /**
     * 驗收比較的起點：本任務工作區建立／承接當下的 commit，不隨返工改寫，也不是需求版本雜湊。
     * 系統把新的基準合併進任務分支時（{@link BaseSync}、{@link PullRequestSync}）改成新基準 commit，基準帶進來的變更不算本任務的修改。
     */
    public String comparisonBase;
    public String activeNode;
    public boolean dialogue;
    public String dialogueRole;
    public String parentId;
    /** 用完自動處理次數後，由負責人承接成的新任務編號；有值時本任務不再接受任何操作。 */
    public String successor;
    /** 本任務承接自哪個任務；工作區從該任務的分支 HEAD 開始。 */
    public String continuationOf;
    /** 純詢問結束後，以「開成新需求」按鈕從 out_of_scope 開立的任務：項目序號（從 1 起）→ 新任務編號。防止重複開立。 */
    public Map<Integer,String> spinoffs = new LinkedHashMap<>();
    /** 本任務由哪個任務的純詢問發現開立；不沿用該任務的任何核准或工作區。 */
    public String spinoffOf;
    /** 本任務是哪個任務的審查提案開立的 skill 任務（{@link ProjectSkills}）；有值時本任務不再提案。舊快照為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public SkillProposalLink skillProposal;
    public record SkillProposalLink(String sourceTask, String name) {}
    /** 本任務的審查提案已開立的 skill 任務編號；防止重新發布時重複開立。舊快照為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String skillProposalTask;
    /** 本任務是由哪個任務的瀏覽器 E2E 詢問開立的安裝任務（{@link BrowserE2e}）；有值時不再詢問。舊快照為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String browserE2eSetup;
    /** 測試計畫提出的瀏覽器 E2E 詢問；setupTask 有值代表負責人已同意並開出安裝任務。舊快照為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public BrowserE2eOffer browserE2eOffer;
    public record BrowserE2eOffer(String reason, String setupTask) {}
    /** 由 GitHub issue 建立的任務：在 issue 提問釐清、PR 合併後關閉該 issue（{@link GitHubIssueFlow}）。舊快照為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public GitHubIssueFlow.Link githubIssue;
    /**
     * 受保護路徑改派（2026-10-04 前的舊行為）：節點 → 實際執行的角色，整個節點交給改派角色。
     * 只保留給已經這樣決定的舊任務沿用；新決定改走 {@link #delegatedParts} 的分段改派。
     */
    public Map<String,String> roleOverrides = new LinkedHashMap<>();
    /** 上游 agent 選擇的負責角色；同一輪續跑沿用，不借用 legacy fallback 欄位。 */
    public Map<String,AgentDispatch.Assignment> assignments = new LinkedHashMap<>();
    public List<AgentDispatch.Assignment> assignmentHistory = new ArrayList<>();
    /** 唯一協調角色核發的結構化工作單；空值省略，不改舊快照序列化。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,CentralDispatch.Order> workOrders = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String pendingDispatch;
    /** 實際交接的來源與目的節點；只供提示選取上一棒的報告。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public HandoffEdge incomingHandoff;
    public record HandoffEdge(String source, String target) {}
    /**
     * 受保護路徑分段改派：節點 → 本輪改派段的結果。改派角色只改允許的受保護路徑，系統核對後代為提交，
     * 其餘工作接著由原角色完成。返工保留候選，以 inputDigest 與目標 Git 物件重新核實後才沿用。
     */
    public Map<String,DelegatedPart> delegatedParts = new LinkedHashMap<>();
    public record DelegatedPart(String role, String startHead, String head, List<String> files, String summary,
                                String inputDigest) {
        public DelegatedPart(String role, String startHead, String head, List<String> files, String summary) {
            this(role, startHead, head, files, summary, null);
        }
    }
    public String acceptanceOwner;
    /**
     * 驗收負責人以「開 PR」命令發布、但審查還沒跑時記下指令者：先補跑審查，流程走到發布核准節點且檢查全過就直接發布，
     * 不再停在等待核准 PR。審查只剩可放行的提醒等級時也依此放行。停下等人時清除，之後要再命令一次。
     */
    public String ownerPublishBy;
    public String baselineRevision;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean advisoryReview;
    /** 固定新任務的技術交接與防重派語意，缺此欄的快照繼續原流程。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean executionRecovery;
    /** 舊快照未啟用，不將歷史核對逕行轉成新派工。 */
    public boolean evidenceRecovery;
    /** 僅保存系統產生的收據索引，不含命令、路徑或日誌。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,List<com.zipe.aiteam.review.OperationProof.Ref>> operationHistory = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,String> pendingInterventions = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,String> pendingCompletionBases = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    @com.fasterxml.jackson.annotation.JsonIgnore public transient String contextReads = "";
    public boolean taskContract;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.zipe.aiteam.review.RequirementMemory requirementMemory;

    public com.zipe.aiteam.review.TaskContract contract(TeamDefinition.Node node) {
        return new com.zipe.aiteam.review.TaskContract(this,node);
    }

    static FlowRun newTask(TeamDefinition.Snapshot snapshot) {
        var flow = new FlowRun(snapshot);
        flow.taskContract = snapshot.definition().version() >= 2;
        flow.requirementMemory = com.zipe.aiteam.review.RequirementMemory.create(flow);
        flow.advisoryReview = RequirementReview.policy(snapshot.definition()) != null;
        flow.executionRecovery = flow.taskContract && flow.advisoryReview;
        flow.evidenceRecovery = flow.executionRecovery || snapshot.definition().systemAgents()!=null;
        return flow;
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<RequirementReview.Entry> requirementReviews = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<com.zipe.aiteam.review.AcceptanceControl.Record> acceptanceChanges = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public java.util.concurrent.CopyOnWriteArrayList<JsonNode> understanding = new java.util.concurrent.CopyOnWriteArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public java.util.concurrent.CopyOnWriteArrayList<JsonNode> recoveryAttempts = new java.util.concurrent.CopyOnWriteArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public RequirementReview.Seal requirementSeal;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String documentReviewTrace;
    public String changeTarget;
    public String pendingPlanRevision;
    public boolean changeAuthorized;
    public String prUrl;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT) public boolean internalOnly;
    @JsonInclude(JsonInclude.Include.NON_NULL) public com.zipe.aiteam.publish.InternalDelivery.Capture internalBuild;
    @JsonInclude(JsonInclude.Include.NON_NULL) public com.zipe.aiteam.publish.InternalDelivery.Receipt internalReceipt;
    public String publishedHead;
    /*
     * 已開 PR 與基準衝突的自動同步（{@link PullRequestSync}，#1056）。空值不寫入 JSON，理由同下方協作欄位。
     */
    /** 進行中的同步輪；沒有在同步時為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public PullRequestSync.Round pullRequestSync;
    /** 實作節點動手前同步最新基準時有衝突、尚待該節點解完的合併（{@link BaseSync}）；沒有時為 null。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public BaseSync.Round baseSync;
    /** 已開始過的同步輪數，不因成功或失敗退還；上限見 project.autonomy.pullRequestSyncRounds。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int pullRequestSyncRounds;
    /** GitHub 回報 PR 已合併或關閉，之後不再查詢。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean pullRequestClosed;
    /** 已在討論串說明過、系統不自動處理的 PR 狀態；同一狀態只說一次。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String pullRequestNotice;
    public IndependentVerifier.Receipt independentEvidence;
    /** 同一任務內通過過的獨立驗證指令（最多 20 筆）；相同配置、指令與輸入指紋時重用，見 VerificationPlan。缺欄位的舊快照為空。 */
    public List<VerificationPlan.HistoryEntry> verificationHistory = new ArrayList<>();
    public List<JsonNode> baselineHistory = new ArrayList<>();
    public Map<String,Integer> visits = new LinkedHashMap<>();
    /** Only link feedback to the outcome of the current invocation. Missing links never certify a result. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,java.util.List<Long>> pendingExperience = new LinkedHashMap<>();
    /**
     * 各節點上次啟動時的輸入指紋，以及「輸入完全相同的連續重跑」次數。
     * 防循環要擋的是原地打轉，不是正常往前推進：輸入變了（新 commit、新的前置結果、
     * 新的受阻證據）就是有進展，不該佔用重試次數。
     */
    public Map<String,String> nodeFingerprints = new LinkedHashMap<>();
    public Map<String,Integer> repeats = new LinkedHashMap<>();
    /** 系統自身失敗（啟動不了、暫時性錯誤）的自動重試次數；不佔用節點重試次數。 */
    public Map<String,Integer> systemRetries = new LinkedHashMap<>();
    /**
     * 真人補充的次數。納入節點輸入指紋，讓「人給了新資訊」一定算成新的輸入；
     * agent 自己每輪追加的受阻紀錄則不算，否則防循環會失效。
     */
    public int supplements;
    public Map<String,JsonNode> receipts = new LinkedHashMap<>();
    /**
     * 尚未解除的受阻發現，以節點 ID 為鍵（因此筆數受配置節點數限制，不會無限成長）。
     * 受阻報告不會寫入 receipts，而 context 有長度上限會淘汰舊段落；
     * 這份紀錄是唯一保證送達下游節點的開放缺陷來源，該節點自己通過後才移除。
     */
    public Map<String,JsonNode> blockedFindings = new LinkedHashMap<>();
    /** Complete discovered-issue inventory; never evicted with rolling conversation context. */
    public Map<String,JsonNode> issueInventory = new LinkedHashMap<>();
    /** Historical per-issue evidence, preserved across continuation but never treated as fresh approval. */
    public Map<String,JsonNode> issueEvidence = new LinkedHashMap<>();
    /**
     * 問題清單版本別名：新版本 → 舊版本。只記錄「既有待決項目僅更新 evidence／reason」這類不改變驗收對象的變動，
     * 讓分流停下前補充待決說明不會使先前的驗收失效（#1055）。最多保留 50 筆。
     */
    public Map<String,String> issueRevisionAliases = new LinkedHashMap<>();
    /**
     * 被清掉的前次收據（節點 → report／head／baseline／configuration／actionable_issues），供流程重走時原樣沿用（{@link ReceiptReuse}）。
     * 只是候選，不是有效收據；每個節點只留最近一份，沿用後移除。
     */
    public Map<String,JsonNode> priorReceipts = new LinkedHashMap<>();
    public String issueContext = "";
    /** One approved requirements-change cycle; agents cannot grant this themselves. */
    public boolean issueScopeChangeAuthorized;
    public Map<String,String> heads = new LinkedHashMap<>();
    /** 各 workspace 節點最近一次真正開始執行時的 HEAD，供人工修復重驗比對。 */
    public Map<String,String> attemptHeads = new LinkedHashMap<>();
    public Map<String,OperationPreflight.Evidence> executionContexts = new LinkedHashMap<>();
    public Map<String,PlanApproval> planApprovals = new LinkedHashMap<>();
    /** 工作圖核准（{@link GraphApproval}）；只在 project.dynamicPlan 啟用時使用，空值不寫入 JSON，舊 JAR 可讀。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public GraphApproval workGraphApproval;
    /** 動態工作圖已實例化並重生快照；重生後 dynamicPlan 已清空（enabled=false），此旗標另記供稽核與防重入。空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean workGraphInstantiated;
    /** 已使用的語意偏離觀察者（唯讀 AI）次數；受 observeDriftBudget 上限約束（Phase C2b）。預設 0 不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int observerChecksUsed;
    /** 語意偏離觀察者次數上限，重生快照時從 dynamicPlan.observeDriftBudget 複製（重生後 dynamicPlan 已清空，故存這裡）。0＝關閉。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int observeDriftBudget;
    /** 執行語意偏離觀察者的角色 ID（重生時取 planner 的角色）；空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String observerRole;
    /** 已核准的工作計畫（planner 產出）：重生後供觀察者取各工作項的 objective 與最終目標。空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public JsonNode workPlan;
    public List<TeamDefinition.Snapshot> migrationHistory = new ArrayList<>();
    /** 已提交的釘選腳本改版、等負責人核准（{@link ScriptPinChange}）；空值不寫入 JSON，舊 JAR 仍能讀取。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ScriptPinChange.Pending pendingScriptPin;
    /** 已預審過的釘選腳本版本（操作@新雜湊），同一版本不重審（{@link ScriptPinReview}）；空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Set<String> pinReviewed = new LinkedHashSet<>();
    /** 最近一次預審的結果，附在核准卡上；空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ScriptPinReview.Outcome pinReviewOutcome;
    /** 各釘選操作上次由負責人核准的 commit；核准卡的差異從這裡算起（{@link ScriptPinChange}）。空值不寫入 JSON。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> approvedPinHeads = new LinkedHashMap<>();
    /** 任務專屬腳本。保留首次核准前的共用值及最後核准版本，舊快照不推定有待發布變更。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, ScriptPinChange.Pending> taskPins = new LinkedHashMap<>();
    /** 預審執行期間才有值，給執行器組提示；不保存。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public ScriptPinReview.Request pinReview;
    /*
     * 角色諮詢與共享看板。需求釐清可獨立使用諮詢紀錄。空值不寫入 JSON：
     * 沒用到協作的任務，快照仍能被不認得這些欄位的舊 JAR 讀取，回滾時不必還原 DB。
     */
    /** 團隊共享看板：B-<n> → 項目；只增不刪，結案以狀態表示。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,TeamBoard.Entry> board = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int boardSeq;
    /** 已完成的諮詢問答，保留全部紀錄；依節點與執行次數取用。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<Consultation.Answer> consultations = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String,com.zipe.aiteam.review.DecisionHistory.Entry> escalationHistory = new LinkedHashMap<>();
    /** 尚未答完的一輪諮詢；額度中斷續跑時先補答再接回提問者。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Consultation.Pending pendingConsult;
    /** 任務生命週期已使用的諮詢題數，不因續跑或格式重送退還。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int consultUsed;
    /**
     * 只部署的 service 由系統提交的部署檔路徑（還原前次部署檔、服務建置設定）。
     * 分流改走開發流程時據此移出，部署檔不進 PR；不碰承接來的開發 commit。空值不寫入 JSON。
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> serviceCommittedPaths = new ArrayList<>();
    public FlowRun() {}
    public FlowRun(TeamDefinition.Snapshot snapshot) { this.snapshot = snapshot; this.node = snapshot.definition().entry(); }
}
