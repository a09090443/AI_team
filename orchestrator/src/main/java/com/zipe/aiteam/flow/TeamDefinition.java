package com.zipe.aiteam.flow;

import com.zipe.aiteam.review.RequirementReview;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/** 管理者配置，不接受 agent 修改。角色 ID 不帶任何流程語意。 */
public record TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                             String entry, int maxTransitions, Map<String, Node> nodes,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Collaboration collaboration,
                             /**
                              * 選填：所有角色共用的工作規則檔（配置目錄內相對路徑），附在每個正式階段的角色提示之後。
                              * 序列化時省略 null，未設定的配置 revision 不變。
                              */
                             @JsonInclude(JsonInclude.Include.NON_NULL) String sharedInstructions,
                             /** 選填：agent 宣告、系統驗證後上傳到討論串的檔案。未設定＝停用（舊快照一律如此），見 {@link Attachments}。 */
                             @JsonInclude(JsonInclude.Include.NON_NULL) AttachmentPolicy attachments,
                             /** 選填：GitHub issue 接單、在 issue 提問釐清與合併後關單。未設定＝停用（舊快照一律如此），見 {@link GitHubIssueFlow}。 */
                             @JsonInclude(JsonInclude.Include.NON_NULL) GithubIssues githubIssues,
                             /** 選填：唯一派工角色的入口節點；舊快照省略時沿用上游交接。 */
                             @JsonInclude(JsonInclude.Include.NON_NULL) Coordination coordination,
                             @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.experience.MemoryPolicy experienceMemory,
                             @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.review.ResourcePolicy resources,
                             @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.agents.AgentPolicy systemAgents) {
    public TeamDefinition {
        if (systemAgents != null && !systemAgents.enabled()) systemAgents=null;
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions, AttachmentPolicy attachments, GithubIssues githubIssues, Coordination coordination,
                          com.zipe.aiteam.experience.MemoryPolicy memory, com.zipe.aiteam.review.ResourcePolicy resources) {
        this(version,id,project,roles,entry,maxTransitions,nodes,collaboration,sharedInstructions,attachments,githubIssues,coordination,memory,resources,null);
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions, AttachmentPolicy attachments, GithubIssues githubIssues, Coordination coordination,
                          com.zipe.aiteam.experience.MemoryPolicy memory) {
        this(version,id,project,roles,entry,maxTransitions,nodes,collaboration,sharedInstructions,attachments,githubIssues,coordination,memory,null);
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions, AttachmentPolicy attachments, GithubIssues githubIssues, Coordination coordination) {
        this(version, id, project, roles, entry, maxTransitions, nodes, collaboration, sharedInstructions, attachments, githubIssues, coordination, null);
    }
    public record Coordination(String dispatcher) {}
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions, AttachmentPolicy attachments, GithubIssues githubIssues) {
        this(version, id, project, roles, entry, maxTransitions, nodes, collaboration, sharedInstructions, attachments, githubIssues, null);
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions, AttachmentPolicy attachments) {
        this(version, id, project, roles, entry, maxTransitions, nodes, collaboration, sharedInstructions, attachments, null);
    }
    /**
     * @param clarifyRounds 同一任務最多在 issue 上提問幾輪（1..5）；提出者回覆後自動續跑需求整理，超過改停給 Slack 上的負責人
     */
    public record GithubIssues(int clarifyRounds) {}
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes) {
        this(version, id, project, roles, entry, maxTransitions, nodes, null, null);
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration) {
        this(version, id, project, roles, entry, maxTransitions, nodes, collaboration, null);
    }
    public TeamDefinition(int version, String id, Project project, Map<String, Role> roles,
                          String entry, int maxTransitions, Map<String, Node> nodes, Collaboration collaboration,
                          String sharedInstructions) {
        this(version, id, project, roles, entry, maxTransitions, nodes, collaboration, sharedInstructions, null);
    }
    /**
     * @param maxFiles 每份報告最多上傳幾個檔案（1..10）
     * @param maxBytes 單檔上限（1..50MB）
     * @param allow    選填，相對工作區的 glob；有設定時只上傳符合的檔案
     * @param deny     選填，額外禁止的 glob；系統內建的機密檔清單不能由配置放寬
     */
    public record AttachmentPolicy(int maxFiles, long maxBytes, List<String> allow, List<String> deny) {}
    /**
     * 角色諮詢與共享看板的上限；未設定代表整個功能關閉（舊快照一律如此）。
     * 序列化時省略 null，未啟用的配置 revision 與舊版逐字相同。見 {@link Consultation}、{@link TeamBoard}。
     */
    public record Collaboration(int consultPerVisit, int consultPerTask, int questionsPerRound, int boardMaxEntries,
            @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.support.Workshop.Policy workshop,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean agentDecisions,
            @JsonInclude(JsonInclude.Include.NON_NULL) String decisionRole,
            @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.review.AgentInquiry.Policy inquiry) {
        public Collaboration(int visits,int total,int questions,int board,com.zipe.aiteam.support.Workshop.Policy workshop,
                             boolean directed,String decisionRole) {
            this(visits,total,questions,board,workshop,directed,decisionRole,null);
        }
        public Collaboration(int visits,int total,int questions,int board,com.zipe.aiteam.support.Workshop.Policy workshop) {
            this(visits,total,questions,board,workshop,false,null);
        }
        public static boolean directed(FlowRun f) {
            return java.util.Optional.ofNullable(f.snapshot.definition().collaboration()).map(Collaboration::agentDecisions).orElse(false);
        }
        public Collaboration(int consultPerVisit, int consultPerTask, int questionsPerRound, int boardMaxEntries) {
            this(consultPerVisit,consultPerTask,questionsPerRound,boardMaxEntries,null);
        }
    }
    public record Project(String name, String repositoryEnv, String baseBranch,
                          String buildInstructions, String testInstructions, List<String> protectedPaths, List<String> cachePaths, List<String> requiredTools,
                          Verification verification, Map<String, Operation> operations, boolean requirePlanApproval,
                          /**
                           * 計畫通過系統的機械檢查（覆蓋全部驗收項目、每條情境有反例、操作可執行）時自動核准，
                           * 不再等真人按。發布仍必須由真人核准，需求變更也仍要真人同意。
                           */
                          boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget, Autonomy autonomy,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Boolean jsonAdditionsComparison,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Boolean focusedHandoffs,
                          /** 選填：專案 repo 內的 skill 索引與提案。未設定＝停用（舊快照一律如此），見 {@link ProjectSkills}。 */
                          @JsonInclude(JsonInclude.Include.NON_NULL) SkillPolicy projectSkills,
                          /** 選填：瀏覽器 E2E 預設能力；載入時展開成固定操作，專案就緒才生效。未設定＝停用，見 {@link BrowserE2e}。 */
                          @JsonInclude(JsonInclude.Include.NON_NULL) BrowserE2ePolicy browserE2e,
                          /** 選填：任務導向動態拆解（planner 產出工作圖、核准後重生快照）。未設定＝停用（舊快照一律如此），見 {@link DynamicPlan}。 */
                          @JsonInclude(JsonInclude.Include.NON_NULL) DynamicPlanPolicy dynamicPlan) {
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget,
                       Autonomy autonomy, Boolean jsonAdditionsComparison, Boolean focusedHandoffs, SkillPolicy projectSkills,
                       BrowserE2ePolicy browserE2e) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths, cachePaths,
                    requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget,
                    autonomy, jsonAdditionsComparison, focusedHandoffs, projectSkills, browserE2e, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget,
                       Autonomy autonomy, Boolean jsonAdditionsComparison, Boolean focusedHandoffs, SkillPolicy projectSkills) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths, cachePaths,
                    requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget,
                    autonomy, jsonAdditionsComparison, focusedHandoffs, projectSkills, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget,
                       Autonomy autonomy, Boolean jsonAdditionsComparison, Boolean focusedHandoffs) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths, cachePaths,
                    requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget,
                    autonomy, jsonAdditionsComparison, focusedHandoffs, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget,
                       Autonomy autonomy, Boolean jsonAdditionsComparison) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths, cachePaths,
                    requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget,
                    autonomy, jsonAdditionsComparison, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget, Autonomy autonomy) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths, cachePaths,
                    requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget, autonomy, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid, ServiceTarget serviceTarget) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths,
                    cachePaths, requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, serviceTarget, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification, Map<String, Operation> operations,
                       boolean requirePlanApproval, boolean autoApprovePlanWhenValid) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths,
                    cachePaths, requiredTools, verification, operations, requirePlanApproval, autoApprovePlanWhenValid, null);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths,
                    cachePaths, requiredTools, verification, null, false, false);
        }
        public Project(String name, String repositoryEnv, String baseBranch, String buildInstructions,
                       String testInstructions, List<String> protectedPaths, List<String> cachePaths,
                       List<String> requiredTools, Verification verification,
                       Map<String, Operation> operations, boolean requirePlanApproval) {
            this(name, repositoryEnv, baseBranch, buildInstructions, testInstructions, protectedPaths,
                    cachePaths, requiredTools, verification, operations, requirePlanApproval, false);
        }
    }
    /**
     * 專案 repo 內的 skill（agent 可讀的專案作法）。有設定就在派工提示列出索引；內容不改變任何權限。
     * @param directory        skill 根目錄，相對 repository；其下每個子目錄一份 SKILL.md
     * @param proposals        審查角色可提出 skill 提案；系統核對後另開獨立任務，仍須走完整流程與 PR 真人核准
     * @param maxOpenProposals 同時進行中的 skill 提案任務上限（proposals 開啟時 1..5）
     */
    public record SkillPolicy(String directory, boolean proposals, int maxOpenProposals,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Boolean learning,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String mirrorDirectory) {
        public SkillPolicy(String directory, boolean proposals, int maxOpenProposals) {
            this(directory, proposals, maxOpenProposals, null, null);
        }
    }
    /**
     * 瀏覽器 E2E 預設能力（管理者一行啟用）。
     * @param directory 前端目錄，相對 repository（可為 "."）
     * @param offer     專案尚未就緒時，QA 可提出詢問、負責人按鈕同意後由系統開安裝任務；null 視為 true
     */
    public record BrowserE2ePolicy(String directory, Boolean offer) {
        public boolean offers() { return offer == null || offer; }
    }
    /**
     * 任務導向動態拆解（{@link DynamicPlan}）。planner 節點產出工作計畫，真人核准後系統以 templates 把它實例化成
     * 一份全新 v2 定義並重生快照；權限一律來自 templates（管理者宣告），planner 只決定拆解、角色、依賴與引用哪個範本。
     *
     * @param planner   產出工作計畫的唯讀 AGENT 節點 ID（通常接在需求節點之後）
     * @param triage    受阻去處的 AGENT 節點 ID（實例化後各工作項 blocked 指向它）
     * @param approval  發布核准 APPROVAL 節點 ID（實例化後涵蓋所有工作項）
     * @param templates 執行範本調色盤：範本 ID → 節點樣板（gate／scope／schema／權限由管理者宣告，role／邊由實例化時填）
     * @param observeDriftBudget 選填（Phase C2b）：每任務喚唯讀 AI 觀察者判斷「工作項是否偏離目標」的次數上限（0＝關閉，預設）。
     *                           決定性監控（越界／權限／契約／進度）由既有機制涵蓋；這只處理結構都過但疑似偏離目標的語意判斷。
     * @param observerRole 選填：語意觀察使用的角色 ID；省略則沿用 planner 的角色。
     */
    public record DynamicPlanPolicy(String planner, String triage, String approval, Map<String, Node> templates,
                                    int observeDriftBudget,
                                    @JsonInclude(JsonInclude.Include.NON_NULL) String observerRole) {
        public DynamicPlanPolicy(String planner, String triage, String approval, Map<String, Node> templates) {
            this(planner, triage, approval, templates, 0);
        }
        public DynamicPlanPolicy(String planner, String triage, String approval, Map<String, Node> templates,
                                 int observeDriftBudget) {
            this(planner, triage, approval, templates, observeDriftBudget, null);
        }
    }
    /** 管理者宣告各節點的必要操作；不接受模型新增權限。writes 相對於 repository 根目錄。 */
    public record Operation(List<String> nodes, String directory, List<String> argv, List<String> writes, String scriptSha256,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Integer qaRehearsalOrder,
                            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean isolatedBuild) {
        public boolean atRepositoryRoot() { return ".".equals(directory); }
        public Operation(List<String> nodes, String directory, List<String> argv, List<String> writes, String scriptSha256,
                         Integer qaRehearsalOrder) {
            this(nodes, directory, argv, writes, scriptSha256, qaRehearsalOrder, false);
        }
        public Operation(List<String> nodes, String directory, List<String> argv, List<String> writes, String scriptSha256) {
            this(nodes, directory, argv, writes, scriptSha256, null);
        }
        public Operation(List<String> nodes, String directory, List<String> argv, List<String> writes) {
            this(nodes, directory, argv, writes, null);
        }
    }
    /**
     * 管理者授權的自主恢復（2026-10-22，#1053）。null＝停用，照舊停下等人。不擴權、不代替核准 PR，每項都有上限。
     * @param modelTimeoutRecoveries   模型逾時且沒有長作業紀錄時，自動接續原 session 的每任務次數上限（0..3）
     * @param maxTimeoutSeconds        自動接續那一輪的節點時限；小於節點原值時沿用原值（最多 3600）
     * @param verificationContinuations 獨立／基準驗證用完總時限時，沿用已通過指令自動續驗的輪數上限（0..3）
     * @param requirementChangeOptions 分流可提出 change_requirements 選項：需求負責人按下即等同「核准需求變更」
     * @param channelCommandRouting    頻道頂層訊息「#編號 已知指令」視為該任務的補充，不另開新任務
     * @param deferUnverifiable        驗收環境驗不了的驗收項目由測試計畫列為延後、不停給真人，PR 逐項列出（2026-10-23）；舊配置缺欄位時為 false
     * @param pullRequestSyncRounds    已開 PR 與基準衝突時，回原任務解衝突並推回同一分支的每個 PR 輪數上限（0..3，0＝停用；#1056）
     * @param pullRequestSyncAutoPush  同步輪的證據全部通過時直接推回原 PR
     * @param autoCreatePullRequest  首次發布通過檢查後自動推分支開 PR，舊快照預設關閉
     * @param reviewCoverage           審查每輪逐項交代所有驗收項目（acceptance_checks），再次審查帶入上一輪判定（{@link ReviewCoverage}，2026-12-08）
     * @param scriptPinReview          釘選驗收腳本改版時，停給負責人前先由訂計畫的角色對照計畫唯讀預審，有缺口交回實作（{@link ScriptPinReview}，2026-12-08）
     */
    public record Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                           boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                           int pullRequestSyncRounds, boolean pullRequestSyncAutoPush, boolean reviewCoverage,
                           boolean scriptPinReview,
                           @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean autonomousResolution,
                           @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean capabilityPlanning,
                           @JsonInclude(JsonInclude.Include.NON_NULL) RequirementReview.Policy requirementReview,
                           @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean autoCreatePullRequest,
                           @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.publish.InternalDelivery.Policy internalDelivery,
                           @JsonInclude(JsonInclude.Include.NON_NULL) com.zipe.aiteam.review.ProjectKnowledge.Policy knowledgeDiscovery,
                           @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean dispatchRecovery,
                           @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean scopeRecovery) {
        public Autonomy(int recoveries, int timeout, int continuations, boolean change, boolean routing,
                        boolean defer, int rounds, boolean sync, boolean coverage, boolean pin, boolean resolution,
                        boolean capability, RequirementReview.Policy review, boolean autoPr,
                        com.zipe.aiteam.publish.InternalDelivery.Policy delivery) {
            this(recoveries,timeout,continuations,change,routing,defer,rounds,sync,coverage,pin,resolution,
                    capability,review,autoPr,delivery,null,false,false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                        int pullRequestSyncRounds, boolean pullRequestSyncAutoPush, boolean reviewCoverage,
                        boolean scriptPinReview, boolean autonomousResolution, boolean capabilityPlanning) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, pullRequestSyncRounds, pullRequestSyncAutoPush,
                    reviewCoverage, scriptPinReview, autonomousResolution, capabilityPlanning, null, false, null);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                        int pullRequestSyncRounds, boolean pullRequestSyncAutoPush, boolean reviewCoverage,
                        boolean scriptPinReview, boolean autonomousResolution) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, pullRequestSyncRounds, pullRequestSyncAutoPush,
                    reviewCoverage, scriptPinReview, autonomousResolution, false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                        int pullRequestSyncRounds, boolean pullRequestSyncAutoPush, boolean reviewCoverage,
                        boolean scriptPinReview) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, pullRequestSyncRounds, pullRequestSyncAutoPush,
                    reviewCoverage, scriptPinReview, false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                        int pullRequestSyncRounds, boolean pullRequestSyncAutoPush, boolean reviewCoverage) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, pullRequestSyncRounds, pullRequestSyncAutoPush, reviewCoverage, false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable,
                        int pullRequestSyncRounds, boolean pullRequestSyncAutoPush) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, pullRequestSyncRounds, pullRequestSyncAutoPush, false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting, boolean deferUnverifiable) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions,
                    channelCommandRouting, deferUnverifiable, 0, false);
        }
        public Autonomy(int modelTimeoutRecoveries, int maxTimeoutSeconds, int verificationContinuations,
                        boolean requirementChangeOptions, boolean channelCommandRouting) {
            this(modelTimeoutRecoveries, maxTimeoutSeconds, verificationContinuations, requirementChangeOptions, channelCommandRouting, false);
        }
    }
    /**
     * 管理者核准的部署目標與檢查操作；模型不能用報告自行指定其他主機。
     *
     * @param deployUnaffectedPaths 選填：不屬於已部署服務的路徑（例如驗收腳本 {@code qa/**}）。系統依 git diff 判定
     *                              變更全部落在其中時，沿用前次沙箱部署而不重新部署（見 {@link SandboxE2e#carryDeployment}）；未設定＝一律重新部署。
     */
    public record ServiceTarget(String name, Map<String, String> checks, List<String> deployUnaffectedPaths) {
        public ServiceTarget(String name, Map<String, String> checks) { this(name, checks, null); }
    }
    /** 管理者固定的 argv；不能由模型的 command 欄位提供。 */
    /**
     * @param docOnlyPaths 選填。系統查得的變更檔案全部符合這些路徑（且不在 {@link DocOnlyChanges} 的強制全跑名單）時，
     *                     略過建置測試指令；未設定＝一律全跑。
     * @param commandScopes 選填，與 commands 一一對應：每個指令負責的路徑。設定後只跑變更檔案落在範圍內的指令（見 {@link VerificationPlan}）。
     * @param qaOnlyPaths   選填，需與 commandScopes 一起設定：系統沒有對應指令、由 QA 固定操作或內容檢視驗證的路徑。
     */
    public record Verification(List<List<String>> commands, int timeoutSeconds, List<String> docOnlyPaths,
                               List<List<String>> commandScopes, List<String> qaOnlyPaths,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean allowDocumentPlan,
                               @JsonInclude(JsonInclude.Include.NON_NULL) List<String> commandGroups,
                               @JsonInclude(JsonInclude.Include.NON_NULL) List<String> junitDirectories) {
        public Verification(List<List<String>> commands, int timeoutSeconds, List<String> docOnlyPaths,
                            List<List<String>> commandScopes, List<String> qaOnlyPaths,boolean allowDocumentPlan) {
            this(commands,timeoutSeconds,docOnlyPaths,commandScopes,qaOnlyPaths,allowDocumentPlan,null,null);
        }
        public String group(int index) {
            return java.util.Optional.ofNullable(commandGroups).map(groups -> groups.get(index)).orElse("shared");
        }
        public String reports(int index) {
            return java.util.Optional.ofNullable(junitDirectories).map(dirs -> dirs.get(index)).orElse("");
        }
        public Verification(List<List<String>> commands, int timeoutSeconds, List<String> docOnlyPaths,
                            List<List<String>> commandScopes, List<String> qaOnlyPaths) {
            this(commands, timeoutSeconds, docOnlyPaths, commandScopes, qaOnlyPaths, false);
        }
        public Verification(List<List<String>> commands, int timeoutSeconds, List<String> docOnlyPaths) {
            this(commands, timeoutSeconds, docOnlyPaths, null, null);
        }
        public Verification(List<List<String>> commands, int timeoutSeconds) { this(commands, timeoutSeconds, null); }
    }
    public record Role(String name, String runtime, String model, String prompt,
                       String botTokenEnv, String appTokenEnv, List<String> tools, String reasoningEffort, String capabilities,
                       /**
                        * 選填：角色對話前由系統以 GET 代查的固定網址（服務清單、OpenAPI 等），見 {@link DialogueReferences}。
                        * 序列化時省略 null，未設定的配置 revision 不變。
                        */
                       @JsonInclude(JsonInclude.Include.NON_NULL) List<Reference> references) {
        public Role(String name, String runtime, String model, String prompt,
                    String botTokenEnv, String appTokenEnv, List<String> tools, String reasoningEffort, String capabilities) {
            this(name, runtime, model, prompt, botTokenEnv, appTokenEnv, tools, reasoningEffort, capabilities, null);
        }
        public Role(String name, String runtime, String model, String prompt,
                    String botTokenEnv, String appTokenEnv, List<String> tools, String reasoningEffort) {
            this(name, runtime, model, prompt, botTokenEnv, appTokenEnv, tools, reasoningEffort, null);
        }
        public Role(String name, String runtime, String model, String prompt,
                    String botTokenEnv, String appTokenEnv, List<String> tools) {
            this(name, runtime, model, prompt, botTokenEnv, appTokenEnv, tools, null);
        }
        public String executionLabel() {
            return name + "／" + runtime + "／模型：" + (model == null || model.isBlank() ? "CLI 預設" : model)
                    + (reasoningEffort == null || reasoningEffort.isBlank() ? "" : "／推理：" + reasoningEffort)
                    + "（要求值）";
        }
    }
    /** 管理者固定的參考網址；模型不能提供或改寫。 */
    public record Reference(String label, String url) {}
    public enum Scope { READ_ONLY, WORKSPACE, LIMITED }
    public enum Gate { REPORT, REQUIREMENTS, IMPLEMENTATION, TEST_PLAN, VERIFICATION, REVIEW, SERVICE }
    public enum Kind { AGENT, APPROVAL, END }
    /**
     * 實作節點選填：需求要改「原角色 runtime 必定寫不了」的路徑（例如 Claude Code 的 `.claude/`）時，
     * 若全部落在 paths 內，就改派給 role 實作；系統事後核對實際變更。見 {@link ProtectedPathFallback}。
     */
    public record Fallback(String role, List<String> paths,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Boolean programRules) {
        public Fallback(String role, List<String> paths) { this(role, paths, null); }
    }
    public record Node(Kind kind, String role, String schema, Scope scope, Gate gate,
                       boolean workspace, List<String> writablePaths, String plan,
                       String next, String blocked, Map<String, String> routes,
                       List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                       boolean localTestNetwork, Fallback protectedPathFallback, List<String> candidateRoles, List<String> skills,
                       @JsonInclude(JsonInclude.Include.NON_NULL) List<String> consultRoles,
                       /*
                        * 選填（2026-12-06）：true 時本節點的固定操作由協調器在外層沙箱代跑（{@link SystemOperationRunner}），
                        * 模型只送操作 ID。null 不序列化，舊快照與配置 revision 不變。
                        */
                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean systemOperations,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String model) {
        public Node {
            if (model != null && (kind != Kind.AGENT || scope != Scope.READ_ONLY || model.isBlank()
                    || (candidateRoles != null && !candidateRoles.isEmpty())))
                throw new IllegalArgumentException("節點 model 限固定角色的唯讀 AGENT，且不可空白");
        }
        public Role executionRole(TeamDefinition team) {
            Role r = team.roles().get(role);
            return model == null ? r : new Role(r.name(), r.runtime(), model, r.prompt(), r.botTokenEnv(),
                    r.appTokenEnv(), r.tools(), r.reasoningEffort(), r.capabilities(), r.references());
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork, Fallback protectedPathFallback, List<String> candidateRoles, List<String> skills,
                    List<String> consultRoles, Boolean systemOperations) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork,
                    protectedPathFallback, candidateRoles, skills, consultRoles, systemOperations, null);
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork, Fallback protectedPathFallback, List<String> candidateRoles, List<String> skills,
                    List<String> consultRoles) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, protectedPathFallback, candidateRoles, skills,
                    consultRoles, null);
        }
        /** 是否由系統代跑固定操作。 */
        public boolean runsSystemOperations() { return Boolean.TRUE.equals(systemOperations); }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork, Fallback protectedPathFallback, List<String> candidateRoles, List<String> skills) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, protectedPathFallback, candidateRoles, skills, null);
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork, Fallback protectedPathFallback, List<String> candidateRoles) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, protectedPathFallback, candidateRoles, null);
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork, Fallback protectedPathFallback) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, protectedPathFallback, null);
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, false, null);
        }
        public Node(Kind kind, String role, String schema, Scope scope, Gate gate, boolean workspace,
                    List<String> writablePaths, String plan, String next, String blocked, Map<String,String> routes,
                    List<String> requires, int maxVisits, int timeoutSeconds, int maxTurns, String instructions,
                    boolean localTestNetwork) {
            this(kind, role, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, null);
        }
        /** 改派時用：同一個節點契約，換成另一個角色執行。 */
        public Node withRole(String other) {
            return new Node(kind, other, schema, scope, gate, workspace, writablePaths, plan, next, blocked, routes,
                    requires, maxVisits, timeoutSeconds, maxTurns, instructions, localTestNetwork, protectedPathFallback, candidateRoles, skills, consultRoles,
                    systemOperations, java.util.Objects.equals(role, other) ? model : null);
        }
    }
    /** 此處只保存檔案內容與環境變數名稱，不保存 token 值。 */
    public record Snapshot(String revision, TeamDefinition definition, String repository, Map<String, String> assets) {}
}
