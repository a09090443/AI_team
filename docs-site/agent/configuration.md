---

sidebar_position: 5
title: 設定參考
description: env.sh 環境變數與團隊配置 JSON 的欄位、可選值與限制。
---

# 設定參考

管理者可透過 `service-context/<target>.slack.json` 啟用[登錄入口查詢](/docs/slack-progress#登錄入口查詢)，明列 `target`、`channels`、`queries` 與 `url`。預設關閉，獨立於任務配置，送出前以現行登錄與頻道重新核對。可另設 `service-context/<team>.answers.json` 啟用語意分流，欄位與限制見[問答來源](/docs/slack-progress#問答來源)。

`project.autonomy.scopeRecovery` 預設 `false`。啟用前核對系統分工、派工修正、證據規劃、資源探索及讀檔收據能力，詳見[交付與驗收範圍](/docs/configurable-team#交付與驗收範圍)。

`project.autonomy.dispatchRecovery` 預設 `false`。僅在 v2 且啟用系統角色分離時可開啟。含系統監督者的快照才使用異常診斷與重驗額度，否則沿用一般交接補正。詳見[派工異常監督](/docs/configurable-team#派工異常監督)。

選用 `AI_TEAM_PRIVATE_CONFIG=true` 時，ExecutionSandbox 把 XDG_CONFIG_HOME 指向每個 systemd 單元的私有 /tmp/agent-config。預設關閉，未放寬家目錄權限。重啟後生效。會影響依 XDG 尋找設定的 CLI，先驗證登入與建置，再於實例啟用。獨立驗證仍用私有 HOME，子程序清空環境時不保證保留此值。

新 v2 配置載入時，系統將 `contracts/issue-tracking-v1` 共用問題追蹤契約納入快照與版本雜湊，
不需逐專案新增欄位，也不以專案名稱分支；既有任務不因重啟自動啟用。
此為系統生成的快照資產，不是要在 teams 下建立同名檔案。細節見[問題完整性](/docs/engineering-workflow#跨專案問題完整性2026-10-11)。

設定分兩處：**`~/ai-team/env.sh`**（權限 600，含憑證，不進版控）與 **團隊配置 JSON**
（不含憑證，只引用環境變數名稱；內附範例在 `orchestrator/teams/`，各專案實例的配置放實例的 `team-overlay/`）。
範本是 `deploy/env.sh.template`；欄位驗證在 `config/AiTeamProperties.java` 與 `flow/TeamDefinition.java`。

## 環境變數

選填的 `~/ai-team/team.env`（同樣 600）會在 `env.sh` 之後載入，兩邊都有時以 `team.env` 為準；
用途是把「切換團隊配置」和含憑證的 `env.sh` 分開。

| 變數 | 用途 |
|---|---|
| `SLACK_APP_TOKEN`、`SLACK_BOT_TOKEN` | 主 App 的 `xapp-`（Socket Mode）與 `xoxb-` token |
| `SLACK_BOT_TOKEN_<角色>` | 角色 App 的 Bot Token；留空則以主 App 原身分代發，無法被 @ |
| `SLACK_HTTP_<後綴>` | 配置式角色 HTTP 模式，含本機埠、App ID、工作區與簽章密鑰。後綴取自 appTokenEnv，與該角色 App-Level Token 互斥，預設關閉。見[自動註冊](/docs/slack-agent-apps#選用自動註冊工具) |
| `SLACK_APP_TOKEN_<角色>` | 角色 App 自己的 App-Level Token，啟用直接對角色提問；不可共用主 App 的 |
| `AI_TEAM_ALLOWED_USERS` | 允許觸發的 Slack user ID，逗號分隔（不是顯示名稱） |
| `AI_TEAM_CHANNEL_ID` | 運作頻道 ID；preflight 視為必填 |
| `AI_TEAM_DEFINITION` | 團隊配置 JSON 的絕對路徑；**留空＝legacy 五角色模式**。修改後重啟，只影響新任務 |
| `AI_TEAM_TEAM_OVERLAY` | 實例 overlay 目錄（預設 `$AI_TEAM_HOME/team-overlay`），放專案自己的團隊配置；`deploy-orchestrator.sh` 合併部署時讀；服務在 PR 合併且驗證新版釘選腳本後也會讀，用來同步改寫 overlay 與線上 teams 的 `scriptSha256`（見[釘選腳本改版的核准](/docs/browser-e2e#釘選腳本改版的核准)）。見 [內附範例與實例 overlay](/docs/configurable-team#內附範例與實例-overlay) |
| `GRADLE_USER_HOME` | 只有 Gradle 專案需要：指向 `$HOME/.cache/gradle`，配置 `cachePaths` 宣告 `.cache/gradle`；沙箱白名單會帶入，系統獨立驗證不受影響 |
| `AI_TEAM_INSTANCE` | 服務實例名稱（建議放 `team.env`）。單一服務留空；同一台 VM 多個專案服務時**必填且不可重複**，systemd unit 改名為 `ai-team-<實例>-…`。格式見 [多個服務實例](/docs/configurable-team#同一台-vm-多個服務實例) |
| `AI_TEAM_HOME`、`AI_TEAM_REPO`、`AI_TEAM_WORKSPACES`、`AI_TEAM_LOGS` | 服務根目錄、目標 repo 鏡像、任務工作區、階段 log |
| `CLAUDE_BIN`、`CODEX_BIN`、`OPENCODE_BIN` | 各 CLI 絕對路徑。Java 啟動檢查固定要求 `CLAUDE_BIN`；`CODEX_BIN`／`OPENCODE_BIN` 僅在角色使用該 runtime 時要求。bootstrap `preflight.sh` 另固定要求 Claude 與 Codex 都可執行，並在 `OPENCODE_BIN` 非空時檢查它，即使團隊只用一種 runtime 也不能省略 preflight 所需路徑 |
| `AI_TEAM_GITHUB_TOKEN` | 推分支與開 PR；留空時管線能跑完但核准後推不出去（啟動 log 會出 WARN）。`PullRequestPublisher` 以它當 HTTPS git 推送密碼並呼叫 GitHub REST API 開 PR。建議用只限目標 repo 的 Fine-grained token：<https://github.com/settings/personal-access-tokens/new> → Repository access 只選該 repo → Repository permissions 設 **Contents: Read and write**、**Pull requests: Read and write**（Metadata 唯讀自動帶入）；配置開啟 `githubIssues` 時另加 **Issues: Read and write**（讀 issue、留言、關單，見 [GitHub issue 接單](/docs/github-issues)）。每個實例填自己 repo 的 token，由使用者本人填入 `env.sh`；到期要換新並重啟 |
| `AI_TEAM_BASE_BRANCH`、`AI_TEAM_BRANCH_PREFIX` | 基準分支（留空自動偏好 `develop`）與任務分支前綴 |
| `AI_TEAM_GIT_USER_NAME`、`AI_TEAM_GIT_USER_EMAIL` | agent commit 署名，寫在工作區 local config |
| `AI_TEAM_MAX_CONCURRENCY` | 實例內 legacy 階段的並行槽上限，不影響配置式任務；配置式任務的並行由下一列控制；訂閱帳號建議 1 |
| `AI_TEAM_PARALLEL_TASKS` | 同時執行的配置式任務數，預設 1（依序），範圍 1–4，超出會自動收斂。設 2 以上時，寫程式與分析可同時進行，部署到驗收、建置驗證、發布各自一次一件。見[任務並行](/docs/parallel-tasks) |
| `AI_TEAM_READONLY_SLOTS` | 額外的唯讀通道數，預設 0（關閉），範圍 0–4。提問與需求分流不必等主通道的長工作，分流後需要開發的任務交回主通道。見[任務並行](/docs/parallel-tasks) |
| `AI_TEAM_MONITOR_ENABLED`、`AI_TEAM_MONITOR_PORT` | 選用的唯讀監控頁。`true` 才開 HTTP（只綁 127.0.0.1，預設埠 8787，範圍 1024–65535，格式錯誤時啟動失敗）；未設定時不開任何埠。同機多實例要用不同埠。見[唯讀監控頁](/docs/monitor-dashboard) |
| `AI_TEAM_RESUME_OPERATION_TASK` | 2026-10-20 已部署。只在一次啟動指定一個數字 task ID，將符合條件的舊 AWAIT_HUMAN 排回原長作業；須同 activeNode、乾淨工作區與有效同 HEAD journal。不是批次掃描或核准開關，用後移除，勿常駐 env.sh／team.env |
| `AI_TEAM_RESUME_PREPARATION_TASK` | 單次啟動時指定一個數字任務編號，僅接回符合分階段交付且計畫退件、未進實作的分流任務。不新增授權、核准或重試額度。請勿寫進常駐設定。 |
| `AI_TEAM_RESUME_CONFIRMED_REVIEW_TASK` | 可在一次啟動指定一個數字任務編號。只接回已收到負責人確認、舊版停在需求問答路由且原 QA 可核實的任務。系統以原配置、原計畫及同一提交的驗證紀錄排入審查。此變數僅供該次啟動使用 |
| `AI_TEAM_TASK_TIMEOUT_SECONDS`、`AI_TEAM_GIT_TIMEOUT_SECONDS` | 全域逾時覆寫（0＝用各階段設定）與 git 逾時 |
| `AI_TEAM_PROGRESS_INTERVAL_SECONDS` | 進度卡更新秒數，預設 300、最小 30；**不能設成空字串** |
| `AI_TEAM_REPORT_DETAIL` | 預設 `brief` 精簡停止說明，`full` 也受 Slack 外送限制，無法取出完整階段紀錄。此設定不會開啟個人開發者模式。 |
| `AI_TEAM_BACKGROUND_BASELINE` | 預設 true。單一背景基準驗證，與工作區獨立驗證互斥。false 時沿用中央佇列。 |
| `AI_TEAM_QUEUE_PROGRESS` | 預設 true。更新原排隊訊息，更新失敗時改回原討論串。false 時另發開始通知。 |
| `AI_TEAM_VERIFICATION_READONLY_DIRS` | 預設空白。以逗號分隔可整體唯讀的相對目錄，禁止在其中新增檔案。異動會改變驗證鍵。 |
| `AI_TEAM_BASELINE_VERIFY` | `on`（預設）或 `off`。on 時服務啟動會在「目前驗證指令／工具鏈＋基準分支最新 commit」還沒有結果時自動跑一次（只改提示詞、角色或流程不會觸發）[基準驗證](/docs/baseline-verification)；off 只關掉自動觸發，Slack「基準驗證」指令照樣可用 |
| `AI_TEAM_SLACK_FILES`、`AI_TEAM_SLACK_FILES_MAX_BYTES`、`AI_TEAM_SLACK_FILES_CONVERT` | 接收使用者附檔（2026-11-06 起）。`on`（預設）時 @訊息附上的檔案在 agent 執行前下載到工作目錄的 `.ai-team-inbox/`（不進 git／PR）；`off` 時附檔不交給 agent 並在討論串說明。單檔上限預設 20971520（20 MiB），最多 50 MiB；每則訊息最多 10 個，只收文件類檔案（文字／資料格式、PDF、Office）。`AI_TEAM_SLACK_FILES_CONVERT`（預設 `on`）另把 PDF、docx、xlsx、xls、pptx 轉出同名加 `.md` 的純文字輔助版本（原檔保留），`off` 只放原檔。Slack App 需要 `files:read`，見 [接收使用者附檔](/docs/configurable-team#接收使用者附檔2026-11-06) |
| `AI_TEAM_SLACK_PDF2MD_PATH` | 選用 Linux 本機 `pdf2md` 的絕對路徑。空白（預設）使用 PDFBox。設定後未加密 PDF 優先在 Bubblewrap 內以 `pdf2md` 轉成 Markdown，失敗回退 PDFBox。見 [安裝方式](/docs/INSTALL#選用-pdf-轉換器) |
| `AI_TEAM_WORKSPACE_RECLAIM`、`AI_TEAM_WORKSPACE_RECLAIM_IDLE_HOURS` | 工作區佔用控制（2026-11-05 起）。`on`（預設）時可用空間低於 1 GiB 先自動回收已結束任務的工作區與閒置任務的建置產物，回到 2 GiB 才停；`off` 維持舊行為（空間不足直接停等真人）。IDLE_HOURS 預設 24：保留中的閒置任務超過這個時數沒有狀態變更就刪建置產物，`0` 表示只在空間不足時回收。只刪被 `.gitignore` 忽略的整個目錄，git 工作樹、commit 與未提交修改不動，見 [工作區佔用控制](/docs/engineering-workflow#工作區佔用控制2026-11-05) |
| `AI_TEAM_RETIREMENT_REPOSITORY` | 選用。維護 AI Team 自身的儲存庫絕對路徑，須與快照一致。留空只觀測，不自動開重構任務。詳見[相容分支淘汰](/docs/configurable-team#相容分支淘汰)。 |
| `AI_TEAM_PR_TRACKING` | 已開 PR 的合併／關閉追蹤（2026-11-06 起）。`on`（預設）時每 10 分鐘查 `PR_CREATED` 任務的 PR：已合併就轉 `COMPLETED` 並刪除工作區，關閉未合併只停止追蹤、保留工作區；與衝突同步 `project.autonomy.pullRequestSyncRounds` 分開。`off` 且未開衝突同步時不查；若衝突同步仍開啟，查到合併仍會結案。見 [PR 合併後結案](/docs/engineering-workflow#pr-合併後結案2026-11-06) |
| `AI_TEAM_BACKUP_KEEP` | 部署腳本（`deploy-orchestrator.sh`、`deploy-jar-safe.sh`）成功後保留的 `orchestrator-backup.*` 份數，含本次備份，預設 5；本次備份（回復點）一律保留，`0` 或非數字＝不輪替。部署失敗時不輪替。服務本身不讀 |
| `AI_TEAM_EXPLAINER_MODEL`、`AI_TEAM_EXPLAINER_ENABLED` | 系統錯誤白話說明所用模型（預設 haiku）與開關；布林值不能設成空字串 |
| `AI_TEAM_RESUME_IDLE_MINUTES` | 續跑時舊 session 閒置超過幾分鐘就改開新 session，預設 60、`0`＝停用（一律接回）；**不能設成空字串**。見 [長時間中斷後改開新 session](/docs/quota-continuation#長時間中斷後改開新-session2026-11-07) |
| `AI_TEAM_CODEX_STALL_MINUTES` | codex 串流停滯門檻：沒有進行中的工具呼叫、事件流與 session 紀錄都超過幾分鐘沒有變化就提早中止並改開新 session 重試，預設 12、`0`＝停用；**不能設成空字串**。見 [模型串流停滯提早中止](/docs/codex-cli-argument-contract#6-模型串流停滯提早中止2026-12-05) |
| `systemAgents.coordinatorEnabled`、`systemAgents.supervisorEnabled` | 團隊 JSON 選填布林值，各自預設 false。角色分離時可分別開啟系統總控與監督者。 |
| `systemAgents.inspectorEnabled` | 團隊 JSON 選填布林值，預設 true。角色分離時設 false，僅新快照略過五問建議與完工模型核對。 |
| `AI_TEAM_SYSTEM_AGENTS`、`AI_TEAM_SYSTEM_PROFILE` | v2 角色分離開關與總控選模方案。停用總控時分流使用專案 PM 選模。內附範例預設關閉，見 [派工與選模](/docs/configurable-team#系統與專案角色分離) |
| `AI_TEAM_MODEL_ROUTING_ENABLED`、`AI_TEAM_MODEL_MAX_ESCALATIONS` | 動態選模開關及最高升級層級，預設 true、2 |
| `AI_TEAM_SYSTEM_<角色>[_<工作>]_*`、`AI_TEAM_PROJECT_<角色ID>[_<層級>]_*` | 分離模式可設 RUNTIME、MODEL、REASONING_EFFORT（或 EFFORT）。鍵名用大寫，建立快照時解析 |
| `AI_TEAM_MODEL_<角色>`、`AI_TEAM_RUNTIME_<角色>`、`AI_TEAM_CODE_REVIEW` | **僅 legacy 模式**；配置式模式改在 JSON 的 `roles` 設定 |

`<角色>` 為 `PM`、`ARCHITECTURE`、`BACKEND`、`QA`、`CODE_REVIEW`。

:::danger

使用 Claude 訂閱帳號時不可設定 `ANTHROPIC_API_KEY`，也不能用 `--bare`。

:::

## 團隊配置 JSON

結構對所有專案相同；`orchestrator/teams/` 內附的配置可當範例，可用的功能開關見[功能開關一覽](/docs/configurable-team#功能開關一覽)。

:::warning

所有 prompt／schema 路徑必須在配置檔所在目錄內，跳脫或 symlink 指向外部會被拒絕。

:::

```json
{
  "version": 2,
  "id": "<團隊 ID>",
  "project": { "...": "專案層設定" },
  "roles": { "<角色 ID>": { "...": "角色設定" } },
  "entry": "intake",
  "maxTransitions": 24,
  "sharedInstructions": "prompts/shared.md",
  "collaboration": { "consultPerVisit": 2, "consultPerTask": 12, "questionsPerRound": 2, "boardMaxEntries": 100 },
  "attachments": { "maxFiles": 5, "maxBytes": 10485760, "allow": ["reports/**"] },
  "nodes": { "<節點 ID>": { "...": "節點設定" } }
}
```

`sharedInstructions` 是選填欄位：所有角色共用的工作規則檔（配置目錄內相對路徑），建立快照時一併凍結，
正式階段附在角色提示之後、技能與本次階段指示之前（「【團隊共用工作規則】」區塊）；唯讀對話與諮詢回答不附。
沒設定時不序列化，revision 不變。內附的 `node-web`、`gradle-fullstack`、`maven-library` 指向 `prompts/shared.md`。動態工作圖與唯讀範例未設定，仍依各節點的 `instructions` 載入階段提示。
輸出語言規則（台灣繁體中文、禁用簡體字與大陸用語）不在這個檔案，由程式附在每次 agent 呼叫的系統提示末尾，不需配置，見 [輸出語言](/docs/configurable-team#輸出語言2026-11-07)。

`collaboration` 是選填欄位，用來啟用角色諮詢、共享看板，以及給需求／分流節點的團隊名單（2026-10-28 起），各欄位的上限如下：

頂層另可選填 `coordination: { "dispatcher": "triage" }`，將派工集中到該唯讀 REPORT 節點的角色；需求與 planner 必須同角色，專業節點受阻路線回總控，總控路線涵蓋各工作。專業角色只回報，由總控核發版本綁定 `work_order`；動態工作圖核准後沿用預排佇列。未設定維持原模式，不新增真人步驟。詳見[單一協調角色派工](/docs/configurable-team#單一協調角色派工2026-12-11)。新 v2 快照的 `contracts/work-brief-v1` 固定注入本輪工作項目標與驗收條文，舊快照不回填。

| 欄位 | 範圍 | 說明 |
|---|---|---|
| `workshop` | 選填物件 | 直接委託的 maker、tester、inspector 三個不同角色 ID 和 isolatedFilters 開關，選填 lifecycle、runnerSha256、instructions、imports，見[工具與 Skill 委託](/docs/configurable-team#工具與-skill-委託) |
| `consultPerVisit` | 0～2 | 每次節點執行最多幾輪諮詢 |
| `consultPerTask` | 0～16 | 每個任務最多幾題 |
| `questionsPerRound` | 1～3 | 每輪最多幾題 |
| `boardMaxEntries` | 1～200 | 看板最多幾筆 |

所有新 v2 派工都索引工作區記憶，不需啟用諮詢。技能依 `project.projectSkills.directory` 主本，詳[來源限制](/docs/configurable-team#專案-skill-索引與提案)。

沒設定時不啟用一般諮詢與共享看板。新 v2 任務仍可回問需求入口，預設每次到訪兩輪、每任務十二題，詳見[任務需求記憶](/docs/configurable-team#任務需求記憶)。舊配置的 revision 不變。行為說明見[角色諮詢與共享看板](/docs/configurable-team#角色諮詢與共享看板2026-10-17)。

`attachments` 是選填欄位，讓 agent 在報告宣告的檔案經系統驗證後上傳到討論串（2026-11-03 起）：

| 欄位 | 範圍 | 說明 |
|---|---|---|
| `maxFiles` | 1～10 | 每份報告最多上傳幾個檔案 |
| `maxBytes` | 1～52428800 | 單檔大小上限（位元組） |
| `allow` | 選填，最多 20 條 | 相對工作目錄的 glob；有設定時只接受符合的檔案 |
| `deny` | 選填，最多 20 條 | 額外禁止的 glob；系統內建的機密檔清單不能由配置放寬 |

沒設定時整個功能關閉，revision 不變。目前未核可內容不外送，`files:write` 不會啟用外送。行為與檢查規則見[附件上傳到討論串](/docs/configurable-team#附件上傳到討論串2026-11-03)。

`githubIssues` 是選填欄位，開啟 GitHub issue 接單（2026-11-08 起）：`{ "clarifyRounds": 3 }`。`clarifyRounds`（1～5）是同一任務最多在 issue 上提問幾輪；
repo 由主 repo 的 `origin` 判斷，token 需要 **Issues: Read and write**。沒設定時整個功能關閉，revision 不變。詳見 [GitHub issue 接單](/docs/github-issues)。

### `project`

| 欄位 | 意義 |
|---|---|
| `name`、`repositoryEnv`、`baseBranch` | 專案名稱、存放 repo 路徑的環境變數名、基準分支 |
| `buildInstructions`、`testInstructions` | 注入角色的建置／測試規範；`testInstructions` 的每一步都要有對應 `operations` |
| `focusedHandoffs` | 選填 Boolean。`true` 依本輪派工與階段前置契約挑選提示中的報告，較早的報告可按需查閱；並略過 runtime 會自行載入的 `AGENTS.md`，服務部署歷史、檔案比對用法與看板已結項目只附給用得到的階段。省略或 `false` 沿用完整報告模式，三份內附配置已啟用。詳見 [配置式團隊](/docs/configurable-team) |
| `operations` | 操作契約：`{ "<id>": { nodes, directory, argv, writes } }`。`argv` 不支援管線，多步驟請拆開。執行檔不可為 `rm`（Codex 會拒絕，載入配置即失敗；清空目錄用 `find <目錄> -mindepth 1 -delete`）。`writes` 中沒有 git 追蹤檔的目錄會被系統自動寫進工作區 `.git/info/exclude`，不進寫入稽核或代為提交（見 [configurable-team](/docs/configurable-team)） |
| `verification` | 系統獨立驗證：管理者固定的 `commands`（1～5 條，超過時靜態驗證以「v2 缺少有界的獨立驗證指令」拒絕；要多驗一項時把 Gradle 工作併進同一條指令，例如測試後接建置工作）與 `timeoutSeconds`（最多 1800；超時不算測試失敗，交給真人；啟用 `project.autonomy.verificationContinuations` 時先在同一個 clone 自動續驗剩下的指令），在 QA 前於全新 clone 執行，依賴下載快取放在 `<安裝目錄>/verification-cache`；選填 `docOnlyPaths`（路徑 glob）：系統依 git diff 判定變更全部落在其中、且不含強制全跑檔時略過建置測試；同一份清單也會寫進實作節點的指示，要求純文件變更不要自行編譯（見 engineering-workflow）；選填 `commandScopes`（與 `commands` 一一對應的負責路徑，只跑範圍內有變更的指令）與 `qaOnlyPaths`（由 QA 驗證、系統不跑指令的路徑，須與 commandScopes 一起設定且不得重疊）；有不屬於任何範圍的變更就全跑。相同輸入指紋已通過的指令會重用（2026-10-17 起） |
| `verification.commandGroups`、`verification.junitDirectories` | 選填，依指令順序設定重跑群組與逐案證據目錄，預設同群組且不讀 XML。見 [獨立驗證](/docs/engineering-workflow)。 |
| `nodes.<實作>.protectedPathFallback` | 選填 `{"role", "paths"}`：前置計畫的 protected_path_changes 明列原實作角色 runtime 寫不了的路徑、且其中有落在 `paths`（目錄 `/**`）內的，就分段改派這些檔案（範圍外的不交出去，原角色要改時被拒而停下問人；2026-10-08 前要「全部」在範圍內才改派）：該角色只改 `paths` 內的檔案（系統核對全部在範圍內後代為提交），其餘工作仍由原角色完成；行為設定類路徑寫死禁止（見 multi-runtime） |
| `nodes.<實作>.protectedPathFallback.programRules` | 選填布林值，省略／false＝既有改派；true 僅允許原角色為 claude-code。計畫與配置允許的清單全是已存在的 `.claude/rules/**/*.md` 時，先由原角色唯讀產生 path／sha256／content 提案、程式驗證套用；最多10檔、每檔64 KiB、總量256 KiB。提案不合或不支援安全目錄操作時回既有改派；開始寫入後的失敗停止流程。不得覆蓋專案 protectedPaths；仍須 fallback role／paths。詳見 [rules 程式套用](/docs/multi-runtime#rules-由程式套用2026-11-06) |
| `requiredTools` | 啟動時沙箱工具鏈自檢逐一檢查，缺任一項服務不啟動 |
| `protectedPaths`、`cachePaths` | 限寫角色與分段改派不得寫入的路徑。新快照自動加入 `**/AGENTS.md`，此項也約束整個工作區的實作者。快取目錄限 `.m2/repository`、`.npm`、`.gradle/caches`、`.cache/<名稱>`，瀏覽器 E2E 用 `.cache/ms-playwright`，見 browser-e2e。 |
| `requirePlanApproval`、`autoApprovePlanWhenValid` | 測試計畫是否須有核准收據、是否允許系統檢查通過後自動核准（預設 false） |

### `roles.<角色 ID>`

| 欄位 | 意義 |
|---|---|
| `name` | Slack 顯示名稱，例如 `QA Agent` |
| `runtime` | `claude-code`、`codex` 或 `opencode`（opencode 在 VM 沙箱下只驗證過唯讀角色對話，正式階段尚未驗證） |
| `model` | 該 runtime 認得的模型名；三家格式不通用（opencode 為 `provider/model`） |
| `reasoningEffort` | 選填，目前僅 Codex 支援 `low`／`medium`／`high`／`xhigh` |
| `prompt` | 角色一般職責的提示檔 |
| `capabilities` | 自主派工候選角色必填的能力與限制描述，最多 2000 字；提供模型判斷，不會授予權限 |
| `references` | 選填，最多 4 筆 `{ "label", "url" }`（不含帳密的 http/https）。直接 @ 該角色對話時，系統在模型前從服務主機以 GET 代查（不跟隨 redirect、逾時 10 秒、每筆 32 KB）並附進脈絡；模型不能提供或改網址。見 [直接對角色提出請求](/docs/direct-agent-requests#系統代查的固定參考網址2026-11-03) |
| `botTokenEnv`、`appTokenEnv` | Slack token 的**環境變數名稱**（值不進 JSON、不進快照） |
| `tools` | 工具白名單，例如 `Read`、`Bash(mvn *)`。優先核對是否可用已授權的工具或證據。唯讀節點使用完全未配置的工具遭拒又宣稱未受阻，報告將被作廢。Claude Code 的非空清單僅含 Read、Grep、Glob 的子集時，同時以 `--tools` 限制可見工具。Claude Code 以 `--permission-mode dontAsk` 執行，**沒列在這裡的工具一律拒絕**，包含 `WebSearch`、`WebFetch`：角色要查網路（例如查套件最新版）必須明列，可寫成 `WebFetch(domain:repo1.maven.org)` 限定網域。Codex runtime 目前未開啟網頁搜尋 |

### `nodes.<節點 ID>`

| 欄位 | 意義 |
|---|---|
| `kind` | `AGENT` 或 `APPROVAL` |
| `role`、`schema`、`instructions` | 執行角色、輸出 schema、階段指示（優先於角色 prompt） |
| `model` | 選填非空白模型名稱，限固定角色的 `READ_ONLY` AGENT 節點，不可搭配非空的 `candidateRoles`。省略時沿用角色設定。 |
| `candidateRoles` | 選填 1～16 個不重複的合格角色 ID（須含原 role）；非入口 agent 節點可用。上游以 handoff 選擇下一階段負責人，缺漏或越權會受阻；未設定時維持原 role |
| `collaboration.agentDecisions`、`collaboration.decisionRole`（頂層） | 前者預設 false。啟用時可指定已登錄的協調者，僅在可諮詢名單內提供建議。未指定時由當前角色判斷。同步啟用實作操作範圍核對、最後監督逐項補證與符合條件的等待事件分析。 |
| `consultRoles` | 選填 1～8 個可諮詢的角色 ID，須先設定頂層 `collaboration`。不可含自己（含 candidateRoles）；REVIEW 節點不可諮詢實作角色；被諮詢角色須有 `capabilities`。見 [角色諮詢與共享看板](/docs/configurable-team#角色諮詢與共享看板2026-10-17) |
| `scope` | 寫入權限，見下表 |
| `gate` | 工作契約，見下表 |
| `workspace` | 是否建立任務工作區；已有工作區的 READ_ONLY 節點仍唯讀查看該副本 |
| `writablePaths` | `LIMITED` 可寫路徑，支援 `/`、`*`、`**` |
| `localTestNetwork` | 只允許隔離 namespace 內本機 TCP；限 Codex、`LIMITED`、`VERIFICATION` 節點 |
| `systemOperations` | 選填，預設不啟用。`true` 時本實作節點的固定操作由協調器在外層沙箱代跑，模型只送操作 ID（`system-op.py run <ID>`）。限 `IMPLEMENTATION`、`workspace: true`、未開 `localTestNetwork`，`requiredTools` 須含 `python3`。固定操作可另設 `project.operations.<id>.isolatedBuild`（預設 false），僅支援 WORKSPACE 實作節點代跑的非釘選操作，驗證後丟棄副本。開啟 `evidenceRecovery` 時，本輪已成功、但之後來源又被修改的操作，會在完工核對前由系統依最終版本補跑一次，不需另設（見[過期收據由系統補跑](/docs/agent-supervision#補證及受阻分流)）。見[系統代跑](/docs/local-test-capabilities#實作節點的固定操作由系統代跑systemoperations2026-12-06) |

Antigravity 可在配置式角色指定 `runtime: "antigravity"`，選填 `model`，並設定可執行的絕對路徑 `ANTIGRAVITY_BIN`。
只允許 `READ_ONLY` 節點與 Read／Grep／Glob 工具；仍須先完成本人登入。 啟用 Task Contract 時各團隊的實作完工核對獨立執行，無須設定觀察額度。含監督者的分離快照由 `system_supervisor` 觀察動態工作圖。其他快照可用 `project.dynamicPlan.observerRole` 指定語意觀察的唯讀角色，省略沿用 planner。見[多 Runtime 設計](/docs/multi-runtime#antigravity-cli唯讀選用)。
| `plan` | 驗收節點引用的計畫節點 |
| `next`、`blocked`、`routes` | 成功、受阻時的下一站，以及 agent 可回傳的 route 鍵；保留目標 `human`、`end`。需求節點可加 `"light": "plan"` 讓小修改略過設計（只能略過未執行的 REPORT 節點），見[團隊名單與精簡路線](/docs/configurable-team#團隊名單與精簡路線2026-10-28) |
| `requires` | 必須先有有效收據的前置節點；`APPROVAL` 節點至少要涵蓋實作、計畫、驗收、審查 |
| `maxVisits`、`timeoutSeconds`、`maxTurns` | 相同輸入連續重跑上限（最多 3）、逾時（秒，最多 3600；2026-10-22 前為 1800）、回合上限（最多 80）。`timeoutSeconds` 可用配置遷移套用到舊任務，另兩項不行 |

| `scope` | 權限 |
|---|---|
| `READ_ONLY` | 只允許 runtime 自身狀態寫入 |
| `WORKSPACE` | 獨立 clone 可寫；必須配 `IMPLEMENTATION` 契約 |
| `LIMITED` | 只有 `writablePaths` 匹配的目錄與該 clone 的 Git 狀態（明確目錄不存在時先建立空目錄；萬用字元只匹配既有目錄，全無匹配即停止）；沙箱外逐筆核對 commit 與未提交路徑 |

| `gate` | 契約 |
|---|---|
| `REPORT` | 共用完成／失敗報告 |
| `REQUIREMENTS` | 需求基準：需求 ID、原子驗收項目與維度、範圍、待確認問題 |
| `IMPLEMENTATION` | 成功狀態、建置品質、無範圍衝突 |
| `TEST_PLAN` | 情境覆蓋所有原子驗收 ID，每條有反例與可執行的 `operation_ids` |
| `VERIFICATION` | 逐情境實際結果與證據，引用計畫節點 |
| `REVIEW` | 獨立核實、檢查紀錄、無 blocker 或 HIGH finding |

### 驗證與生效

```bash
java -jar orchestrator/target/ai-team-orchestrator-0.1.0.jar --validate-team <配置檔>
bash deploy/bootstrap/check-source.sh
```

`--test-five=<任務編號>` 讀取同一份團隊配置，`--questions`、`--models=recorded`、`--author` 和 `--reviewer` 只影響本次隔離測試。實跑另需實例資料庫、唯讀五問入口、已登入的模型及可用沙箱，見[獨立五問測試](/docs/configurable-team#獨立五問測試)。

`--validate-team` 只驗證結構、引用、資產與 repo 目錄，不驗證 CLI 登入、Slack scope 或沙箱。
配置在服務啟動時讀取；改完要重啟，且**只影響新任務**。舊任務沿用建立時的快照。

完整說明見 [configurable-team](/docs/configurable-team) 與 [cross-project-execution](/docs/cross-project-execution)。


## 自主恢復（project.autonomy）

選填，null＝停用。欄位 `modelTimeoutRecoveries`（0～3）、`maxTimeoutSeconds`（0～3600）、`verificationContinuations`（0～3）、
`requirementChangeOptions`、`channelCommandRouting`、`deferUnverifiable`（2026-10-23，缺欄位為 false）、
`project.autonomy.internalDelivery` 選用，含 requireForAttachments、artifacts 與選用的 [deliveryPolicy](/docs/engineering-workflow#依內容決定交付方式)；內部路線優先於自動 PR。詳見[內部交付](/docs/engineering-workflow#內部交付)。

`autoCreatePullRequest`（缺欄位為 false，啟用後依任務快照通過發布檢查即推分支並首次開 PR，不合併）、`pullRequestSyncRounds`（0～3，缺欄位為 0）、`pullRequestSyncAutoPush`（缺欄位為 false）、`reviewCoverage`（2026-12-08，缺欄位為 false；審查逐項交代所有驗收項目，見 [逐項審查](/docs/review-gate#逐項審查2026-12-08選用)）、`scriptPinReview`（2026-12-08，缺欄位為 false；釘選驗收腳本改版時，停給負責人前先由訂計畫的角色唯讀預審，見 [核准前的 agent 預審](/docs/browser-e2e#核准前的-agent-預審2026-12-08選用)）。各欄位可分別開關，只開部分欄位時其餘行為與未設定相同。

選用 [驗收變更監督](/docs/configurable-team#驗收變更監督) 時設定 `project.autonomy.requirementReview.changeControl.supervisor`，同層 `maxBatches` 預設 2、`maxPerItem` 預設 1，皆不可超過 `maxRevisions`，每項不可超過每代批次。省略 `changeControl` 關閉。

[Task Contract](/docs/configurable-team#task-contract) 適用所有新 v2 正式任務，無須額外開關。舊任務續跑沿用原交接模式。

[五問與實作監督](/docs/configurable-team#五問與實作監督) 設在 `project.autonomy.requirementReview`，省略即關閉。新任務每版只嘗試一次，分析失敗也繼續。新建 v2 五問任務一併啟用[技術問題交接](/docs/configurable-team#技術問題交接與防止重派)，不需另設團隊欄位。五問歷程中的契約預檢最多補正一次。設定獨立 `reviewer`、`maxRevisions`（1 至 3）、`maxReviewRetries`（0 至 1）及選用的 `documentImages`。`evidencePlanning` 預設 false，啟用後共用唯讀查證結果、追蹤退件並核對結構化升級引用。
同層 `attachVerifiedImages` 預設 false，須啟用 `evidencePlanning` 並明列 `documentImages`。只在允許將指定圖片提交給 Codex 驗收模型時啟用。
v2 可在 `collaboration.inquiry` 設 `enabled`（預設 false），選填 `pool`、`methods` 與 `purposeReview`（預設 false，啟用 inquiry 後才生效，新快照一併固定返工指引、`revision-contract=2` 與 `review-continuity=1`，新 Q0 快照另固定 `revision-recovery=1` 和 `attempt-history=1`，不需另設版本鍵）。作用及隔離限制見[全流程查證](/docs/configurable-team#全流程查證)。
用途審查的新快照自動固定 `link-choices=1`。搭配來源規劃時，主責選取必要性分類，系統寫入 `necessity`。不需另設團隊欄位。

Q0 的 `projectUnderstanding.completeAnalysis` 與 `projectUnderstanding.reviewRouting` 預設關閉，設定與時限見 [完整分析與監督分工](/docs/project-understanding)。

`project.autonomy.knowledgeDiscovery.projectUnderstanding` 同時啟用 `enabled` 和 `completeAnalysis` 後，新快照會固定 `supervision-context=1`。舊任務不自動啟用。來源定位重用仍由 `knowledgeDiscovery.reuseVerifiedEvidence` 控制。詳見[監督交接](/docs/agent-supervision#五問與監督交接)。

可選的 `project.autonomy.knowledgeDiscovery.enabled` 預設關閉，需下述 `sourcePlanning`。同層可設 `decisionReview: true` 啟用條款與異議重驗，預設關閉。同層的 `projectUnderstanding.enabled` 預設關閉，請核對[Q0 相依配置與版本限制](/docs/project-understanding)。可設定入口、引用數、摘要長度與重用方式，詳見[專案知識探索](/docs/configurable-team#專案知識探索)。

同層 `sourcePlanning` 預設 false。開啟[任務與附件來源](/docs/configurable-team#任務與附件來源)需 `evidencePlanning` 及 `project.autonomy.autonomousResolution`。只影響新快照。

[交付核對](/docs/configurable-team#必要驗收與操作核對) 的 `capabilityPlanning` 預設 false，需 v2 與 `autonomousResolution`，只能在新任務切換。其餘自主恢復設定可原地配置遷移。PR 衝突同步的兩個欄位讀**目前**配置（舊任務快照沒有），見 [已開 PR 的衝突同步](/docs/engineering-workflow#已開-pr-的衝突同步2026-10-23)。
行為與邊界見 [失敗回報](/docs/failure-reporting)「管理者授權的自主恢復」一節。

## 專案 skill（project.projectSkills）

選填，null＝停用。`directory`（repository 內相對目錄）、`proposals`（審查角色可提案）、`maxOpenProposals`（`proposals` 開啟時 1～5，否則 0～5）。
有設定就在一般階段、對話、規則提案、諮詢、工作觀察及執行中複核的派工提示列出該目錄下 skill 的名稱與說明；`proposals` 另讓審查報告多一欄 `skill_proposal`，PR 開出後由系統另開獨立任務處理。
選填 `learning: true` 需要 `proposals: true`，預設停用。回饋與歷史分析只在快照與現行專案及 skill 配置一致時運作，不依賴 experienceMemory。
選填 `mirrorDirectory` 指定一個與來源不重疊的相對目錄，例如 `.claude/skills`。需要 proposals，預設不產生副本。實作角色須具備同步需要的工具與寫入授權。
索引讀任務快照的設定；開立任務時還要**目前載入**的配置也開啟提案。詳見[專案 skill 索引與提案](/docs/configurable-team#專案-skill-索引與提案)。

## 瀏覽器 E2E（project.browserE2e，2026-11-15）

選填，null＝停用。`directory`（前端目錄，repository 內相對路徑，可為 `.`）、`offer`（缺欄位為 true）。
載入時由 `BrowserE2e.expand` 展開成固定的 `e2e-browsers`／`e2e` 操作、`.cache/ms-playwright` 快取、測試產物可寫路徑與附檔允許路徑，
再照常經 `TeamCatalog.validate` 檢查；管理者已寫同名操作時不覆蓋。操作在 repository 根目錄以 `npm --prefix <directory>` 執行，
claude-code 角色要有 `Bash(npm --prefix <directory> *)` 之類的權限；快取目錄由系統在派工前建立。專案有 `playwright.config.*` 與 `test:e2e` script 才生效；
`offer` 開啟且未就緒時，測試計畫可詢問負責人是否另開安裝任務。詳見[瀏覽器 E2E 驗收](/docs/browser-e2e)。

靜態團隊可設定 `project.verification.allowDocumentPlan: true`，讓符合 `docOnlyPaths` 且只需讀檔的需求走[純文件計畫](/docs/browser-e2e#純文件計畫)。預設關閉，只有系統核實變更範圍後才能免除部署與沙箱驗收。

E2E 預設依授權環境選擇：已有 `serviceTarget` 時使用 `sandbox-e2e` 驗收部署後的真實系統，停止本機安裝詢問，
獨立驗證不追加本機 E2E，並排除與本機 E2E 操作相同的指令；沒有部署目標才沿用上述本機路線。
手寫 `e2e` 操作同樣適用。沙箱故障、版本不符或缺少已釘選 Runner 不會降成本機；操作未配置時計畫與發布拒絕放行。

## 服務建置與指定腳本

`project.serviceTarget` 指定管理者核准的服務目標名稱及檢查操作 ID（至少 start、health）；選填 `deployUnaffectedPaths`（不屬於已部署服務的路徑 glob，例如 `["qa/**"]`，只改這些路徑且通過部署與問題清單核對時沿用前次沙箱部署，見[服務建置](/docs/service-delivery#產品配置)）；null 時不能啟動 service runtime，intake 也會被告知不要選 service 路線。三份內附範例都帶沙箱版 service 節點，`serviceTarget` 預設 null（關閉），實例填入即啟用（[內附範例](/docs/configurable-team#內附範例與實例-overlay)）。

操作 `argv` 與角色 `tools` 中的 `${teams}` 在載入時展開成配置所在的 teams 目錄（反斜線轉成斜線），只在這兩處展開；快照存展開後的路徑。
`Gate.SERVICE` 限 LIMITED 工作區，成功直接 end，不套用開發 QA／PR 閘門；完整欄位與證據限制見 [服務建置](/docs/service-delivery)。
`project.operations.*.nodes` 可用 `template:<範本 ID>` 指向有工作區的可寫實作、限寫服務或限寫驗收範本。核准工作圖後，操作會綁定採用該範本的工作項。`sandbox-e2e` 的驗收範本須恰好產生一個工作項。見[跨專案契約](/docs/cross-project-execution)。

測試計畫可引用系統為 `project.verification.commands` 列出的 `project-verification:<配置序號>`，從 1 起算。沿用獨立驗證的指令、沙箱與收據，同一入口只須宣告一次。
選填 `verification.commandGroups` 與 `verification.junitDirectories` 要逐一對應原始指令。後者空字串表示該指令不擷取逐案報告。
`project.autonomy.internalDelivery.artifacts[].inspection` 在新快照預設 `DIGEST`。需要 ZIP 相容封裝的檔名清單時選 `ZIP_DIRECTORY`，同檔所有命中規則均須允許。
同一套固定測試優先指定獨立驗證 ID。若另有角色環境的驗收要求，必須另外指定操作及其證據。見[工程流程](/docs/engineering-workflow)。

沙箱 E2E 團隊可在骨架分流設定 `routes.plan` 指回 planner，搭配專用 `observerRole` 與正數 `observeDriftBudget` 啟用核准前收據分工的語意審閱。重生後 `plan` 路線改指測試計畫。部署操作只綁部署節點，`inspect-deployment-receipts` 由系統提供給測試計畫與 QA。見[沙箱 E2E](/docs/browser-e2e#使用已部署的沙箱驗收)。

`project.operations.*.scriptSha256` 支援固定的 bash 相對腳本、`sandbox-e2e` Runner 與獨立停機的兩支固定腳本，執行時核對內容並釘選唯讀。驗收腳本改版由負責人核准後先更新任務，PR 合併且核實基準版本後才更新共用配置。停機操作須由管理者登錄。見 [跨專案契約](/docs/cross-project-execution)與[沙箱 E2E](/docs/browser-e2e#使用已部署的沙箱驗收)。

`project.operations.*.qaRehearsalOrder` 可選填，設為 1–8 的整數，且同一 QA 節點內不得重複。只適用 v2 有工作區、限寫的 `VERIFICATION` 節點與本機固定操作。`sandbox-e2e` 和遠端服務執行器不能加入。需要共用於實作及 QA 的操作可另外宣告 QA 專用的操作 ID。見 [QA 配置試跑](/docs/baseline-verification#接入部署後-qa-時的試跑)。

預演只沿用環境白名單中精確指向已宣告快取實體目錄的路徑，這些綁定也納入預演快取鍵。啟用學習後，獨立驗證退回修正的操作紀錄可與沙箱失敗及重查紀錄一併提供線索。限相同專案、頻道與配置，取近 30 天未遭反證的最近 6 筆，仍須重新驗證。

問答來源的選用引文 `projectEvidence` 與附件核可目錄 `attachment-approvals` 詳見 `slack-progress.md`。

`project.jsonAdditionsComparison: true` 啟用 v2 的內建 `compare-json-additions`，預設關閉。可透過既有配置更新套用至舊任務，
仍需重訂含此操作的測試計畫。見 [QA 情境流程](/docs/qa-scenario-workflow#允許新增-json-陣列項目)。


## 服務執行工具（2026-10-10）

服務建置以 `project.operations` 的四個 `service-*` 操作與 `serviceTarget` 指定目標；Agent VM 的 `~/.config/ai-team/ssh-targets/` 直連設定（`sandbox-target.sh register` 產生的檔名為 `<目標名稱>-<實例目錄名>.json`；執行器以設定檔路徑加鎖，同一台目標的多個實例須各用一份）指定 destination、port、identity_file、known_hosts_file 與 source_paths（start 封裝的版控路徑；sandbox 目標可寫 `["."]` 送整個工作樹），固定執行器依即時 SERVICE 狀態授權。工作區請求目錄是 `serviceTarget.checks.start` 操作唯一的 `writes`；目標 VM 的產品佈局（目錄、Compose 專案與服務名）由 `install-ssh-target.sh` 寫入 `/etc/ai-team-service/target.json`。缺項時固定工具明確失敗。服務配置與直連設定的 `mode: sandbox` 宣告整台目標可拋棄：agent 可用 `client.py exec <腳本>` 以 root 自行安裝與啟動，固定入口由執行器自動升級（[沙箱目標](/docs/service-delivery#沙箱目標sandbox)）。詳見 [服務建置](/docs/service-delivery#產品配置)。


### 節點 skill

`nodes.<id>.skills` 選填，最多 8 份不重複的 `skills/<name>/SKILL.md` 或 `skills/<name>/references/<name>.md` 相對路徑。檔案須位於 teams 目錄內，每份不超過 256 KB。
舊配置缺欄位照舊；skill 與參考內容納入 revision／snapshot，角色改派保留 skills，唯讀對話不注入。變更 skill 須新任務承接，不能以能力遷移替換提示。

直連設定僅存私鑰與 known_hosts 的路徑；私鑰留在 Agent VM，目標的 forced-command 入口由管理者一次性安裝；已授權測試部署不需逐版來源manifest。

## 文件驗收配置（2026-10-12 來源更新）

`project.verification.docOnlyPaths` 配合系統 Git 差異與文字副檔名限制略過不相關產品建置，內附配置均已提供；SQL／腳本／設定不適用。
必要文件站建置另由 verification 操作處理。可配置 qa-docs-dir／clean／snapshot／extract／install／build 等操作，僅寫 target/qa-docs，原 docs-site 唯讀，安裝離線使用實作準備的 npm 快取。
plan 的 protected_path_changes 明列需跨 runtime 改派的檔案；不新增權限，仍須符合節點 protectedPathFallback.paths。已完成改派以相關契約指紋與目標 Git 物件內容核對後沿用；詳見[配置流程](/docs/configurable-team)及[多 runtime](/docs/multi-runtime)。
protectedPathFallback.paths 每項為「明確目錄/**」或根目錄單一檔名（例如 `.npmrc`），不可涵蓋禁止清單或會自動執行的檔案；Claude Code 寫檔節點沒設定時，驗證與啟動 log 會提醒。詳見[多 runtime](/docs/multi-runtime)（2026-10-28 起）。


### 2026-10-19 部署脈絡（已部署）

實例可放 service-context/&lt;target&gt;.json，提供不含機密的宿主程式、設定路徑、啟動指令與歷史收據索引；詳見 [服務建置](/docs/service-delivery)。此檔僅供說明，不增加操作權限。同目錄的 `<target>.files/` 由系統自動維護：保存最近一次成功交付的部署檔，下次部署前還原到工作區（[部署檔保存與還原](/docs/service-delivery#部署檔保存與還原)）。


### SSH 直連規格

Agent VM 的 systemd 固定部署執行器以 SSH 公鑰直連目標 VM；網路、公鑰、主機指紋、受限入口與 health 已實測，不需要 Windows broker。舊 skill 快照的任務須新任務承接。詳見 [直連部署](/docs/direct-ssh-deployment)。

## 長作業恢復的設定邊界（2026-10-20）

AI_TEAM_RESUME_OPERATION_TASK 在一般 recoverOnStartup 之後讀取，只接受單一數字任務編號；限定配置流程、非角色對話、AWAIT_HUMAN、node=activeNode、乾淨工作區與有效同 HEAD journal。由中央佇列排 RESUME_QUEUED；不是套用新快照、重新核准計畫或核准 PR。管理者應先以固定 executor --reconcile 驗證原成功收據，用後清除變數；程式不會自動修改你的 env 檔。

沒有新增團隊 JSON 的 operation timeout 設定。client 每次最多等待 100 秒（`WAIT_PER_CALL`）後交回 OPERATION_PENDING，同一 job 在 300 秒內（`WAIT_PER_JOB`）可再呼叫接著等；executor journal deadline 建立時為 7200 秒；遠端 root job 的 RuntimeMaxSec 為 7000 秒、TimeoutStopSec 為 30 秒；模型 sandbox 的 TimeoutStopSec 為 3 秒。這些是不同層的來源常數，不能用調高節點 timeoutSeconds 取代結果對帳。

標準佈局下，Java 依 AI_TEAM_HOME、Python 依 workspace 的 home 定位 operation-jobs、operation-cancellations、operation-executor-heartbeat。journal 不在模型工作區；自訂 workspaces 位置時須核對兩者是否指向同一實例 home，不可假稱任意佈局已實測。可信 prepare/start 只在 task／activeNode／target／HEAD 相符時重用，health 仍須核對 start release。詳見[直連部署](/docs/direct-ssh-deployment)。

正式恢復使用一次性啟動變數，不需修改 env.sh／team.env。


## 服務追問支援（已部署）

home/service-context/&lt;target&gt;.json可設定access_endpoints陣列（1～4筆），每筆audience、url、probe_url；url為使用者完整入口，probe_url為Agent VM受控實測位置。config_file沿用既有SSH設定引用；auto_repair_existing_release=true允許固定工具只修復已部署active應用，不build或動資料。沒有設定不自動推定URL或新增主機。HTTP探測不跟隨redirect，不接受憑證/query/fragment URL。

例外是沙箱目標：`sandbox-target.sh register` 會在同一檔補上 `user_host`（使用者連沙箱的位址，即接沙箱時給的 IP）、`config_file`、`host`、`program`，保留既有欄位。
沒有 access_endpoints 時，service 角色據 `user_host` 組交付網址，系統交付前只實測摘要中主機為 `user_host` 的網址（2xx 才通過，見 [服務建置](/docs/service-delivery)）；有 access_endpoints 時仍以登錄入口為準。

AI_TEAM_RESUME_DIALOGUE_TASK只在一次啟動指定舊AWAIT_HUMAN、dialogue=true且有parent的單一對話ID；已COMPLETED服務對話僅在保存答案含不可執行的執行前綴建議時允許校正，走原中央佇列重新回答同一問題；不更換快照、不重開部署、用後移除。service-support/&lt;task&gt;保存current.json與health/diagnose/repair原job；dialogue-evidence/&lt;task&gt;是已清理來源之結案對話的證據資料夾，不是產品clone。

`AI_TEAM_SANDBOX_PREVIEW=<任務編號>:<完整核准commit>:<沙箱目標>` 是管理者單次啟動參數，供目前等待 PR 核准且尚未部署的版本進入既有沙箱部署回路。條件與換手額度見[服務建置與開發分流](/docs/service-delivery)。


### 持久診斷期限（已部署）

沒有新增環境變數或team.json欄位。Linux support worker的job.json記錄600秒deadline，Java等待上限610秒；remote每次操作另有180秒查詢界線，期限不因worker重啟延長。重啟恢復限定有效診斷服務角色對話，或原activeNode且乾淨同HEAD的SERVICE階段；不會改env.sh或既有快照。中央槽維持循序執行。

## 自主處理開關

`project.autonomy.autonomousResolution` 在載入團隊檔時預設為 true。省略整段 `autonomy` 也會開啟，明確設定 false 可關閉。舊任務沿用快照。啟用後增加[工作圖預檢](/docs/configurable-team#規劃預檢與自主處理)與真人升級證據檢查。系統獨立驗證失敗且有可用的 REPORT 受阻分流時，先交分流角色判讀證據，再依配置返工或重驗。角色權限不變。

## 資源探索設定

團隊 JSON 頂層 `resources.enabled` 預設關閉。啟用後共用核准與收據摘要，保有決策監督時可要求原角色補查，不增加監督或諮詢額度。可選 `purposes`、`endpointRoles`、`preparations`、`publishedMethods` 與 `acceptedMethods`。詳見[配置與範例](/docs/configurable-team#資源探索與補裝)。升級前的嚴格監督須搭配自主處理和決策監督，長期經驗另行啟用。

該開關同時提供階段狀態及工具庫候選摘要。搭配 `project.autonomy.requirementReview.evidencePlanning`，新產生的五問修正項須選 `REVISE` 或 `DISPUTE`，未結案的同代退件可讀到監督意見。既有快照仍依各自的開關，先前的修正紀錄不改寫。

## 專案長期經驗設定

同時啟用 `resources.enabled`、`experienceMemory.enabled`、`experienceMemory.learning` 和 `experienceMemory.retrieval` 時，新任務預設啟用交付環境查證與原提單人回饋。可設 `experienceMemory.deliveryLearning: false` 關閉。新設定只套用新快照，舊對話沿用原單快照。詳見[檢索與回饋](/docs/configurable-team#檢索與回饋)。

同時開啟 `resources.enabled` 和 `experienceMemory.enabled` 時，`learning` 控制異議、監督意見、受阻線索、固定操作執行結果與工具交接核對摘要的寫入，`retrieval` 控制檢索。LOW 模式也適用，無額外模型呼叫。

團隊 JSON 根層可加入以下區段。示範角色 ID 請換成配置已定義的角色。可先只啟用學習，核對結果後在新任務開啟檢索。修改前讓舊工作先完成，背景工作會略過政策已不一致的快照。

```json
{
  "experienceMemory": {
    "enabled": true,
    "projectId": "node-web",
    "learning": true,
    "retrieval": true,
    "learningMode": "LOW",
    "extractorRole": "tester",
    "verifierRole": "security_auditor",
    "topK": 1,
    "maxQueries": 0,
    "maxLearningRunsPerTask": 0,
    "maintenance": {
      "enabled": false,
      "candidateDays": 30,
      "verifiedDays": 90,
      "staleDays": 30,
      "rejectedDays": 30,
      "supersededDays": 90,
      "retiredDays": 180,
      "archivedDays": 365,
      "maxJobsPerDay": 5
    }
  }
}
```

省略整段或 enabled 為 false 時停用。learning、retrieval 各自預設 false。projectId 需 1～80 個英數字、點、底線或連字號，使用穩定且唯一的專案識別。學習須選不同的兩個現有角色。建議從 LOW 開始。省略 learningMode 沿用 BACKGROUND，已保存的舊快照不自動轉換。

| 欄位 | LOW | BACKGROUND |
|---|---|---|
| extractorRole、verifierRole | 既有 VERIFICATION、REVIEW 節點的實際角色，兩者須有工作區且依序執行 | 另開兩個唯讀 session，使用所選角色的 runtime 與模型 |
| topK（1～5） | 預設 1 | 預設 3 |
| maxQueries（0～5） | 預設 0，停用額外查詢 | 預設 3 |
| maxLearningRunsPerTask | 預設 0，亦可設 2～12 供模型維護 | 2～12，預設 6，背景學習與維護共用 |

另設 [自動補學習](/docs/configurable-team#結案自動補學習) `experienceMemory.autoLearningRounds`（0～2，預設 0）。須開啟 learning、retrieval。每輪另保留兩次模型呼叫，僅適用已授權的新任務快照。事件核對與檢索本身不呼叫模型，角色輸入及輸出會增加。

[歷史補學習](/docs/configurable-team#純文件證據與歷史補學習)及增量補學習各須由維運者另行授權兩次呼叫，不修改此表的常態預算。

上例適用 node-web。maven-library 可用 tester 與 inspector。每次模型維護預留兩次呼叫。切換到 LOW 時請一併檢查舊配置中的明確數值，明確設定會優先於預設。呼叫數以任務為單位，無法代表訂閱剩餘額度。未來若有經驗證的地端 runtime，可透過角色配置指定，現階段未附地端推論服務或自動切換。

維護預設關閉，啟用需同時開啟 enabled、learning 與 maintenance.enabled。上述即各欄預設值，天數 1～3650，maxJobsPerDay 為實例每日 1～50 件（UTC）。staleDays 控制缺證據時記錄待查的期限。archivedDays 從封存日起算，期滿會自動刪除經驗正文。啟用前請確認既有資料年齡與保留需求。

詳見[專案長期經驗](/docs/configurable-team#專案長期經驗)。

## 執行中監督

在 `team.env` 或 `env.sh` 設定，重啟後生效。下列兩個開關均預設為 `true`。

- `AI_TEAM_LIVE_SUPERVISION` 控制主階段的工具事件監督、進度提醒、授權範圍內的登錄入口抽查及複核。關閉時不影響既有逾時或完工審查。
- `AI_TEAM_LIVE_REVIEW` 控制執行中、配置式派工與真人升級的額外唯讀模型呼叫。設為 `false` 仍保留本機偵測與回饋。
- `AI_TEAM_LIVE_REVIEW_RUNTIME`、`AI_TEAM_LIVE_REVIEW_MODEL` 預設皆空，沿用執行角色設定。若改用輕量模型須成對指定，使用該 runtime 的預設推理設定。
- `systemAgents.evidenceOutputs` 缺省關閉。空物件啟用逐情境證據、派工前相依紀錄與普通派工預留；非空時另按操作量測已授權輸出。見[驗收證據與重驗](/docs/configurable-team#驗收證據與重驗)。
- `AI_TEAM_LIVE_REVIEW_LIMIT` 預設 3，範圍 0–3，每任務跨階段與續跑共用。五問需求入口建立基準前，最後一席由最後送審前監督與有佐證的真人升級複核共用。其他情況最後一次保留給異常或有佐證的真人升級，五分鐘提醒不能使用最後兩次，單純用量訊號只在本機提醒。 `AI_TEAM_LIVE_REVIEW_TOKENS` 預設 32000，須為正數，代表下一次用量檢查的增量門檻。詳見[監督流程](/docs/configurable-team#執行中監督)。

## 執行統計

`AI_TEAM_METRICS_ENABLED=true` 於服務啟動時啟用。預設關閉，可獨立於監控頁啟用。停用後既有資料保留。詳見[統計資料](/docs/data-model#模型執行統計)。
選填 `AI_TEAM_METRICS_PRICES` 為單行 JSON，例如 `{"revision":"example","models":{"<model>":{"input":1,"output":2}}}`。數字是每百萬 Token 的美元示意單價，未提供時不估算。優先比對 `<runtime>:<model>`，再比對模型全名。opencode 保留 `provider/model`。以下為示意價，請依供應商方案填入並於調價時更新 revision。

```json
{"revision":"demo-v1","models":{"codex:<model>":{"input":2,"output":4,"cacheRead":1},"claude-code:<model>":{"input":2,"output":4,"cacheRead":1,"cacheWrite":3},"opencode:<provider>/<model>":{"input":2,"output":4,"cacheRead":1,"cacheWrite":3,"reasoning":4}}}
```

Codex 從輸入扣除快取讀取量後分開計價，推理包含在輸出。Claude Code 與 opencode 的快取讀寫另計。opencode 推理按獨立分項，若已計入輸出可明訂 reasoning 為 0。非零分項缺單價時整次不估算。

可用 [Code By AI 快取命中率與成本計算器](https://www.codebyai.net/zh/cache-hit-rate) 交叉核對。先依上述規則把提示拆成互斥的普通輸入、快取讀取、快取寫入三項。快取命中率為讀取量除以三項總量，寫入量只計入分母。總量為零或無法區分讀寫時，無法判定命中率。

例如 10 次相同請求，每次提示 100,000 Token，其中讀取 60,000、寫入 10,000，另有輸出 5,000。假設每百萬 Token 的普通輸入、讀取、寫入、輸出單價依序為 0.50、0.05、0.625、2.50 美元，命中率為 60%。每次費用為 `(30000 × 0.50 + 60000 × 0.05 + 10000 × 0.625 + 5000 × 2.50) / 1000000 = 0.03675` 美元。10 次共 0.3675 美元，相同提示全部按普通輸入計費則為 0.625 美元，節省 41.2%。

計算器遇到兩種寫入單價時採用 5 分鐘費率。系統每個模型只設定一個 `cacheWrite`，Claude Code 僅保存寫入總量，混用 5 分鐘與 1 小時快取時無法精確拆帳。請依實際方案選價，並在 `revision` 標示採用的費率版本與時長假設。系統不會自動套用該站價格。

分享相關的 `AI_TEAM_METRICS_SHARE`、`AI_TEAM_METRICS_SUMMARY_ONLY` 預設 false，`AI_TEAM_METRICS_PEERS` 預設空，見[跨專案彙總](/docs/monitor-dashboard#跨專案)。

## 資料庫及獨立管理服務

`AI_TEAM_DB_TYPE` 未指定時預設為 sqlite，另可選 postgresql。設定 `AI_TEAM_DB_HOST`、`AI_TEAM_DB_PORT`（5432）、`AI_TEAM_DB_NAME`、`AI_TEAM_DB_USERNAME`、`AI_TEAM_DB_PASSWORD`。憑證只由受保護的執行環境提供，不放入 team.env。每實例獨立資料庫，遠端須驗證 TLS。
`AI_TEAM_ARTIFACT_SCOPE` 為穩定且獨立的實例識別，匯入及監控讀回須一致。
獨立管理服務使用 `AI_TEAM_ADMIN_PORT`（18731）及 `AI_TEAM_ADMIN_VIEWER`、`AI_TEAM_ADMIN_BACKUP`、`AI_TEAM_ADMIN_OPERATOR`。只為啟用的角色提供不同的高熵金鑰（至少 32 個 ASCII 字元），只注入管理程序。詳見[維運操作](/docs/INSTALL#db-management)。


### 跨主機統一管理

[多主機統一管理中心](/docs/management-center)獨立於上述本機服務。每實例的 AI_TEAM_MANAGEMENT_CONFIG 指向本機 JSON，mode 預設 standalone，可選 monitor 或 managed。AI_TEAM_HOME 必須與配置的 home 一致。中心使用 CENTER_POLICY、CENTER_BIND、CENTER_PORT、CENTER_KEYSTORE、CENTER_TRUSTSTORE、CENTER_STORE_PASSWORD、CENTER_JDBC_URL。只在各自的程序注入所需設定。

### 同機多實例的管理設定

每次執行 `bash database.sh serve` 只管理該安裝目錄的一個實例。管理服務獨立於唯讀監控，沒有跨實例切換選單。每個實例分別設定下列項目。

| 項目 | 分配方式 |
|---|---|
| AI_TEAM_HOME、AI_TEAM_INSTANCE | 使用不同安裝目錄及實例識別。各自有 ai-team.db、database-backups、排程與維運紀錄。 |
| AI_TEAM_MONITOR_PORT、AI_TEAM_ADMIN_PORT | 啟用時分配不同的本機埠，兩類服務也不可互撞。管理埠預設 18731，不會自動遞增。 |
| AI_TEAM_ARTIFACT_SCOPE | 每個實例指定不同且穩定的值，可沿用該實例識別。跨機還原後維持不變。 |
| AI_TEAM_ADMIN_* 角色金鑰 | 分別注入各管理程序，不跨實例共用。不同埠本身不提供權限隔離。 |
| PostgreSQL | 可共用伺服器與連線埠，每個實例使用獨立資料庫及受限角色，不共用任務表或發號器。 |

備份排程各自執行，依啟用時間錯開以降低磁碟負載。跨實例追蹤要同時記錄實例與任務編號。還原前另行核對備份來源，雜湊驗證無法判定備份是否屬於預期實例。同一作業系統帳號可讀取其有權存取的檔案，需要更強隔離時分開服務帳號及檔案權限。
