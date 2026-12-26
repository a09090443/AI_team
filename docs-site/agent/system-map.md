---
sidebar_position: 2
title: 系統全貌
description: 分層責任、任務生命週期、流程節點、任務狀態與程式碼地圖。
---

# 系統全貌

基準驗證預設使用獨立背景執行緒，和 `IndependentVerifier` 的工作區驗證互斥。一般任務由 `TaskOrchestrator` 派工，預設依序，啟用[任務並行](/docs/parallel-tasks)後可同時執行，依 Slack 訊息識別更新排隊卡。

`FlowEngine` 每輪先處理中斷。未開始的任務可由 `SlackAnswers` 與 `SlackNotifier` 核對管理者登錄的精確問句、頻道及使用者網址，送出成功直接結案。選配的 `AnswerPolicy` 讓兩個配置角色依來源描述各自選擇，系統重新核對登錄資料。判讀在專案目錄執行，共用 Q0 查證與工具授權。附件由 `AttachmentRelease` 核對受信目錄的內容及目的地收據。`ConfiguredExecutor` 也提供唯讀參考來源選擇。一般純詢問與角色對話在結案前另查 Slack 送出結果，進度卡成功不等於已回答。

`AgentPolicy` 在建立新快照時加入各層 `AGENTS.md` 的保護政策。`ConfiguredExecutor` 釘選既有檔案，`FlowWorkspace` 查核變更路徑。`ProjectUnderstanding` 在寫入節點缺證時要求原角色唯讀補查，仍缺證由既有受阻路線處理。

`scopeRecovery` 由 `ResourcePolicy` 提供交付範圍欄位及分流查核，`Traceability` 在封存前驗證，`TaskContract` 傳遞同版線索。`DispatchRecovery` 核對本輪監督指定的修復方式與負責角色資格，`LiveSupervisor` 透過 `CommandRuns` 核對重驗的讀檔紀錄。

`review/EvidenceCycle` 提供情境證據欄位與核對紀錄。`OperationProof` 在固定操作邊界量測配置指定的輸出。`AutonomousResolution` 共用前置缺口判斷，角色選擇查證方法，獨立核對後才可採納。

`FlowReports` 於派工採納前使用 `agents/DispatchRecovery`。`ConfiguredExecutor` 呼叫監督與唯讀修正，`DecisionHistory` 保存初審的修復選擇，`FlowReports` 接回同輪唯讀重規劃，`LiveSupervisor` 計算共用額度，`FlowEngine` 恢復時核對上游收據。參見[派工異常監督](/docs/configurable-team#派工異常監督)。

`agents/AgentPolicy` 在 `TeamCatalog` 載入時分離系統與專案角色。`ModelPolicy` 解析設定，`AgentRouting` 依快照選模，`EvidenceWork` 保留獨立補證紀錄。派工及操作授權仍由 `flow` 下的執行契約檢查。

啟用 [Q0](/docs/project-understanding) 時，`ConfiguredExecutor` 與 `DispatchInput` 在保存派工前加入角色理解契約，`ProjectUnderstanding` 核對回覆並將查證歷程寫入 `FlowRun.understanding`。
唯讀諮詢由 `ProjectUnderstanding.consult` 限制 Q0 補正次數與剩餘時間。原角色重新查證後，只有完整通過核對的答案才進入 `Consultation.record`。
新版服務階段也可在同版安全條件下唯讀補正一次 Q0。SandboxE2e 核對核准計畫與開放問題，IndependentVerifier 依群組重驗並可由 CaseEvidence 保存逐案摘要。
BrowserE2e 保留原始指令位置，OperationContract 在 QA 派工時排除未另行指定的重複入口。重用、ConfiguredExecutor 交接與驗收各自透過 CaseEvidence.verify 核對逐案 JSON 與日誌。InternalDelivery.visit 共用查閱及交付查核，依快照設定提供產物摘要或封裝清單。

啟用完整分析的新快照由 `RequirementReview.dispatchAdvice` 核對封存前草稿。封存後，`EvidenceCycle.supervision` 串接五問、來源定位及證據分工。`OperationProof.beforeDispatch` 在分流前重查歷史收據，`LiveSupervisor` 發出提醒，`CompletionReview` 逐輪核對識別碼、差異及證據。見[五問與監督交接](/docs/agent-supervision#五問與監督交接)。

配置式任務由 `ConfiguredExecutor` 在模型呼叫前後通知 `RoleProgress`，`FlowWorkspace` 補上實作核對的最終判定。主 App 繼續管理共用卡和核准。Slack 通知由 `SlackAudience` 檢查摘要與版面，派工、諮詢與五問另存於任務紀錄。詳見[進度通知](/docs/slack-progress)。

`DraftRevision` 驗證沿用欄位及分段草稿。`DispatchInput` 比對當次授權的完整替代格式。`LiveSupervisor.forReview` 依快照選監督模型，共用原有監督次數。詳見 [Q0](/docs/project-understanding)。

`ProjectUnderstanding` 在同一到訪依版本、角色與階段提取失敗摘要。`ConfiguredExecutor` 交回逾時事件，`AntigravityRuntime` 只從可辨認的失敗步驟定位缺少的必填路徑、長度違規和單鍵分類錯誤。詳見 [Q0 返工接續](/docs/project-understanding#諮詢後返工與逾時接續)。

`EvidencePlan` 依已維持的退件追蹤重複修法。`DecisionReview` 與 `ReviewFields` 在新版用途審查契約下，要求重審解釋新增缺失，並對歷次已修正項目逐一重驗。詳見[配置式團隊](/docs/configurable-team)。
`DraftRevision` 依快照提供來源分類選項，`SourcePlan` 將唯一選項轉成 `necessity` 後沿用原驗證和儲存格式。

`ProjectKnowledge` 在需求派工前定位版本內知識導航及相對連結，回報時核對原文引用，沿用五問與需求收據傳遞至後續角色。啟用 `decisionReview` 時由 `DecisionReview` 記錄本版指令資格與條款，`RequirementReview` 使用既有審核重試額度獨立重查衝突。詳見[專案知識探索](/docs/configurable-team#專案知識探索)。

`SourcePlan` 按快照擴充需求 schema、核對來源及原檔引用。`ConfiguredExecutor` 將來源提供給階段、諮詢與監督，`FlowReports` 在既有轉交補查內請求缺證診斷。`DecisionHistory` 只交接本輪新裁定的遮蔽摘要。發布與備援資料由 `SourcePlan` 直接讀取快照，執行時仍須另行驗權。

獨立 SERVICE 可依需求基準執行[停機與查核](/docs/service-delivery#停止既有沙箱服務)。ServiceDelivery 核對報告，FlowReports 從 OperationJobs 查核固定執行器的收據。

`AgentPolicy.compile` 分別按 `coordinatorEnabled` 與 `supervisorEnabled` 建立總控及監督者。執行時以快照角色判定，`AgentPolicy.hasCoordinator` 決定總控複核，`reviewActor` 選擇監督者。兩者預設停用，保留專案 PM 分流、資格檢查與本機提醒。`DispatchRecovery` 需要系統監督者及派工修正設定。下段模型監督與異議流程適用於仍有模型監督的快照。

角色分離時，`AgentPolicy.compile` 依 `systemAgents.inspectorEnabled` 建立查核角色。設為 false 時，`RequirementReview.evaluate` 保留需求預檢與變更控制，省略五問建議。實作仍建立 `CompletionReview.start` 起點以更新收據，`CompletionReview.check` 略過模型呼叫，不另啟工作圖觀察者代查。

`ConfiguredExecutor` 與舊版 `StageRunner` 在主角色執行期間啟動 [LiveSupervisor](/docs/configurable-team#執行中監督)。背景工作只讀工具事件與授權收據，在本輪專用檔案回饋並留下稽核。`FlowReports` 在節點報告檢查時核對偏離後的收訖及行動證據，缺證交原引擎處理，配置式派工另由 `ConfiguredExecutor` 依 runtime 與操作契約篩選候選、寫入前重驗，並和真人升級檢查共用唯讀監督額度。決策監督依類別傳回查證指引。資源探索啟用後，派工補查共用交接修正額度，`DecisionHistory` 保存同次到訪的異議。`DispatchInput` 與發布共用 `FlowGates.exemptDependency` 檢查同版核准與收據。資源探索和證據規劃均開啟時，`DecisionHistory` 另保存未解五問的監督理由，`ResourcePolicy.stage` 提供雙方同代資料，`EvidencePlan` 核對修正或異議的來源。五問正式送審前，`FlowReports` 由 `RequirementReview.beforeSubmission` 檢查補件及最後一輪決策監督，兩者各限一次重送，正式審核仍獨立執行。重驗退件計畫時，`FlowGates` 將被檢查的計畫節點交給 `Traceability` 查操作資格，分流節點不會取代原計畫。動態工作圖的 `WorkObserver` 保留完工與草稿審閱。

`FlowCommands` 收到負責人核准需求變更時會清除舊的待審腳本，優先回需求階段，不讓腳本退修改派覆蓋這次決策。
已回覆的待決問題交需求階段確認時，已配置的需求路線與未配置的需求節點 ID 都由 `IssueTracker.systemRequirementsRoute` 判定；確認模式沿用原需求基準。舊版誤停的任務由原負責人續跑時，另核對保存的回報與回覆，不能藉此核准需求變更。

`ConfiguredExecutor` 透過 `ToolLibrary.outputs` 向正式節點、一般唯讀諮詢及決策監督提供本次核對過的產物索引。`EvidencePlan.workspaceFacts` 提供實作候選與路徑限制，供角色區分工作區編輯和系統代跑命令。

[獨立五問測試](/docs/configurable-team#獨立五問測試)由 `AiTeamApplication` 在正式服務初始化前轉交 `FiveQuestionReplay`，只註冊測試所需元件，`--preview` 在建立隔離目錄前結束。實跑依選模結果建立獨立快照，使用隔離的 `TaskStore` 及 `ConfiguredExecutor`。`QuestionReplay` 是僅供 CLI 建立的 `FlowRun` 子類別，以當題的作答與審核契約共用 `FlowReports.reviewDraft`。各題有獨立的退件與審核重試紀錄，同一次測試沿用同一代驗收變更紀錄。不執行正式 `FlowEngine.run` 或封存正式收據。

啟用 [驗收變更監督](/docs/configurable-team#驗收變更監督) 時，`FlowReports` 在補件前呼叫 `RequirementReview.pinInitial`，`review/AcceptanceControl.java` 比對版本，必要時由 `ConfiguredExecutor.reviewAcceptanceChange` 另開唯讀監督，完成逐項核准後才進入本版五問。封存及派工核對驗收歷程。

新 v2 任務由 `FlowRun.newTask` 固定 `taskContract`。`WorkBrief` 組裝工作項，`review/TaskContract` 產生當步契約與假設核對 schema，`HandoffContext` 選取證據，`DispatchInput` 核對內容及版本。詳見 [Task Contract](/docs/configurable-team#task-contract)。

啟用 `requirementReview` 時，`FlowReports` 在採納草稿前透過 `ConfiguredExecutor` 做唯讀獨立審核，`RequirementReview` 綁定版本，`FlowEngine` 核對後才派工。啟用五問的新正式任務由 `FlowRun.newTask` 固定 `advisoryReview`，`executionRecovery` 固定技術交接模式。`AutonomousResolution` 記錄入口缺口，`TaskContract` 交接到執行角色，`ContractRecovery` 與 `AgentDispatch` 比對已失敗的派工方法。`RiskAdvisor` 每版嘗試一次，`ConfiguredExecutor` 將建議交給執行中監督及決策複核。沒有建議或分析失敗都繼續派工。啟用 `evidencePlanning` 後由 `EvidencePlan` 從同代審核紀錄追蹤退件，`OperationPreflight.preview` 唯讀查核路徑與釘選，正式派工仍須通過沙箱預檢。啟用資源探索時由 `ResourcePolicy` 組合操作、適用節點及入口。真人升級由 `ResourcePolicy` 與 `EvidencePlan` 核對節點、操作及諮詢引用，`AutonomousResolution` 分開計算格式補正與技術重評。`LiveSupervisor` 依共用額度複核，啟用資源查證且補查耗盡時由 `FlowReports` 保存原因並停止。實作代跑依 `ResourcePreparation` 比對探測與補裝收據。

啟用 `capabilityPlanning` 時，`AutonomousResolution` 擴充需求 schema，`Traceability` 核對需求基準及測試計畫。`FlowReports` 在需求定版前比對操作提案，分流派工前透過 `WorkScheduler.inputs` 核對目的節點的前置計畫退件。缺口送回配置的受阻路線，擬訂需求及分流升級前可經 `Consultation` 詢問負責角色。

效率機制：`FlowEngine` 對測試計畫的延後／情境重複提供一次原節點自修；受保護路徑改派以相關契約指紋與 Git 物件內容核對後沿用。
`teams/scripts/verify-gradle-jars.py` 提供配置式 Gradle 範例建置與 plain JAR 檢查，可由固定操作及系統獨立驗證使用。

啟用 `purposeReview` 時，`AgentInquiry` 傳遞任務理解與版本，`DraftRevision` 在派工及回報間提供同版欄列沿用，重新檢查合併內容，`ReviewFields` 依本版草稿產生五問選項，新版將缺失與待查陣列轉回共用收據，局部補正後仍由 `RequirementReview` 完整重驗。

`AgentInquiry` 在 `ConfiguredExecutor` 與 `DispatchInput` 套用查證契約，`Consultation` 管理異議，`DecisionReview` 核對來源清單，`ProjectMemory` 篩選可提示的方法代碼。

## 分層責任

| 層 | 負責者 | 內容 |
|---|---|---|
| 人機介面 | Slack 主 App（`zipe-ai-team`）與各角色 App | 事件接收與 ack、去重、白名單授權、討論串回覆、按鈕 |
| 任務治理 | Java Orchestrator | 狀態機、中央佇列與並行槽、人工閘門、稽核、checkpoint |
| 安全隔離 | `ExecutionSandbox`（systemd user unit） | 唯讀掛載、限定可寫路徑、資源上限、逾時 |
| Agent 執行 | runtime CLI（Claude Code／Codex／opencode） | 角色提示、工具白名單、回合上限、結構化輸出 |
| 產物 | Git／GitHub | 每任務獨立 clone、分支、commit、PR |

中央佇列由 `TaskOrchestrator` 依排入順序執行，預設一條主通道；`WorkLanes` 依配置增加主通道與唯讀通道，並分配部署、發布、建置等共用資源
（[任務並行](/docs/parallel-tasks)）。`QueuedTask` 保留任務身分，
排入時以實際 active／pending 工作回報前方任務，開始時通知原討論串。
FlowEngine 的新任務承接、續跑、發布及角色請求均保留這個身分；不能用資料庫任務編號排序代表續跑的 FIFO 順序。

安全隔離刻意放在 runtime 外層：若依賴各 CLI 自己的權限旗標，系統安全性就等於最弱的那個 runtime。
主 App 負責排程、按鈕與流程控制；角色 App 只用來以角色身分發言與接收 @提問，不能自己觸發或中止任務。
啟用 `candidateRoles` 的階段由上游 agent 依能力選擇負責角色，`AgentDispatch` 驗證並保存交接；
執行仍經中央排程與原階段的權限／驗收契約，詳見 [自主派工](/docs/configurable-team#agent-自主派工)。
啟用 `project.focusedHandoffs` 時，`HandoffContext` 依本輪派工與階段依賴挑選提示報告；未解證據及有效需求、計畫與核准仍由系統提供。同一個開關也讓 runtime 會自行載入的專案規則檔不重複附上，服務部署歷史、檔案比對用法與看板已結項目只附給用得到的階段。
`RequirementMemory` 將需求釐清綁定同任務的基準、補充及決策。`FlowEngine.runConsultations` 先核對歷史答案，未命中時才由 `ConfiguredExecutor.consult` 將原文及歷史交給需求入口。提問者沿用原續跑機制。

設定了 `collaboration` 的團隊另外提供兩種協作：
- **自主選角**（`collaboration.agentDecisions`）由 `OperationContract.scoped` 限定實作操作，`Consultation` 依角色提問交接，`RequirementReview` 與 `LiveSupervisor` 核對退件。新受阻事件由 `ProjectMemory` 排入 `ExperienceLearner`，只存待驗線索。
- **角色諮詢**（`Consultation`）：節點可以暫停，向 `consultRoles` 裡的角色唯讀提問，再用原本的 session 接著做，不計次。
- **共享看板**（`TeamBoard`）：所有角色共用的決策、假設、問題與風險紀錄，承接成新任務時一起帶過去。

兩者都不會新增人工停止點，也不能擴權。詳見[角色諮詢與共享看板](/docs/configurable-team#角色諮詢與共享看板2026-10-17)。

設定了 `githubIssues` 的團隊可在 Slack 以 `issues`／`處理 issue #N`、清單上的「處理」按鈕，或由 intake／角色對話在報告的 `github_issue_request` 請系統代辦，接 GitHub issue（`IssueCommands`）：需求不清時系統在 issue 留言提問，`PullRequestMonitor` 查到提出者回覆就自動續跑，PR 合併後關閉 issue（`GitHubIssues`、`GitHubIssueFlow`）。agent 不能自行留言或關單。詳見 [GitHub issue 接單](/docs/github-issues)。

設定了 `attachments` 的團隊，agent 可在報告宣告要給使用者下載的檔案；`Attachments` 驗證路徑、機密檔與大小後，

設定了 `project.projectSkills` 的團隊，`ConfiguredExecutor` 和 `DispatchInput.readOnly` 以 `ProjectSkills.index` 列出專案 repo 內 skill 的名稱與說明；
開啟提案時審查報告多一欄 `skill_proposal`，PR 開出後 `FlowPublication.openSkillProposal` 另開獨立任務，依新任務設定發布 PR。
選用的 SkillLearning 在既有回合記錄使用觀察，SkillReads 另核對 CLI 讀檔事件，審查時附上同專案歷史。詳見[專案 skill 索引與提案](/docs/configurable-team#專案-skill-索引與提案)。

固定唯讀節點可由 `Node.executionRole` 套用快照的 `nodes.<id>.model`。進度標籤及正式呼叫採用該模型，派工檢查依快照獨立核對。角色對話仍沿用角色設定。

`ConfiguredExecutor` 在 runtime 呼叫前以 `DispatchInput` 核對最終輸入並按次保存提示／schema／來源／結果。新 v2 快照以資產契約標記強制，舊快照只觀察。`TaskContract.evidenceMismatch` 按整數值核對交接資料。查閱檔缺失或損壞可重建一次，來源本身無法完整還原則直接走原受阻路由，防循環與權限不變。詳見[最終輸入核對](/docs/configurable-team#派工前的最終輸入核對)。

設定了 `project.browserE2e` 的團隊，`TeamCatalog.load` 以 `BrowserE2e.expand` 展開固定操作；`IndependentVerifier.effectiveSpec`
只有沒有授權部署目標時，才在 HEAD 已有 Playwright 設定時追加本機 E2E 指令；測試計畫未就緒時可填 `browser_e2e_offer`，`FlowReports.offerBrowserE2e` 貼詢問按鈕，
負責人按下由 `enableBrowserE2e` 經 `openSystemTask` 另開安裝任務。詳見[瀏覽器 E2E 驗收](/docs/browser-e2e)。
`WorkScheduler` 依 `SandboxE2e.documentRoute` 將符合條件的純文件實作直接交 QA，`FlowEngine` 查核實際變更，發布時另核對系統收據。`ContractRecovery` 在分流重派前核對同一閘門的退件次數。

有授權 `serviceTarget` 時由 `SandboxE2e` 優先要求部署後真實 E2E 與同次部署收據，缺 Runner 不降成本機；開啟 `autonomy.reviewCoverage` 時由 `ReviewCoverage` 要求審查逐項交代所有驗收項目並帶入上一輪判定；釘選驗收腳本改版時 `ScriptPinChange` 停給負責人核准，開啟 `autonomy.scriptPinReview` 時先由 `ScriptPinReview` 請訂計畫的角色唯讀預審，有缺口交回實作（`#pin-review`）；新提交只改 `serviceTarget.deployUnaffectedPaths` 時由 `SandboxE2e.carryDeployment` 核對前次部署，`IssueTracker.carryDeploymentIssues` 只把符合核准計畫的新增 QA 問題留為 OPEN 交驗收，QA 沒對目前部署跑 E2E 時系統請它補跑一次（`#sandbox-e2e-missing`）；獨立驗證只保留非本機 E2E 指令。
`FlowEngine` 在這條路線啟動部署前核對已提交 Runner 與工作區檔案；已提交內容改版時由 `ScriptPinChange` 停下請負責人核准，核准後只修改 `FlowRun.taskPins` 與任務快照。`FlowSuccessors` 對承接版本重新查證，`FlowPublication` 收到 PR 合併證據後重查發布條件，再由 `PinnedConfigUpdater` 比對遠端基準、同步寫回 overlay 與線上 teams，`TeamCatalog.reload` 確認版本後才提供給新任務（見[釘選腳本改版的核准](/docs/browser-e2e#釘選腳本改版的核准)）。QA 選用的本機固定操作由 `IndependentVerifier` 在隔離副本試跑，成功證據可按配置重用。詳見 [QA 配置試跑](/docs/baseline-verification#接入部署後-qa-時的試跑)。
未經獨立內容核可時，`SlackNotifier.uploadConfigured` 不傳送附件，不影響驗收收據。詳見[附件上傳到討論串](/docs/configurable-team#附件上傳到討論串2026-11-03)。
反方向：使用者 @訊息的附檔由 `SlackListener` 經 `InboundFiles` 登錄（不連網），`FlowDialogue.stageInbox` 在執行 agent 前以 `SlackNotifier.downloadFile` 下載並放進工作目錄的 `.ai-team-inbox/`（git exclude），PDF／Office 另由 `DocumentMarkdown` 轉出 `.md` 輔助版本。附件索引保存在 `FlowRun.attachments`。`ConfiguredExecutor.invoke` 透過 `InboundFiles.acquire` 為獨立審核、諮詢及一般派工核對版本並補回副本。啟用任務並行時，還沒有工作區的帶附件任務改在 `WorkspaceManager.readCopy` 建立的專用唯讀副本執行（[附件隔離](/docs/parallel-tasks#附件隔離)）。Linux 可讓 PDF 優先在隔離環境使用本機 `pdf2md`，失敗回退 PDFBox。詳見[接收使用者附檔](/docs/configurable-team#接收使用者附檔2026-11-06)。

`FlowWorkspace` 在實作開始時保存當步契約與起始差異，`CompletionReview` 透過獨立唯讀 session 查核實際變更及同版建議。`FlowReports` 在採納成果前處理已確認的偏差。新任務的實作段不再使用選用的工作圖觀察額度。
若首次完工核對有工具失敗，`CompletionReview` 沿用一次重試，要求新 session 逐項補證並核對契約引文及 Git 差異。兩輪皆未完成時保留成果，啟用 `evidenceRecovery` 後交回受阻分流，舊快照仍走原錯誤處理。`OperationProof` 重核當輪與同分段歷史收據，分辨契約與來源變動。缺少監督收訖時，有固定操作紀錄的實作段可進入獨立重判。分流前以 `WorkScheduler.inputs` 查待補證的前置結果。

`experience/SharedContext` 供新 v2 的 ConfiguredExecutor 與 DispatchInput 共用。SkillReads 核對讀檔事件，CompletionReview 取得當輪實作證據。任務釐清仍由 RequirementMemory 管理。

設定了 `project.dynamicPlan` 的團隊採任務導向動態拆解：planner 節點產出工作計畫（`DynamicPlan` 驗證），`FlowEngine` 在 planner 完成後停下請真人核准工作圖（`GraphApproval`），核准後以管理者範本把工作項實例化成全新 v2 定義（`DynamicPlan.instantiate`／`regenerate`，通過完整 `TeamCatalog.validate`）並重生該任務快照，之後原樣驅動；權限只來自範本，重生後 `dynamicPlan` 清空。動態工作項在建立工作單前由 `WorkGraph.prerequisites` 列出核准計畫內所有上游，再由 `FlowEngine.checkNodeDependencies` 核對契約；同一輪續跑不重複派工。工作圖模型與排程判斷在 `WorkGraph`／`WorkItem`／`WorkScheduler`；觀察者（`WorkObserver`）在驅動期回報工作圖進度（第 6 點），並在 `observeDriftBudget`&gt;0 時以唯讀 AI（有界 budget）判斷工作項是否偏離目標，偏離則循既有 `blocked` 路由交 triage，不自行擴權。記憶採兩層：共同記憶（`flow_run` 快照裡的看板、問題清單、交接、報告收據、工作計畫與觀察者狀態）持久且跨 CLI／角色／session，是唯一交接面；角色私有記憶（各 CLI 的對話 session）僅限單次會話、非交接面。未設定＝停用、既有配置不變。已在隔離 Slack 實例驗證工作圖核准、實例化、範本固定操作綁定與專用語意觀察者呼叫。詳見[任務導向動態拆解](/docs/configurable-team#任務導向動態拆解2026-12-10)與其中的[記憶分層](/docs/configurable-team#記憶分層)。

## 兩種執行模式

新 v2 快照共用 `IssueTracker`：`FlowRun.issueInventory` 完整保存問題、承接不遺漏。
啟用 `coordination.dispatcher` 時，新問題改由同一協調角色整理分類，專業角色只報證據與既有 issue_checks。`CentralDispatch` 核對角色／路線及版本綁定工作單，`WorkBrief` 固定注入工作項目標、驗收條文與交付條件；靜態工作無有效單先回總控，動態首次派發可沿用已核准工作圖，不額外呼叫總控模型。舊快照不升級，既有核准與次數上限不變。詳見[單一協調角色派工](/docs/configurable-team#單一協調角色派工2026-12-11)。

沙箱 E2E 草稿由 `DynamicPlan` 與 `SandboxE2e` 核對執行部署和唯讀核對收據的節點。啟用核准前審閱時，`WorkObserver` 對已通過結構檢查的草稿回報語意偏離，沿 planner 的受阻路線交總控重派。`SandboxE2e` 以 `OperationJobs` 的固定執行器紀錄核對 QA 引用的部署收據。

需求映射與逐項驗收缺漏會被 `FlowGates` 擋下，沿既有責任路由修正。角色與專案名稱不參與判斷；
舊快照維持舊契約，詳見[跨專案問題完整性](/docs/engineering-workflow#跨專案問題完整性2026-10-11)。

指定舊檔保持不變時，`FileComparison` 處理測試計畫的路徑契約，`WorkspaceManager` 比較固定 Git 版本的檔案物件，
`IndependentVerifier` 保存比對收據並於發布前查核；差異沿既有驗證失敗路線交回實作。這項能力不需要擴充 agent 的 shell 權限。
`JsonAdditionsComparison` 沿用這條路線，沿承接鏈取得原始 Git 基準，再比較允許指定新增項目的 JSON。

| 模式 | 啟用方式 | 狀態 |
|---|---|---|
| 配置式（v2） | `AI_TEAM_DEFINITION` 指向團隊 JSON | **現行**。流程、角色、權限都在 JSON；由 `FlowEngine` 執行 |
| legacy 五角色 | `AI_TEAM_DEFINITION` 留空 | 相容舊任務用。不要再擴充 legacy role switch |

每個服務實例只載入一份團隊配置。每個任務建立時保存完整配置快照（`flow_run`），
之後修改配置**不影響**既有任務；要讓舊任務套用新規則，需走受控配置遷移或「改用新任務繼續」。

`FlowVerification` 與 `FlowReports` 留下相容路由、決策與重驗稽核。新 PR 建立後 `FlowPublication` 呼叫 `BranchRetirement` 評估並依配置派出獨立任務。
`WorkScheduler` 合併圖與節點依賴，並解析通過回報的目的地。
`FlowVerification` 交付驗證失敗證據，`FlowReports` 處理回報與補件，`FlowEngine.transition` 統一記錄交接。
`FlowEngine.runFlow` 依序處理前置檢查、節點進入、執行、回報驗證與轉移，每個階段可以要求重新檢查節點或停止。
失敗時依原規則恢復本輪計次與一次性授權。動態工作圖以重生後的循序配置執行。`DynamicPlan` 把引用實作、服務與驗收範本的固定操作綁到對應工作項，`OperationContract` 依該節點驗證操作，`SandboxE2e` 驗證部署、QA、審查與發布前置。見[流程引擎的責任邊界](/docs/configurable-team#流程引擎的責任邊界)。

配置了 `service` 節點與 `serviceTarget` 的團隊另提供 `intake → service → end`：由 Infrastructure 建置既有服務並檢查啟動結果，
失敗經 `service_triage` 派回修正。服務路線不進 QA 計畫、開發獨立驗證或 PR 發布；目標主機未配置則等待補齊。
開發流程另有 `review 受阻 → triage → deploy → review → approval`（2026-10-31）：deploy 同為 SERVICE，但不提交、保留獨立驗證收據。
service_triage 可改派 `plan` 進開發流程（2026-10-31），FlowServiceArtifacts.leaveStandaloneService 先移出系統提交的部署檔；
intake 看得到工作區尚未交付的 commit（ConfiguredExecutor.pendingCommits），避免承接任務走不開 PR 的只部署路線。
詳見 [服務建置](/docs/service-delivery)。

## 任務生命週期（典型配置）

節點與角色都由團隊配置決定，以下是內附配置共用的典型流程；不同專案可以增刪節點與角色（例如不設 design、另加 frontend），不需要改程式。

```text
Slack @主機器人 需求
  → intake        PM（coordinator）整理需求基準：需求 ID、原子驗收項目、範圍、待確認問題
  → design        Architecture（architect）設計
  → plan          QA（tester）撰寫測試計畫：每個情境引用 operation_ids 並提供反例
  → implementation Backend（builder）在獨立 clone 實作並 commit
  → [確認測試計畫已核准]（可依設定自動核准，失效計畫在階段開始前退回重訂，rules 程式套用需要在提案前核准）
  → [系統獨立驗證：管理者固定的建置／測試指令，產生綁定 HEAD 的收據]
  → verification  QA（tester）逐情境執行並附證據
  → review        Code Reviewer（inspector）獨立審查
  → approval      [依快照自動或手動開 PR] → 推分支、開 PR → 狀態 PR_CREATED
  （核准前發現問題）驗收負責人回報 → 舊核准卡失效 → 回既有審查分流 → 重新檢查與核准
  （有配置沙箱 E2E）部署 → QA 實測已部署版本 → 審查 → 依快照自動或手動開 PR
  （選用）PR 與基準衝突 → 回原任務 implementation 解衝突 → 驗證／驗收／審查 → 推回同一個 PR（PullRequestSync）
  PR 已合併 → COMPLETED 並刪除工作區（PullRequestMonitor → FlowEngine.checkPullRequest，AI_TEAM_PR_TRACKING，2026-11-06）；來自 GitHub issue 的任務同時關閉 issue
```

同一流程的圖示（虛線是受阻分流，粗框是真人閘門）。計畫核准由 `FlowEngine` 在進入 VERIFICATION 閘門節點前檢查，
所以實作可以先跑：

```mermaid
flowchart TD
  start(["Slack @主機器人 需求"]) --> intake["intake<br/>PM 需求基準"]
  intake -->|question| answer(["回答後 end"])
  intake -->|服務路線| service["service<br/>Infrastructure 建置服務"] --> svcEnd(["end，不開 PR"])
  intake --> design["design<br/>Architecture"]
  design --> plan["plan<br/>QA 測試計畫"]
  plan --> impl["implementation<br/>Backend 實作並 commit"]
  impl --> approved{"計畫已核准？<br/>PlanApproval"}
  approved -->|否| waitPlan["AWAIT_HUMAN<br/>等提出者核准"]
  waitPlan --> verify0
  approved -->|"是（含自動核准）"| verify0["系統獨立驗證<br/>IndependentVerifier"]
  verify0 --> verification["verification<br/>QA 逐情境驗收"]
  verification --> review["review<br/>Code Reviewer"]
  review --> prGate{"依快照自動或手動開 PR"}
  prGate --> pr["推分支、開 PR<br/>PR_CREATED"]
  pr -.->|"選用：與基準衝突<br/>PullRequestSync"| impl
  pr -->|"已合併<br/>PullRequestMonitor"| done(["COMPLETED"])

  design -.->|blocked| triage["triage<br/>PM 分流"]
  plan -.->|blocked| triage
  impl -.->|blocked| triage
  verification -.->|blocked| triage
  review -.->|blocked| triage
  triage -.->|"implementation／verification／plan／design"| impl
  triage -.->|requirements| intake
  triage -.->|human| human["AWAIT_HUMAN"]

  classDef person stroke:#d97706,stroke-width:3px
  class waitPlan,prGate,human person
```

典型配置中，design、plan、implementation、verification、review 節點受阻（`blocked`）時交給 **triage**（PM 分流）；
intake 與 triage 受阻則交真人。實際依任務保存的配置快照，舊快照的 design 可能直接交真人。
`prompts/intake.md` 以目標、工作性質、做法、證據與重估條件引導需求分析。使用 `prompts/shared.md` 的正式角色遇到反證時回報影響與重驗方式，`prompts/planner.md` 將必要條件帶入工作項，`prompts/triage.md` 依證據調整派工。各提示依快照設定載入，不依工作類型新增流程分支。
正式工作角色依共用規則以既有報告提出有證據的專案規則修正要求，分流依原授權決定合併派工或保留建議。分流只能回傳配置中既有的 route：
`implementation`、`verification`、`plan`、`design`、`requirements`（回到 intake 改需求）或 `human`。
agent 不能自行指定角色或跳到任意節點。

### 防循環與上限

- 節點 `maxVisits`（最多 3）計算的是「輸入完全相同的連續重跑」；commit、前置結果、受阻發現或真人補充改變就重新起算。
- 整輪 `maxTransitions`（範例為 24，上限 64）。
- 達上限後，有證據且依配置路由的受阻事件可自動交接：每任務最多 6 個事件、每事件最多經過 12 個節點。
- runtime 啟動的系統性失敗（執行檔不存在、DNS 中斷、沙箱啟動失敗等）自動重試最多 2 次，不計次。
- 用完時停止訊息會說明原因並提供真的可用的選項（延長授權、受控恢復、改用新任務繼續）。
- 負責人新的真人輸入只往 PR 核准走時（「移出範圍」裁定待決問題、「開 PR」補跑審查），沿 `next` 到核准節點的固定步數另給一次有界額度，
  任何節點受阻就收回（`OwnerIssueDecision`，2026-10-23）。
- PR 衝突同步每輪另有固定 8 次換手額度，整輪上限已用完的舊任務也能完成一輪，不重設歷史計數（`PullRequestSync`，2026-10-23）。
- 在主 repo 執行的唯讀節點，派工前先 fetch 遠端記錄（60 秒內不重複），提示寫明記錄時間（`WorkspaceManager.refreshOrigin`，2026-10-23）；主 repo 在基準分支且沒有修改時快轉到 `origin/<基準分支>`，讓前段節點讀到最新程式（2026-10-31）。
- 實作節點（`scope=WORKSPACE`）每一輪動手前，系統先把最新基準 merge 進任務分支；有衝突由該輪角色先解，系統核對合併結果（`BaseSync`，2026-10-24）。
- 流程重走時，前次結果仍然有效（同 commit、前置結果相同、需求沒變或只刪減、沒有新問題）的設計、計畫、實作直接沿用，不呼叫 agent、不計換手（`ReceiptReuse`，2026-10-23）；節點一旦開始重跑，同一節點的格式重送或恢復不再沿用它自己的舊結果（2026-12-07）。
- 需求節點選 `light` 路線時直接進測試計畫；從未執行的 REPORT 節點（設計）在前置與發布檢查視為略過，不補跑（`FlowGates.bypassed`，2026-10-28）。
  需求與分流節點的 context 附全隊名單，跟著 `collaboration` 開關（`TeamRoster`，2026-10-28）。

### 人工閘門（永遠需要真人）

- 測試計畫核准（除非專案設定自動核准且通過機械檢查）
- 需求變更核准
- DeliveryPolicy 依需求及審查契約核對交付範圍，推送前比對原件。FlowPublication 通過原發布檢查後，內部路線由 InternalDelivery 保存驗證產物與變更集，跳過 PR。詳見[內部交付](/docs/engineering-workflow#內部交付)。

- 首次發布由 `FlowPublication` 讀取快照，`autoCreatePullRequest=true` 時通過檢查即轉 `PUBLISH_RUNNING`，否則等待 PR 核准。**計畫核准不等於 PR 核准**；核准收據綁定配置、需求基準與計畫版本。
  另有已開出的 PR 衝突同步後，若配置開啟 `pullRequestSyncAutoPush` 且證據全部通過，就直接推回同一個 PR（使用者 2026-10-23 同意）
- `PR_CREATED` 只表示自動開發管線結束，**不代表已合併、發布或產品驗收**；系統查到 PR 已合併時才轉 `COMPLETED`

只有任務提出者（`requester_user_id`，即驗收負責人）能核准計畫、需求變更與 PR。

## 任務狀態（`task.state`）

| 分類 | 值 |
|---|---|
| 佇列 | `QUEUED` |
| 等待 | `WAITING_QUOTA`、`RESUME_QUEUED`、`TRIAGE_QUEUED`、`AWAIT_PR_APPROVAL`、`AWAIT_HUMAN` |
| 執行中（v2） | `PM_TRIAGE_RUNNING`、`DIRECT_RUNNING`、`STAGE_RUNNING`、`PUBLISH_RUNNING` |
| 執行中（legacy） | `PM_RUNNING`、`ARCH_RUNNING`、`QA_PLAN_RUNNING`、`IMPL_RUNNING`、`QA_RUNNING`、`REVIEW_RUNNING` |
| 終止 | `COMPLETED`、`PR_CREATED`、`ABORTED`、`FAILED` |

配置式流程目前停在哪個節點，存在 `flow_run` 的 JSON 快照（`node`、`activeNode`、`visits`、`receipts`、
`blockedFindings`），不在 `task.state`。完整欄位見 [data-model](/docs/data-model)。

## 程式碼地圖

根目錄 `orchestrator/src/main/java/com/zipe/aiteam/`：

| 套件 | 責任 | 關鍵類別 |
|---|---|---|
| `task/` | 任務狀態機、佇列、legacy 管線與各種閘門 | `TaskOrchestrator`、`Task`、`ReviewGate`、`QaGate`、`TriageGate`、`QuotaAutoResume` |
| `flow/` | 配置式流程引擎與 v2 契約 | `FlowEngine`、`TeamDefinition`、`TeamCatalog`、`FlowLimits`、`AutomaticHandoff`、`Traceability`、`IndependentVerifier`、`VerificationPlan`、`OperationContract`、`OperationJobs`、`PlanApproval`、`ToolTrust`；動態拆解：`WorkGraph`、`WorkItem`、`WorkScheduler`、`DynamicPlan`、`GraphApproval`、`WorkObserver` |
| `runtime/` | 各 CLI adapter、typed timeout 與診斷 | `AgentRuntime`、`RuntimeRegistry`、`ClaudeCodeRuntime`、`CodexRuntime`、`OpenCodeRuntime`、`RuntimeTimedOut`、`QuotaExceeded`、`ProviderAccessDenied`、`ProviderRefusal` |
| `sandbox/` | systemd 執行沙箱與政策 | `ExecutionSandbox`、`SandboxPolicy`、`SandboxUnitCleanup`、`TaskUnits` |
| `slack/` | Slack 進入點、發言身分、按鈕、進度卡 | `SlackListener`、`SlackEvents`（選用的角色 HTTP 簽章驗證與事件分流）、`SlackNotifier`、`SlackAudience`、`RoleProgress`（角色狀態與交接）、`DeveloperMode`（個人統計）、`SlackLinks`、`HumanGate`、`HumanInput`、`PlanReview`、`SpinoffButtons`、`StageProgress` |
| `store/` | 預設 SQLite、實驗性 PostgreSQL 存取與稽核；寫入成功後發監控事件（選配） | `TaskStore`、`AuditLog` |
| `monitor/` | 選用的唯讀監控頁後端（預設關閉、只綁本機）：查詢、指標、SSE | `MonitorController`、`MonitorQueries`、`MonitorStream`、`RoundTripMetrics`、`WorkGraphView`、`PromptFiles`、`Redaction` |
| `workspace/` | 每任務獨立 clone；磁碟不足或閒置時回收建置產物 | `WorkspaceManager`、`WorkspaceReclaimer` |
| `publish/` | 推分支與開 PR；GitHub issue 讀取、留言與關閉 | `PullRequestPublisher`、`GitHubIssues`、`GitHubRepo` |
| `agent/` | legacy 階段定義與執行 | `StageSpec`、`StageRunner` |
| `config/` | 啟動設定驗證 | `AiTeamProperties` |

其他位置：

| 路徑 | 內容 |
|---|---|
| `orchestrator/teams/*.json` | 團隊配置的內附範例（node-web、maven-library、gradle-fullstack）；各專案實例的配置放實例 `team-overlay/`，部署時疊進 `teams/`（[實例 overlay](/docs/configurable-team#內附範例與實例-overlay)）。流程、角色、權限與操作都寫在配置裡，程式不含專案特例。可用的功能開關見[功能開關一覽](/docs/configurable-team#功能開關一覽) |
| `orchestrator/teams/prompts/`、`schemas/` | 配置式節點的提示與輸出 schema |
| `orchestrator/prompts/`、`orchestrator/schemas/` | legacy 五角色的提示與 schema |
| `orchestrator/src/main/resources/schema.sql` | SQLite DDL 與 PostgreSQL 建庫基準 |
| `monitor-ui/` | 唯讀監控頁前端原始碼；建置產物提交在 `orchestrator/src/main/resources/static/monitor/`，見[唯讀監控頁](/docs/monitor-dashboard) |
| `deploy/bootstrap/` | 新安裝與升級共用 `build-orchestrator.sh`。新安裝由 `workdir.py` 管理暫存、證據與回收，升級保留呼叫者的來源目錄 |
| `deploy/bootstrap/artifacts.py` | 隔離建置可選用區塊去重封存，憑整檔摘要驗證並還原。各站正式執行與回復檔獨立保留 |
| `deploy/bootstrap/portable.py`、`PortableEvidence.java` | SQLite 分站壓縮去重、隔離還原與歷史證據重驗，不啟動服務或覆寫經驗 |
| `deploy/bootstrap/disk_guard.py` | 選用的使用者計時器監控容量，僅回收通過收據、身分及占用檢查的受管工作暫存 |
| `deploy/bootstrap/dependency_pool.py` | 依審查過的清單建立維運工作專用副本，沿用產物去重庫的儲存格式，原驗證快取與執行器權限不變 |
| `deploy/bootstrap/cli_update.py` | 既有 CLI 固定版本準備和交換。候選與紀錄存於服務帳號的私有目錄，登入資料由原 CLI 管理 |
| `deploy/deploy-orchestrator.sh`、`deploy-jar-safe.sh` | 既有 VM 的受控部署（新機不用） |
| `deploy/agent-manifests/` | 角色 Slack App manifest |
| `.ai/` | 開發者本機的跨工具交接紀錄（不進版控、不是執行設定） |

## 執行時資料在哪（正式機）

| 資料 | 位置 |
|---|---|
| 服務根目錄 | `~/ai-team`（`AI_TEAM_HOME`） |
| 資料庫 | 預設 SQLite，另可由 database.sh 初始化 PostgreSQL。管理服務獨立於監控，預設不啟動 |
| 任務工作區 | `AI_TEAM_WORKSPACES` 下的 `task-<id>` 獨立 clone |
| 階段 log | `AI_TEAM_LOGS/<id>/`，例如 `verification.codex.jsonl`、`*.stderr.log` |
| 固定執行器 journal（2026-10-20 來源新增） | AI_TEAM_HOME/operation-jobs/&lt;task&gt;/&lt;id&gt;.json，在模型工作區外 |
| 沙箱 E2E 截圖與影片（2026-12-04 起） | AI_TEAM_HOME/operation-artifacts/&lt;task&gt;/&lt;job&gt;/，固定執行器自沙箱取回，見 [browser-e2e](/docs/browser-e2e) |
| 系統代跑固定操作收據（2026-12-06） | AI_TEAM_HOME/system-operations/&lt;task&gt;/&lt;id&gt;.json 與同名 .log；client 在 AI_TEAM_HOME/system-operations/system-op.py；工作區 `.ai-team-ops/` 只是請求佇列，選用 isolatedBuild 時由 isolated-build.py 在 unit 私有 /tmp 驗證，不回寫產物，見 [本機測試能力](/docs/local-test-capabilities) |
| 取消要求／執行器心跳（來源新增） | AI_TEAM_HOME/operation-cancellations/&lt;task&gt;/&lt;id&gt;.json、AI_TEAM_HOME/operation-executor-heartbeat |
| 服務 log | `~/ai-team/orchestrator.log` |
| 每次 agent 呼叫實際送出的提示與輸入 | AI_TEAM_HOME/flow-assets/&lt;task&gt;/&lt;rev&gt;/&lt;node&gt;-call-*/（監控頁「提示詞」分頁讀這裡） |


## 服務執行工具（2026-10-10）

服務建置另有 `orchestrator/teams/skills/service-build/`：工作區 client → Agent VM systemd 執行器 → SSH 公鑰直連目標。執行器讀即時任務授權，執行四個固定操作，目標持久化收據並交回工作區；不透過 Slack 傳遞憑證。詳見 [服務建置](/docs/service-delivery)。

### 文件任務驗證（2026-10-12 來源更新）

工作分類由共用提示指導，純文字採合併內容查核、文件站採隔離副本建置、SQL／設定採行為驗證；不是新的節點或跳關。
plan.protected_path_changes 由實作前置計畫提供，ProtectedPathFallback 取清單與允許目錄交集，FlowEngine 在代提交前逐檔核對。文字提及不再觸發改派。
`CentralDispatch` 為改派及接手衍生各自的角色與起始 commit，保留原派工。改派沙箱只對核准的單一檔案開放寫入，`DispatchInput` 依本次分段工作單檢查。
實作節點可選 `protectedPathFallback.programRules`：`ConfiguredExecutor.proposeRules` 以原角色的新唯讀 session 產生已授權 rules 提案，`RulesProposal` 核對原文與安全路徑後套用，沿用稽核與收據；提案不符時退回原改派。詳見[多 runtime](/docs/multi-runtime#rules-由程式套用2026-11-06)。
現有 requires、計畫核准、QA／Review 與 PR 閘門保持；舊快照不自動載入新提示／schema／操作，詳見[配置流程](/docs/configurable-team)。


### 2026-10-19 部署脈絡（已部署）

服務目標的歷史背景由 TaskStore.serviceHistory → ServiceDeploymentContext → ConfiguredExecutor 注入所有正式節點；管理者說明讀自實例 service-context/&lt;target&gt;.json，不自動執行管理命令。service 節點交付成功時 FlowEngine 以 ServiceArtifacts 把部署檔存到 service-context/&lt;target&gt;.files/，下次執行 service 節點前補回工作區並提交（開發後部署的 deploy 節點只補不提交，結束後以 WorkspaceManager.revertPaths 移出）。


### SSH 直連規格

Agent VM 的 systemd 固定部署執行器以 SSH 公鑰直連目標 VM；網路、公鑰、主機指紋、受限入口與 health 已實測，不需要 Windows broker。舊 skill 快照的任務須新任務承接。詳見 [直連部署](/docs/direct-ssh-deployment)。

2026-10-20：SSH目標取消逐版來源manifest比對，沿用任務SERVICE授權、SSH身分與固定操作；SHA256只作傳輸完整性和收據綁定。新版本不需人工更新清單。

## 持久長作業恢復分層（2026-10-20）

client → Agent VM 固定 executor → SSH root 固定入口 → 獨立 systemd job／持久 result。角色仍只呼叫四個固定業務操作；result/status/cancel 由執行器管理，不給模型任意 SSH。Agent journal 與遠端 root 收據分開保存，SQLite 連線明確關閉，heartbeat 獨立於工作區。

OperationJobs 驗證 task／node／HEAD 與結果綁定；ConfiguredExecutor 注入系統檢查點。client 每次最多等待 100 秒後交回 OPERATION_PENDING（附 next），同一 job 300 秒內模型再呼叫接著等，之後才 BLOCKED；FlowEngine 在一般受阻路由之前等待 journal，沒有模型程序但保留中央執行槽，續同 activeNode 不新計次。RuntimeTimedOut 的 MODEL 階段須 cleanup=CONFIRMED 才可走逾時對帳；精確模型 unit 的 cgroup 清理不波及獨立 executor／遠端 job。

重啟恢復由 TaskOrchestrator.recoverOnStartup → FlowEngine.recover 經中央佇列排原 task；只涵蓋原執行中／RESUME_QUEUED、node=activeNode 且有有效同 HEAD journal 的配置任務。舊 AWAIT_HUMAN 另需管理者先核實收據，再以一次 AI_TEAM_RESUME_OPERATION_TASK 指定。真人中斷產生精確 job 取消要求，模型 timeout／SSH 斷線本身不取消。

靜態團隊啟用交付能力核對時，`StagedDelivery` 比對計畫內仍待獨立驗收的 ID。準備驗收有效後，`FlowEngine` 在審查前銜接獨立服務節點並回到原審查。缺少路線時保留準備工作；`FlowPublication` 再查本次作業紀錄。

原範圍內補驗的負責人確認由 `FlowEngine` 銜接 `ContractRecovery` 與 `IndependentVerifier`。系統核對已確認的問題版本、原 QA 報告及獨立驗證紀錄，直接排既有審查節點。舊版停在需求問答路由時，可用一次性的 `AI_TEAM_RESUME_CONFIRMED_REVIEW_TASK` 重新核對並排原任務。

已驗證的同 HEAD prepare/start 可重用，health 綁當次 start release。未知結果不新建相同 start，已成功的版本不得重建。流程細節見[直連部署](/docs/direct-ssh-deployment)。Linux cgroup 與 SSH 背景 health 已實測；重啟、取消與所有故障組合的真實端對端尚未全面演練。


### 服務追問與來源清理（已部署）

ConfiguredExecutor在結案來源已清理時建立dialogue-evidence，保持非產品來源標示；ServiceSupport從非機密service-context啟動固定support.py，從service-support取得新探測/修復證據。模型收到歷史收據與新診斷，FlowEngine驗證入口並必要時自動改寫回覆；原任務驗收不被對話覆寫。root SSH新增repair只操作已存在active應用，沒有新來源建置。原對話可透過AI_TEAM_RESUME_DIALOGUE_TASK正式續跑。


### 模型前持久診斷（已部署）

FlowEngine先執行固定ServiceSupport worker並用StageProgress回報，再呼叫ConfiguredExecutor。worker以Linux flock保護每task診斷，原子保存job/current與原repair ID；模型改寫只讀結果。FlowEngine.recover僅對有效、身分相符的執行中服務對話，或乾淨同HEAD/activeNode的SERVICE階段排回原任務，不更換快照或父任務。ConfiguredExecutor依任務狀態產生對話system與目前能力摘要；未新增角色權限或並行。

## 受阻處理邊界

需求定稿時由 `RequirementReview` 提供範圍查核指引，`RiskAdvisor` 獨立核對。受阻時 `FlowReports` 經 `EvidencePlan` 把可驗證的本輪諮詢交給直接承接的分流角色。`RequirementMemory` 保存版本索引，`ResourcePolicy` 保留失敗證據與獨立複核條件。詳見[分流與受阻處理](/docs/pm-triage)。

`ConfiguredExecutor` 組裝選用的自主處理契約，`DynamicPlan` 驗證展開後的工作圖。`FlowReports` 在正式諮詢後、登錄問題前呼叫 `AutonomousResolution` 核對升級證據。既有格式補件由 `ReportRecovery` 判定，技術方案由 Agent 在配置路線內選擇。

## 專案長期經驗

啟用交付學習時，`FlowDialogue` 完成角色對話後交給 `ProjectMemory.captureDeliveryFeedback` 核對原單與身分。`ProjectMemory.prepare` 依團隊配置提供環境查證提示及待驗線索。`InlineLearning` 與 `ExperienceLearner` 沿用同版收據與獨立審查，追蹤候選在後續任務是否解決。

`ProjectMemory` 同步記錄受阻線索、固定操作收據摘要、ToolLibrary 核對的交接索引檔數及後續節點進展，與背景驗證的成功經驗分開保存。

TeamCatalog 驗證 MemoryPolicy，DynamicPlan 保留快照設定。ConfiguredExecutor 透過 ProjectMemory 在正式派工前檢索、回報後取出查詢與回饋。ExperienceLearner 從終態補單，優先領取已授權的 AUTO 工作。LearningEvents 從稽核、階段與使用紀錄還原事件，逐組核對來源與經驗。LearningFollowup 核對缺項、逐筆檢索、安排下一輪及記錄停止原因。LearningBatch 核對最多五筆提案與逐項審查，ArtifactTrace 依使用紀錄重驗跨任務檔案。純文件結案經 IndependentVerifier、DocumentImages 和 WorkspaceManager 重驗原始提交。AiTeamApplication 的單次補學習入口跳過 Slack 監聽、任務恢復與正常領單。LOW 由 InlineLearning 在正式驗收及審查回合收取提案和判斷，結案後核對證據。BACKGROUND 使用既有唯讀沙箱另行萃取與驗證。兩種策略均不改核准和結案。見[專案長期經驗](/docs/configurable-team#專案長期經驗)。

MemoryMaintenance 共用 ExperienceLearner 的背景工作者、唯讀模型及呼叫額度。ProjectMemory 在矛盾回饋和檢索前先隔離失效項目。維護只讀同專案已完成任務的驗證收據，寫入 experience_event，沒有遞迴派工。

## 執行統計

`ConfiguredExecutor`、`StageRunner`、`ErrorExplainer` 經選用的 `ExecutionMetrics` 包裝 runtime 呼叫。每筆確定性資料由 adapter 解析，不向模型加問。此路徑不負責派工與驗收。
FlowReports 將已判定的節點結果連回執行識別。ExecutionMetrics 保存 session 指紋與分項估價結果。MetricsController 唯讀查詢，QualityEvidence 以相同基準與版本關聯成果，MetricsProjects 僅向管理者指定的 loopback 埠讀取彙總。


## 工具與 Skill 委託

正式角色的 support_order 經 Consultation 暫停與續跑，Workshop 透過 ConfiguredExecutor 分開呼叫製作、審查和測試角色，FilterSandbox 執行隔離資料轉換，SourceSandbox 只執行預先釘選的解譯器，ToolLibrary 核對產物、分類和維護。DecisionHistory 保留真人升級反證。

## 選用的多主機維運

`management-ui` 打包入 `management-center`。中心保存授權實例狀態、維運工作和收據，由每實例 `management-agent` 主動連線及執行核准操作。不參與 Slack 派工或任務核准。見[管理中心](/docs/management-center)。
