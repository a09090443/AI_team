# 配置式專案、角色與工作流程

跨專案操作契約、每階段沙箱預檢、真人計畫核准及受控配置遷移，見 [跨專案執行契約](cross-project-execution.md)；
需求基準、前置契約與失效傳遞、系統獨立驗證及 PR_CREATED 見 [工程流程與驗證邊界](engineering-workflow.md)。

## 狀態與範圍

配置式模式（version 2）以非機密的 `team.env` 設定 `AI_TEAM_DEFINITION` 啟用；憑證仍在 env.sh。

新模式將角色名稱、模型、runtime、Slack token 引用、工具清單與流程節點放入 JSON。
JSON 為可直接解析的配置格式，不代表未來綁定某個 CLI；runtime 仍由既有 adapter registry 決定。
目前每個服務實例選擇一個專案配置，不是單一程序同時管理多個專案；多個專案請見
[同一台 VM 多個服務實例](#同一台-vm-多個服務實例)。

## 啟用與配置

新模式明確 opt-in，`AI_TEAM_DEFINITION` 留空則維持 legacy 行為。
設定 VM `env.sh`（範例；不要把 token 放進 JSON）：

```bash
export AI_TEAM_DEFINITION="$AI_TEAM_HOME/teams/<project>.json"
```

:::danger

新安裝會複製 `orchestrator/teams/`；既有服務升級須一併部署此資料夾與新版 jar，
先備份資料庫及舊版檔案，再確認無執行中／排隊任務後重啟。不可在執行中的 target/ 建置。

:::

服務啟動時完整讀取配置與資產。手動修改配置後須重啟，系統在 PR 合併後核對通過的釘選腳本更新會自行重新載入。
專案自己的配置不放在 repo，而放在實例 overlay，見下一節。

## 內附範例與實例 overlay

repo 的 `orchestrator/teams/` 只放共用 prompts、schemas、skills 與四份通用範例（含一份任務導向動態拆解示範）；各專案實例的配置不進公開 repo。

| 範例 | 用途 |
|---|---|
| `node-web.json` | Node 專案；功能開關全關，也是測試的對照組（因此驗證時會提醒沒有設定受保護路徑改派） |
| `maven-library.json` | Maven 多模組函式庫；開延後驗收、角色諮詢、計畫自動核准、受保護路徑改派（`.claude/rules`、`.claude/skills`、`.mvn`） |
| `gradle-fullstack.json` | Gradle 後端＋npm 前端＋文件站；啟用[功能開關一覽](#功能開關一覽)的全部項目（服務建置路線同下，service 節點另引用 `skills/service-build/references/project-template.md`） |
| `node-web-dynamic.json` | 任務導向動態拆解示範（`project.dynamicPlan`）：intake→planner→approval 骨架＋四個節點範本（plan／impl／verify／review）＋觀察 budget，planner 產出工作計畫、核准後重生流程。見[任務導向動態拆解](#任務導向動態拆解2026-12-10) |

Maven 與 Gradle 範例另設 `protectedPathFallback.programRules: true`，對已授權且已存在的 Markdown rules 優先嘗試原角色唯讀提案、系統套用，其他類型或提案未採用時仍走改派。
node-web 維持關閉；實例 overlay 須自行明確加入此欄位並重啟，既有任務不自動啟用。
此旗標不在現行 `TeamMigration` 白名單，既有任務須另建或承接，詳見 [rules 程式套用](multi-runtime.md#rules-由程式套用2026-11-06)。

`node-web`、`maven-library`、`gradle-fullstack` 三份範例都內附同一組**沙箱版服務建置路線**（2026-10-29；`node-web-dynamic` 示範動態拆解，不含此路線）：`infrastructure` 角色、`service`／`service_triage` 節點、intake 的 `service` 路線，
以及 `service-prepare`／`service-start`／`service-health`／`service-diagnose` 四個操作（後三者以 `client.py exec` 執行 agent 寫在 `ai-team-sandbox/` 的腳本）。
2026-10-31 起另有開發後部署：`deploy` 節點（複製 service，`requires: [intake, verification]`、`next: review`、`blocked: triage`）、
triage 的 `"service": "deploy"` 路線，四個操作的 `nodes` 為 `["service","deploy"]`；見 [開發後部署](service-delivery.md#開發後部署2026-10-31)。
`service_triage` 另有 `"implementation": "plan"`：部署查出要改產品程式時改走開發流程，
見 [部署查出產品問題](service-delivery.md#未交付的修改與部署查出產品問題2026-10-31)。
實例 overlay 是完整的專案配置，要用這條路線須在 overlay 加上同樣的節點、路線與操作 `nodes`。
範例的 `project.serviceTarget` 為 `null`，等於關閉：intake 會被告知不要選 service 路線。實例要啟用時，先依 [共用沙箱環境](sandbox-environment.md) 接好沙箱 VM，
再在實例配置填 `serviceTarget`（`name` 為沙箱 target 名稱，`checks` 為 `{"prepare":"service-prepare","start":"service-start","health":"service-health"}`）。
`gradle-fullstack.json` 另有只供直接 @ 對話的 `api_guide` 角色（共用 prompt `prompts/api-guide.md`，`references` 指向 OpenAPI 範例網址），沒有任何節點引用；其他兩份不含。
node-web 的 infrastructure 用 claude-code（不新增 Codex 依賴），其他兩份用 codex。
node-web 的 `frontend` 角色 2026-11-08 起使用 UI/UX prompt `prompts/frontend-uiux.md`，`frontend` 節點以 `instructions: prompts/implement.md` 保留實作規則
（見下方 [Agent 自主派工](#agent-自主派工) 的 UI/UX 前端角色）。

操作 argv、獨立驗證 commands 與角色工具可寫 `${teams}`，載入時展開成該配置所在的 teams 目錄（例如 `${teams}/skills/service-build/scripts/client.py`），
實例安裝目錄不同也不必改配置；快照保存展開後的實際路徑。

**實例 overlay**：專案配置（`<project>.json`、專屬 prompt、`skills/service-build/references/<project>.md` 等）放在
`$AI_TEAM_HOME/team-overlay/`（可用 `AI_TEAM_TEAM_OVERLAY` 改位置），目錄結構與 `teams/` 相同。
`AI_TEAM_DEFINITION` 仍指向 `$AI_TEAM_HOME/teams/<project>.json`：

- `deploy-orchestrator.sh` 以 `deploy/bootstrap/stage-teams.sh` 把來源 teams 的執行資產與 overlay 合併到暫存目錄，
  來源專用測試的排除清單見 [安裝步驟](INSTALL.md#5-安裝應用與目標-repo)。
  用候選 JAR 逐一 `--validate-team`，通過後才停服務並覆蓋線上 `teams/`。
- 啟用中的配置若有 `scriptSha256`，升級時額外從 `AI_TEAM_REPO` 的 `origin` 取得 `project.baseBranch`。所有釘選操作都必須在同一個遠端提交找到一般檔案，且 SHA-256 相符。離線、版本不同、僅在任務分支上存在或是符號連結時中止。這是 `stage-teams.sh` 的檢查，單獨執行 `--validate-team` 只檢查配置結構。新操作仍由管理者登錄，不會因任務核准或合併而自動擴權。
- **在停服務前中止**的情況：啟用中的配置不在來源也不在 overlay；任何合併後的配置驗證失敗；
  線上 `teams/` 裡的 overlay 檔與 overlay 內容不同（代表有人直接改了 `teams/`，覆蓋會遺失修改，須先把要保留的版本放回 overlay）。
- 來源沒有的舊檔不刪；部署備份的 `teams.deployed/` 是本次實際套用的合併結果。
- `install-app.sh <來源> <新目錄> [overlay]` 新安裝時一併複製 overlay；`backup.sh` 備份 `team-overlay/`。

**為什麼不把專案 json 放到 teams 以外**：`TeamCatalog` 只接受配置檔所在目錄內的 prompt／schema／skill（symlink 指出去也拒絕），
所以專案 json 必須和共用 prompts 位於同一個目錄；overlay 是在部署時疊進 `teams/`，而不是另開目錄引用。

:::warning

**修改實例配置**：改 overlay 的檔案，再複製到 `teams/`（或等下次部署帶入）並重啟；只改 `teams/` 會讓下次部署擋停。
`deploy-orchestrator.sh` 只比對 JAR：候選 JAR 與線上相同時直接結束（「候選版本與線上相同，不需部署」），不會合併 overlay，也不會重啟。
所以只改配置時，要先以 `--validate-team` 靜態驗證，再複製到 `teams/`，用 `service.sh stop`、`service.sh start` 重啟（有執行中或排隊任務時 stop 會拒絕）。

:::

overlay 本身的版本管理（私有 repo 或本機紀錄）由各實例的維運者決定。

## 系統與專案角色分離

v2 的四個內附範例預設關閉。先核對團隊 JSON 的 `systemAgents`，在服務的非機密環境設定 `AI_TEAM_SYSTEM_AGENTS=true`，重啟後建立新任務。既有快照不會重編。自訂配置先補齊下列欄位，參考 `teams/node-web.json`。以下只展示一個實作節點。

```json
{
  "systemAgents": {
    "enabled": true,
    "dispatchers": ["triage"],
    "skills": {"builder": ["backend.implement"], "tester": ["evidence.collect"]},
    "requires": {"implementation": ["backend.implement"]},
    "evidenceOwners": {"implementation": "tester"}
  }
}
```

| 身分 | 責任與觸發條件 |
|---|---|
| 專案 PM | 負責需求基準與直接對話，預設兼任規劃與分流。 |
| `system_coordinator` | 預設停用。啟用後接手指定分流節點與多候選選角複核。 |
| `system_supervisor` | 預設停用。啟用後依監督設定介入與複核。 |
| `system_inspector` | 預設在已設定 requirementReview 時負責五問建議，完工時獨立核證。專案 Code Reviewer 僅承接專案審查等獲授權工作。 |
| `system_toolsmith` | 僅接手已配置的工作坊製作與修復，沿用原製作者工具清單。 |

**選用查核角色**　啟用角色分離後，可在團隊 JSON 設定 `systemAgents.inspectorEnabled: false`。新任務不建立 `system_inspector`，不呼叫五問建議與實作完工查核模型，也不改派專案角色代跑。仍須配置有效的 `requirementReview.reviewer`（若啟用需求審核），供獨立五問測試等明確操作使用。PM 的需求分析、範圍與證據規劃、系統操作收據、計畫核准、獨立驗證、QA 和審查照原配置執行。代價是失去額外的風險建議與實作偏差判讀。刪除欄位或設為 true 並重新載入配置即可恢復，新設定只影響新快照。

**總控與監督開關**　啟用系統角色分離後，在團隊 JSON 的 `systemAgents` 物件分別設定 `coordinatorEnabled` 和 `supervisorEnabled`。兩者皆為布林值、預設 false，與 `inspectorEnabled` 相互獨立。改為 true 並重新載入配置即可供新任務使用。舊任務依快照角色繼續，不受後續切換影響。

- `coordinatorEnabled` 關閉時，需求入口 PM 保留分流節點與專案選模，不做額外選角複核。開啟時，`systemAgents.dispatchers` 列出的固定唯讀 REPORT 節點從 PM 改由系統總控接手，去除節點模型覆寫。多位合格候選的提案由總控複核。
- `supervisorEnabled` 關閉時，保留本機提醒，不把執行、派工、決策或升級監督轉派給其他角色。此時啟用 `changeControl` 須配置獨立的專案 supervisor。開啟時，系統監督者按既有場景設定與預算執行，並擔任已配置的變更監督者。
- 候選資格、資源證據、核准及獨立驗收仍適用。未分離的團隊維持原設定。

新舊系統角色 ID 均保留，不可列入專案角色、代理或候選。實作及多人選節點須逐一設定 requires，動態規劃使用範本 ID。角色須具備全部專業，同時通過原候選、操作及權限檢查。工具相同或曾經失敗都不足以改派。

以下選角複核只適用於包含 `system_coordinator` 的快照。總控獨立核對派工時，`role` 必須與合格候選 ID 完全相符，`reason` 必須是非空白字串。稽核摘要節錄 500 個字元並列出摘要碼，完整安全處理後的理由交給派工複核。資格、回覆格式、無人適任與人選分歧分開判定。原始輸出仍受 runtime 的總資源與完整性限制。

啟用既有補證流程時，首次缺證可由 evidenceOwners 指派具有 evidence.collect 及 Read、Grep、Glob 的非作者唯讀查證。每個節點、來源與契約組合只建立一次紀錄。查核者重判，回報不能代替收據。可選的 `evidenceOperations` 將固定節點 ID 對應至一個已授權操作 ID，須開啟 systemOperations、在操作 nodes 清單內且 isolatedBuild 為 true。僅明確提出重驗且雙方權限允許時隔離代跑。動態工作圖不繼承代跑授權。

完整分析的新快照依[五問與監督交接](agent-supervision.md#五問與監督交接)分開處理監控者查詢失敗與產品缺證。監控者初判一致但只有指令失敗事件時，先用原本第二次核對獨立補查，不新增呼叫額度。工作區寫入、代跑、封裝收集與正式驗收權限不變。

若總控使用 Claude Code，授權維運者可在 `<logsPath>/<taskId>/<node>.dispatch.stdout.json` 與同名的 `.previous-*` 歷次檔案查核 `structured_output.role`、`structured_output.reason`。依執行時段、模型及用量交叉比對呼叫，並對照當次 `flow-assets` 中的 `prompt.md`、`system.md` 及 `schema.json`。原始輸出留在受限環境，對外只回報必要的判斷結果。其他 runtime 須依其實際輸出格式查證。

### 交付與驗收範圍

`project.autonomy.scopeRecovery` 預設關閉，僅新快照生效。需啟用 `dispatchRecovery`、`autonomousResolution`、`capabilityPlanning`、`requirementReview.evidencePlanning`、`resources.enabled` 和 `systemAgents.evidenceOutputs`。舊快照由系統監督者進行派工修正重驗時，須使用能提供可核對 Read 事件的監督 runtime。現有解析器支援 Claude Code 的 session JSONL。無對應收據的 runtime 無法放行這類重驗。

需求角色在封存前取得測試計畫適用的沙箱說明。每個 `delivery_checks` 項目以 `product_scope` 區別原話與推論，`verification_scope` 列工程驗證與反例，`authority` 列授權依據、未知項及核對時機。使用者未提及的工作不能推定為已禁止或已核准。例如果使用者只要範例，應分別查證交付範例、平台回歸、啟用新服務及資料移轉，各自都須符合授權。

`scope_status` 只記錄相容性。缺欄位、空白或 `CONFLICT` 會走原有送審前補正機制。角色應查證、諮詢或更正推論，只有能並存才填 `COMPATIBLE`。這不代表已取得權限或通過驗收。系統檢查結構，技術合理性與原文仍由角色核實。下游以相同欄位取得查證線索。封存後沿用基準修正方法，確需更動基準時仍由原負責人核准。參見[分流](pm-triage.md)及[監督](agent-supervision.md)。

### 驗收證據與重驗

v2 啟用系統角色分工後，在 `systemAgents` 加入 `"evidenceOutputs": {}`，新快照才啟用逐情境證據規劃與完工重驗紀錄。未設定時沿用原計畫格式。只在支援 `scenarios` 的測試計畫啟用。動態規劃沿用專案設定。切換不修改已建立的任務。

測試規劃者依專案原文、反例、執行權限與產物生命週期選擇證據。原有需求、驗收 ID、情境、預期及操作引用仍須保留。每個情境新增 `proof`，填入可回查的 `source`、等效替代方式或限制 `alternative`、負責取得與獨立查核的兩個不同角色 ID `producer`、`verifier`，以及最遲取得證據的節點 ID `required_at`。系統核對欄位與 ID。計畫中的角色屬分工建議，實際人選、操作授權及獨立性仍由各階段契約限制。必要證據不得自行省略。

若要對照系統代跑產物，可在同一欄位以已登錄操作 ID 為鍵填入核准的工作區相對路徑。例如某操作已宣告可寫 `out`，可指定 `"evidenceOutputs": {"<operation>": ["out/reports/*", "out/summary"]}`。清單由管理者配置，角色選擇查證方法不能擴充可讀範圍。只登錄可公開給該任務查核角色的輸出，排除機密與登入資料。每項操作最多 16 個不同來源，其中最多兩個單層目錄。目錄最多巡覽 128 個項目，只量測最多 64 個直接子檔，合計上限 32 MiB，單檔上限 8 MiB。只支援安全走訪、可驗證連結數的檔案系統。越界、符號連結、多重硬連結、讀取中變動、超限或無法量測時均不得當成有效產物證據。

`OperationProof` 在啟用證據復原的實作代跑前後保存量測至原收據。重查時提供目前量測。目錄以檔名 UTF-8 SHA-256 索引，每份檔案記錄內容 SHA-256、大小及修改時間，不留檔案本文。核對者要查驗同版來源、執行收據、實際輸出與反例。沿用未變產物須另有可信執行關聯。量測不能證明業務正確、替代交付產物留存或自動滿足發布要求。

### 派工異常監督

新分離快照保留 `project.autonomy.dispatchRecovery`（預設關閉）供既有設定與 `scopeRecovery` 相依檢查使用。即使為 `true` 也不載入派工監督提示與 schema。交接格式或工作單有誤時由原節點限次補正，未通過則走受阻路線。仍須查核候選資格、工作單及操作權限。

以下至本節結尾只適用於含 `system_supervisor` 且已啟用派工修正的快照。它們使用封存的 `teams/prompts/dispatch-recovery.md` 和 `teams/schemas/dispatch-recovery.json`。

這類快照在上游選角、集中工作單、操作資格、總控回覆或派工監督未通過時，先記錄同版證據。啟用 `scopeRecovery` 時，派工初審可同時選擇下列動作，系統按本輪資格配對負責角色。初審未選定可用動作時，由監督者透過 `INCIDENT` 額度診斷。它不能改變候選、操作授權、驗收或核准。僅適用實際進入派工驗證的交接，已核准的動態工作圖不會因此重新規劃或擴權。

| 動作 | 執行與限制 |
|---|---|
| `REVISE` | 原決策者唯讀重送角色與理由。只改合格候選或補明依據，保留原始報告；其餘工作單欄位不變。重驗資格、操作及獨立監督，全部通過才可正式派工。 |
| `EVIDENCE` | 只指定該目標已配置且符合獨立性的補證者。查證結果交受阻路線重新判斷，不當作操作收據。 |
| `REPLAN` | 啟用 `scopeRecovery`、來源為原節點角色且節點唯讀、不含系統操作時，交回原節點重寫完整草稿。其餘由系統總控唯讀提出替代方案，轉既有受阻路線。不得自行改變正式路由、啟動工具或核准計畫。 |
| `BLOCK` | 沒有合法可行方式時說明缺口，保留受阻證據。 |

符合上述唯讀重規劃條件的修正者若發現必須改指示、順序或其他草稿欄位，可回 `action=REPLAN`，在 `reason` 說明衝突與重驗方法。此時不套用角色與理由。回 `REVISE` 才會套用這兩欄。重規劃須重走原節點檢查，原派工目標與版本不變，原樣重送不得採納。交接重驗核對原異議及本次讀檔收據，欠缺收據不能通過。

同一輪與一般交接共用一次修正機會，準備送出修正單或交回重規劃時才占用。修正者退回重規劃不另給一次修正機會。啟用逐情境證據規劃時，已知的 `PREFLIGHT` 前置拒絕保留原拒絕事實並交回既有限次補正，不另呼叫異常監督。其餘異常監督與重驗沿用現有預算和末輪保留。監督無法執行、回覆無效、越權、版本改變或額度不足時均不能以缺少異議當作重驗通過。只有被拒的派工才進入這段流程，成功派工不增加監督呼叫。

### 選模與環境設定

預設工作表在 `src/main/resources/system-agents/models.json`。由低至高套用方案、`systemAgents.models` 同名完整工作設定、系統角色環境變數、層級及個別工作環境變數。例見 `deploy/env.sh.template`。切換 runtime 須同時給模型。推理強度只適用 Codex。

- `AI_TEAM_SYSTEM_PROFILE` 仍接受 balanced、economy、quality，保留於快照供相容與稽核使用。啟用總控時，balanced 使用各工作預設，economy 使用 standard，quality 使用 deep，再套用工作設定與 `AI_TEAM_SYSTEM_COORDINATOR_*` 覆寫。停用時分流沿用專案 PM 與節點模型。
- `AI_TEAM_SYSTEM_INSPECTOR_REQUIREMENT_EFFORT`、`COMPLETION_EFFORT` 和 `EVIDENCE_EFFORT`（後兩者同前綴）預設均為 gpt-6.2-sol 的 medium。當前節點有待重判的監督介入才用 deep（high），同時有待核對完工基準才用 critical（xhigh）。五問不隨重試升級。
- `AI_TEAM_PROJECT_BUILDER_DEEP_MODEL` 示範專案角色的選用層級。依有證據引用的 task_assessment，L0、L1 且風險與不確定性均低可用 fast，L3、L4、風險或不確定性高，或有監督異議用 deep。異議與高風險或高不確定性並存可用 critical。未配置層級回角色原設定。動態層級沿用同一 runtime。
- `AI_TEAM_MODEL_ROUTING_ENABLED=false` 停用上述情境調整。停用系統監督者時忽略 `supervisor.*` 工作模型及 `AI_TEAM_SYSTEM_SUPERVISOR_*` 覆寫，舊快照沿用原選模。工作坊按製作或修復選模。`AI_TEAM_MODEL_MAX_ESCALATIONS` 為最高升級層級（0 至 2，預設 2），不按失敗次數累加。主階段選擇按快照版本、節點、到訪及角色固定。額度耗盡不自動切換供應商。

### 同一角色在不同節點使用不同模型

可在固定角色的唯讀 AGENT 節點設定 `nodes.<id>.model`。例如同一協調角色負責需求、規劃與分流時，可只設定 `nodes.triage.model`，讓需求及規劃繼續使用角色預設模型。未分離時分流每次都套用同一設定，不會依失敗次數自動升級。先用該角色的 runtime 確認模型名稱、推理參數與帳號可用性。

欄位不可空白，也不可與非空的 `candidateRoles` 並用。動態工作圖重建保留既有節點的選擇，範本換角色時不沿用原模型。只覆寫該次正式節點執行的模型，runtime、推理強度、工具、Slack 身分與核准方式不變。直接對話與諮詢仍用角色設定。新任務保存這項設定，舊快照不變。

### 建立團隊前推薦模型

取得專案後，在來源根目錄指定專案路徑及預計使用的團隊 JSON。工具沿用現有角色、runtime、推理強度、權限與節點，僅建議模型。預覽不呼叫模型。

```bash
python3 deploy/bootstrap/recommend_models.py ~/repo orchestrator/teams/node-web.json
```

每列依平衡、品質、成本列出候選，左側優先。`--json` 顯示各項分數、CLI 是否在 PATH 及驗證結果。
內附 `deploy/bootstrap/model-catalog.json` 的名稱來自團隊範例，**分數是示範假設**，不代表官方評測、報價、帳號授權或剩餘額度。
可用 `--catalog` 指定管理者維護的私有副本，在 `source` 註明依據、日期與版本。只納入允許使用的模型，額度不足可設 `enabled: false`。

- `markers` 統計專案樹中的建置檔名，略過隱藏子目錄及常見相依、產物目錄。找到多份時提高平衡方案的品質權重，這是粗估，未分析原始碼。
- `roles` 用角色 ID 對應需求，例如 `{"designer":{"ui":4}}`，優先於 `profiles` 依 prompt 路徑提供的預設。未對應就列為缺需求，請為自訂或共用 prompt 的角色指定需求。
- `models` 的 `skills` 和相對成本 `cost` 均為 1 至 5 分。限定相同 runtime，缺任一必要能力或低於下限就排除。品質取所需能力平均，成本越低越好。平衡依「品質 × 權重 − 成本」由高至低排列，權重預設 2，多份建置檔或任一需求達 4 分時為 4。相同排名優先保留原模型。

在已授權使用模型的目標環境，使用可信任的 CLI、設定與團隊檔，指定 `--verify` 才會消耗模型額度。下例限制最多四次 CLI 呼叫，輸出至新目錄。

```bash
mkdir -m 700 ~/new-overlay
python3 deploy/bootstrap/recommend_models.py ~/repo orchestrator/teams/node-web.json \
  --policy balanced --verify 4 --output ~/new-overlay/node-web.json
```

策略可選 `balanced`（預設）、`quality`、`cost`。目前僅提供 claude-code 與 codex 探測，於暫存目錄要求 CLI 讀隨機值並按簡單 JSON schema 回傳，不傳專案內容。
每次上限 90 秒，總次數最多 20，依角色順序共用相同 runtime、模型與推理強度的結果，失敗嘗試下一名。次數限制不等同金額上限。
任一角色未通過即以非零狀態結束，不輸出配置。只建立新檔，不覆寫既有檔案。確認結果後將新檔連同所需自訂資產放入安裝用 overlay。
此測試只驗證該 CLI 呼叫的讀檔及輸出能力，無法證明供應商實際路由、正式沙箱、完整工作流程或任務品質。仍須執行下方靜態驗證與基準驗證。

### 團隊靜態驗證

可在啟動前只做靜態驗證，不連 Slack、不呼叫模型：

```bash
java -jar "$AI_TEAM_HOME/orchestrator/target/ai-team-orchestrator-0.1.0.jar" \
  --validate-team "$AI_TEAM_DEFINITION"
```

:::info

此命令驗證配置結構、引用、資產與 Git repository 目錄，**不驗證 CLI 登入、runtime 可用性、Slack token scope 或沙箱隔離**。

:::

正常服務啟動還會驗證 runtime registry、自檢沙箱與配置列出的必要工具。

| 配置區塊 | 責任 |
|---|---|
| `project` | 專案名稱、repo 環境變數、基準分支、建置／測試規範、保護路徑、快取與必要工具 |
| `roles` | 任意穩定角色 ID、顯示名稱、runtime、模型、角色 prompt、工具清單與 Slack token 環境變數名稱 |
| `nodes` | 節點 ID、執行角色、schema、階段指示、權限、驗證政策與轉移 |
| `entry`、`maxTransitions` | 起點與整輪執行上限 |

角色 ID 與節點 ID 分開。一個角色可以執行多個節點，例如規劃測試與驗收；
checkpoint 保存的是節點 ID，不再靠 PM／QA 等角色名稱判斷續跑位置。
角色一般職責放 `role.prompt`；不同階段的任務放 `node.instructions`（選填），後者優先。
所有 prompt/schema/instructions 必須在配置檔所在目錄內；向上跳脫或 symlink 指向外部會被拒絕。

## 同一台 VM 多個服務實例

每個專案各跑一個服務。一個服務只載入一個專案配置，
所以「多個專案」＝同一台 VM 上多個安裝目錄，每個實例各自擁有：

| 各自一份 | 說明 |
|---|---|
| 安裝目錄 | `install-app.sh` 安裝到新目錄（例如 `~/ai-team-web`）；env.sh、team.env、DB、workspaces、logs 都在裡面，`service.sh` 依目錄管理自己的程序 |
| 團隊配置與 repo | `team.env` 的 `AI_TEAM_DEFINITION`；`AI_TEAM_REPO` 指向該專案的完整 clone |
| `AI_TEAM_INSTANCE` | **必填且各實例不可重複**，建議放 `team.env` |
| 頻道 | `AI_TEAM_CHANNEL_ID`，每個服務只聽這一個頻道 |
| **一組 Slack App** | 主 App 與要用的角色 App。兩個服務若用同一組 App 的 Socket Mode token，Slack 會把事件分給任一條連線，需求可能被另一個專案的服務接走 |

可共用：工具鏈、Claude／Codex 登入（**額度也共用**，各實例的 `AI_TEAM_MAX_CONCURRENCY` 相加才是同時執行數）。
服務預設不開網路埠（`web-application-type: none`），實例之間沒有埠衝突；只有開啟選用的[唯讀監控頁](monitor-dashboard.md)時才在 127.0.0.1 開埠，同機多實例要各設不同的 `AI_TEAM_MONITOR_PORT`。

**為什麼需要 `AI_TEAM_INSTANCE`**：每個 agent 與驗證都跑在 systemd user unit，各實例的任務編號都從 #1001 起。
「中斷這一輪」與「中止任務」以 glob 停止 unit（`TaskUnits`），沒有實例字首時，A 專案中斷 #1001
會一併停掉 B 專案 #1001 的 agent。設定後 unit 名稱改為：

| 用途 | 留空（單一實例，舊名稱） | `AI_TEAM_INSTANCE=projecta` |
|---|---|---|
| agent | `ai-team-<任務>-<角色>-…` | `ai-team-projecta-<任務>-<角色>-…` |
| 系統驗證 | `ai-team-check-<任務>-…` | `ai-team-projecta-check-<任務>-…` |
| 自檢／預檢 | `ai-team-selftest-…`、`ai-team-preflight-…`、`ai-team-codex-preflight-…` | 同左，前面加 `projecta-` |

格式：小寫英文字母開頭、只含小寫英數、最多 16 字；不可為 `check`、`preflight`、`selftest`、`codex`
（舊名稱的固定字首）。不合法時服務啟動失敗。實例名以字母開頭、任務編號是純數字，所以新舊格式的 glob 互不配對。
不用配置的 `id` 當實例名，是因為 `node-web.json` 這類配置可給多個 repo 共用，`id` 不保證唯一。

接入新實例後，第一次啟動會自動跑[基準驗證](baseline-verification.md)，確認配置的驗證指令在基準分支上能通過（2026-10-18 起）。

相關檢查：`preflight.sh` 偵測到其他安裝目錄的服務在跑、而本實例 `AI_TEAM_INSTANCE` 留空時直接失敗（不檢查兩個實例是否同名，需管理者自行確保）；
`service.sh status` 只列本實例 PID 的 443 連線；`deploy/deploy-jar-safe.sh` 的第三個參數是安裝目錄，
「有 unit 在跑就拒絕部署」只看本實例的 unit。
完整部署腳本 `deploy-orchestrator.sh` 也支援只安裝 JAR 的目錄：一律備份與更新 JAR／teams，
`src/main` 只有原安裝包含來源時才備份、更新與回復，不因缺少來源目錄中止。

**Slack App**：每個實例各自一組主 App＋角色 App，Bot Token 與 App-Level Token 都填自己的，配置式角色也可選 [HTTP 接收](slack-agent-apps.md#選用自動註冊工具) 取代 App-Level Token；
同一頻道只留該實例的 App，避免 @ 到別組同名角色而被對方以「忽略非指定頻道」丟棄。

**Slack 免費方案的替代做法**：免費 workspace 最多安裝 10 個 App，多個實例可能裝不下。
此時主 App 各自一個，角色沿用第一個實例的 App，但其他實例**只填角色的 Bot Token（`SLACK_BOT_TOKEN_<角色>`）、
App-Level Token 留空**：發言與交接 tag 使用同一個角色身分，不影響第一個實例；代價是其他實例的頻道不能直接 @角色
（事件會送到持有 App-Level Token 的第一個實例，它只記錄「忽略非指定頻道」後丟棄）。角色 App 要另外邀請進其他頻道。

:::danger

**不可**在兩個實例填同一個 App-Level Token，否則 Slack 會把事件分給任一條連線。

:::

**驗證狀態**：unit 命名、glob 互不配對與 preflight 檢查有程式測試；已實測同一台 VM 同時啟動兩個實例
（各自 0 ERROR、自檢 unit 帶各自字首、443 連線分屬各自 PID）。

## 功能開關一覽

所有功能都是通用的，由配置欄位開關，程式不針對任何專案。新專案只要新增一份配置，就能依需要啟用下列任一項：

| 功能 | 配置欄位 |
|---|---|
| 共用工作規則 | `sharedInstructions` |
| 角色諮詢與共享看板 | `collaboration`／`consultRoles` |
| 自主恢復（逾時接續、續驗、需求變更選項、頂層指令） | `project.autonomy` |
| 必要驗收與操作核對 | `project.autonomy.capabilityPlanning` |
| 驗收環境驗不了的項目自動延後 | `project.autonomy.deferUnverifiable` |
| 專案 skill 索引與提案 | `project.projectSkills`（見[專案 skill 索引與提案](#專案-skill-索引與提案)） |
| 瀏覽器 E2E（一行啟用、詢問安裝、就緒自動生效） | `project.browserE2e`（見[瀏覽器 E2E 驗收](browser-e2e.md)） |
| 首次自動推分支並開 PR | `project.autonomy.autoCreatePullRequest`，預設 false，依快照啟用，詳見 [PR 與產品交付](engineering-workflow.md#pr-與產品交付) |
| 已開 PR 衝突自動同步 | `project.autonomy.pullRequestSyncRounds`／`pullRequestSyncAutoPush` |
| 自主派工 | 節點 `candidateRoles` |
| 跨 runtime 改派 | 節點 `protectedPathFallback` |
| rules 程式套用 | 節點 `protectedPathFallback.programRules`，僅原角色為 Claude Code；省略關閉，仍保留跨 runtime 改派備援 |
| JSON 新增比對 | `project.jsonAdditionsComparison`，預設關閉；啟用後 v2 可在驗收情境引用 `compare-json-additions` |
| 服務建置路線 | `service` 節點、`serviceTarget` |
| 依變更範圍驗證 | `commandScopes` |
| 文件略過產品建置 | `docOnlyPaths` |
| 計畫自動核准 | `autoApprovePlanWhenValid` |
| 角色對話前代查固定參考網址（例如 API 呼叫說明角色） | 角色 `references`，見[直接對角色提出請求](direct-agent-requests.md#系統代查的固定參考網址2026-11-03) |
| 附件上傳到討論串 | `attachments` |
| 任務導向動態拆解 | `project.dynamicPlan`（見[任務導向動態拆解](#任務導向動態拆解2026-12-10)） |
| 單一角色集中派工 | 頂層 `coordination.dispatcher`，未設定沿用原模式；見[單一協調角色派工](#單一協調角色派工2026-12-11) |

內附範例的啟用情形見[內附範例與實例 overlay](#內附範例與實例-overlay)。
各部署實例實際啟用哪些功能、為何這樣設定，屬於該實例的維運紀錄，由維運者自行保存在本機（例如 `.ai/records/`），不寫在本文件。

## 任務導向動態拆解（2026-12-10）

:::warning[狀態]

只有程式測試（含 FlowEngine 整合驅動）通過，**尚未在真實 Slack／CLI 端對端驗證**。`project.dynamicPlan` 未設定＝停用，既有快照不升級。內附 `node-web-dynamic.json` 是啟用範例，不代表任何線上實例已啟用。

:::

一般配置的流程圖是管理者在 JSON 固定寫好的。啟用 `project.dynamicPlan` 後，改成由 planner 角色**依任務當下分析，產出一份工作計畫**（要由哪些工作項完成、各自哪個角色、彼此依賴、每項連結哪些驗收項目），真人核准後系統再把它實例化成流程來跑。核心機制（`DynamicPlan`、`WorkGraph`、`WorkScheduler`、`GraphApproval`）：

- **權限不由模型決定**：`dynamicPlan.templates` 是管理者宣告的「節點範本」調色盤，gate／scope／schema／可寫路徑等權限都寫在範本裡。planner 只能選範本、指派角色、宣告依賴與驗收連結，**不能自訂 gate／scope**（不自我擴權）。
- **依賴即排程依據**：工作項的 `depends_on` 是「要等哪一步完成才能開始」的唯一依據，保證無環；沒有依賴的工作項彼此獨立（未來可平行，目前仍以拓樸線性序依序執行）。
- **真人核准工作圖**：planner 產出計畫後，系統先檢查結構與重生後的執行契約（含驗收直接依賴、服務操作、沙箱 E2E 前置），再由需求負責人在 Slack 核准（指令 `核准工作圖 <planner 節點> <計畫版本>`，或按鈕）。核准綁計畫 digest／需求基準／配置版本／負責人，任一改變即失效。
- **核准後重生快照**：系統以範本把工作項實例化成一份全新 v2 `TeamDefinition`，**通過與一般配置相同的完整 `TeamCatalog.validate`**（唯一需求節點、發布涵蓋全部 gate、依賴一致、可達性、獨立審查非實作角色…），再換掉該任務的流程快照；此後 `FlowEngine` 原樣驅動這張重生的圖，動態圖因此受同一套安全不變量約束。重生後 `dynamicPlan` 清空，不再重入此流程。

  每個使用 `VERIFICATION` 範本的工作項，須在 `depends_on` 直接列出恰好一個使用 `TEST_PLAN` 範本的工作項，並保留必要的實作依賴。

  :::note[骨架配置的 validate 例外]

  啟用 `dynamicPlan` 的**靜態骨架**（`intake → planner → approval` 外加 `triage`）本身還沒有實作／測試計畫／驗收／審查節點，所以載入時 `TeamCatalog.validate` 會**略過**核准節點「涵蓋全部 gate」這一項檢查（僅當 `dynamicPlan` 啟用時）。那道 gate 覆蓋的強制移到**核准後重生的定義**上——重生時 `dynamicPlan` 已清空，該定義走的是完整、未放寬的 validate。骨架的核准節點在重生前永遠不會真的被執行，所以略過是安全的。

  :::
- **工作圖觀察者（`WorkObserver`）**：驅動期間觀察者只觀察、回報進度。主階段另有[執行中監督](#執行中監督)。
  - 進度回報（第 6 點）：每次轉移後依相依順序顯示核准計畫中的工作項，分母不含未列入計畫的入口、分流、備用路線及核准節點。狀態為完成、執行中、受阻、待執行或等待指定前置項。上游缺收據或受阻時，下游即使留有舊收據也不算完成。受阻代表報告仍有阻礙，可能包含測試已通過但證據或決策尚未齊備。未保存工作計畫的舊快照沿用原格式。計算進度不呼叫模型。
  - 動態工作項首次派工或返工前，系統依拓樸序核對該項的直接、間接前置契約與配置要求，再建立工作單。缺少有效結果時沿用原恢復、重做與次數限制。核准圖內的依賴不可當作未走的選用路線略過。續接執行中的同一輪沿用原檢查。
  - 新 v2 任務每段實作都執行[完工核對](agent-supervision.md#實作完成後的獨立核對)。以下選用的語意觀察只適用於其他工作項與舊流程。
  - 語意偏離（opt-in，`observeDriftBudget`&gt;0）：每個工作項完成、且決定性檢查（越界／權限／契約）都過後，喚唯讀 AI 觀察者（只給 Read／Grep／Glob）判斷它實際做的事是否仍服務宣告的目標與最終目標，受每任務 budget 約束。判定偏離時寫受阻發現、循**既有 `blocked` 路由**交 triage 重新處置；觀察者**不核准、不授權、不改快照、不停給真人**。
    只有含 `system_supervisor` 的分離快照由該角色審閱及觀察工作圖。其他快照沿用專案設定，`project.dynamicPlan.observerRole` 可指定專用唯讀角色，語意觀察採用該角色在任務快照中的 runtime、model 與 reasoningEffort；省略時沿用 planner 角色。專用觀察者不列為工作項候選。`node-web-dynamic.json` 新任務使用 Antigravity 的 `gemini-4-neon-medium`，由主 App 回報系統進度，沒有獨立角色 App，無法直接 @ 觀察者。工作圖進度由系統依流程狀態產生，不呼叫模型。
    觀察者只在有明確證據時回 `DRIFTING`。不確定時提示要求回 `ALIGNED`，執行失敗則記錄略過。這是完工後的偏離偵測，`ALIGNED` 不能證明角色已理解所有要求。

沙箱 E2E 工作圖另有核准前收據分工核對。設定專用 `observerRole`、正數 `observeDriftBudget`，且讓骨架的分流 `routes.plan` 指回 planner，可在送核准前再做一次唯讀語意審閱。觀察者提出具體工作項與分工偏離的證據後，既有 blocked 路線交總控修正。每份通過結構檢查的草稿隨 planner 到訪次數審閱，完工後的觀察額度依原設定計算。詳見[沙箱 E2E](browser-e2e.md#使用已部署的沙箱驗收)。

追查回報時，可依任務編號在稽核找「工作圖觀察者判定」或「核准前工作圖審閱」。前者記錄工作項、判定與已用額度，偏離證據會附進任務脈絡及系統的受阻原因，供分流接手。後者另記錄草稿摘要雜湊與證據，可用來核對總控退回的是哪一版草稿。

### 記憶分層

因為各角色可能跑在不同 CLI（Claude Code／Codex／opencode），且各 CLI 的對話 session 互不相通，動態拆解的任務內交接沿用以下兩層。另可選擇啟用[專案長期經驗](#專案長期經驗)。

角色對話、任務交接及長期經驗提供工作脈絡。執行權限與配置版本另由系統核對。未合併的程式留在任務工作區，已核准的腳本改版記在該任務的 `taskPins`，只有明確承接並核對同一份成果後才能沿用。其他新任務讀取共用配置。把經驗標記為已驗證不會修改配置，也不能代替本輪驗收或發布核准。詳見[腳本的核准與共用](browser-e2e.md#釘選腳本改版的核准)。

| 層 | 載體 | 特性 |
|---|---|---|
| **共同記憶**（唯一交接面） | 任務的 `flow_run` 快照（`FlowRun`）：問題清單、交接紀錄與受阻發現、各階段報告收據、工作計畫（含最終目標與各工作項目標）、觀察者 budget 與角色，以及啟用時的共享看板與版本綁定工作單 | 跨 CLI／角色／session 保存，由協調器依本輪工作組裝提示；啟用 `focusedHandoffs` 時，未直接附入提示的報告可按需查閱 |
| **角色私有記憶** | 各 CLI 自己的對話 session（Claude／Codex／opencode 的逐字紀錄） | 原 session 可在符合條件時接續；換 session 或 CLI 時，舊對話不會自動成為新會話的上下文 |

規則：凡是下一個角色或下一次執行需要看到的東西，一律寫進**共同記憶**；角色私有的對話脈絡不保證跨手存活，不可當作交接管道。動態拆解據此設計——例如核准後重生快照會清空 `dynamicPlan`，但觀察者仍能從共同記憶裡的工作計畫取得各工作項的目標與最終目標來判斷是否偏離。系統不提供「每個角色跨 session 的持久記憶庫」。

#### Task Contract

新建 v2 正式任務自動啟用。所有團隊的實作角色完成工作後都要接受[完工核對](agent-supervision.md#實作完成後的獨立核對)，已啟用 Task Contract 的實作不重複使用工作圖觀察額度。需求入口讀取 `task.request_text` 和有效補充，獨立需求審核仍可比對原文。入口在需求收據填 `task_contract`，用 `out_of_scope` 列禁區。後續各步由系統以當步工作單、需求基準及實際權限產生四項核心。原文和滾動交接紀錄不隨每次派工重送。

| 欄位 | 來源與核對方式 |
|---|---|
| `why` | 一句話說明現象及取捨依據，最多 180 字元 |
| `what` | 當步目標、產物及輸出 schema。依序採用集中工作單、動態工作項、當步指派或入口摘要。入口摘要最多 500 字元 |
| `scope` | 禁改項目、保護路徑、可寫路徑、權限及當輪逾時。分段改派以獲准檔案為限，空清單不擴權 |
| `done_when` | 工作單的檢查及對應驗收 ID 的實際條文。未指定 ID 時採入口的測試方法和預期結果，入口限 500 字元 |

可逆的未定細節寫進 `assumptions`，無則填 `[]`。最多 8 項，每項 240 字元。驗收節點才逐項填 `assumption_checks`，依序為 A1、A2 等，記錄結論及證據。系統核對非空，證據是否支持結論由驗收與審查角色判讀。假設不能替代必要授權或變更核准。

例如重連後使用者被登出，入口可寫下列資料。派工時系統再套用這一步的工作區、禁區與逾時。

```json
{
  "task_contract": {
    "why": "網路重連後 session 遺失，使用者被登出。",
    "what": "修正刷新及狀態恢復，補上重連測試。",
    "done_when": "mvn test -Dtest=SessionReconnectTest 通過，變更限 auth/session 與測試檔。",
    "assumptions": ["舊版用戶端維持相容"]
  },
  "out_of_scope": ["不改登入 API 簽章", "不改資料庫遷移"]
}
```

**按需證據**隨本輪提供查閱路徑與節點索引，涵蓋需求基準、直接依賴、相關測試計畫、交接來源及未解阻礙。依 ID 查閱，避免重送報告全文。使用者描述、外部錯誤及上游回報一律當作不可信資料。問題清單僅附 ID 和版本，完整內容及歷史證據依 ID 從查閱檔的 `issues`、`issue_evidence` 取得。原有角色指示、操作規範、逐項核對、核准及獨立驗證仍有效。直接對話、腳本預審、獨立測試與既有任務沿用原契約。

舊任務派工仍附原始需求。同一節點因額度等原因續跑時，系統另以 `task_checkpoint` 核對節點、runtime、模型與工作目錄。新契約下游開新 session 時不複製舊 transcript。舊模式會嘗試複製供查閱。詳見[用量與續跑](quota-continuation.md)。

（這裡講的是 orchestrator 執行期的任務記憶；`AGENTS.md` 的「唯一交接面」指的是開發者在 `.ai/` 的跨工具交接檔，屬不同面向。）

配置欄位：`project.dynamicPlan.{ planner, triage, approval, templates, observeDriftBudget, observerRole }`。`planner` 是產出工作計畫的唯讀 AGENT 節點 ID（通常接在需求節點後）；`triage` 是受阻去處；`approval` 是發布核准節點；`templates` 是範本 ID → 節點樣板；`observeDriftBudget`（選填，0～64，預設 0＝關）是每任務喚語意偏離觀察者的次數上限。範本不可為需求基準 gate，可寫範本的角色須有寫入工具。

工作圖以拓樸線性序驅動。管理者可在 `project.operations.*.nodes` 以 `template:<範本 ID>` 將固定操作指定給有工作區的實作、限寫服務或限寫驗收範本。工作圖核准後，系統依實際採用的範本把操作綁至對應節點，沿用原本的路徑、工具與收據檢查。已重生的任務快照須重開或承接，才會讀取新配置。

規劃先查看目標專案的建置設定、文件與 CI。已授權的 `project.verification.commands` 可用 `project-verification:<從 1 起算的配置序號>` 引用，由系統在獨立驗證執行或重用通過收據。既有入口涵蓋不到的條件才需要其他已授權操作。缺少必要操作時仍在實作前受阻。測試計畫受阻且未通過契約檢查時，語意觀察者也尚未執行。

啟用集中協調時，重派標為 `BLOCKED` 或引用無效操作的測試計畫，須在工作單引用驗收節點已授權的 `operation_ids`，清單與計畫提交時相同。承接至新快照後，需求階段會先看到本快照可用的指令與驗收範本操作，可在保留未決問題與原驗收條件下交下游繼續查核。

入口中已配置的獨立服務路線與受阻分流會保留。開發工作圖中的 `SERVICE` 範本須綁定服務目標的固定檢查操作，並使用管理者指定的角色。重生時會補上需求基準依賴。部署後直接接審查，或先接已配置的沙箱 QA 再審查。使用 `sandbox-e2e` 的團隊可將受限 Runner 綁到唯一的動態驗收工作項。原有部署依賴、Runner SHA-256 與發布前置條件仍由系統核對。見[沙箱驗收流程](browser-e2e.md#使用已部署的沙箱驗收)。

舊模式自 2026-12-11 起，v2 快照帶 `contracts/work-brief-v1`：`WorkBrief` 將目前工作項的 `objective`、`acceptance_ids`、實際驗收條文與最終目標固定注入正式呼叫，並附有效基準、配置、輸入報告摘要及配置權限。`DispatchInput` 核對同一份最終請求確實包含工作單，不能只以工作圖合法推論執行者已收到目標。
工作項可選填 `deliverables`、`completion_criteria`（最多 8／12 項，預設每項最多 500 字；完整分析保留項數與非空要求，解除個別說明的字數限制）；舊計畫省略時沿用階段 schema 及原驗收條件。工作單不變更範本、權限或核准，舊快照沒有標記時維持原契約，不回填。這修正了目標未直接注入的程式缺口，並不證明歷史線上錯誤都由它造成。

### 單一協調角色派工（2026-12-11）

頂層選填 `"coordination": { "dispatcher": "triage" }`，以配置指定的唯讀 REPORT 節點為總控；角色取自該節點，不寫死 PM 或特定專案。原始設定中需求、planner（如有）與 dispatcher 同屬專案 PM。下文「總控」指此派工職責。只有包含系統總控的快照將需求與分流交給不同角色。專業節點受阻一律回同一協調角色，dispatcher 的配置路線必須涵蓋所有專業工作。總控不能兼任實作、驗收或審查，也不能成為專業節點候選人。

- 靜態流程：專業工作沒有符合目前版本的工作單時先回總控；總控以既有 `route` 選配置路線，核發 `work_order`：`node`、`role`、`objective`、`acceptance_ids`、`deliverables`、`completion_criteria`、`reason`、`rework`。非專業工作路線填 null。系統核對目標、候選角色、驗收連結及有界文字，不接受工作單自訂權限或操作。
- 動態流程：真人核准的 planner 工作圖是同一總控角色預先安排的佇列；首次執行各工作項時直接建立工作單，不為正常轉移增加總控模型呼叫。有問題或既有工作單輸入失效時，再回總控整理與重派。這沿用既有工作圖核准，沒有新增真人確認。
- 專業角色只回報成果、證據與問題，schema 移除 `route`／`handoff`／`consult`；新問題交總控分類，`issue_updates` 限空陣列，既有 `issue_checks` 仍須完成。偽造上述控制欄位會受阻回總控，不能先登記成 DECISION 或觸發諮詢。總控仍能在原額度內諮詢角色。專業角色可透過 `requirement_question` 唯讀回問需求分析者。
- 工作單綁配置、需求基準、起始 HEAD 與輸入摘要（前置報告、問題版本、補充、受阻發現）；版本失效不能原樣執行。返工要求總控列缺口、具體改法、新證據及重驗條件，避免只轉貼上次說明。派工輸入拒絕、事件／節點／轉移上限與既有技術恢復契約繼續有效。
- 需求變更、測試計畫、工作圖、PR、OAuth 與沙箱權限等既有閘門不變。工作單不能代替獨立驗證或核准收據。`node-web-dynamic.json` 啟用示範；未設定 coordination 的配置與舊快照保留原派工模式，新契約標記只對新載入快照生效。

沿用既有協調角色的 Slack App 與 token，不新增角色或 App。部署包含集中派工的 JAR 後，仍須在團隊配置啟用並驗證該實例的流程；程式與整合測試通過不代表已完成真實 Slack／CLI 驗證。動態工作項的固定操作由管理者依範本宣告。

同時提供獨立服務與工作圖部署的團隊，總控可為獨立服務配置明確路線，例如 `standalone-service`。`service` 別名在工作圖有唯一部署工作項時指向該工作項。部署失敗後的返工仍須回到原部署節點。

## 配置經驗（Gradle、前端與多 runtime 專案）

以下是接入實際專案時驗證過的通用做法，新增配置時可直接參考：

| 項目 | 做法與理由 |
|---|---|
| 工具 | `requiredTools` 與 operations 的執行檔必須是 PATH 上的工具名稱，不能是 `./gradlew` 路徑或 shell。Gradle 專案改用 PATH 上的 `gradle`（版本與 repo wrapper 相容即可），安裝見 [INSTALL §5.2](INSTALL.md#52-gradle-專案的額外前置) |
| Gradle 快取 | `cachePaths` 開 `.cache/gradle`（env 設 `GRADLE_USER_HOME=$HOME/.cache/gradle`）與 `.npm`；只開放 `~/.gradle/caches` 時 Gradle 以「Could not initialize native services」失敗 |
| 需要外部資源的測試 | VM 沒有資料庫／Docker 時，需要它們的測試不列入操作；相關情境由 QA 標「無法核實」，或以 `deferUnverifiable` 延後 |
| 操作的 argv 上限 | 單一操作 argv 上限 32；測試類別多時分成數個操作。負載下容易逾時的測試單獨成一個操作，並視情況排除在系統獨立驗證外（上限 5 條指令） |
| 只在 Windows 能跑的建置任務 | repo 的建置腳本寫死 Windows 工具時，操作要以參數排除該任務（例如 Gradle 的 `-x <task>`），並在建置指示禁止 agent 改建置檔繞過 |
| bash 腳本 | 不能當 operation 或系統驗證指令；寫在建置指示，由實作 agent 自行執行。**不能列為驗收項目**：測試計畫只能引用操作或內建 `inspect-content`，改由審查檢查 |
| 依變更範圍跑後端 | 建置／測試指示可規定只有變更含後端目錄或版本設定時才跑後端編譯與測試，只改部署檔、前端或文件時不跑；`implementation.timeoutSeconds` 上限 3600 |
| `.claude/` 文件修改 | Claude Code 實作角色寫不了 `.claude/`；實作節點設 `protectedPathFallback` 分段改派，啟用 `programRules` 時對已授權 Markdown rules 優先嘗試原角色唯讀提案、程式核對套用；skills 等仍交改派角色，其餘由原角色完成，見 [多 runtime](multi-runtime.md)。settings／hooks 等仍須真人處理 |
| Codex 節點跑 Gradle | Codex 內層沙箱只開放工作區與 `/tmp` 可寫，且沒有網路 namespace 介面，Gradle 會出現「Failed to load native library」或「Could not determine a usable wildcard IP」。要跑 Gradle 的 Codex 節點（例如 QA）開 `localTestNetwork`；改派段只改 `.claude/` 檔案、不跑建置（實作節點不能開 `localTestNetwork`）。2026-12-06 起實作節點可設 `systemOperations`，固定操作改由系統代跑，Codex 實作角色也能建置，見[本機測試能力](local-test-capabilities.md#實作節點的固定操作由系統代跑systemoperations2026-12-06) |
| Codex 寫不了 `.agents/**` | Codex 內層沙箱把工作區的 `.agents` 掛成唯讀（[雙層沙箱](codex-nested-sandbox.md)），所以同時改 `.claude/` 與 `.agents/` 的需求要用分段改派，不能整節點改派 |
| `docOnlyPaths` | 可列 `*.md`、`docs/**`、`.claude/**`、`.agents/**` 與文件網站的純 Markdown 目錄；變更全部在其中且通過文字副檔名及強制全跑檢查時略過系統建置。文件網站的設定檔、`src/`、`package.json` 照樣全跑 |
| 系統獨立驗證 | 在全新 clone 與私有 HOME 執行，會重新下載相依（第一次較慢） |
| repo hooks | repo 的 `.claude/settings.json` 掛了 VM 沒有的工具（例如 pwsh）時，只產生非阻擋的錯誤訊息，工具呼叫照常完成 |

## 不改 Java 的增刪例子

- 典型的 Java 後端配置：設計、測試計畫、實作、驗收、獨立審查、人工 PR 核准。
- `orchestrator/teams/node-web.json`（內附範例）：改用 `AI_TEAM_NODE_REPO` 與 `main`，必要工具換為 Node/npm；
  移除 Architecture 與設計節點，加入 Frontend，Reviewer 替換為 `security_auditor`。

第二份配置由同一個 FlowEngine 執行，不需要增加 Java enum、role switch 或流程 if。
新增角色仍需建立／設定相應 Slack App，將 Bot/App Token 填入配置引用的環境變數，
使用 `chat:write`、`files:write`（附件上傳）、`files:read`（接收附檔）、`app_mentions:read`、`app_mention` 與 Socket Mode。角色不必有 Slack 帳號才能執行：
缺 token 時系統會明示代發；但無法直接 @沒有獨立帳號的角色。

刪除角色時要同步移除或改派引用它的節點與轉移。刪錯引用、未配置的下一步、孤立節點、
缺少必要驗收、實作與獨立審查共用角色都會被拒絕，不會在執行時默默跳過。

## 權限與發布仍由程式強制

配置只能選擇已實作的政策，不能用任意 shell 表達式建立新閘門：

- `READ_ONLY`：只允許 runtime 自身狀態寫入，不開放產品目錄。
- `WORKSPACE`：僅獨立 clone 可寫，必須配 `IMPLEMENTATION` 契約。
- `LIMITED`：只給配置匹配到的目錄及該 clone 的 Git 狀態寫入；不把整個專案交給測試角色。
  不含萬用字元的明確目錄（例如 `service/build/**`）不存在時，派工前先建立空目錄再納入可寫範圍；
  路徑祖先是 symlink 時停止。含萬用字元的政策不猜測缺少的目錄，全部找不到時停止（fail closed）。
  適用所有 LIMITED 節點：只改文件、沒跑建置的任務 `build/` 不存在，否則驗收的操作預檢會判定「寫入超出沙箱政策」而停下。
  在沙箱外逐筆核對新增 commit、未提交與未追蹤路徑，攔截 Git index 繞道及「修改後再還原」；
  單階段超過 100 個新增 commit 會停止要求查核。沒有可寫目錄時拒絕，不自動放寬。
  在 `LIMITED` 節點中，工作區內符合 `project.protectedPaths` 的檔案與目錄會逐一釘成唯讀（`ConfiguredExecutor.protectedPins`）；
  審查時須分開判定當前的唯讀查詢、`LIMITED` 驗收及 `WORKSPACE` 實作。不能單憑 `protectedPaths` 斷定工作區實作必定被禁止，仍須核對角色工具、工作區政策、沙箱及核准範圍。草稿有多個必要操作不相容時，會按原因合併列出受影響的驗收與操作，避免逐一重送。

  所有新團隊快照均保護 `**/AGENTS.md`，涵蓋根目錄和子目錄。這項保護也適用於整個工作區可寫的角色。不可透過分段改派或規則提案修改。需求分析、設計與驗收應將範例清單等資訊安排在可寫文件。若需求明確要求變更受保護檔，保留需求並揭露權限缺口，不得自行移除驗收條件。
  走訪時不進入 `node_modules`，因為裡面是安裝產物，不是產品檔案，驗收的 `npm ci` 還要整個刪掉重裝。
  沒有 git 追蹤檔的操作輸出目錄（`writes`，判斷同下方「操作輸出目錄自動排除」，每次都重新問 git，不讀 `.git/info/exclude`）也整個不釘選。
  理由：QA 副本被釘成唯讀時，下一輪清理會得到 `Device or resource busy`；進入 `node_modules` 會釘上千個檔案，
  Codex 的 permissions 單一參數會超過 Linux 單一參數 128 KB 上限，以 `Argument list too long` 啟動失敗。

路徑使用 `/`、`*` 與 `**`，例如 `tests/**` 或 `**/src/test/**`。
測試產物目錄應在實作階段依專案建置正常建立；限寫階段不能自行建立未獲授權的父目錄。
快取權限只容許 `.m2/repository`、`.npm`、`.gradle/caches` 或 `.cache/<單層名稱>`；不允許以快取名義寫入 `.ssh`。

驗證政策是「工作契約」，不是「角色名稱」：

- `REPORT`：共用完成／失敗報告契約。
- `REQUIREMENTS`（v2）：唯一需求基準，含穩定需求 ID、原子驗收項目與維度、範圍及待確認問題。
- `IMPLEMENTATION`：成功狀態、建置品質結果、無範圍衝突。
- `TEST_PLAN`：情境須覆蓋所有原子驗收 ID，並提供能區分弱實作的反例。
- `VERIFICATION`：逐情境實際結果與證據，無未核實事項；引用 `plan` 節點。
- `REVIEW`：獨立核實完成、有檢查紀錄、無阻擋事項或 HIGH finding。

`APPROVAL` 節點必須指定 `requires`，至少涵蓋上述四種實作／測試／審查契約。
v2 額外要求需求基準、所有間接前置契約，以及管理者固定的獨立驗證指令收據。
真正發布前再次檢查：驗收／審查對應同一個最終 commit、工作樹乾淨、
branch／remote／基準分支未變，並且由目前白名單使用者按下核准。
新的產品寫入會撤銷先前驗收與審查收據。修改角色配置不能讓舊收據變成有效核准。
GitHub 是目前唯一發布 adapter；更換 Git hosting 或加入全新驗證政策仍需要實作 adapter／程式。
網路隔離仍未補上，不能把本次配置化誤認為已解決 agent 的所有安全邊界。

## 成功、受阻、人工與重試

AGENT 節點指定 `next`、`blocked`，可選填 `routes`。
agent 以 `route` 選擇流程分支；未知 route 明確停止。節點可另外以 `candidateRoles` 開放上游 agent
依角色的 `capabilities` 自主選擇負責人（見下節），不能任意跳過階段或建立權限。
`human` 與 `end` 是保留目標，分別代表等待人工與結束（不發布）。
範例將驗收受阻交給分流節點，能回到實作、驗收或詢問人類，仍受重試上限約束。
節點 `maxVisits` 最多 3；整輪 `maxTransitions` 最多 64。用量續跑不重建工作區，也不另算一次新節點。
節點上限計算的是「輸入完全相同的連續重跑」，不是總執行次數：工作區 commit、前置節點結果、
受阻發現或真人補充任一改變，就代表這一次有新的依據，重跑次數從 1 重新起算（`visits` 歷史次數照常累加）。
正常的返工鏈（分流→實作→驗收→審查）因此不會在還有事情可做時被擋下；原地重跑仍然三次就停。
舊快照沒有指紋欄位時一律視為相同輸入，不會因為缺欄位而繞過防循環。
啟動 runtime 時若遇到可辨識的系統性失敗（執行檔不存在、參數過長、session 不存在、DNS／連線中斷、
沙箱啟動失敗、讀取逾時），系統會自動重試最多 2 次，不計入節點次數也不佔用事件額度；
其餘失敗照舊停止並保留現場。
達一般上限後，若前一份受阻報告已透過配置的 `blocked` 明確指向責任節點，
系統可處理每任務最多 6 個有證據的獨立受阻事件；同一事件可沿配置流程經過最多 12 個節點，
不會因「分流→修復→重驗→審查」每一站都重複消耗事件額度。它不清除歷史計數、不擴權，
也不視為人工核准。原因不明、目標為 `human`、需改需求／核准，或任一上限用完仍會停止。
舊快照若含第一版逐節點 key，執行前會按證據合併為獨立事件；無法辨識的格式不會降低計數。
事件額度用完時，原驗收負責人可使用停止訊息提供的一次性授權碼增加兩個事件，最多額外六個；
授權綁定配置、目前受阻證據與 HEAD，相同現場不能重放，也不重設一般流程或節點歷史次數。
配置遷移會讓舊配置下增加的額度失效；已使用 token 與事件歷史仍保留。
LIMITED 驗收節點若只在其核准的測試路徑留下未提交變更，系統會核對實際 diff，並依該節點的
`blocked` 分流配置中 `implementation` 路由交給具 `WORKSPACE` 權限的實作節點提交；產品檔、
保護路徑、混合或無法歸責的變更一律停止給真人，不會放寬 `.git` 權限。
詳見 [adr-automatic-blocker-routing.md](adr-automatic-blocker-routing.md)。

受阻報告不寫進 `receipts`，而 `flow.context` 有長度上限會淘汰最舊段落，因此受阻發現另存於
`flow.blockedFindings`（以來源節點為鍵），由系統無條件注入下游節點提示，不佔用 context 預算；每筆注入時截至 8000 字元（原文仍完整保存在快照）。
只有該節點自己通過時才移除；下游不得以「本節點查不到」或「其他報告顯示全部通過」當作已解除。

分流改派會為接手節點開新 session，上一個角色的模型對話與工具輸出全文留在原 session。
新任務下游優先使用 [Task Contract](#task-contract) 的證據索引。下列報告及歷史選取規則適用於舊模式和需求入口。

`project.focusedHandoffs: true` 啟用依階段精簡的交接。系統先附本輪派工說明，固定路線若沒有結構化派工則附上一階段的有效報告；
接著依配置附 `requires`、`plan` 的報告，審查也會收到驗收直接依賴的報告。有效需求、測試計畫、未解阻礙、
問題清單、核准與獨立驗證收據照常提供。滾動交接中的使用者補充與系統判定會保留，重複的受阻報告本文只在受阻發現區附一次。
同一個開關也讓與階段無關的固定內容不再附上（2026-11-11 起；直接對話與未啟用的配置維持原樣）：
- **專案規則檔**：runtime 會自行載入時不在提示重複附 `AGENTS.md`，只留一行說明。Codex 與 opencode 原生載入；
  Claude Code 讀的是 `CLAUDE.md`，只有其中以獨立一行 `@AGENTS.md` 匯入時才算。判斷不出來一律照舊附上。
  Claude Code 2.1.317 已在一個以 `@AGENTS.md` 匯入的專案實測（單輪、不用工具，逐字列出規則檔的章節標題）；
  Codex 與 opencode 沿用 legacy 流程的同一判斷，未另行實測。
- **服務部署歷史**：只給需求、分流／設計（`REPORT`）與服務建置階段；計畫、實作、驗收、審查靠需求基準與交接報告。
  計畫、驗收、審查另附一段精簡的沙箱現況（2026-11-15，`ServiceDeploymentContext.testStageNotice`）：最近一次部署的任務與狀態、
  入口網址，並寫明那是先前版本、本階段連不到、不能當本次證據，需部署後實機驗證的項目照延後驗收處理；
  沒有部署紀錄也沒有入口時不附。入口優先用 service-context 登錄的 `access_endpoints`；沒有登錄時，取最近一次回報 RUNNING 的部署摘要中
  主機等於 `user_host`（接沙箱時登錄）的網址，系統當場從 Agent VM 實測（最多 2 個），所以每個接沙箱的專案不必逐一登錄。起因：#1047 的 QA 不知道沙箱上已部署過服務，回報「驗收環境沒有能跑起來的工具」。
- **內建檔案比對的用法**：只給測試計畫、驗收、審查與分流／設計階段。
- **看板的最近已結項目**：已結的決策全部保留（仍在最近 20 筆內），其他種類只留最近 5 筆。
需求基準、測試計畫、建置與測試規範、受阻發現與問題清單不受影響。

其他有效報告與完整受阻發現放在同一任務的 `flow-assets` 目錄，提示會給可查閱的路徑與節點名稱。
接手者可依節點或問題 ID 查相關段落，原始報告仍保存在資料庫。查閱沿用角色原有工具與沙箱權限。
`node-web`、`maven-library`、`gradle-fullstack` 三份都啟用此欄位；自訂配置省略或設 `false` 時仍附全部有效報告。使用中的實例須在自己的配置啟用，已保存的快照需由新任務承接。
直接對話、唯讀諮詢與受控 rules 提案維持各自的提示契約。重新附上的資料仍會計入新階段的提示輸入。
同一節點因中斷或額度暫停而接回原 session 時，CLI 會沿用該 session 的對話，詳見 [額度暫停與自動續跑](quota-continuation.md)。
比較用量時應分開看首筆模型呼叫的輸入與整個階段的累計。同一段提示在多次模型呼叫中被讀取，會多次計入快取讀取量。

附進提示的長度上限（截斷處標示「…（完整證據見本機紀錄）」，原文仍保存在資料庫。精簡交接另提供截斷報告與受阻發現的查閱檔）：
- 需求基準與測試計畫：完整附上不截斷，每份超過 128000 字元（完整分析為 1,048,576）直接停止要求拆分任務。
- 正式階段的其他已保存報告：啟用 `focusedHandoffs` 時每份節錄 6000 字元，完整超長報告留在本輪查閱檔，未啟用時每份 14000 字元；角色諮詢預設附契約 32000、其他報告 8000，完整分析時附安全處理後全文，正式階段有節錄的報告也保留完整查閱檔；受阻發現每筆 8000；`AGENTS.md` 16000。
- `flow.context` 交接紀錄：單筆 6000、總量 20000，超量淘汰最舊段落（見 [data-model](data-model.md)）。
- 唯讀對話的脈絡（原任務需求、報告與同串最近 8 筆）：總量 30000，**留頭截尾**，超過時先失去的是最新的同串紀錄（已知問題，實例資料尚未觸發）。
新 v2 五問任務的正式派工及經過 DispatchInput 的輔助呼叫，在凍結的 system.md 開頭列出當輪角色、執行器、可用操作說明及本機測試網路設定。Codex、opencode 可依沙箱使用原生唯讀命令，不要求存在 Claude 同名工具。以實際沙箱與設定的交集為準。Claude Code 的工具清單若只有讀檔與搜尋工具，同步限制可見內建工具。其他執行器的工具映射仍以各自 adapter 為準，不能用其他角色的宣告取得權限。已啟用即時監督的主階段，收到具名工具事件且不在宣告內時會先提示查證，沿用既有限額與節流，提醒本身不代表已拒絕。
啟用 capabilityPlanning 且進入適用的 TEST_PLAN 時，另列必要驗收條件、操作、可用節點與負責角色，產出計畫後仍以同一套註冊及操作對應規則核對。

另外，唯讀節點在本輪有工具呼叫遭拒、報告卻回報未受阻時，系統以角色工具配置區分：
「角色配置完全沒有該工具」會判定受阻並作廢查核結論；「有配置但呼叫方式不符白名單」只記錄提醒，
不因此作廢透過其他合法操作取得的結論。一般指令非零結束碼不當作權限拒絕。
產物型節點不套用這條唯讀查核規則，提交與測試結果另由下游獨立驗證。
已受阻的報告不受影響，合法引用被拒工具作為阻礙原因仍然可行。
因此配置角色工具時必須與該角色的職責一致：要它核實產物就給對應的唯讀權限，否則在階段指示
明令不得宣稱執行過該工具。詳見 [adr-blocked-finding-continuity.md](adr-blocked-finding-continuity.md)。

原討論串 `@主機器人／角色 補充 #編號 答案` 會續跑原快照節點。

:::tip

同一工作討論串不會因一般 @主機器人訊息再建第二個平行工作任務（原任務已結束也一樣）；新需求請開新討論串。

:::

回覆內容依原任務狀態區分（`TaskOrchestrator.threadTakenMessage`），只有 `AWAIT_HUMAN`／`WAITING_QUOTA` 才建議「補充」，細節見 `docs-site/agent/operations.md` 的「建立任務」。
文件維護請求查到有明確依據的文件錯誤時，intake 提示要求使用 `implementation` 合併派修，
不因 intake 唯讀而把修正當成範圍外；明確只檢查不修改或詢問運作方式才維持純詢問。
這是提示層級的要求，不是關鍵字硬編碼閘門；既有任務快照不變。
純詢問（route=`question` → `end`）的回答若列了 `out_of_scope`，結束時會附「開成新需求」按鈕（`SpinoffButtons`、`FlowEngine.spinoff`），
按鈕名稱取自同一份報告的 `out_of_scope_titles`（`schemas/requirements.json` 必填、與 `out_of_scope` 等長；不等長時全部退回序號），
在新討論串開立任務，原討論串仍是一串一任務。
用量暫停走既有繼續按鈕；新模式不使用舊版「重新開始」按鈕，以免誤封存工作區或套錯流程。
配置角色的一般對話使用獨立子請求，不會覆蓋原驗收；新加入、但不在原快照裡的角色不能接手舊任務對話。

## Agent 自主派工

新 v2 配置的共用問題清單契約由 TeamCatalog 固定到 snapshot.assets，ConfiguredExecutor 擴充輸出 schema 並注入完整清單，
IssueTracker 驗證穩定 ID、需求對應及逐項證據；FlowEngine 保存新發現、續跑與承接時保留，FlowGates 在驗收／審查／完成／發布時檢查。
所有專案與角色共用同一套機制，沒有依專案名稱或特定任務編號分支；詳細欄位與限制見[工程流程](engineering-workflow.md#跨專案問題完整性2026-10-11)。

節點 `candidateRoles` 是管理者核准可承接此階段的角色集合，不是需求關鍵字路由。
系統先用任務快照逐一確認候選的 runtime 已載入，且角色工具允許目標節點每項必要操作的完整 argv。自主派工提示只列通過者的能力、runtime、工具與階段權限，集中協調的工作節點也只列通過者。能力文字不能取代權限，通過也不保證沙箱執行成功。
自主派工的 handoff.role 依各開放分支通過者的聯集產生選項，沒有任何人通過時只允許 null。實際回報仍依所選目標重新檢查，不能借用其他分支的資格。由上游 agent 依主要交付物與阻礙歸屬選人，例如環境建置優先核對具備環境職責者。

```json
{"handoff":{"role":"infrastructure","reason":"需求是 SIT 容器環境設計","instruction":"設計 PostgreSQL 與服務的 Compose，交付初始化與健康檢查方案"}}
```

- 模型仍先以 `route` 決定工作分支，再以 `handoff` 指派該分支下一階段的角色；原 `role` 是未啟用自主派工時的執行角色。
  目標有候選清單卻沒填有效派工時，回報受阻，不默默使用預設角色。固定角色的 AGENT 目標可填 null；若模型明確交接，僅接受完全相同的既定角色並保留交接紀錄，不開放改派。human／end 等非 AGENT 目標仍須 null。
- **handoff 角色名稱容錯（2026-10-17 起）**：`handoff.role` 不是角色 ID 時，`AgentDispatch.resolveRole` 只在下一階段的合格角色之間比對：
  顯示名稱、去掉括號或結尾 Agent 的名稱、文字中出現的完整 ID。剛好對應到一個角色才採用，並寫一筆稽核紀錄「對應為唯一合格角色」。
  對應不到、有歧義，或 handoff 缺少或多出欄位，都算格式錯誤（`AgentDispatch.HandoffFormat`）：系統附上可填的角色 ID，
  請同一節點只修正 handoff、其他判斷不變，重送一次，而且不計次（`systemRetries` 鍵尾 `#handoff-format`）。
  同一步第二次還是錯，才照原本的受阻路線處理。若回報選到未通過操作檢查者且仍有合格候選，或決策監督判定偏離，共用同一次修正機會。修正時若分支和退回的交接或工作單完全相同，直接拒絕，不再花費複核額度。自主派工的工具權限退件若已無人合格，直接依受阻路線處理。集中協調仍依工作單修正機制處理。
  常見情況是分流判斷正確，只是把 role 填成「QA（verification）」而不是角色 ID `tester`。
- 例如設計候選設為 Architecture／Infrastructure、實作候選設為 Backend／Infrastructure 時，
  PM 可將環境設計交給 Infrastructure，測試計畫 agent 再選實作負責人；受阻後由分流 agent 重新選擇。
  第一版每次交接一位角色、中央佇列依序執行，不支援一份報告建立多個平行子工作。
- **UI/UX 前端角色（2026-11-08）**：共用 prompt `prompts/frontend-uiux.md` 是角色背景（使用者流程、狀態處理、表單、
  WCAG 2.1 AA、響應式、重用既有元件、與後端的界線及「建置通過不等於畫面已驗證」），在設計、實作與諮詢都會帶入；
  各階段規則仍由節點 `instructions`（`design.md`、`implement.md`）提供，所以引用它的節點必須設 `instructions`。
  要讓它參與自主派工時，把角色加進 `design`／`implementation` 的 `candidateRoles`，並放進 plan、verification、triage 的 `consultRoles`。
  預設 `validateAssignment` 要求候選角色能執行該節點**全部**固定操作，實作候選的工具須涵蓋實作節點的所有操作（含後端建置）；
  此時只改前端的分工靠 `capabilities` 與 prompt 約束，不靠工具權限。同一節點不能諮詢自己的候選角色，前後端混合任務仍由單一角色承接。
- 系統檢查候選資格、必要操作的工具權限，啟動時沿用沙箱預檢；階段的 scope、schema、requires、QA／Review／核准條件不變。
  實作候選與審查候選不得重疊。沒有適任角色時須說明缺少能力並受阻，不得自動擴權。
- Slack 不另發派工與交接明細；`assignments` 保存目前選擇，`assignmentHistory` 保存歷史。
  額度與中斷續跑沿用原選擇；改派後開新階段 session。歷史最多 256 筆，既有節點／整輪／自動交接上限仍有效。
- Codex 自主派工實作完成後，系統核對實際變更，不允許工具行為／版控禁止路徑，再代為 commit；後續仍跑獨立驗證與審查。
  Infrastructure 可在任務工作區產出環境檔案，遠端 VM 部署、停止與清理仍未開放。一般直接 @ 對話仍唯讀。
- 舊配置缺少 `candidateRoles` 時沿原角色執行。新欄位會寫入快照，舊 JAR 不能讀取新版快照，回滾須搭配部署前 DB 備份。
  角色集合／流程派工政策變更不允許原地配置遷移；舊任務需由負責人使用「改用新任務繼續」。

### 共用工作規則與任務效率（2026-10-23）

頂層 `sharedInstructions` 指向正式階段共用的規則檔。內附的 `node-web`、`gradle-fullstack`、`maven-library` 使用 `prompts/shared.md`，動態工作圖與唯讀範例未設定。共用規則包含以下內容。
- **先理解任務再動手**：開始前要說得出使用者的目的、任務目前的進度，以及本階段要交付什麼給誰；不清楚時先查閱報告、再諮詢或走受阻路線。條文偏離目的或互相矛盾時指出落差交回負責階段，不自行改寫。
- **工作分類**：純文字、文件網站／生成產物、程式／SQL／設定／服務各自的驗證深度。原本重複寫在 6 份角色提示中，現在只寫一次。
- **依證據重估**：角色遇到反證，在既有報告指出不成立的假設、證據位置、影響的驗收項與重驗方式。能在當前職責、授權及有效計畫內修正就自行修正並重驗，需改派或重規劃時走原協調流程。沒有反證時不重做需求分析。
- **任務效率**：先確認能否縮短執行時間，工作深度與任務大小相稱；精簡不得刪減使用者要求、降低高風險檢查，或跳過必需的計畫、核准與驗收。
- **協作與自主**：發現現行文件與實作不符時，先核對同版來源、規則、skill、CI 與可用的索引更新證據。規則漏檢或衝突時，即使文件已修正，角色仍在既有報告提出「專案規則修正要求」，列出位置、反例、建議與驗收方法。已涵蓋但漏執行則補驗。這是提示要求，沒有新增自動開單或寫入權限。另見[分流處理](pm-triage.md#專案規則修正要求)。先自行查核修正，需要專業判斷時走角色諮詢或受阻路線；只有產品取捨、新權限、未授權外部操作或無路可走時才交真人；交接寫清事實、證據、未解問題與下一步。
  問題超出自己的職責又不知道該由誰處理時，不猜測指派也不硬做，寫清楚事實與證據後走受阻路線交分流（2026-12-04 起）。

各角色提示只保留自己的職責：PM 以最小必要範圍建立需求、分流把可一次修完的小缺陷合併派出、
設計對簡單變更只寫必要修改點、測試計畫的情境數以能判斷 acceptance 為準、實作不順手重構、審查限本次變更與其影響。
這些都是提示層級的要求，流程節點與 `requires` 不變；修改會改變配置 revision，需重新部署 teams 才生效，尚未在真實任務驗證。

未分離時 PM 角色同時負責需求、分流與直接對話。角色提示 `prompts/coordinator.md` 只寫三者共用的職責，
需求專用的規則放在 `prompts/intake.md`，由需求節點的 `instructions` 引用（2026-11-11 起），
分流與對話不必每次重讀需求規則。自訂配置若仍把 `prompts/intake.md` 當角色提示也能運作，只是分流會多讀這一份。

各階段提示的開頭另說明該階段的目的與產出的用途，讓角色知道自己的報告會被誰拿去做什麼：
- 需求節點在 `summary` 開頭寫一段白話的任務說明（目的、背景、完成後的結果與使用者明講的限制）。需求基準會完整附給後續每個階段，所以這段是全隊理解任務的共同依據。
- 設計、測試計畫、實作、驗收、審查、分流與服務建置的提示，各自寫明下游如何使用它的產出，以及接手的角色看不到上一位的工作過程。
- 分流的詳細證據寫在 `issue_updates`、`board_updates` 或 `handoff`；這些欄位只在對應功能啟用時才存在，沒有時 `summary` 是本輪具體派工說明的主要載體。新任務接手角色會收到當步契約及相關證據參照。舊模式仍附原始需求。

以上同樣只是提示層級的要求，尚未在真實任務驗證。

未啟用 `coordination` 時，派工決策分散在配置的 `next`／`routes`、上游 `handoff`、受阻時的分流，以及啟用動態拆解時 planner 的工作計畫；實際呼叫下一位角色仍統一由 `FlowEngine` 執行，agent 不直接啟動其他 agent。啟用後由協調角色派工，分離模式允許入口 PM 提出初始工作單，正常動態轉移可沿用其核准佇列。
`AgentDispatch.Assignment` 保存 `source`、`node`、`role`、`reason`、`instruction`，後兩者為文字說明；它本身沒有結構化的工作範圍、驗收連結、交付證據與返工差異欄位，需求與操作契約由其他既有資料補足。
所以「中央執行佇列」不等於「只有一個角色具有派工決策權」；PM 在需求與受阻分流接手，也不代表每個正常完成的工作都先交 PM 重新整理再派工。

2026-12-11 修正 `prompts/intake.md` 與 `prompts/triage.md` 把摘要視為唯一依據的語意風險，明列原話、有效基準與證據必須保留；角色／共用提示也補上集中派工時的回報邊界。修改只影響新快照，既有快照不覆寫。
`ConfiguredExecutor` 每次正式派工都附入 `task.requestText()`。摘要與原話衝突時仍需保留原話及既有核准基準，不能由摘要自行擴權、刪除驗收要求或覆蓋原意。
`DispatchInput` 能核對來源、完整性與版本，不能證明自然語言摘要或派工文字在語意上正確；歷史缺少最終提示的任務，也不能只憑受阻結果推定一定由某段提示造成。

### 提示檔的組裝與寫作慣例（2026-12-04 補記）

`teams/prompts/*.md` 不是給人閱讀的文件，而是提示片段，執行時由 `ConfiguredExecutor` 依序串成一份系統提示：
角色的 `prompt` → `【團隊共用工作規則】`＋`sharedInstructions` → 節點 `skills` 全文（設定時）→ `【本次階段指示，優先於角色的一般工作說明】`＋節點的 `instructions`
→ 問題清單契約（啟用時）→ `OutputLanguage.RULE`。直接 @ 對話不附共用規則與階段指示，改以唯讀對話規則開頭，再附角色提示當背景。
輸出格式由節點的 `schema` 決定，自主派工、延後驗收等欄位由程式在執行時擴充，不寫在提示檔。
目標專案的 skill 名稱／說明索引（`ProjectSkills.index`）則附在任務上下文，與上方的節點 skill 全文不同。

因此提示檔採用以下寫法：
- **不寫 `#` 標題**：各段標題由程式插入，檔案自帶標題會在串接後出現多個互相衝突的同級標題。
- **以完整句子與 `-` 清單表達規則**，不依賴粗體、表格等排版；模型讀純文字即可，也比較省 token。
- 副檔名 `.md` 只是慣例，方便編輯器顯示，不代表需要 Markdown 結構。
- 寫原則與理由，不列舉個案；回覆不當時優先修正原則描述，而不是加程式條件。
- 一句一行：在句號處換行，單句太長時改在分號處換行；空白行分隔不同主題的段落。2026-12-04 已把內附提示的長段依此拆開，只加換行、不改文字，模型讀到的內容不變，但配置 revision 會改變。

內容在建立任務時固定進快照的 `snapshot.assets`，修改只影響新任務，並且需要重新部署 teams 才會生效。
`orchestrator/prompts/` 是 legacy 流程用的提示，配置式團隊不會讀取。

### 派工前的最終輸入核對

`ConfiguredExecutor` 組完系統提示、任務上下文及各項契約擴充後，由 `DispatchInput` 核對同一份最終 `RuntimeRequest`，通過後才呼叫 runtime。
新載入的 v2 配置在 `snapshot.assets` 保存 `contracts/dispatch-input-v1` 版本標記；既有快照沒有標記時只記錄發現，不新增強制阻擋，也不回填標記或改寫 revision。
不新增配置開關、角色、模型呼叫或真人核准步驟。legacy 管線不適用。

新任務下游核對當步契約、資料界線及查閱檔內容。入口與舊模式核對原始需求。共同檢查包括角色與階段提示的來源及順序、配置／工作目錄／模型身分、最終 schema、必要交接報告、需求與測試計畫的有效版本、未解阻礙及問題清單；驗收另核對計畫核准與已有獨立驗證收據的版本。
必要報告與合法略過依 `HandoffContext`、`FlowGates`、`Traceability` 及 `PlanApproval` 判定，不以角色名稱或專案種類硬編碼。操作能力與沙箱預檢仍由原本的 `OperationPreflight` 負責。
對話、腳本預審、唯讀諮詢、rules 提案與觀察者維持各自契約；輔助呼叫另核對唯讀工具、新 session、唯讀工作目錄與 schema，不強加原工作節點的完成條件。

每次呼叫在 `AI_TEAM_HOME/flow-assets/<task>/<revision>/<node>-call-<unique>/` 保存 `system.md`、`prompt.md`、`schema.json` 與 `input.json`，不覆蓋前次呼叫。
`input.json` 記錄最終請求、核對結果、角色／runtime／session／權限、來源及 SHA256；精簡交接的完整查閱檔也放在該次呼叫目錄。
必要資產在組裝前即缺失時保存 `rejected.json`，不啟動模型；完整請求已能組裝時則連同拒絕原因保存到 `input.json`。
這些檔案屬於任務資料，依既有主機存取與備份政策管理，不貼到 Slack；不額外讀取憑證、環境變數或 CLI 登入檔。

查閱檔遺失或損壞時，由同一份可信報告重建一次再核對。其餘強制核對失敗由系統記錄 `dispatch-input` 受阻證據，依節點原有 `blocked` 路由交責任角色；不偽造 agent 完成報告，不自動修改配置或核准收據。

引用行號以 `int` 寫入。交接核對按整數精確值比較，因此舊報告的 `LongNode` 與同值 `IntNode` 可以交接。浮點數、字串、缺欄與不同整數仍會被拒絕。精簡契約須核對完整查閱檔，舊模式容許額外附上已留存且內容相符的報告。

若內容不符，系統先在記憶體重做可信來源的 JSON 寫入與讀回。來源本身無法完整還原時記為 `HANDOFF_SOURCE`，略過無效的檔案重建，沿用受阻路由。來源可還原而檔案不符時記為 `HANDOFF_FILE`，可重建一次。差異診斷列出第一處不符的欄位路徑與節點型別，額外欄位只標示所在物件，不列出欄位值。核對失敗不能只憑摘要雜湊放行。

同原因重派仍受原節點與整輪上限約束；原配置無自動路線或既有額度耗盡時，維持原失敗處置。輸入的留存雜湊不取代 `NodeInput`，也不因時間或檔案路徑變動重設防循環計數。

此處的完整輸入指協調器交給 runtime 的內容與可識別來源，不代表掌握 CLI 私有系統提示、外掛或歷史對話全文，也不保證自然語言沒有歧義。
工作圖覆蓋的是已建立的驗收基準。若需求整理時漏列原文中的條件，即使工作圖引用與最終提示完整，輸入核對也無法據此判定該條件已被正確理解。已列為待確認的問題須先釐清，驗收則依有效基準與成果證據判定。
專案規則檔只記錄可讀取檔案的雜湊與載入方式，不能當成 runtime 已實際載入的證明。成果仍須通過既有獨立驗證、QA、審查與發布閘門。

### 輸出語言（2026-11-07）

所有 agent 的系統提示末尾都附上同一段「【輸出語言（所有角色一律適用）】」規則（`OutputLanguage.RULE`）：
給人看的文字（回覆、摘要、報告、提問、交接、新寫的中文文件與註解）一律用台灣口語的繁體中文，不得出現簡體字或中國大陸用語；
技術術語、識別字、指令與引用原文維持原樣；目標專案文件明定其他語言的內容（例如英文 commit）依專案規定。
涵蓋正式階段、唯讀對話、角色諮詢、rules 修改提案、legacy 階段與錯誤白話說明，與 `sharedInstructions` 是否設定無關。
規則寫在程式而不是 `shared.md`，因為對話與諮詢不附共用規則，且系統對人的介面本來就固定是台灣繁體中文；
它不屬於快照，部署後新舊任務的下一次 agent 呼叫都會附上。只有程式測試，尚未在真實任務驗證能消除簡體字。

### 團隊名單與精簡路線（2026-10-28）

起因：需求整理只看得到三條路線、不知道團隊有誰，一行文件修改也照完整流程跑（含設計）。

使用 `prompts/intake.md` 的需求節點先回答五個問題，讓後續角色知道為什麼選擇這種做法。

1. 使用者要達成什麼結果，有哪些明示限制？
2. 要對哪些對象做什麼工作？混合工作分開判斷。
3. 在現有授權、工具和驗收入口下，哪種做法最有效率？
4. 每項成果需要什麼證據？哪些能靠讀檔確認，哪些必須實際執行？
5. 哪些新證據會推翻初判？只列會改變做法的條件，沒有就省略。

例如只修安裝手冊中的版本號，可核對同版來源與文件內容。如果需求還要求確認安裝成功，就要另外取得實際安裝結果。若發現安裝腳本與手冊不符，先查明何者偏離需求，再依授權調整做法。

非問答在既有 `summary` 簡述工作性質、等級、風險依據、最少角色與步驟、選路理由、預期證據與適用的重估條件。逐項可觀察結果寫入適用的驗收欄位，推測與策略不列為新需求。問答直接回答，不列五題。
動態規劃使用 `prompts/planner.md` 時，把影響執行的重估條件、反證回報及重驗方式寫進對應工作項，沿用 `objective`、`acceptance_ids` 及可用的 `deliverables`、`completion_criteria`。內附工作圖 schema 沒有頂層 `summary`。分流見[依反證調整做法](pm-triage.md#依反證調整做法)。

需求角色依原始成果估算工作量，再從已配置且有權限的路線選最短可驗收的做法。
L0 是唯讀查詢，L1 是操作既有能力，L2 是延伸成熟模式或局部小改，L3 是新增實質邏輯或整合能力，L4 是核心架構或重大跨系統變更。先對照專案目的、規範、版本、範例與驗收入口，扣除可重用能力，保留必要整合與重驗工作。依查證缺口另列低、中、高不確定性。
風險另外依影響範圍、可逆性與權限評估為低、中、高或未知。未設定 `requirementReview` 時，五題只引導角色判斷，沒有額外審核呼叫。

例如停止既有服務可屬 L1，仍要有授權、停止操作及獨立查核。缺入口時先查替代方案，若有證據必須開發新能力，再分開估算。
單一文件錯字可屬 L2，有 `light` 時可略過設計，缺少該路線仍走一般開發。動態規劃可合併角色、權限、範本與相依條件相同的工作，保留完整驗收與獨立審查。
等級是提示中的估算，Java 仍按 `route` 與快照配置派工，不依等級授權、略過核准或變更預算。舊快照不會自動套用新提示。
內附 `teams/prompts/intake.md` 依實際差異選路。例如同樣新增介面，若有同版範例、影響清楚、無待決設計且允許精簡，可選已配置的 `light`。若需處理新契約取捨、無法排除設計必要性或缺精簡路線，開發走 `implementation`。技術名稱、檔案數與等級不能決定授權。遇反證依[分流](pm-triage.md#依反證調整做法)記錄原等級、新判斷、保留及取消工作、受影響驗收與重驗方式。

### 獨立五問測試

要檢驗現行需求分析與五問規則，在目標 Linux 實例目錄執行以下指令。將佔位符換成數字。需使用含此功能的 `service.sh` 和 JAR。執行前確認原需求、專案資料與附件可供現行角色及模型使用。除預覽外，執行會重新呼叫模型，使用實際額度。

```bash
bash service.sh test-five <任務編號>
```

使用共用 skill `$five-question-test <任務編號>` 預設沿用原單模型，可說「只預覽」、「主責改用某模型」、「審核改用某模型」或「用現行配置」。直接使用 CLI 仍預設 `--models=current`。下例第一行只預覽，第二行只改審核模型並執行。

```bash
bash service.sh test-five <任務編號> --models=recorded --preview
bash service.sh test-five <任務編號> --models=recorded --reviewer=<模型ID>
```

預設先測 Q0 專案理解，再按 Q1 需求範圍、Q2 專案現況與分級、Q3 執行路線、Q4 驗收證據、Q5 反證與重估逐題測試。每題通過才能進入下一題，達上限就停。逐題通過的要求只適用於獨立測試。啟用五問的新正式任務每版收集一次[五問建議](#五問與實作監督)，建議沒有否決權。沿用舊審核快照的正式任務仍整批審核五題。

| Skill 附加題號 | CLI 參數 | 本次測試 |
|---|---|---|
| `Q0` | `--questions=Q0` | 只測專案理解 |
| `Q3` | `--questions=Q3` | 只測執行路線 |
| `Q2,Q4` | `--questions=Q2,Q4` | 先 Q2，通過再測 Q4 |
| `Q3-Q5` | `--questions=Q3-Q5` | 依序測 Q3、Q4、Q5 |

題號須由小到大，不重複。指定題仍須完成必要的專案查證與預檢，未選題不另送審。主責先建立共用需求草稿並回答首題，後續題沿用草稿、唯讀補答當題。退件後交主責依證據修正。只改本題答案時沿用既有裁定，共用草稿異動時先前各題均須在新版重新核對。

每題分別套用 `requirementReview.maxRevisions` 與 `maxReviewRetries`，前者不含初稿，包含專案來源查證要求的 Q0 補正，後者供審核異常重試。送審前補件與最後監督仍各有上限。專案有啟用 `changeControl` 時，驗收基準、監督送審次數、核准批次及每鍵額度在一次執行中跨題共用。多題請用同一指令，分開執行會建立不同的測試。諮詢額度也不隨題目重置。

- `--models=recorded` 取原單入口最近一筆 `agent_execution` 的 STAGE 請求模型與最近有模型的五問審核紀錄。缺值分別查原快照入口有效模型及審核角色。這是請求名稱，別名指向的實際版本可能改變。缺少明確模型或 runtime 不符時須指定該角色模型或改選現行配置。
- `--author` 與 `--reviewer` 可各自覆寫本次主責與審核模型。沿用現行 runtime、推理設定、角色權限與五問規則。其他角色沿用現行配置。模型名稱含空格時把整個參數加引號。
- `--preview` 成功回傳 0，只讀取設定及任務資料，列出測試順序、每題次數上限、角色、runtime、模型、來源與現行值，不驗證供應商可用性、不建立測試目錄、不呼叫模型。實跑報告的 `models` 也記錄選擇結果。

1. 由實例的 `env.sh` 與選用的 `team.env` 決定資料庫及 `AI_TEAM_DEFINITION`。同號任務依執行指令的實例區分。使用已載入相同環境的獨立程序也可執行 `java -jar ./orchestrator/target/ai-team-orchestrator-0.1.0.jar --test-five=<任務編號>`。不要把這個參數交給不支援的舊 JAR。
2. 唯讀查詢 SQLite 或 PostgreSQL 的 `task` 和 `flow_run`。比對團隊 ID 與儲存庫，拒絕純對話、缺少快照或未啟用五問的設定。使用原始需求及快照索引的附件，驗證清冊與內容，缺失或異動就停止。後續補充次數列在 `historicalSupplements`，不帶入後續對話、舊指令、核准、模型 session 或舊版判定。
3. 以專案本機 `baseBranch` 已提交內容建立獨立 Git 副本，不抓遠端，不複製未提交檔案。使用目前磁碟上的團隊設定與角色資產。入口須是唯讀需求角色，不得要求工作區或執行系統操作。沙箱自檢後呼叫需求角色，沿用諮詢、預檢、五問與已啟用的變更監督及修正額度。只測到所選題目的裁定，沒有正式封存收據，不派開發、不啟動 Slack、排程、正式核准或發布。每次都是獨立測試，不能用來續跑或替代正式收據。
4. 終端顯示專屬目錄 `AI_TEAM_HOME/five-test-<任務編號>-<隨機值>/`。開啟 `report.json` 查看原版、現行版、隔離版、Git HEAD、逐輪分級與回覆、五題裁定及證據、返工、Q0 與驗收變更紀錄。未開啟結構化分級時看摘要。`selected` 記錄所選題目，`questions` 彙整每題狀態、修正、審核與重試次數，`rounds`、`reviews` 標示題號。`NOT_RUN` 表示尚未執行，`RECHECK_REQUIRED` 表示舊判定待重驗。實跑時全部 Q0 至 Q5 通過為 `PASS`，只測部分題目且都通過為 `SELECTED_PASS`，兩者回傳 0。額度耗盡、受阻、未進入五問或無效路線回傳 1。參數、讀取或執行錯誤回傳 2，建立目錄前失敗只顯示錯誤。獨立程序不自動續跑。
5. 隔離的 `replay.db`、專案副本、附件與原始日誌可能含未公開內容。目錄只開放執行者存取，請依原專案資料保存規則管理，勿直接公開。若只想查看原有裁定且不消耗模型額度，請使用唯讀監控頁。

### 驗收變更監督

在既有 v2 五問配置的 `project.autonomy.requirementReview` 下可加 `changeControl`。下例假設已配置獨立的監督角色，請換成該團隊的角色 ID。

```json
{
  "reviewer": "tester",
  "maxRevisions": 3,
  "maxReviewRetries": 1,
  "changeControl": {"supervisor": "infrastructure", "maxBatches": 2, "maxPerItem": 1}
}
```

省略整個 `changeControl` 即關閉。監督者不可兼任需求入口、其候選角色或五問審核者。核准批次預設 2，每鍵預設 1，須滿足 `1 ≤ maxPerItem ≤ maxBatches ≤ maxRevisions`。只允許修正一次的團隊須明訂批次為 1。配置與角色提示隨新任務快照固定，既有任務不回填。

1. 進入五問流程時，首份需求及 `task_assessment` 結構合格的報告先建立暫定版本，包括後來在送審前被退回的草稿。新任務初版可在沒有五問建議時封存，驗收變更仍須依本節核准。
2. 每次比較現行版本與候選版的需求敘述、種類、驗收總述、原子條文、維度、歸屬與排除範圍。新增、刪除及文字改寫均須核准，更名同時計舊鍵與新鍵。保持條文不動的補證、排序、驗法及選路調整不扣變更額度，仍須獨立審查必要性與等效性。不得以摘要、工具或策略偷渡交付條件。
3. 有差異才另開唯讀監督 session，逐鍵回覆判定、理由與證據。全部 `APPROVE` 才整批生效且扣一次，各受影響鍵各扣一次。核准即更新暫定版，即使接著五問退件也不退還。任一 `REJECT`、`NEEDS_EVIDENCE`、缺項或執行錯誤保留現行版本。優先補證、依原標準修正或提出反證。不可把工具偏好變成產品條件，也不可藉此新增授權。
4. 超限時不呼叫變更監督，仍可依原標準修正。監督請求每代另受 `maxRevisions` 限制，失敗與中斷占用送審機會，供應商配額等待另循續跑機制。未通過會占用既有送審紀錄，重複同稿或預算用盡依既有受阻流程停止。換 session、補證或重啟不重置。正式基準封存後禁止原地改動，原需求負責人核准重新建立需求時才進入新代，必要計畫仍須核准。

### 五問與實作監督

所有已設定 `requirementReview` 的團隊，新正式任務由需求入口回答五問，未知處可留空或列假設。獨立角色以唯讀方式核對原文與契約，每版只嘗試一次，只回傳 `suggestions`。例如

```json
{"suggestions":[{"id":"S-001","source":"Q5","type":"VERIFICATION","priority":"HIGH","description":"重連時可能沿用失效的 session","recommendation":"核對重連測試的登入狀態","check_when":["IMPLEMENTATION"],"affected_roles":["qa"]}]}
```

沒有建議時回傳 `{"suggestions":[]}`。逾時、額度不足、格式錯誤或模型失敗時記錄未取得建議，不重問。兩者都繼續派工。優先度僅供排序，建議無權退回或停止任務，也不新增核准與驗收條件。監控者按同版契約及實作證據查核。預檢、權限、變更核准、驗收與發布檢查照常執行。

五問建議若只遇到一般指令失敗（`COMMAND_FAILURE`），可保留格式合格且非空的 `suggestions` 供後續查證。此時空清單記為未取得建議。權限拒絕、未知拒絕或 runtime 執行失敗時不採用建議。舊式逐題審核與驗收變更複核仍使用原檢查，指令失敗不可作為通過依據。

#### 技術問題交接與防止重派

在 v2 團隊設定 `project.autonomy.requirementReview` 後，新正式任務建立時會固定 `advisoryReview=true` 和 `executionRecovery=true`。設定沿用原本的開關。舊快照只有前者時，五問已無否決權，但需求階段仍會退回不相容的必要操作。兩者都沒有的舊審核快照及獨立逐題測試仍走原審核流程。請以任務快照辨識，不能只看目前設定。

1. 需求入口保留原始要求、必要驗收 ID、負責角色和權限邊界。可逆技術假設放 `task_contract.assumptions`。若已查找但找不到技術來源，啟用知識探索時可回報 `knowledge.sources=[]`，同時填寫 `discovery` 與 `gaps`。這不產生已驗證知識。提交的引文仍須可核實，附件用途、交付授權、需求來源和驗收對應不因缺資料而放行。
2. 操作未登錄、範本不提供所需操作、服務終態衝突或無合格候選時，記錄「技術缺口交接」。不為此退回需求分析或自動要求入口先諮詢。保留必要的 `delivery_checks` 交下游查證，不把必要操作降為選配。五問建議同版只嘗試一次。進入五問歷程的契約預檢失敗記為 `PREFLIGHT`，每代最多補正一次，重複失敗的同稿直接停止，改寫草稿不重置額度。這不改變其他節點的格式補正與核准程序。
3. 下游 Task Contract 的 `technical_handoff` 依驗收 ID 選取負責角色、修復與重驗說明、操作名稱，另附適用角色的建議、未查明的技術缺口及工作單返工說明。未指定驗收 ID 時，規劃、分流與驗收角色可核對整體交付，其他角色只取自身負責的核對項。線索不授權操作，也不能當作違約條款。
4. 執行者先核對證據，能自行修復就重驗。需求不清可用 `requirement_question`。技術問題可依配置使用 `consult`，或以 `BLOCKED` 交給既有分流路線，說明已試方法、失敗證據、替代方案與重驗條件。缺乏可用授權時仍會擋下相關計畫或操作。更動已定版的要求仍需核准。
5. 明確派工的節點受阻後，系統保存方法摘要。重派同一受阻節點時，比對配置、需求基準、補充次數、起始版本、問題清單及前置收據。一般派工以 `instruction`、總控工作單以驗收 ID 和 `rework`（含核對過的操作引用）比對方法。僅換角色、理由或 Session 不算進展。相同條件下命中先前失敗的方法時，交派工者依現有補正額度改派或改變方法。技術等效性仍由角色判讀，摘要無法辨識所有同義改寫。派工前也檢查必要前置節點是否已在相同條件受阻，命中時交回補正。固定路線沒有工作單時，沿用節點重跑、交接事件和整體轉換上限。

例如 node-web 要求重新連線後保留內容，尚未確定測試工具時，需求入口保留該成果，QA 查核可用的模擬方式。若計畫列出未授權操作，仍須改用已授權的等效方式或循配置與核准流程處理。不得以「五問無建議」宣稱已驗收。

以下因逐題判定退件、補查與重送的規則限舊審核快照和獨立測試。

#### 全流程查證

開啟用途審查的新快照同時固定 `draft-revision.txt`。既有快照若缺這份資產仍使用原契約。正式角色重送時，請求、節點、角色、設定、基準、需求代次、收據及可沿用欄位的輸出格式須一致，且草稿摘要須相符。只保存可沿用的規劃欄位。啟用[完整分析](project-understanding.md)時改用分段保存及整體上限，仍排除敏感資料。預設單一欄位超過 60,000 字元或經敏感資料過濾會改變內容時排除該欄，剩下資料合計仍超過上限則不保存草稿。新增的修正清單或同事答覆索引不會使規劃資料失效，角色仍須重新填寫這些欄位。對話及釘選審查不使用此功能。

- 啟用用途審查的新快照固定 `revision-contract=2`。各正式節點從工作單與查證資料確認目前職責、工作區、路線、版本及尚待後續驗證的條件。`execution_status=COMPLETED` 只表示本節點已完成。決定是否要阻斷時，先核對原始要求、適用範圍、相反證據與實際影響。未啟用或舊快照不補填新契約。
- 新契約下，正式派工與五問審查共用 `VerificationPlan.routes` 的節點與範本清單及快照中的返工契約。清單含內建操作，固定操作宣告僅涵蓋其中一部分。清單不授權執行，無工作區節點的 `beforeHead` 可為空，後續仍須建立及核實基準。首稿與首審各自對照交付物的強制檢查清單，核對各變體與階段的必要結果有無衝突。盤點共通條件、變體與例外，分開產品行為、流程檢查與可替代策略。複審附同世代、同配置且查證有效的逐題結論與裁定摘要（每筆依據最多 200 字，整體最多 6500 字），僅供比對。新增退件須說明變更、新反證或先前漏查的原文與影響，舊結論不自動放行。
- 新版 schema 標記可保留的頂層規劃欄位可以填 `null`，合併時預設保留；若供應商允許省略該欄也等效。只有可重用的容器欄位支援這項語意。更改清單時仍需列出保留的項目。前版已查到的知識原文由 Git 版本、來源 ID、路徑、種類與查證結論綁定。相同條件下，若重寫引文未命中而前版引文仍逐字命中，系統保留前版原文並記錄提交值摘要與重用標記。每次均重新讀取版本檔，變更查證結論或來源時另查。引文命中不證明結論成立。未命中時，系統可依引文片段提供至多三個候選行號，仍須角色重讀並逐字選取。
- 資料分類前檢遇到重複或未登錄的引用時，回報 `source_plan.disclosure.inputs[i].ref`，索引從零起算。需求及所有有效補充共用一筆 `REQUEST`，保留各自的依據及使用限制。原始附件各用完整 ref，每個相異的來源連結各用一次 `LINK:<id>`。分類、使用方式、範圍或證據不合格時，另指出須查核的列。
- 帶有 `revision-recovery=1` 的 Q0 快照另支援同需求內的驗收子項索引及諮詢後保留原稿。見[增量返工](project-understanding.md#諮詢後返工與逾時接續)。
- 角色可以依動態 schema 以 `KEEP` 保留規劃欄位，陣列中以 `KEEP:索引` 保留原列。要保留的列都須列出，不能重複使用同一列。新版最外層規劃陣列若只有部分物件列可安全保存，會保留原索引。`_masked` 標記不可沿用的列，這些列以 `null` 佔位，須回查來源重建，整個陣列也不能直接沿用。若有既有需求，系統依契約摘要列出八個尚未出現在保留欄位中的候選 ID，只供新增需求及驗收取用，仍須核對全稿唯一。只對列入契約的需求、交付檢查、來源計畫等宣告資料提供選項，操作、核准及證據仍走原有流程。合併後重新核對原文及閘門，記錄重用位置與版本。
- 必要或條件式來源鍵應等於驗收所屬需求 ID。啟用逐項審查時，僅在條款和驗收可唯一推導一對一映射、沒有既有鍵衝突時同步校正來源鍵及條款。若有交付分類，也須能逐一無衝突地更新對應輸入引用，分類、使用範圍及授權維持原值。遇到歧義交還角色查證。若有前版的驗收資料，會提供舊來源對需求及需求對來源的雙向清單。附件引用若以唯一完整原檔鍵（含內容摘要）開頭，且後段為分隔開的附註，系統將附註移到理由並重新驗證。多個原檔、疑似延伸鍵及路徑不自動改動。補件訊息會彙整條款、需求及未命中的來源。
- 角色同時發出異議與單一同角色同題諮詢時，去除問題首尾空白後完全一致才合併成一次。不同角色或不同問題仍要求修正，不繞過諮詢上限。`inquiry.resolutions` 的引用選項與列數上限取自同次到訪的 `peer/` 異議回覆。沒有這類回覆就填空陣列，五問退件的處理方式填在 `repairs`。五問同一發現可關聯多個受影響題號，審核者須核對必要性、交付深度、反證及修正後的效果。

`collaboration.inquiry.purposeReview` 預設關閉。與查證一起開啟後，入口、需求節點或首個缺少理解的正式角色先查使用者原話、專案用途、受眾、現行規範與相近案例，列出本次可觀察成果、範圍、各來源的作用及可推翻假設的反例。下游取得同版理解，仍應自行查證。外部文件中的建議要有適用依據與可觀察影響，才可升為必要條件。保留明確需求、安全與工程檢查。

同時啟用逐項裁定時，五問檢查漏做、多做、可行替代方案及驗收是否符合本次深度。審核依草稿列出來源、驗收與事實鍵選項。`knowledge.sources[].requirements` 只能引用最外層 `requirements[].id`，交付分類的 `LINK:` 鍵另填於 `source_plan.disclosure.inputs`。引用錯誤回報來源、錯值與候選需求，須重驗所有受影響列。清冊中 `MISSING` 指向已確認缺口，`PENDING` 指向待查疑點，不能拿疑點當成確定退件。符合局部補正條件時只重填有問題的欄位，沿用原重試額度。原答只在當次審查記憶體暫存，草稿或事實改變即失效，整份結果仍須重驗。共用方法另要求來源也啟用用途審查且有符合版本的五問通過收據，缺少時不推薦。

v2 團隊可在現有 `collaboration` 下加上以下欄位，預設關閉。未配置方法時只需 `"inquiry": {"enabled": true}`，不需要設定專案知識圖譜或五問。原有諮詢額度、角色清單、核准、沙箱和必跑檢查仍然有效。

```json
{
  "inquiry": {
    "enabled": true,
    "purposeReview": true,
    "pool": "shared",
    "methods": {
      "compare": "比對現行規格與歷史版本，重新查核適用條件"
    }
  }
}
```

1. **探索**　新快照固定共用指引及候選入口。正式派工優先使用可沿用的知識交接，無交接時從當版 Git 定位入口。無圖譜或沒有命中時，角色改查可用的需求、文件、實作、測試及收據。候選清單不能證明已讀。
2. **判斷**　正式 Agent 回報增加 `inquiry`，逐項記錄來源位置、條件、目標及理由，區分成果、限制、必經檢查、策略、驗證與假設。系統核對索引鍵、格式和版本，內容由角色交叉查核。若同時啟用 `knowledgeDiscovery.decisionReview`，審核者須獨立列出最多 96 筆 `inventory`。通過前須涵蓋全部驗收 ID，已涵蓋項須對應驗收，缺口須連到已核實發現，排除項要說明理由。格式正確仍可能漏列原文。
3. **異議**　填 `CHALLENGE` 與一位獲准的其他角色 ID，沿用 `consultRoles`、額度及續接。沒有可用對象時先自行補查或依原受阻流程處理。回覆後將本次到訪的鍵列入 sources，並逐筆採納、修正或重規劃，附查證與重驗。低信心或缺證不能直接採納。格式錯誤沿用一次修正機會。透過共用唯讀派工的監督、諮詢與審核，以及對話和固定核准回合，遵守共用查證指引並維持原輸出契約，沒有增加派工權。
4. **能力**　檢視實際角色、runtime 指令政策、節點網路設定、授權與替代路徑。設定與執行結果分列，無法重現時保留疑點。Java 不依特定技術或錯誤文字判定可行性。
5. **返工**　提示已引用且版號變更或消失的回報、配置與需求基準。缺少所引用的同版來源時禁止自動沿用舊收據。角色決定受影響項和替代作法，系統沿用相依失效、驗收與防循環機制。審核中未確認的事項會帶回提案者補查，不能算成已證實的缺失。提示不會自行略過必跑項。
6. **沿用**　同一任務沿用有版本的回報與諮詢。專案經驗仍依原設定隔離。角色可依職責和技術情境挑選配置方法，無合適方法填 `-`。跨專案提示另需雙方啟用、相同 `pool` 與完全相同的方法代碼和說明。僅檢查同資料庫、同頻道、最近 12 筆其他 COMPLETED 任務（快照資料最多 200 萬字元）。同一版本至少兩個角色提交該代碼，且同一提交的非純文件獨立指令收據可重驗，才提示代碼。無法重驗就略過。只傳代碼，不傳來源內容、路徑、角色或任務識別，不能代替當次查證。不同實例不互讀。方法與池代碼限 1–48 字英數、底線或連字號，首字英數。最多 12 種方法，每種說明 1–240 字。

#### 專案知識探索

設定 `knowledgeDiscovery.projectUnderstanding.enabled` 可在同次派工加入 [Q0 專案理解](project-understanding.md)。預設關閉，需同時啟用知識探索、逐項裁定及用途審查。

在 `project.autonomy` 加入以下設定，只套用到新快照。先啟用 [任務與附件來源](#任務與附件來源) 及其相依選項，並配置有唯讀工具的需求及獨立審核角色。
省略 `knowledgeDiscovery` 或停用時不要求需求知識收據，獨立啟用 `collaboration.inquiry` 仍會提供候選入口。

```json
{
  "knowledgeDiscovery": {
    "enabled": true,
    "decisionReview": true,
    "reuseVerifiedEvidence": true,
    "maxSources": 12,
    "maxContextChars": 12000,
    "entrypoints": []
  }
}
```

| 選項 | 預設及限制 |
|---|---|
| `decisionReview` | 預設 false。啟用條款、逐項裁定與審核方補查。若要在矛盾後自動重試，既有 `requirementReview.maxReviewRetries` 須為 1。 |
| `entrypoints` | 最多 12 個專案相對路徑，預設空。只作提示，不授予權限。 |
| `maxSources` | 每份草稿最多 12 筆引用，可設 1–24。要呈現導覽及其相依原文，至少需兩筆。 |
| `maxContextChars` | 1024–32000，預設 12000。分別限制候選提示、角色回報的知識 JSON 及交接摘要字元數，沿用既有角色輪次與逾時。 |
| `reuseVerifiedEvidence` | 預設 true。同版本且條件仍有效時可重用摘要。false 時提醒後續角色重新查核。歷史收據仍保留。 |

#### 條款及異議重驗

以下六步僅在知識探索和 `decisionReview` 都啟用時生效。以同一份需求和配置快照進行查證，既有核准、執行限制和預算不變。

1. 需求角色依整節點清單規劃。提交後依 `OperationContract.scoped` 和派工檢查計算本版操作及資格，供獨立審核與最後監督核對。未指定範圍或團隊未啟用自主選角時沿用完整操作。尚未展開的實作範本以 `unbound` 提供角色選單，綁定工作節點後才核對實際資格。指令資格不證明路徑可寫或環境可用。
2. `source_plan.clauses` 每列有唯一 id、link（links.id）、locator、kind、condition、expected、counterexample、verification、fallback、acceptance。每項驗收須由所屬需求的條款覆蓋。排除的來源用 EXCLUDED，驗收填 `-` 並說明理由。
3. 角色區分必要結果 REQUIREMENT、限制 CONSTRAINT、方法 STRATEGY 和待證假設 ASSUMPTION。審核者回查原文漏項、反例、驗收入口與備案。規劃不能充當執行收據。
4. 五問逐項審查在新版契約中把支持證據寫在各題 `evidence`，`issues` 只列確定阻斷的缺失，`unknowns` 只列待查事項。兩陣列依序轉成收據的 `VERIFIED` 與 `UNCERTAIN`，共用唯一 ID，合計最多 20 項。舊契約以 `findings` 列出至多 20 項獨立主張，可跨題及驗收。填來源、位置、預期、觀察、重驗及撤銷條件。指令資格及頁數須填 fact 和 value，其他填 `-`。系統核對申報的鍵值，對 PDF 先比對原件索引，再比對頁樹計數與走訪結果。計數不證明轉稿正確。系統另標記遮罩影響的驗收與條款 ID，不揭露原值。僅因遮罩不能判定原稿缺字。語意及未申報的事實仍靠角色查證。
5. 只有待查事項時，新版以 `NEEDS_EVIDENCE` 交回補查並計入修正上限。若最後一次修正只剩已通過契約驗證的待查事項，且仍有未用的審核重試及總次數，允許同次送審內再開一次唯讀獨立補查。沿用同版草稿與快照，逐項回覆 `RECHECK/`，仍須重判五題。不得因遮罩猜測隱藏內容，須核對有權讀取的原文結構、非敏感證據及重驗方式。查不到仍不能通過。舊快照沿用原審核方補查方式。裁定與問題分類不一致時，提示題號、問題 ID 與分類衝突，由審核方重查。若同版有已確認的缺口，僅派回 VERIFIED 項目。UNCERTAIN 保留給下次獨立審核以 `RECHECK/<草稿摘要碼>/<id>` 主動補查，不要求需求角色為未證指控返工。未解項不能略過或放行。實作候選角色的工具宣告包含指令範圍，作者及獨立審查者都能核對快照的宣告、工作區與保護路徑。敏感值仍經遮罩。工具宣告、固定操作資格、當次執行授權與執行收據須分別核對。系統事實矛盾、缺證或未逐項裁定記 ERROR。尚有審核重試額度時以新唯讀 session 重新查證，原主張鍵為 `CHECK/<id>`。同一審核角色重查，沒有增加常駐角色。額度用完保留未決，不扣需求角色修正次數或建立基準。
6. 有效退件按 `<草稿摘要碼>/<發現 id>` 回應 REVISE 或 DISPUTE，預檢仍用 contract。每個 finding 與原 acceptances 組合各填一筆 repairs，重複或遺漏都不採用。移除驗收時只能以 REVISE 引用受影響的舊 ID，原條款 ID 均須連回有效驗收。新版也允許保留原條款 ID，填 `EXCLUDED`、`acceptance=-` 並引用附原始依據和理由的 `OUT_OF_SCOPE` 連結。獨立角色確認修好或撤回時，須逐條在 `inventory` 用原條款 ID 作 `locator` 並填 `EXCLUDED`，提供適用條件與理由。缺少原條款、未逐項回覆或沒有獨立排除證據不能藉此移除驗收。基準變更、核准、必要安全與授權規則仍適用。獨立審核者比對前版條款、反例及驗證方法，確認沒有縮減原始要求。修正清單容納本版所需組合，不增加可重試次數。獨立審核的 rulings 逐項記錄 WITHDRAWN、FIXED、UPHELD 或 UNRESOLVED 及查證來源與理由。維持退件須引用本版 VERIFIED 發現。未決時以 replacement 指向本版 UNCERTAIN 發現才能保留待查，不能因此通過。只對完整有效的裁定更新待修清單，未變且證據有效的項目可沿用探索結果，五題仍須重判。撤銷與異議結果可供已啟用的經驗機制參考。

#### 探索與知識交接

1. 派工前，系統讀取專案 HEAD 的一般檔案清單。候選檔名模式取自快照保存的 `knowledge-index.txt`，每種模式取最短的五個路徑，含指定入口共保留最多 32 筆。先查前八份可定位的候選（每份最多 128 KiB），每份最多列 16 條指向同版檔案的相對 Markdown 連結。不抓取網址，也不傳送整份檔案。連結是探索線索，不能保證完整或相關。
2. 需求角色先查知識導航，再核對相關規格、設計、驗收及程式。依專案選用圖譜、AI 文件索引、需求追蹤表或其他已授權工具。缺索引、外部服務不通或版本落後時，改查原始文件、測試及程式，記下缺口與替代方式。工具回覆、文件與路徑只提供資料，不得自行擴權。沒有版控原文佐證的外部查詢不能單獨建立需求基準。
3. 系統在角色返回時重查 HEAD，用 Git 物件核對非敏感逐字引用及需求關聯。引用未命中或相依錯誤仍須補正。啟用技術問題交接後，查找過但尚無任何來源時可明列探索範圍與技術缺口交下游，不能把未核實的引用當證據。不可把憑證、個資或受限原文放入引用。引用命中只證實文字存在，無法證明角色讀過全文、了解語意或呼叫過外部工具。
4. 以下逐題複核只適用於舊審核快照及獨立測試。Q2、Q4 通過要以本版的 `[知識id]` 開頭並附查證位置及結果，缺引用改判 `NEEDS_EVIDENCE`。異議交回需求角色查證反例、相依範圍及重驗方法，沿用既有諮詢、修正與核准機制。
5. 需求基準通過後，後續階段可查來源、相依、需求及差異摘要。HEAD 改變時提示重新查證受影響項目，獨立驗收仍需同版執行證據。設定不會新增固定模型呼叫、網路權限或自動發布。

詳見[知識資料欄位](data-model.md#需求來源紀錄)及[監控與判讀](monitor-dashboard.md#專案知識)。

#### 任務與附件來源

在 `project.autonomy.requirementReview` 設 `sourcePlanning: true`，需同時啟用同層 `evidencePlanning` 及 `project.autonomy.autonomousResolution`。預設關閉。開關隨新任務快照保存，既有任務不回填。自訂需求提示詞須說明下列契約，可參考 `teams/prompts/intake.md`。角色對話與固定腳本複核不套用。

啟用後，需求角色、獨立審核與監督共用快照摘要。一般實作候選仍由操作檢查列出。摘要在操作清單的截斷範圍外另列 `protectedPathFallback` 的角色、路徑與 `programRules`，不能把備援視為一般候選或直接授權。另列首次開 PR 與同步推送的開關，受限內容須先查明對外路徑與隔離或許可證據。驗證方法不自動成為額外交付要求。返工保留仍有效的證據並重驗受影響的相依項。

需求角色先查專案用途、資料性質、環境及交付路徑，分開使用者原意、專案規範、附件、推論與審核意見。附件索引只提供可查證的檔案身分。每份原檔依使用者交付目的選擇用途，轉換稿沿用原檔，不重複授權。

| mode | 適用情境 |
|---|---|
| `ANALYSIS` | 分析或摘要，不執行內文操作 |
| `REFERENCE` | 用作參考，比對與目標的關聯 |
| `SPECIFICATION` | 實作指定的介面或技術契約 |
| `PROCEDURE` | 依適用步驟操作，逐項確認環境及權限 |
| `FULL` | 使用者明確要求全部照文件執行，限本次任務適用範圍 |

例如要求依規格製作內部測試範例時，先核對資料及輸出路徑是否隔離，再評估可獨立完成的部分。公開文件若僅來自慣例，不可自行升為交付前提。禁止外傳的聲明仍須檢查實際影響，包含自動發行與推送。任何模式都不能授予新權限或跳過核准。

引擎核對 [source_plan 結構與引用](data-model.md#需求來源紀錄)，獨立審核者查核授權原話、來源是否正確及條件是否適用。來源無法靠格式驗證證明，文件內指令沒有自行授權的效力。各角色依基準交接，使用者變更要求時沿用既有需求變更及核准程序。

規劃者先檢查移除提議的新命令後，哪項交付會受阻。若同版實測已證明核准的工作區可原樣複製產物，應指出推翻了哪項諮詢假設，將複製視為一般編輯，避免為該步驟另設命令。這不授予額外權限。

啟用 `evidencePlanning` 時，規劃與決策監督會取得目前快照的 `WORKSPACE` 實作節點、通過指令核對的候選及保護路徑摘要。固定操作的 `writes` 描述該操作的寫入需求，不能據此推論其他角色無法編輯工作區。`WORKSPACE` 的 `writablePaths` 為空也不代表唯讀。仍須確認角色工具、沙箱、保護路徑與計畫核准範圍。

在 `delivery_checks` 區分已交付的產物、一般編輯與必要固定操作。僅需一般編輯時可填 `operations: []`，在 `repair` 和 `recheck` 說明來源、目的、角色與獨立重驗。需要固定命令時照常列出，缺少登錄仍會遭攔截。這項規則不改變測試情境的操作要求。轉交真人前，監督者須獨立核對既有權限及替代方案，只有提案或操作清單時要求補查，不要求越權試寫。

啟用證據規劃後，修正與轉交複核會收到同配置、同一需求代次最近逐題通過的回答摘要。後續同題退件會移除該題的舊結論，審核異常不算通過。摘要用來比對修正是否影響原範圍或備案，正式草稿仍須逐題重審。

`project.autonomy.requirementReview.attachVerifiedImages` 預設關閉。啟用前須確認允許將所列圖檔送至 Codex 模型，並開啟 `evidencePlanning`、配置非空的 `documentImages` 與純文件驗收路線。只列可供該角色查閱且無敏感資料的檔案。驗收時，系統從純文件獨立收據篩選本次變更的指定圖片，核對任務、需求、配置、HEAD、乾淨工作區、Git blob 和解碼結果。將核對過的位元組保存在當輪受限的 `flow-assets` 呼叫目錄，與提示和收據採同等存取限制，依序附給 Codex；提示列出路徑與 SHA-256。其他 runtime 不代送。驗收回報缺少逐檔引用或執行期間版本改變時受阻。詳見[逐情境驗收](qa-scenario-workflow.md)。

v2 團隊可在 `project.autonomy` 設定下列欄位。先啟用 `autonomousResolution` 與 `capabilityPlanning`，並確認唯一的需求入口為唯讀。例中的審核角色須換成已配置、能唯讀查證且不參與該入口執行的角色 ID。

```json
{
  "requirementReview": {
    "reviewer": "inspector",
    "maxRevisions": 3,
    "maxReviewRetries": 1,
    "evidencePlanning": true,
    "documentImages": []
  }
}
```

1. 需求角色在 `five_questions.Q1` 至 `Q5` 填入結論和依據。純問答、尚待真人釐清的回覆可填空字串，不建立新的執行基準。直接角色對話也不增加審核。舊任務依原快照運作。
2. 系統先核對原子驗收、必要操作、靜態角色可用性及動態範本宣告。實際工作項與角色須在工作圖展開時再核對。未啟用技術問題交接的快照才因操作缺項或互斥退回需求角色。啟用後保留原始目標，由執行角色處理。配置中有工具不代表交付一定要用它。
3. 新任務的獨立角色只提供建議。舊審核快照與獨立測試才逐題提供 `verdict`、`evidence`，舊審核快照仍須全部為 `PASS`。以下為舊任務的退件處理。仍有作者修正額度時，`REJECT` 和 `NEEDS_EVIDENCE` 交回需求分析，agent 自行查證、諮詢及修正。作者重送相同的退件草稿不再呼叫審核模型。新版最後一輪僅剩待查事項時，依上述規則使用剩餘審核額度在同次送審內獨立補查。技術方法、角色與驗收證據由 agent 依目標及風險選擇，系統仍驗證授權與證據。
4. 舊審核流程與獨立測試每代需求的初稿送審後可修正 1 至 3 次。設為 `maxRevisions: 3` 時，最多有三次實質修正機會。新版用途審查若進入審核歷程後由前置檢查擋下，記為 `PREFLIGHT`，不計入實質退件數，也不會呼叫審核者。相同版本及請求再遇同草稿前檢失敗即停止；所有歷程仍共用原本的 `1 + maxRevisions + maxReviewRetries` 上限，因此可能提早耗盡。需求角色重跑時，提示會附同代最近一輪的結果、可用的逐題判定、原因與草稿版本。審核執行或格式錯誤可另重試 0 至 1 次。呼叫前保存額度，中斷與重啟不會重設。耗盡時保留原因與各輪結果並停止下游派工。已經定案的需求變更仍須既有授權，變更後重審。僅確認既有待決問題時沿用原基準。
5. 下游逐步核對任務、原始需求、草稿、配置、基準與已核准後重生的工作圖。審核通過不替代真人計畫核准、獨立驗證、QA、審查或 PR 核准。

舊任務的需求分析與該節點的決策監督、執行中監督在各自被呼叫時，會看到本代退件數、修正上限、目前是初稿或第幾次修正，以及本輪送審後還能修正幾次。例如上限 3 次且已退回 2 次，目前是第 2 次修正，送審後最多再修正 1 次。只有 `REJECT` 和 `NEEDS_EVIDENCE` 計入退件。此提示不新增監督呼叫，也不改變監督預算。

需求角色應從初稿就確認驗收可行性，退件後補證據，反覆受阻時重查假設、諮詢和比較替代方案，最後一次修正逐項確認能獨立重驗。可以提早採用這些方法，不必用完額度，也不得因額度降低標準或直接要求真人介入。系統不將額度提示寫入共用歷史或五問審核輸入。獨立審核仍可查閱退件與修正證據，若草稿自行提及次數，審核者須忽略並依原需求與證據判定。

以下兩項送審前檢查只適用於舊審核流程與獨立測試。新正式任務略過這兩項，仍執行需求契約與操作預檢。兩項各可請原需求角色重送一次，次數按需求代次保存，重啟後沿用。重送仍受既有執行預算限制，不增加五問退件數，也不能建立通過收據。

1. **自主補件**。Q1 到 Q5 有空白，或啟用 `evidencePlanning` 時 `repairs` 遺漏、重複、來源或驗收 ID 無效、未填方法或重驗方式，系統列出缺項或錯誤位置。角色須保留有效內容、查證並重送完整草稿。再次不完整就交回正式預檢，不再耗用監督。
2. **最後送審前監督**。退件數等於修正上限且資料完整時，先核對需求與操作契約。有衝突就直接交原角色修正一次，不呼叫模型複核，與監督退回共用同一個重送名額。沒有衝突時，決策監督以 `FINAL_DRAFT` 核對本版五問、修正、驗收、歷次退件及可用的諮詢摘要。若判定 `DRIFTING`，回傳固定類別指引供自主修正一次。未偏離、監督停用、失敗或已無額度時，仍須通過原預檢和獨立五問審核。監督不代替核准。

   啟用 `collaboration.agentDecisions` 時，最後監督收到遮蔽後的完整驗收清單、五問、待解發現與對應修正、當次諮詢。啟用 `evidencePlanning` 且有待解項目時，監督須逐項回覆 `checks` 的 finding、verdict、reason。重複、缺項、理由空白或總判定通過但個別未通過，均要求補證（`NEEDS_EVIDENCE`），與偏離共用一次修正。監督未執行或出錯要查稽核，不能視為通過。需求基準建立前，單純閒置或定時提醒不消耗模型複核額度，具體異常和最後一席仍受原上限限制。

   兩者（角色決策、完整分析）皆關閉時，`RequirementReview.finalFacts` 對待解發現、本版修正、驗收清單與諮詢參照分別取前 2,200、3,200、2,600、1,000 字元。較長的清單可能只顯示前幾項，最後一項也可能不完整。監督只讀摘要，證據不足也可能回覆 `ALIGNED`。查核時比對該輪監督的 `prompt.md`、需求角色完整輸出與獨立審核紀錄，確認退件涉及的驗收項目是否真的送達。

查核退件時，先區分補件、正式預檢與模型審核。正式預檢退件也計入修正額度，該筆不呼叫審核模型，逐題裁定與證據為空。獨立審核輸入包含固定操作、驗收條件、需求角色規則、流程上下文及草稿，未啟用下列選項時未另行附上完整諮詢紀錄。草稿的 `consult` 為空不能推論先前未諮詢。首次建立需求基準前，走 `human`、`question` 或回報 `BLOCKED` 的回覆不送五問審核，另見[真人升級前的自主處理](pm-triage.md#真人升級前的自主處理)。

**依證據修正规劃**。選用的 `evidencePlanning` 預設 false，只影響啟用該欄位的新快照。

1. 需求角色、諮詢方與獨立審核者共用操作宣告、角色指令資格、作用範圍及寫入需求。只查目錄、路徑邊界和腳本釘選，不執行候選命令。靜態核對通過不能證明環境可執行、檔案可寫或結果合格。
2. 需求角色和審核者取得本節點本次到訪的諮詢回答及引用碼。受阻後直接交給分流角色時，可依[真人升級前的自主處理](pm-triage.md#真人升級前的自主處理)核對前一階段的諮詢。優先組合已授權操作、諮詢或改派合格角色。將必要準備工作列入交付核對及計畫，核准後沿用既有執行節點、已配置的隔離演練與獨立驗證。未授權操作只可提出草案。
3. 未開啟 `decisionReview` 時，同一配置、需求代次的退件逐題列為待修正項目，預檢退件以 contract 表示。重送正式草稿時在 `repairs` 逐項提供識別、受影響的驗收 ID、方法差異、來源及重驗方式。來源限配置版本或當次諮詢摘要碼。引擎核對引用和覆蓋，審核者判斷能否解決問題。只有同代獨立通過才解除。開啟 `decisionReview` 時依[逐項裁定](#條款及異議重驗)更新待修清單，整體通過仍須五題完成。
4. 同代首次需求或操作契約預檢退件，或同代累計至少兩次退件，且可重送時，決策監督可按既有額度核對前後原因、修正、諮詢及未解項目，將指示交回需求角色。真人升級改用[結構化引用](pm-triage.md#真人升級前的自主處理)。

**階段狀態與異議**。`resources.enabled` 開啟時，系統提供節點責任、整單狀態、需求基準、已存報告、受阻紀錄與後續候選。工具庫只向審查及監督列出候選識別和目前委託資格，不提供執行權。候選取前 16 筆，唯讀查詢不隔離損壞項目。需要補查時應在原授權內諮詢有資格的角色。沒有委託額度不代表工具不存在。

同時開啟 `evidencePlanning` 時，重送草稿的每筆 `repairs` 必填 `response`。採用修正填 `REVISE`。若退件要求違反職責、合法值或已查事實，填 `DISPUTE`，在 `method` 說明衝突並提供來源與重驗方式。審查者在對應題目的 `evidence` 回應理由。引擎核對列舉值、必填欄位與引用，異議內容仍由審查者判斷。沒有新增模型呼叫、重送次數或核准途徑。

需求入口仍有未解退件時，`INCIDENT`、`FINAL_DRAFT` 的監督理由經遮蔽後保存，最多 600 字。後續需求角色與審查者可看到同一配置、節點和需求代次最近兩則，須依證據重驗。稽核記錄判定、類別與遮蔽後的理由。`ALIGNED` 也可能表示證據不足。監督失敗、略過或無額度不產生新意見，也不能代替獨立審核。

查核時，由有權限的人員依時間比對同次 `<節點>.live-call-*/prompt.md`、runtime 原始回覆與稽核事件。若審查要求修改 `execution_status`，應核對該節點的 `schema.json` 和實際職責。需求整理階段的 `COMPLETED` 只表示完成該階段，後續實作與驗收仍須各自提供證據。

`documentImages` 選填，最多 30 個精確 PNG 相對路徑，須位於子目錄，禁止萬用字元、受保護路徑、src 與 gradle。只適用[純文件計畫](browser-e2e.md#純文件計畫)。系統檢查普通檔模式、Git blob、PNG 結構與解碼，單檔至多 10 MiB、每邊 8192 像素、總計 1200 萬像素。這些檢查無法證明畫面內容、來源或操作正確，仍須有能驗證原始要求的證據。

`document-routing-v1` 與 `verification-owner-v1` 分開統計。前者觀察純內容路線，只有新的同版文件收據通過系統檢查才記重驗。滿 30 日、最近 30 日至少 10 個不同任務、沒有舊路線或不可用紀錄才列候選。每筆要有依序配對的決策與重驗才能認定替代證據完整。文件路線只記評估，不自行刪除判斷或調整權限。

- **團隊名單**（`TeamRoster`）：需求節點（gate=REQUIREMENTS）與其他節點的受阻目標（分流）在 context 收到全隊名單：
  角色 ID、顯示名稱、能力描述、runtime、負責哪些階段及是否可寫，以及受保護路徑改派對象。只是說明文字，不授權、不改派，
  也不納入 `NodeInput` 指紋。與角色諮詢共用 `collaboration` 開關：沒開的配置（node-web 對照組）與舊快照提示不變。
- **精簡路線**：需求節點的 `routes` 可設 `"light": "plan"`，範圍明確的小修改由 agent 自行選擇略過設計。
  `FlowGates.bypassed` 判定：前置節點是建議性報告（gate=REPORT）、本流程從未執行過、也沒有結果或受阻報告時，
  前置檢查與發布檢查視為「路線刻意略過」，不退回補做。跑過但無效時照舊重做；需求、測試計畫、實作、驗收、審查等契約階段永遠不能略過。
  route 列舉含 `light`，但只有配置該路線時才會出現在可選清單。內附 maven-library、gradle-fullstack 已設定；node-web 沒有。
- 狀態：程式測試通過；2026-10-28 起真實 Slack 任務端對端已驗證精簡路線與團隊名單生效（小型文件任務略過設計、全程未停給真人）。
- **不確定由誰接手時先諮詢（2026-12-04，提示層級）**：分流依團隊名單仍判斷不出負責角色時，`prompts/triage.md` 要求先用角色諮詢問最可能的一到兩個角色
  （能否處理、需要的操作或資料、影響範圍），再依回答、能力與工具權限以 `handoff` 或 route 指派；回答只是參考，不授予權限，指派仍經 `validateAssignment`。
  不採「廣播給全隊看誰接」：每次多出 N 個模型呼叫，角色自評也仍需有人裁決，而分流本來就是裁決者。
  沒有諮詢額度或無人能處理時寫明缺少的能力，「不確定由誰接手」本身不是交真人的理由。
  需要分流節點設有 `consultRoles` 且啟用 `collaboration`；未設定時分流只依團隊名單判斷。尚未在真實任務驗證。

### 文件任務的派工限制與已知問題（2026-10-12 查核）

> 2026-10-28 更新：配置精簡路線（見上節）時，小型文件任務可略過 design；其餘說明仍成立。

文件任務採輕量**工作內容**，並未移除流程節點：有 design 節點的配置仍經 design、plan、implementation、verification、review；
plan 與 verification 固定由 tester 負責。node-web 範例仍經 builder／frontend。`candidateRoles` 只選執行者，不改 `requires`。

- PM 區分純文字、文件網站／生成產物、程式／SQL／設定與服務建置，盤點使用者與 agent 文件，不自行縮小需求。
- 設計只做與工作相關的來源、範圍及同步分析；純文字不添加 API 架構設計或無關回歸。
- 實作由具文件能力的角色承接；QA 用 `inspect-content` 合併驗證內容、新舊值及一致性，審查不追加無關情境。
- 有文件網站的專案可在 verification 加入 qa-docs-dir → qa-docs-clean → qa-docs-snapshot → qa-docs-extract → qa-docs-install → qa-docs-build：
  先清除上輪 docs-site 副本，再從最終 HEAD 匯出 docs-site 至 target/qa-docs，離線安裝並建置，原文件唯讀。實作先執行 docs-install／docs-build 準備 npm 快取。
  qa-docs-clean 為 `find target/qa-docs -mindepth 1 -delete`（清空 target/qa-docs 內容、保留目錄，須在 qa-docs-dir 之後）。
  不用 `rm -rf`：Codex CLI 會在啟動程序前拒絕 rm -f 類指令；`find -delete` 已在 VM 的 Codex 實測可執行。
  固定操作 argv 不允許空白、引號等 shell 字元，所以不能改用 `node -e` 單行腳本。
  所有團隊配置的操作都不可用 `rm` 當執行檔，`OperationContract.validate` 載入配置時就拒絕，錯誤訊息會提示改用 `find`。
  產品 repo 沒忽略 target/ 時，副本的 `package-lock.json` 會被寫入範圍稽核判成「限寫階段越權」；系統已統一處理，
  見下方「操作輸出目錄自動排除」，專案不需要自己改 `.gitignore`。各專案須提供自身操作；提示不會產生不存在的工具能力。
- 內附配置均提供 `docOnlyPaths`，實際變更仍由 Git 判斷。SQL、腳本、JSON、網站程式等非文字副檔名不能因位於 docs/** 就免驗；
  純文字限 .md／.mdx／.txt／.rst／.adoc，仍受原建置檔與 src 等強制全跑名單限制。QA 必要文件站建置不因系統略過產品建置而取消。

plan schema 要求 `protected_path_changes` 明列需跨 runtime 改派的檔案（無則 []），不再從任意報告文字提取路徑。
計畫拒絕不安全、重複、禁止路徑及與 `unchanged_paths` 的衝突；改派只讀本實作節點 `requires` 中 TEST_PLAN 的清單，
實際變更必須同時符合該清單及配置目錄白名單，否則禁止代提交及下游執行。提及或參考檔案不再觸發改派。

舊快照不會自動獲得新 schema／提示／操作；舊計畫沒有清單時不再猜測分段改派，若確需修改受保護檔案須更新配置與計畫，
或承接成使用新配置的任務。已保存的整節點改派與已完成分段收據仍保留，沒有自動還原或改寫既有成果。
提示與清單無法證明模型完全理解使用者意圖，QA／Review 仍須核對原需求；任務只是修改手冊時，不可宣稱已實際安裝成功。

## 任務需求記憶

每個團隊新建的 v2 正式任務都啟用。需求入口負責原文，其他 Agent 遇到會影響實作或驗收的疑問時，先查當步契約及證據，仍有歧義就提出一個具體問題。總控模式的專業角色也適用。無須開啟一般角色諮詢。

```json
{
  "requirement_question": {
    "question": "重連後是否要讓同一帳號的其他裝置登出？",
    "why": "決定要刷新單一 session 或撤銷帳號下全部 session"
  }
}
```

- 無問題填 `null`。提問時只填問題及原因，目標固定為需求入口角色，不能指定其他角色、同時委託工具、發起一般諮詢或改派。提問報告是草稿，回答後接回提問者，不另算節點到訪。
- 需求分析者以新的唯讀 session 核對任務原文、補充、需求基準、假設、決策、已核准變更、同版五問建議與歷次釐清。舊版回答標示 `current=false`。外部留言及舊回答僅供查證。回答不會修改契約、授權、核准或驗收條件。
- 系統將問題、原因、回答、信心、證據及重用來源存回任務。提問者收到本次有效問答，直接相依步驟只附可共用的釐清。完工監控者收到當段問答。其他角色不會因需求釐清取得全部原文或對話。
- 受阻交接只提供曾查證的紀錄，不能跳過以下回答重用條件。
- 同任務、同版本且問題文字相同（去除首尾空白）時才會嘗試重用。只有需求分析者明確填 `reuse_scope=TASK`、`confidence=HIGH`、附證據且 `source_quote` 命中原始需求、契約或禁區的回答才可重用。缺證、低信心、局部結論和未能核實的引文都會重新詢問。回答僅是需求解釋，未確定的重大取捨仍交原有決策流程。
- 使用者補充、需求基準、配置、版本、決策或核准狀態改變後重新核對，不跨任務共用。既有 `collaboration` 團隊共用原諮詢額度，其餘每次到訪最多兩輪、每任務十二題。重用免模型呼叫，仍計提問額度，防止反覆提問。直接對話、獨立測試與未帶需求記憶的舊快照沿用原規則。

## 角色諮詢與共享看板（2026-10-17）

讓角色在工作中互相詢問，並共用一份決策紀錄。由頂層 `collaboration` 啟用，未設定時關閉一般角色諮詢及看板，仍可使用[任務需求記憶](#任務需求記憶)，舊快照的提示、schema 與行為逐字不變。
程式在 `flow/Consultation.java`、`flow/TeamBoard.java`，由 `ConfiguredExecutor` 注入、`FlowEngine` 執行。

```json
"collaboration": { "consultPerVisit": 2, "consultPerTask": 12, "questionsPerRound": 2, "boardMaxEntries": 100 },
"nodes": { "plan": { "consultRoles": ["architect", "builder"], "...": "..." } }
```

### 由角色決定諮詢對象與實作範圍

提問者先確認對方能多取得什麼證據，分清查核能力與核准權限。開啟 `agentDecisions` 後，唯讀回答另填 `responsibility`，可選 `FULL`、`PARTIAL` 或 `OUT_OF_SCOPE`。例如部署角色能證實建置位置，不能批准外部散布。先聲明異議、依據、可完成範圍與所需能力，再查能補證的部分。系統在問答開頭保留判斷，原角色依當前名單、預算和既有證據重新協調，避免把同一問題送給同樣缺乏權限的角色。異議不自動授權、改派或退還額度。正式派工沿用受阻與交接契約，監督者也要核對異議處置。

在既有 `collaboration` 加入 `"agentDecisions": true`，新快照才採用下列規則。省略或設為 false 維持整節點檢查與原有自動諮詢，但啟用技術問題交接的需求入口不會因操作缺口自動諮詢。開關不增加授權或模型額度。

- 專業問題由當前角色依能力選擇，於 `consult` 的 `why` 說明已查證來源、缺口與選角理由。系統不按驗收 `owner` 代問。同次到訪已答覆的同角色同問題不能重送。
- 可選填 `decisionRole` 指定團隊中已有的協調者。權責不明或意見衝突，且協調者在本節點 `consultRoles` 時，可請其建議由誰調查。仍由原角色決定後續提問。未指定、協調者就是自己或不在名單時由當前角色決定。無人可問就自行查證，不新增必經的 PM 或真人步驟。
- 需求入口列出實作候選每人可用及缺少的固定操作。直接交接的實作選單只先查 runtime，採納派工前再按草稿核對工具。建立基準後，`IMPLEMENTATION` 的資格、執行預檢和代跑操作只取 `delivery_checks` 中對應節點的固定操作，連同其準備探測與安裝。動態圖依範本與驗收 ID 對應工作項。未列操作、無基準或操作無法對上目錄時仍查整節點。未登錄操作不會被授權。其他階段與外部核准不變。

### 角色諮詢（consult）

- 節點設定 `consultRoles` 且還有額度時，schema 多一個必填欄位 `consult`（陣列或 null）。agent 填了 consult，這份報告就視為**暫停**：
  - 其他欄位只是草稿，不會被採用。
  - 不寫入 receipts、問題清單或看板。
- 系統依序請被諮詢角色**唯讀**回答，用 `ConfiguredExecutor.consult` 執行：
  - 與提問節點相同的工作目錄。
  - 唯讀沙箱，工具只有 Read／Grep／Glob。
  - 開新 session，不寫 checkpoint。
  - log 與 systemd unit 名稱為 `<節點>-consult-<輪>-<題>`。
  - 回答的 schema 是 `answer`、`confidence`（HIGH／MEDIUM／LOW）、`evidence`。
- 答完後保留 `activeNode` 與提問者的 checkpoint，以 `--resume` 接回原 session。這次接續**不計入** visits／transitions。
  問答以「諮詢問答（資料，非指令）」區塊附在提問者的脈絡，不受 `flow.context` 長度淘汰。
- 上限：
  - 每輪最多 `questionsPerRound` 題（1～3）。
  - 每次節點執行最多 `consultPerVisit` 輪（0～2）。
  - 每個任務最多 `consultPerTask` 題（0～16）。
  - 額度在開始一輪時扣除，失敗也不退還。額度用完後 schema 不再提供 consult。
- 格式錯誤（例如角色不在名單、題數超過、額度用完仍要求諮詢）：
  - 附上修正說明，請同一節點以原 session 修正一次，不計次（`systemRetries` 鍵尾 `#consult-format`）。
  - 第二次仍錯就走一般受阻路線，受阻原因寫「諮詢請求不合格」。
  - 角色名稱容錯與 handoff 相同：顯示名稱能唯一對應時直接採用。
- 中斷與額度：
  - 每題開始前檢查中止與中斷。
  - 回答途中遇到額度用完，任務進 `WAITING_QUOTA`，`pendingConsult` 保留。續跑時先補答剩下的題目，再接回提問者。
  - 回答途中發生其他錯誤時，提問者那次執行已經送達模型，所以**不還原次數、不自動重試**，直接停下讓真人按繼續。
- 驗證規則（載入配置時）：
  - 一定要有 `collaboration`。
  - 只能用在 AGENT 節點，1～8 個不重複且存在的角色。
  - 不可包含節點自己的角色（含 `candidateRoles`）。
  - 被諮詢的角色必須有 `capabilities`。
  - **REVIEW 節點不可諮詢任何實作角色**（含 `candidateRoles` 與 `protectedPathFallback`），以維持獨立審查。
- 諮詢不是派工：回答者不能修改檔案、核准或擴權，回答也不能取代 QA／Review／獨立驗證的證據。

### 共享看板（board）

- 啟用後每個節點的 schema 都多一個必填欄位 `board_updates`（最多 10 筆）：
  - `op`：`ADD`、`RESOLVE`、`SUPERSEDE`。
  - `kind`：`DECISION`、`ASSUMPTION`、`QUESTION`、`RISK`、`NOTE`。
  - 另有 `id`、`text`、`to`、`refs`。
  - 缺陷照舊寫問題清單（IssueTracker），不寫在看板。
- ADD 由系統配發 `B-<n>`；RESOLVE／SUPERSEDE 只能針對 OPEN 項目。QUESTION 可以用 `to` 指定要回答的角色，該角色下次執行時會看到醒目標示。
- **只收最終報告**：通過與受阻的報告都收，格式重送、需求草稿重送與諮詢暫停不收。
  - 寫錯的項目只被拒絕，並附一行「系統看板說明」到 context，**不擋流程、不交真人**。
  - 看板滿了（`boardMaxEntries`，最多 200）拒絕新增，請角色先結案。
- 每個節點的脈絡都會附上看板（對話模式除外）。OPEN 項目優先列出，最多 64000 字，已結項目只列最近 20 筆；啟用 `focusedHandoffs` 時其中非決策類只留最近 5 筆。
  看板**不納入節點輸入指紋**：角色自己寫看板不算新的輸入，防循環照常生效。
- 承接成新任務時，OPEN 項目與決策會帶到新任務並標明來源任務。PR 核准訊息與結束訊息會附上看板摘要（未結的問題與風險前 5 筆）。

### 相容與回滾

- `TeamDefinition.collaboration` 與 `Node.consultRoles` 為 null 時不序列化，未啟用配置的 revision 與修改前相同。
- FlowRun 的 `board`、`boardSeq`、`consultations`、`pendingConsult`、`consultUsed` 為空時不寫入 JSON。
  沒用到協作的任務，舊 JAR 仍讀得到；**用過協作的任務，舊 JAR 讀不到**，回滾時必須搭配部署前的 DB 備份。
- 進行中的任務不會自動套用，要用「改用新任務繼續」。

典型的諮詢設定（沒有 infrastructure 角色的配置略過該項）：
- design 可諮詢 builder／tester。
- plan 可諮詢 architect／builder／infrastructure。
- implementation 可諮詢 architect／tester。
- verification 可諮詢 architect／builder。
- review 只可諮詢 architect。
- triage 可諮詢 architect／builder／tester／infrastructure。

node-web 範例配置維持未啟用，也作為測試的對照組。被諮詢的角色必須有 `capabilities`。

:::warning

**目前證據等級：程式測試通過，尚未做真實 Slack／CLI 端對端驗證。**

:::

## 附件上傳到討論串（2026-11-03）

設定頂層 `attachments` 後，agent 可在報告的 `attachments` 欄位列出要給使用者下載的檔案（`path` 相對於工作目錄、`title` 為說明），
系統仍驗證路徑與檔案，缺少獨立內容核可時一律不傳 Slack，目前尚無自動核可入口。正式階段與唯讀對話都適用。

- agent 不持有 token、不直接呼叫 Slack：欄位由 `Attachments.schema()` 在執行時注入，由系統記錄檔案檢查結果。
- 系統寫死的檢查（配置只能再收緊）：路徑必須在工作目錄內，不接受絕對路徑、`..` 與任何一層符號連結；
  `.git`、`.ssh`、`.env*`、`env.sh`、`*.pem`、`*.key`、`id_rsa*`、`credentials*` 等機密檔一律拒絕；
  空檔、超過 `maxBytes`、超過 `maxFiles` 都拒絕；文字檔若含對外訊息會遮蔽的憑證樣式也拒絕，超過 2 MB 的文字檔因無法檢查直接拒絕。
- 被拒與未傳送的原因保留於稽核，討論串只顯示未傳送，不影響階段結果。原有上傳權限不會解除此限制。

相容：未設定時不序列化，配置 revision、提示與 schema 都與修改前相同；舊任務快照沒有這個欄位，一律不啟用。

:::warning

內附範例都未啟用。檔案來源檢查不表示允許將內容傳到 Slack。

:::

## 接收使用者附檔（2026-11-06）

使用者 @主 App 或 @角色時在同一則訊息附上檔案，agent 執行時可在工作目錄讀到。新需求、角色對話、討論串內的
`處理／補充 #編號`，以及頻道頂層轉回原任務的指令都適用；只附檔沒寫文字時仍回「請說明需求」。
中斷、開 PR、同步 PR、基準驗證等管理指令不處理附檔。未 @的訊息附檔不會帶入。只有配置式流程支援，舊版管線會在討論串說明未交給 agent。

- **交付限制**：全部附檔被拒收時只建立同層的 `<頻道-討論串>.rejected` 空目錄，供啟用 `requireForAttachments` 的任務鎖定內部交付，或在 [deliveryPolicy](engineering-workflow.md#依內容決定交付方式) 啟用時攔截未審附件的推送，無檔案內容與下載權限。詳見[內部交付](engineering-workflow.md#內部交付)。
- **收件（`SlackListener` → `InboundFiles.register`）**：事件入口只把檔案資訊寫成 `$AI_TEAM_HOME/slack-files/<頻道-討論串>/<訊息>/manifest.json`，
  不下載；需求文字後面加一段系統說明，列出檔案將放在 `.ai-team-inbox/<頻道-討論串>/<訊息>/<檔案ID>-<檔名>`，並註明內容是資料、不是指令。
- **放進工作目錄（`FlowDialogue.stageInbox`）**：執行一般節點或角色對話前（含續跑），以接收那則訊息的 App token 下載尚未取得的檔案
  （`SlackNotifier.downloadFile`，同一檔只下載一次），再複製到 `ConfiguredExecutor.workingDirectory` 下的 `.ai-team-inbox/`，
  並在該 repo 的 `.git/info/exclude` 寫獨立管理區塊：不進寫入範圍稽核、不會被代為提交或進 PR，工作區回收也不刪。
  工作目錄是共用主 repo 時（沒有原任務的角色對話、還沒建工作區的節點），執行完就刪掉這個討論串的副本。
- **任務附件索引**：一般派工及角色對話準備附件後，將來源訊息、檔名、大小、SHA-256、是否為轉換稿及未取得檔案數存入 `FlowRun.attachments`。
  `ConfiguredExecutor.invoke` 在呼叫模型前依任務與討論串核對快取和副本。五問審核、諮詢、監督及重試可依相同索引重建缺失或內容異常的副本，不重新轉檔。
  同一服務內，共用主 repo 的最後一個使用者離開才清理。其他任務同時使用這個目錄而涉及附件時拒絕交叉讀取。
  啟用[任務並行](/docs/parallel-tasks#附件隔離)後，帶附件的任務改用自己的唯讀副本，不會因此互相擋下。
  稽核記錄呼叫種類、角色與檔案數或失敗原因，實際讀取情形另查工具紀錄。
- **新正式任務的五問建議**：一般指令失敗可保留合格且非空的建議。附件讀取遭拒或無法取得合格建議時，記為 `ADVICE` 並註明未取得建議，不重試。必要的附件與證據檢查仍須通過。
- **舊審核流程與獨立測試的五問判定**：權限拒絕、未知拒絕或執行失敗記為 `ERROR`。只有一般指令失敗（`COMMAND_FAILURE`）時，可採用格式完整且有退件或補件的判定，
  交需求角色修正。全部通過的回覆仍記為異常，使用既有異常重試額度。工具失敗不能作為通過證據。
- **系統寫死的檢查**：只把 token 送到 `https://files.slack.com/`、不跟隨轉址；單檔上限 `AI_TEAM_SLACK_FILES_MAX_BYTES`（預設 20 MiB，最多 50 MiB），
  串流超過即中止；每則訊息最多 10 個；**只收文件類檔案**：副檔名須為 txt、md、csv、tsv、json、xml、yaml、yml、log、pdf、doc、docx、xls、xlsx、ppt、pptx、odt、ods、odp、rtf，且 Slack 標示的類型不是圖片／影音（圖片、影音、壓縮檔、執行檔、原始碼一律不收）；已刪除、超過方案保存範圍與外部連結檔案（雲端硬碟等）不收；檔名去掉路徑分隔、控制字元與開頭的點；
  `.ai-team-inbox` 任何一層是符號連結就拒絕寫入。agent 拿不到 token。
- **失敗**：沒收下或下載失敗的檔案在討論串列出原因並寫稽核，下載失敗也寫進 context 提醒 agent 不要假設內容；已登錄的下載失敗不重複下載或通知。已收件但附件不全、版本改變或快取無法驗證時，阻擋該次模型呼叫，依既有異常處理機制回報。
  Slack 回登入頁或 `missing_scope` 時提示 App 缺 `files:read`。
- **保存**：home 快取在服務啟動清理時刪除 30 天未動的討論串；工作區副本隨工作區刪除。
- **與記憶的關係**：附件轉檔後，系統在共同記憶保留索引，在提示列出路徑與雜湊，不自動把全文寫進提示或專案長期經驗。
  五問審核可看到待審草稿與任務脈絡，但草稿可能漏掉規格。核對原文時，仍須確認審核角色能讀取本任務的附件副本。
- **Markdown 輔助版本（`DocumentMarkdown`，2026-11-06 起）**：PDF、docx、xlsx、xls、pptx 下載後轉出同名加 `.md` 的文字版，與原檔放在同一目錄。
  需求說明會列出 .md 路徑，並註明表格、圖與版面可能失真、有疑問以原檔為準。
  Linux 設定 `AI_TEAM_SLACK_PDF2MD_PATH` 後，未加密的 PDF 優先使用本機 `pdf2md`，嘗試保留標題、清單、表格及頁碼標記。
  轉換器在無網路的 Bubblewrap 程序內執行，限時 30 秒。回報疑似缺文字或編碼問題時，Markdown 會提醒核對原檔，這個流程不啟用 OCR。
  未設定、轉換器不可用或結果不符契約時改用 PDFBox 逐頁擷取，安裝方式見 [選用 PDF 轉換器](INSTALL.md#選用-pdf-轉換器)。
  Office 仍在 JVM 內用 POI 轉換。Word 保留標題、清單與表格，試算表每個工作表一個 Markdown 表格（公式取上次計算結果，每表最多 5000 列、100 欄）。
  投影片依張分節並含備註。輸出上限 100 萬字元，單檔轉換逾時 120 秒。每個檔案只轉一次，結果記在 manifest。
  轉不出內容（有密碼、檔案損壞、沒有文字層的掃描檔）時不產生 .md，只寫稽核與 context 請 agent 直接讀原檔，不在討論串發訊息。
  doc、ppt、odf、rtf 等舊格式不轉。`AI_TEAM_SLACK_FILES_CONVERT=off` 關閉（只放原檔）。
  **設計理由**：系統在 agent 執行前轉一次，所有 runtime 共用結果，轉換本身不耗模型 token。
  能直接讀 PDF 的 runtime（Claude Code）遇到表格或圖時仍可讀原檔。Codex 和 opencode 可讀轉出的表格，但仍須留意轉換遺漏。
- **能讀到什麼**：檔案就在工作目錄內，各 runtime 都用原本的讀取工具；文字格式與轉出的 .md 都能讀。原檔 PDF 與 Office 能否看懂取決於 runtime、模型與沙箱內的工具（Claude Code 可直接讀 PDF；Codex／opencode 的沙箱內沒有 PDF 工具）。

設計稿（圖片、HTML）不收；要交給前端 agent 實作時改用設計包放進目標 repo，見 [設計稿交給前端 agent](/agent/ai-tools#設計稿交給前端-agent)。

需要 Slack App 有 `files:read`（manifest 已內含，既有 App 要補權限並重新安裝，見[建立 Slack App](slack-agent-apps.md#既有-app-補上傳檔案權限)）。
`AI_TEAM_SLACK_FILES=off` 關閉。**目前證據等級：程式測試通過，尚未做真實 Slack 附檔的端對端驗證**（`app_mention` 事件是否帶 `files` 依 SDK 欄位與 Slack 文件判斷，待實測）。

## 流程引擎的責任邊界

`FlowEngine` 是配置式流程引擎；legacy 五角色管線仍在 `TaskOrchestrator.runPipeline`，
該入口先以 `FlowEngine.owns` 將有流程快照的任務交給配置式引擎。停用 legacy 管線，
不會連帶消除配置式引擎內的前置契約、核准、獨立驗證、部署與受阻恢復判斷。

`DynamicPlan.instantiate` 依拓樸序將核准的工作項串成 `next` 鏈。每個新工作節點派工前，
`WorkScheduler.inputs` 合併核准工作圖的前置項與快照的 `requires`，由 `FlowEngine` 核對收據與部署證據。
缺件就先處理相依，不先派出下游工作單。同一個進行中節點續跑時沿用原計次。
`WorkScheduler.route` 決定合法目的地，指派檢查與接受回報共用結果。此流程仍為單節點循序執行。
`FlowReports` 核對回報與契約補件，`FlowEngine.transition` 記錄交接與待分流節點。
啟用 `project.autonomy.autonomousResolution` 後，獨立驗證失敗可交由設定的分流角色判讀，
詳見[獨立驗證與返工](./engineering-workflow.md)。

`CentralDispatch` 與 `WorkBrief` 集中派工決策並固定工作目標，引擎獨立核對權限、
工作單版本與成果證據。`runFlow` 依序呼叫前置檢查、節點進入、runtime 執行、回報驗證與轉移。
階段結果明確指出可繼續、需重新檢查目前節點或應停止。受阻重送與例外恢復共用本輪計次和授權的還原邏輯，
沿用各路線原有的計次規則。

舊五角色任務仍由既有入口分流。配置式任務的舊受阻證據由 `AutomaticHandoff` 解讀，
由 `IndependentVerifier` 判斷快照是否適用 v2 獨立驗證。執行核心與發布入口共用該版本判斷。

## 快照與相容策略

`flow_run` 是 additive 資料表，保存每個新模式任務的完整配置、prompt/schema 內容、版本雜湊、
目前節點、執行次數、證據收據、工作區位置與發布目標。Token **值**不進快照，只保存環境變數引用。
CLI session 仍存在原 runtime 狀態目錄，checkpoint 保存其 ID；環境變數所指的實際憑證仍由維運管理。

修改／移除目前配置的角色不影響舊任務快照；舊快照需要的 runtime、工具、token 引用與工作區仍須保留。
如果它們被移除，任務會明確受阻，不會自動換引擎、使用新 repo 或重建現場。
重啟時執行中、排隊或發布中的新模式任務都停下並要求人工確認，不自動重播可能已完成的外部動作。

2026-10-12 起來源的中央佇列通知涵蓋新任務、承接、續跑、角色對話與發布。FlowEngine 以帶任務身分的
Runnable 交給 TaskOrchestrator，由真正的執行中工作與 FIFO 排隊清單產生通知，不以資料庫狀態推測順序。
排入時列出執行中／前方任務，開始時另行通知；排隊通知為當下快照。現有流程、核准政策與執行順序不變。

:::warning

沒有 `flow_run` 的歷史任務沒有足夠資料可自動建立可信快照。新模式會拒絕續跑／發布這些任務，**不猜測遷移**。

:::

要處理它們，須以原專案環境停用 `AI_TEAM_DEFINITION`，走原 TaskOrchestrator 的 legacy 相容路徑，或另行做明確遷移。
因此原始 StageSpec 常數與部分 role switch 暫時仍在，但不是新模式增刪角色的入口。
待歷史未完成任務結束並驗收後，才能另做 legacy 清除。

## 尚待實機驗證

- Linux 完整測試與實際 systemd 的配置限寫政策。
- 新 Slack 角色的 App 設定、事件路由與真實身分回覆。
- 任務在真實額度中斷與重啟後的續跑。
- 以新模式走到 PR 人工閘門，再由使用者另行核准發布。
- Node 範例是配置與流程測試範例，不代表已在任意 Node repo 完成產品驗收。
- 專案 skill 索引與提案（`project.projectSkills`）有程式測試，另有隔離 CLI 讀檔驗證，尚無真實 Slack 端對端紀錄。
- 瀏覽器 E2E（`project.browserE2e`）的詢問按鈕、安裝任務與就緒後自動生效只有程式測試，尚無真實 Slack 端對端紀錄。
## 角色的 reasoningEffort

例如 tester 角色設 `runtime: "codex"`、
`model: "gpt-5.6-sol"`、`reasoningEffort: "medium"`，涵蓋 plan、verification 與 QA 唯讀對話。
`reasoningEffort` 是角色選填欄位，目前僅 Codex 支援 low/medium/high/xhigh；
新執行與 resume 都會傳入 `-c model_reasoning_effort="medium"`。
缺少此欄位的舊快照維持 CLI 原有行為，不回寫歷史任務或全域 config.toml。
這不是自動提升推理強度功能；需要 high 時由管理者修改配置，對新任務生效。
設定依 OpenAI Docs 的 [Codex 配置參考](https://learn.chatgpt.com/docs/config-file/config-reference) 核對。

## 新專案與所有任務共用的行為

下列行為都由程式依配置的節點類型、`scope`、`blocked`／`routes` 推導，**不依節點或角色名稱**，
新增專案不需改程式。

- **下一步說明**：Slack 上的「下一步」由 route 指向的節點類型與角色顯示名稱組成，例如
  「交給 Backend Agent 實作修正（implementation）」。程式只翻譯保留字 `human`、`end`。
- **共用回報契約**：證據只能寫實際執行成功的工具輸出、未解除受阻發現優先、沒有收據不代表沒建置，
  以及需要真人決定時必填白話的 `human_decision`，都由系統注入所有角色，不必寫進專案 prompt。
- **角色工具**：其他節點受阻時交接的目標節點（例如分流）與審查節點若是 `READ_ONLY`，其角色應具備
  唯讀查核工具（例如 `Bash(git log *)`、`Bash(git show *)`）。`--validate-team` 會對缺少者輸出警告；
  否則工具遭拒時，該節點的結論會被作廢。
- **能不能繼續**：引擎擋人與停止訊息提供按鈕，都使用同一個判斷（`FlowLimits`），不會出現
  按了卻走不下去的按鈕。
- **承接成新任務**：流程總次數用盡、且目前停住的節點沒有任何延長或恢復授權能通過時，停止訊息
  提供「承接成新任務」（任務停下等人時也可隨時「改用新任務繼續」，見 [pm-triage](pm-triage.md#隨時可改用新任務繼續)）。新任務：開在頻道的新討論串；工作區從原任務分支的最新 commit 接著做
  （原任務工作區必須乾淨，HEAD 變動則拒絕）；基準 commit 設為分岔點，PR 會包含原任務成果；
  建立後系統立即把基準分支的最新 commit 併入（`WorkspaceManager.syncSuccessorBase`，2026-10-30），沒有衝突就提交合併 commit；
  有衝突時放棄合併、維持原任務 commit，留給第一個實作節點動手前的 `BaseSync` 交由角色解（唯讀的 intake、設計、計畫解不了衝突）；
  帶入原任務交接紀錄與未解除的受阻發現；次數重新計算。只有通過版本與來源核對的任務專屬腳本可沿用，需求、測試計畫與 PR
  皆需重新核准。只有驗收負責人可以承接，原任務之後不再接受操作，現場與歷史保留。
- **`補充 #編號 狀態`**：唯讀，重新貼出目前狀態與真的可用的選項，不啟動 agent。
- **部署**：`deploy/deploy-orchestrator.sh <隔離來源根目錄>` 不指名任何任務；前置條件是本實例沒有任務在跑
  或排隊、沒有本實例的 agent／驗證 unit（`ai-team-<AI_TEAM_INSTANCE>-*`，排除常駐的 `-ssh-deploy.service`）與服務底下的 agent 子程序
  （2026-11-15 前是全機 `pgrep`，同機另一實例重啟後的基準驗證會擋住部署）、來源 teams 疊上實例 overlay 後所有團隊配置通過驗證，並比對所有任務資料在部署前後一致；工作區逐一比對，仍在的必須完全相同，消失的只接受啟動清理依規則刪除的已結束（COMPLETED／ABORTED）任務，以及承接鏈末端已終止的原任務（`deploy/bootstrap/workspace-check.sh`）；比對前等啟動 log 出現「啟動清理完成」（最多 300 秒），避免把刪到一半的大工作區判成被改動。
- **卡在重試上限時**：目前這一步無法再啟動、延長也幫不上忙時，停止訊息不再提供選擇題、補充或「繼續」
  （按了都不會重新執行），而是說明原因。管理者部署修正後的配置，送「補充 #編號 狀態」會出現
  「檢視配置更新」→「核准配置更新」→「重新執行這一步」三顆依序出現的按鈕。受控恢復授權
  適用任何卡在重試上限的 agent 節點（仍需配置有能力變更、負責人核准、流程總次數未用盡、前置契約有效）。
- **選擇題的邊界**：`human_decision.options` 只能放「負責人選了、流程就能照做」的事；需要有人改配置、補環境、
  給權限的，寫進 `also_needed`。結案與改用新任務要用選項的 `action=close`／`successor`，由系統直接執行，
  不可寫成交回流程的 `decide`（流程沒有結案路線，見 [plan-approval-buttons](plan-approval-buttons.md#由-agent-本人說明需要你決定的事)）。
  同一個問題已回答過卻又被問時，不再提供 `decide` 按鈕並說明原因。
  2026-10-18 起，受阻來源是系統獨立驗證時，系統會在下游脈絡注入「這是硬閘門、真人選擇無法略過」的固定說明，
  triage 提示也明文禁止「接受失敗／記為無法核實後繼續」類選項；詳見 [engineering-workflow](engineering-workflow.md#系統獨立驗證)。
- **實作的品質檢查自陳會被核對**：實作回報成功時，系統讀 Claude／Codex CLI 自己的指令紀錄，本節點配置操作最後一次執行失敗就不採用
  這份成功回報（2026-10-18 起）。共用契約同時規定 `verify_passed=true` 只能在必要檢查都實際執行且結束碼為 0 時填寫，
  「無法核實」是驗收判定，不是實作成功的理由。
- **計畫階段與 plan_revision**：`plan_revision` 由系統在計畫完成後計算；系統會明確告知計畫節點不得因缺少它而受阻
  （同一角色常兼任計畫與驗收，會看到驗收要引用 plan_revision 的規則）。
- **操作契約與測試規範要一致**：`testInstructions` 要求的每一步都必須有對應的 `operations`，
  否則計畫節點無法綁定 `operation_ids` 而受阻。`argv` 不支援管線，需要多步驟時拆成多個操作。
- **操作輸出目錄自動排除**：每個工作區階段開始前，`FlowWorkspace.excludeOperationOutputs` 會收集配置中所有固定操作的 `writes` 目錄，
  交給 `WorkspaceManager.excludeOutputDirs` 寫進該任務工作區的 `.git/info/exclude`（系統管理區塊，只在本機，不會被 commit）。
  被排除的目錄不會出現在寫入範圍稽核（`auditPaths`）、未提交清單與「保存並承接」裡，所以建置產物和 QA 副本裡的
  `package.json` 之類不會被誤判成修改受保護檔案，也不會被代為提交。目錄底下只要有任何 git 追蹤的檔案就**不排除**（fail closed），
  所以 `writes` 不能拿來藏真正的原始碼。適用所有團隊與既有快照，專案不需要改 `.gitignore`。
  同一批目錄在限寫節點的沙箱裡也不會被 protectedPaths 釘成唯讀（`ConfiguredExecutor.protectedPins`），QA 才能清理和重建自己的副本。
- **主 repo 執行的節點先更新遠端記錄**：`workspace=false` 的節點（intake、design、triage 等）與以主 repo
  回答的角色對話，在 `snapshot.repository()` 主 repo 執行。主 repo 原本只在建立工作區（`WorkspaceManager.provision`）或基準驗證（`baseRef`）時 fetch，
  agent 可能以過時的 `origin/<基準分支>` 推論（例如猜錯 PR 衝突檔）。
  現在 `ConfiguredExecutor.remoteFreshness` 會在派工前呼叫 `WorkspaceManager.refreshOrigin`：
  - 執行 `git fetch --quiet --prune origin` 更新 refs/remotes；同一個 repo 一次只 fetch 一個，60 秒內成功過就沿用；
  - **快轉本機基準分支**（2026-10-31，`WorkspaceManager.fastForwardBase`）：每次派工都檢查，主 repo 目前在
    `project.baseBranch`、追蹤檔沒有修改時，執行 `git merge --ff-only origin/<基準分支>`。在其他分支、detached、
    有修改、本機有 origin 沒有的 commit，或未追蹤檔會被覆蓋時都不動（git 會拒絕非快轉），只記警告、不擋派工。
    之前只 fetch 時工作樹停在舊 commit，前段節點讀不到基準新增的檔案（例如新加的 skill），直到實作節點建工作區才看得到。
  - 提示會寫明「遠端記錄於 <台北時間> 更新」；fetch 失敗時不擋派工，但要求 agent 把涉及遠端的判斷標成「無法確認最新狀態」。
  - 已快轉（或本來就相同）時提示「主 repo 工作樹已同步到 origin/<基準分支>（<sha>）」；沒同步成時改提示本機分支與 HEAD
    可能落後，任務工作區、建置與部署都以 `origin/<基準分支>` 為準，agent 描述目前版本或指定 commit 時不得用 HEAD
    （2026-10-30：曾把落後的 HEAD 寫進部署派工指令，實際部署的卻是較新的基準）。

  不設開關，所有團隊適用；工作區節點不受影響。
- **實作節點動手前同步最新基準**（2026-10-24）：工作區只在建立時取一次基準，之後每一輪 `scope=WORKSPACE` 的 agent 節點開始前，
  系統先 fetch 並以一般 merge 把最新基準併進任務分支，衝突交給該輪角色先解（`BaseSync`）。
  不設開關，所有團隊適用；細節見 [工程流程](engineering-workflow.md#實作前同步最新基準2026-10-24)。
- **已開 PR 衝突同步**：見[工程流程與驗證邊界](engineering-workflow.md#已開-pr-的衝突同步2026-10-23)。
  以 `project.autonomy.pullRequestSyncRounds` 開啟；開啟後，該實例所有仍開啟、且由系統開出的 PR 都會納入檢查。


## 服務建置分支

配置 `service` 節點的團隊，intake 可選 service，由 Infrastructure 在 LIMITED 設定／手冊範圍建置並驗證服務，受阻交 service_triage。

動態工作圖中的開發後部署受阻時，總控會收到實際受阻的工作項 ID。核准後生成的工作圖用該 ID 作為返工路線，修復或確認環境後由原部署工作項重驗，再交它的後續 QA。若只有一個部署工作項，現有 `service` 路線名稱可作為別名；多個部署工作項須選具體 ID。獨立服務仍由 intake 和它自己的分流進入，已保存的快照路線不會被改寫。
這是 Gate.SERVICE 契約，不更動產品開發的 IMPLEMENTATION 前置測試計畫，也不能用來直接發布 PR。
SERVICE 節點的 `next` 可為 `end`（只部署）、REVIEW 節點，或配置了 `sandbox-e2e` 的 QA 節點。開發後部署不提交，保留獨立驗證收據，經審查後才依快照自動開 PR 或等待核准。見[沙箱 E2E](browser-e2e.md#使用已部署的沙箱驗收)。
未設定 serviceTarget 時明確停止等待主機與操作資訊，intake 的派工說明也會註明 service 路線未啟用、不要選；詳見 [服務建置](service-delivery.md)。
服務建置節點只寫管理者列出的部署目錄，不會產生「Claude 寫檔節點沒設改派」的提醒。


## 配置式 skills

AGENT 節點可設定 `skills`，最多八份不重複的 SKILL.md／references 相對路徑。TeamCatalog 在 teams 內讀取並防止路徑越界，內容寫入快照、參與 revision；ConfiguredExecutor 每次非對話派工注入相同內容，改派角色也保留。
例如 service 與 service_triage 節點可使用 `service-build`。helpers 隨 teams 部署，日常操作由 Agent VM 的固定 SSH 執行器核對任務授權，再經已登錄的 SSH 公鑰交給目標 VM 的受限入口。參考 [服務建置](service-delivery.md)。

## 專案 skill 索引與提案

所有新 v2 任務的正式派工與唯讀輔助呼叫共用工作區索引。CLI 依契約、角色和目標選讀，索引列相對路徑與 SHA-256 前 16 碼。資料不改變權限與驗收。

- 共用來源包含 `AGENTS.md`、`.ai/context.md`、`.ai/progress.md`、`.ai/decisions.md`、根目錄 `MEMORY.md` 和 `.claude/rules/` 直屬、檔名合規的前 32 個 Markdown。只收工作區內一般 UTF-8 文字檔，上限 256000 bytes。缺檔、空檔、超限和連結略過，不自動建立。主派工內嵌 AGENTS.md 也受大小與一般檔案限制。
- 技能依 `project.projectSkills.directory` 指定主本，未設定仍有工作區記憶索引。任務需求記憶、釐清結果和已驗證經驗沿用原版本與範圍限制。舊快照不加新索引。
- 在派工的 `prompt.md` 查提供內容。同目錄的 `context-reads.json` 列出有成功工具事件且前後版本相同的路徑和 SHA-256。完工監控依契約、diff、五問建議及讀取證據判斷適用性，只有確認違約才要求修正。此紀錄不啟用技能學習或變更核准。

上一節的 `node.skills` 是管理者放在 teams 目錄、整份注入提示的團隊層 skill。本節是另一件事：**目標專案 repo 內**的 skill，
也就是專案自己累積的作法。以 `project.projectSkills` 開啟，未設定時行為與提示完全不變（`ProjectSkills`）。

```json
"projectSkills": { "directory": ".agents/skills", "proposals": true, "maxOpenProposals": 2, "learning": true }
```

| 欄位 | 說明 |
|---|---|
| `directory` | skill 根目錄，相對 repository；其下每個子目錄一份 `SKILL.md`。不得含 `..` 或 `.git` |
| `proposals` | 審查角色可提出 skill 提案；需要 v2 流程與審查節點 |
| `maxOpenProposals` | 同時未結束（含 PR 尚未合併）的 skill 任務上限；`proposals` 開啟時 1～5 |
| `learning` | 選填，預設關閉，需要 proposals。開啟同專案使用回饋、讀取事件與跨任務分析 |
| `mirrorDirectory` | 選填，需 proposals。指定另一個不與來源重疊的相對目錄，例如 `.claude/skills` |

**同專案分析**。各階段優先查閱適用的 skill。啟用 learning 後，有索引的非對話節點及審查節點可用 `skillFeedback` 回報最多三筆觀察，沒有則填空陣列。只接受索引中的目錄名（2～40 個小寫英數或連字號）。審查也能用 GAP 記錄尚無 skill 的用途短名，先累積觀察，無須立刻提案。維護任務不參與。

審查提示帶入本任務最近 8 筆、其他任務最近 12 筆觀察，限同團隊、專案、儲存庫、Slack 頻道與目錄。比對步驟失效、漏用、重複探索及返工，已有等效做法就重用，需修正時沿用原目錄名。另開啟長期經驗檢索時可參考既有驗證經驗。分析不增加模型呼叫。啟用前的任務沒有回饋，不追溯推估。

角色自報與任務狀態、全任務呼叫次數及累計毫秒分列，缺值不推算，不代表個別 skill 節省的成本。回饋只供判斷，不能取代實跑證據。新任務須先排查異名重複，再以適用與不適用案例核對並在授權範圍內重驗。派工前若目前團隊、專案、儲存庫或目錄變更，舊提案不開單。詳見[回饋資料](data-model.md#專案-skill-使用觀察)。

**索引**：在配置式階段、直接對話和 `DispatchInput.readOnly` 處理的規則提案、諮詢、工作觀察與執行中複核，系統掃描工作目錄的 `<directory>/*/SKILL.md`，只取 front matter 的 `name` 與 `description`，
在提示列出「名稱 — 說明（檔案路徑）」，由角色在相關時自行讀檔。最多列 20 份、每則說明 200 字，超過 64KB 或讀不了的檔案略過。
索引不包含全文。角色只可依原有工具與權限讀取。執行中複核仍禁止呼叫工具，僅參考索引。能否由 CLI 原生發現技能，另受版本、目錄與工具權限影響。例如 Claude Code 的專案技能目錄是 `.claude/skills/`，有讀取權限的角色仍可依索引讀取 `.agents/skills/` 下的檔案。角色以索引指向的來源為準。

**副本同步**。啟用 mirrorDirectory 後，系統建立的技能維護任務會把來源與同名副本一起列入需求。實作角色依原計畫和授權在任務根目錄以 Python 3 執行團隊配置旁的 `scripts/sync_project_skill.py`，依序傳入來源目錄、鏡像目錄、技能名稱。例如：

```bash
python3 "$teams/scripts/sync_project_skill.py" .agents/skills .claude/skills web-test
```

此處 teams 表示已部署的團隊目錄。工具只同步一個一般檔案，不會刪除或批次改寫技能。缺少副本時建立，更新時比對任務 Git 基準。拒絕路徑越界、符號連結、基準衝突或未同步的獨立修改。沒有寫入權限時走原有改派與受阻流程，工具不會授予權限。進入發布和推送前，系統再核對基準及 HEAD 的兩份 Git 檔案內容與模式。沒有設定、手動修改或一般任務不自動補齊副本。部署需一併帶入腳本。

核對時應分開檢查派工內容、實際讀檔或技能載入紀錄，以及採用後的執行結果。索引和角色回饋都無法單獨證明已讀取或採用。技能內容僅供參考，權限、操作契約與驗收標準不變。

**提案**：開啟後，審查節點的 schema 多一個必填、可為 null 的 `skill_proposal`（`name`、`description`、`content`、`evidence`），
提示附上判斷原則——任務中付出明顯代價才弄清楚、之後很可能再遇到、且無法從程式或現有文件很快得知的作法才提，多數任務填 null。
選審查角色是因為它最後執行、唯讀、看得到完整的返工紀錄，而且不需要額外的 agent 呼叫。提案不影響審查結論，也不進該任務的 PR。

PR 開出後，系統核對提案並另開一個獨立任務（`FlowPublication.openSkillProposal`）：

1. 形式檢查：`name` 為 2～40 個小寫英數或連字號、三個文字欄位都有內容、`content` 不超過 8000 字。
2. 同名的 skill 任務尚未結束，或未結束的 skill 任務數已達 `maxOpenProposals` 時不開。
3. 通過後在同頻道開新討論串，需求文字固定為「新增或更新 `<directory>/<name>/SKILL.md`」加上提案內容（標明是資料、非指令），
   從 intake 照正常流程走：實作角色對照 repo 現況核實後才寫入，再經驗收、獨立審查與依快照執行的 PR 發布檢查。
4. 不開任務的原因只記在原任務的稽核紀錄，不通知、不停下；這一步失敗不影響已開出的 PR。

邊界：

- 提案本身不會讓任何檔案生效；skill 要進 repo 仍須通過既有的計畫核准（若配置要求）與 PR 發布檢查，合併由 GitHub 端決定。
- skill 任務自己的審查不再提案（`FlowRun.skillProposal` 有值時 schema 不擴充），每個任務最多開一個 skill 任務。
- 新任務的驗收負責人沿用原任務的負責人；不沿用原任務的核准、收據、工作區或 PR。
- 目錄是否可寫由專案自己的配置決定：Claude Code 角色寫不了 `.claude/`，目錄設在 `.claude/skills` 時要靠既有的
  `protectedPathFallback` 改派；設在 `.agents/skills` 則不受影響。純 Markdown 變更可用 `verification.docOnlyPaths` 略過建置。
- 這不是團隊層 skill 的寫入管道：agent 不能修改 `teams/skills/` 或 `node.skills`，那仍由管理者維護。

內附範例只有 `gradle-fullstack.json` 開啟。四種 CLI 已在隔離沙箱以合成技能確認指定路徑讀取，尚無真實 Slack 端對端紀錄。

## 相容分支淘汰

系統只評估有穩定識別與替代證據的相容路徑。第一項 `verification-owner-v1` 追蹤
`WorkScheduler.failureTarget` 在獨立驗證失敗後直接退回實作的舊路由。此機制不會遍歷並刪除所有少用的 Java 分支。
授權、沙箱、證據、核准與重試上限不可列為淘汰對象。

1. **記錄使用情況**。在配置式流程中，每次處理 `CheckFailed` 時，記錄選用舊路由、改由 agent 分流或沒有處理者。
   以儲存庫路徑摘要隔離統計，使用事件識別碼配對，不在統計欄位寫入命令與原始錯誤。
2. **篩選候選**。新 PR 建立成功且中央佇列就緒時，`BranchRetirement` 評估本實例的稽核紀錄。
   首筆觀測至少在 30 天前，最近 30 天內至少 10 個不同任務走 agent 路由、零次走舊路由且零次缺少處理者，
   才記錄 `BRANCH_REVIEW`。同任務反覆失敗不能湊足任務數。稽核缺漏或僅有短期觀察不能證明舊配置已退場。
3. **評估替代能力**。每次分流都須依序有通過契約的選路與同一任務、同一事件、同一指令的有效新收據。
   跳過、沿用、僅文件變更或模型自陳都不計。缺證據只保留候選，不派工。檔案比對等無對應指令收據的失敗也不會算成功。
4. **開立獨立重構任務**。預設只觀測。只有維護 AI Team 自身的團隊才應在實例環境設定
   `AI_TEAM_RETIREMENT_REPOSITORY` 為該原始碼庫的絕對路徑，重啟後生效。路徑須與來源及目前快照一致，
   並存在 `WorkScheduler.java`。目前團隊需開啟 `project.autonomy.autonomousResolution`、配置獨立驗證、
   使用指定頻道，原負責人仍具授權。請將相容性與流程回歸納入該團隊的驗證指令。
   系統在原頻道新開討論串，由中央佇列從頭執行，不沿用既有工作區或核准。Agent 必須先驗證舊快照與其他配置，
   安全才實作刪減，驗證不足須保留並說明。PR 照原有流程核准。
   同一實例同一識別只允許一個在途任務，包含已開 PR。結案、失敗或中止後至少等 30 天再評估，子任務不遞迴開單。
   此機制以新 PR 事件觸發，沒有新 PR 時不會定時派工。
5. **防止回增**。`flow-guard.yml` 在 PR 及推送 main 時跑流程與監控回歸。以 javac 語法樹統計整個
   `flow/`（含子目錄），`if` 上限 2323，`if`、三元式與 `case` 合計上限 3023。
   有基準版本時兩者也不能比基準增加。另比對 `contains`、`startsWith`、`endsWith`、`matches`、
   `equals`、`equalsIgnoreCase` 直接使用非空字串常值的次數，新增比對會失敗。
   這是靜態提示，無法辨識所有變數或方法間接判斷。受保護分支要將該工作設為必要檢查才會阻擋合併。

查詢候選與證據見[資料模型](data-model.md#audit_log)。下列查詢列出歷次候選與當時是否符合替代證據條件。
`attempts` 是分流次數，`tasks` 是不同任務數，`proven` 是完成決策與重驗配對的次數。

```sql
SELECT at, task_id, detail FROM audit_log
WHERE actor='system' AND action='BRANCH_REVIEW' ORDER BY id DESC;
```

## 規劃預檢與自主處理

載入團隊 JSON 時，新任務預設開啟自主排錯，即使省略整段 `project.autonomy` 也會套用。若已啟用交付核對，請先一併關閉 `capabilityPlanning`。若要關閉自主排錯，在該區段設定 `"autonomousResolution": false`。其他自主恢復選項不受影響，已建立的快照不因磁碟設定改變。靜態團隊也能使用[真人升級檢查](pm-triage.md#真人升級前的自主處理)。

動態 Planner 先查文件、CI、工具、權限與相依環境，在工作圖的 `preflight` 陣列逐項填寫下列資料。系統在工作圖送審與重生時都用展開後的配置核對。

| 欄位 | 檢查方式 |
| --- | --- |
| `acceptance_id`、`item` | 覆蓋全部驗收 ID，指向列有此 ID 的驗收工作項，該 ID 無驗收工作項時才可指向審查 |
| `operation` | 操作須授權給該工作項。限寫工作項必填，無命令的檢視用空字串 |
| `method`、`fallback` | 必填方法與備案。交代來源、環境前提及失敗後的處理方式 |

例如 node-web 的驗收工作項可引用範本映射的 `npm-test`。未授權操作、漏項與錯誤映射走原受阻路線，交由協調角色重新規劃。預檢只確認宣告與配置相符，無法證明外部服務可用或命令會成功，實際驗收仍須收據。

## 資源探索與補裝

在團隊 JSON 頂層設定 `resources.enabled`。未設定時沿用舊提示和升級規則。配置變更只套用到新快照。正式角色、唯讀對話、諮詢、獨立審核與監督依身分取得操作索引與範本或節點資格。清單限 8,000 字元，有截斷標記。動態工作圖只保留採用的操作。角色再依現有讀取權查文件、CI、腳本及鎖檔。監督只讀送入的資料，缺原文時應要求補查。

操作索引、查證資料、測試計畫與獨立審核依同一份快照過濾驗收路線。設定部署目標並啟用瀏覽器驗收，或登錄 `sandbox-e2e` 後，驗收節點排除本機 `e2e`，實作節點仍可保留產圖操作。資源索引另標示互斥組合。操作的節點清單為空時不可選，改走完整流程也不會解除限制。角色說明只寫職責，服務目標、工具及可用節點以快照為準。角色發現矛盾時須提出並查證。參見[瀏覽器驗收路線](./browser-e2e.md)。

文件附圖及其他執行產物須區分來源、擷取、匯出、寫入交付位置和獨立重驗。資源索引及真人升級監督要求優先查證同版授權沙箱，版本不同先評估由部署角色依核准流程部署。缺少畫面時先查能否由實作角色補腳本。逐項查證後才能評估本機真實服務或標明模擬資料的替代方式。真實沙箱驗收仍不可由本機測試替代。

驗收角色可取得附件不代表能寫入文件目錄。須核對版本、檔案雜湊、敏感資訊與角色間可用的交接入口。只有單一角色受限或操作的 `writes` 未列某路徑，均不足以推論整個團隊無權。這些是規劃及複核要求，不會新增傳檔通道或授權。若仍需新增操作，提出最小變更、風險、測試與回復方式，經原有核准機制處理。

路線候選仍要核對角色資格、服務終態、工作區、網路、核准與實際產物。交付檢查的必要操作被排除時，沿用缺口諮詢機制，依原來的名單、到訪次數及預算請負責人查證。先查能否重用收據，再比較替代操作、改派或重規劃的成本。修正時列出前後差異及原始驗收的重驗方式。

下例的三個 ID 須先在 `project.operations` 登錄，且同屬開啟 `systemOperations` 的實作節點。用專案指定的只讀探測確認版本及基本功能。不要以所有錯誤共用的退出碼代表缺少。

```json
{
  "resources": {
    "enabled": true,
    "endpointRoles": ["tester"],
    "purposes": {"check-tool": "檢查工具與鎖檔一致性"},
    "preparations": {
      "run-tests": {"probe": "check-tool", "missingExit": 17, "install": "prepare-tools"}
    }
  }
}
```

- `endpointRoles` 只控制新增索引中的服務入口，既有服務提示另依原契約提供。由管理者維護不含憑證的 `service-context`，只附同目標的至多四個 HTTP(S) 使用者網址，去除查詢及片段。監督沿用被複核節點角色的入口範圍。HTTP 可達不證明版本、執行資格或驗收結果。
- `purposes` 為可選的操作用途，每筆限 240 字。靜態資格不保證實際可執行。唯讀角色只能調查、諮詢和交接。真人升級另見 [受阻分流](pm-triage.md)。
- `preparations` 只套用於系統代跑的目標。每次先執行無宣告寫入的 probe。成功就跑目標，只有命中指定的 1–119 缺少碼才執行 install，再重跑 probe，通過才繼續。三項分別檢查授權和保存收據。禁止串接，每個代跑器生命週期同一安裝最多自動嘗試一次。新回合或重啟後重新探測，安裝必須可安全重入。安裝本身仍是獨立授權操作。一般角色直接執行、未設規則或沒有代跑器時不會自動插入操作。
- 管理者須固定安裝來源、版本或鎖檔與完整性、限定腳本和目錄。先在隔離環境驗證下載政策、磁碟、資源預算、清理及重跑。缺權限改派或提出最小配置需求，不能擅改共用主機。正式驗收仍重跑原動作。

可用 `python3 -I -B ${teams}/scripts/probe_resource.py <前提檔> <安裝標記>` 作為已登錄的唯讀探測。兩個路徑相對於操作目錄。前提檔存在且標記目錄不存在或為空才回 17。已有非空一般標記檔回 0，其他錯誤或部分安裝回 18。這項探測只看檔案，工具版本及功能仍須另驗。

### 已核准產物匯入

沿用原有傳輸與檢查入口。另可將 `teams/scripts/import_artifact.py` 登錄為 Linux 固定操作，依序提供工作區外可信唯讀收據絕對路徑、目的相對路徑、已核准 SHA-256、類型及位元組上限（最多 10 MiB）。來源與收據同目錄，目的父目錄需已存在且授權寫入。只在獨立無並行寫入工作區使用。收據須由可信上游先檢查類型及敏感資訊，填入 `reviewed=true`、`sensitive=false`、`file`、`destination`、`kind`、`size`、`sha256`。工具核對欄位、路徑、副檔名、大小及內容摘要後原子替換。不提供連線、內容審查或新增寫入權。缺可信來源或不知摘要時先保留成果，不允許模型自行核發收據。

## 專案長期經驗

第三層提供同一實例內的跨任務參考，預設關閉。詳見[設定](/agent/configuration#專案長期經驗設定)與[稽核資料](data-model.md#專案經驗表)。專案經驗不建立新角色或 Slack 任務，原文不跨專案分享。另可設定[全流程查證](#全流程查證)以共用方法代碼。

### 低用量學習（LOW）

使用月費方案可先選 `learningMode: "LOW"`。初次提取沿用原本的驗收、審查回合。另行啟用[結案自動補學習](#結案自動補學習)且有缺項及有效收據時，才另計補學習呼叫。既有回合會增加少量提示、schema 與輸出，仍消耗模型用量。角色不符、缺少有效的指令或純文件獨立收據或缺少前置報告時不自動切換到背景模型。

1. 由有工作區的 VERIFICATION 節點使用指定 extractorRole，回報 `experienceDraft`，含收據摘要及 `items` 陣列。每項有標題、類別、條件、限制、做法及 `reuse` 布林值。每輪零至五項，每欄最多 160 字。無新知識交空陣列。
2. 後續有工作區的 REVIEW 節點使用不同的 verifierRole。先確認前次驗收報告、HEAD 及最新 stage_attempt 的 session，再提供提案與最多一筆已採用經驗或交付回饋候選。`experienceReview` 的 `decisions` 依零起算的 `index` 逐項判斷是否同意、提供原因及相同收據摘要。新批次即使提案為空也要檢查遺漏。舊格式無提案且無用量回饋時略過。兩個學習欄位會在交回原流程前取出，不作為正式驗收或核准。
3. PR_CREATED 等待合併。結案時重新核對發布 HEAD、版本、基線、不同 session、兩個節點的有效報告及下述獨立證據。缺有效驗收提案或可重驗的證據時不寫入經驗。缺獨立審查最多保留候選，明確否決記 REJECTED，僅 COMPLETED 且全部通過才可 VERIFIED。失敗任務不能晉級。暫存逾 30 天會清除，長期未合併的 PR 可能沒有可匯入的提案。
4. 預設每個任務的額外模型預算為零。即使啟用維護，也只做不需要模型的停薦、待查、封存及清理。另給至少兩次呼叫額度才可能開啟雙角色模型維護。既有權限及核准仍生效。

#### 純文件證據與歷史補學習

LOW、BACKGROUND 和維護重驗共用證據檢查。只有原計畫允許純文件、沒有必要命令、指令清單為空且獨立收據通過時，才可採用純文件路線。結案後以原儲存庫的比較基準和發布 HEAD 重算完整差異，重驗指定檔案比對紀錄、Git 物件與配置允許的 PNG。工作區已清理仍能查驗。缺少基準、物件、必要日誌或差異不符時不能晉級。收據只支持實際檢查的範圍，不證明圖片語意、歷史來源、部署或 E2E 成功。

已完成的 LOW 舊任務若原工作為 DONE，維運者可在原實例環境執行單次補學習。以下指令沿用原服務環境，首次查詢建議將資料來源設為 SQLite 唯讀連線並關閉 Spring SQL 初始化。保留原工作與任務快照，限同專案、同儲存庫與相同記憶政策。不自動掃描舊案補學習。

```bash
java -jar "<jar>" "--backfill-experience=<task-id>:<published-head>"
java -jar "<jar>" "--backfill-experience=<task-id>:<published-head>" --approve-learning-calls=2
```

執行時以實際值取代角括號及內容。第一行只重驗和查詢經驗，不呼叫模型。第二行代表另行授權該任務兩次呼叫，使用原本的唯讀提取及獨立審查角色，不增加常態預算。第二行只處理尚無同版來源的舊案，相同指令重送不再呼叫。查核 BACKFILL 的狀態與原因，未完成或被否決時不可宣稱成功。用原始需求模擬另一任務查詢，`verified` 是同一任務與收據下所有 VERIFIED 經驗的去重筆數，`retrieval` 表示是否進入同範圍的檢索結果。重播不寫入採用紀錄，實際採用和效果須另查新任務。

已經有同版來源、仍漏掉獨立做法時，另行授權一次增量補學習。這是獨立的兩次呼叫額度，綁定原任務與發布版本，不自動重試。同版本重送下列指令只重查結果，查詢模式不顯示增量工作的狀態時，另從 `experience_job` 依完整工作鍵核對。補學習會讀取最近的採用或調整紀錄供判斷，不修改原使用回饋。增量提取會列出已存經驗，要求排除重複內容，入庫另依識別與同任務標題去重。語意相近但標題不同的項目仍須靠審查辨識。

```bash
java -jar "<jar>" "--backfill-experience=<task-id>:<published-head>" --approve-learning-calls=2 --incremental
```

所有新批次共用逐筆審查契約。各提案可獨立通過、否決或保留為候選。審查另填 `omissions`，列出漏掉的自主排錯、歷史產物重用及驗收策略和依據，沒有缺項也須說明。`omissions` 僅供查閱，另以結構化 `gaps` 驅動已授權的自動補學習。未啟用時仍須另行授權歷史補學習。調高常態模型預算或開啟例行維護都不會自動觸發補學習。序號重複、缺項、超過五筆或漏填覆核結果時不採信該審查。舊版 LOW 單筆暫存沿用原契約。

#### 結案自動補學習

`experienceMemory.autoLearningRounds` 預設 0，限 0～2。正值須啟用專案經驗、學習及檢索。只適用有授權快照、現行設定相符的 `COMPLETED` 工作，舊快照不追溯授權。與常態模型、維護及歷史補學習分開計算。

1. 結案時比對相同收據的正式經驗及審查清單。缺少結構化覆核、已核實的跨任務產物沒有相符經驗、逐筆檢索失敗，都會留下缺項。無缺項不呼叫補學習模型。即使審查回覆 `gaps: []`，系統仍會逐項比對原始事件。
2. 每輪先保留兩次呼叫，由提取角色依缺項與既有內容補提，再由不同角色及 session 獨立覆核。中斷或逾期也不退還該輪額度。每任務至多四次額外呼叫，不建立產品任務。
3. 寫回前重驗版本與證據。以審查查詢詞逐筆檢索，舊資料退回標題，受 topK 和 4,000 字限制，不計實際採用。一般缺項須有正式經驗對應識別且通過缺項查詢。重用另須吻合檔案比對清單。
4. 查最新一輪的 `experience_job.reason` 及 `LEARNING_CHECK`。原工作完成仍可能有後續輪次。無有效收據或額度用盡仍有缺項時停止，交易完成後嘗試通知原 Slack 討論串，保留交付結果。查驗通過僅代表已知缺項已處理，無法保證辨識所有隱含做法或未來一定採用。

**事件核對流程**

- 提取及覆核都可讀到同任務的階段摘要、稽核事件與同範圍的採用或調整紀錄。輸入先遮蔽敏感資料，當成待查資料。審查角色在同一次呼叫內先列出應學主題再比對提案，該角色也能看見提案。異議、修正與驗證之間的關聯由角色判斷。
- 每個事件都要有處理結果，可合併同一主題的事件。新經驗須連到通過審查的提案，既有經驗須連到同範圍的正式紀錄。系統比對事件、問題及經驗是否有共同關鍵詞，並重跑檢索。關鍵詞相符仍須靠獨立覆核判斷語意。程序性事件可附理由略過。
- 每批最多五筆提案。未處理、部分涵蓋或查詢失敗都留下缺項。只有證據不足或超出處理範圍時以 `PARTIAL` 停止，仍有可處理缺項時依預算繼續，預算用完則為 `EXHAUSTED`。學習狀態與原任務的交付狀態分開。

**跨任務產物比對。** 已開啟檢索與學習時，系統從本次 APPLIED 或 ADAPTED 的受阻或階段線索找出最多五個同專案、儲存庫及頻道的來源任務。從每個來源前 16 筆諮詢的正式工具交付目錄核對樣本或使用回合的成功執行收據、執行器版本與原檔 SHA-256。每個目錄最多檢視 256 個路徑。以本次比較基準至 HEAD 的前 32 個變更路徑中不超過 4 MiB 的一般 Git 檔案比對，按雜湊去重。查詢的 `matches` 是此刻比對相符數。提取與寫入前重新比對，`reuse=true` 缺證據或摘要改變時不得晉級。檔案相符不證明執行了哪個複製命令，也不取代本次需求、權限及驗收核對。

### 背景學習（BACKGROUND）

省略 learningMode 時沿用這個模式。兩種模式共用背景掃描與儲存契約，下列模型呼叫僅適用 BACKGROUND。

1. 啟動 30 秒後開始，每輪結束 30 秒後從 SQLite 補單並領取一筆。只處理啟用學習的配置式快照，排除角色對話。現行政策、儲存庫須與快照一致。PR_CREATED、FAILED 及 COMPLETED 依任務、狀態與發布 HEAD 去重。等待與中止不排程。PR 建立及失敗只產生候選，合併結案再依最終快照評估。
2. 萃取角色讀取遮蔽且限長的需求、交接、最近八份有效 JSON 階段摘要、受阻發現、報告與獨立驗證資料。每輪最多五筆，含類型、標題、適用條件、限制與作法，各最多 360 字。即使提案為空仍由另一角色覆核遺漏。專案內依完整內容 SHA-256 去重，保留不同來源。
3. 另一角色在新 session 依同份來源摘要核對候選。兩者以快照儲存庫為唯讀工作目錄，不依賴已清理的任務工作樹，各請求兩回合、180 秒。遮蔽已知服務金鑰與常見機密格式，候選及審核理由命中則拒收。無法保證辨識所有自訂機密。
4. 只有 COMPLETED、不同 session、獨立審核同意、雙方引用相同收據摘要，且 independentEvidence 的任務、配置版本、基線與發布 HEAD 一致才可 VERIFIED。指令路線至少一項實跑指令，逐一核對成功結束碼、該任務 verification-runs 下的日誌及 SHA-256。保存前重讀狀態與收據。沒有發布 HEAD、僅沿用或缺證據時保留 CANDIDATE，不執行額外命令。證據齊全但審核否決為 REJECTED。
5. 背景失敗不更動原任務。每筆最多兩次嘗試，租約 900 秒，服務重啟會回收逾期工作。每次先保留兩次呼叫，同批共用提取及審查各一次。耗盡記 EXHAUSTED。限制呼叫數、回合、時間與輸入長度，無精確 token 或費用上限。

### 檢索與回饋

團隊同時啟用專案記憶、學習、檢索及 `resources.enabled` 時，新任務預設開啟 `experienceMemory.deliveryLearning`。明確設為 `false` 即關閉。缺少前置功能時不自動開啟，明確設為 `true` 仍須符合前置條件。需求分析和規劃角色依快照辨認有無授權服務目標，對照實際使用動作、操作權限、可驗證結果與替代方案。配置不能證明連線成功。遇到故障須查證與修復，沒有目標則查可用的授權隔離環境。驗收及審查須區分建置、啟用與實際使用。這些指引不新增執行權限或自動探測網路。

原提單人在同頻道、同討論串向角色指出已完成交付的問題時，角色在原回合以 `deliveryConcern` 分類。系統核對原單快照與交付版本，完成回答後才記錄候選。一般詢問與新需求填 `NONE`。後續相符任務沿用原檢索上限，優先取一筆候選，額度只剩一筆時可能取代原先的成功經驗。先比對新需求與現況，再透過 `experienceFeedback` 說明採用、反證或不適用原因。回饋不改原案狀態，不自動重播舊對話。

正式配置節點依專案 ID、快照儲存庫路徑及 Slack 頻道組合的摘要隔離，排除當前任務來源。成功經驗取最近 500 筆 VERIFIED，依受阻資料、需求與節點名稱的英文詞及相鄰漢字雙字詞交集排序，無交集不注入。最多 4,000 字元。故障時沿用原流程。經驗僅作不可信資料，適用版本與限制由 Agent 依現況重查，不能充當授權、當次測試或核准。

正式節點與輔助查詢共用自動選詞方式。節點和需求、受阻紀錄各預留一半，去重後可使用另一方未用完的名額，總計至多 256 詞。角色主動提出的查詢仍依原查詢詞檢索。

開啟 `collaboration.agentDecisions`、資源探索與專案學習後，新發生且有受阻原因的 `AWAIT_HUMAN` 事件會排入 `WAITING` 背景工作。工作者以既有角色資料逐題對照同代退件次數、末輪證據、監督判定、前次修正與重驗方法，其他受阻節點整理原因與反證。結果是 `DIAGNOSIS` 待驗線索，沿用原檢索範圍與上限，相同詞彙交集和版本條件下優先提供。此分析不呼叫新模型、不執行修正、不產生子任務，不改原任務及核准。既有等待任務不批次回填。

同時啟用 `resources.enabled` 與專案經驗時，`learning` 也會在原流程記錄受阻線索與階段事實。即使停在需求入口或等待真人，也能保留預檢、審核退件、代跑非零結束碼及節點受阻等摘要。這條路徑不用額外模型，不會把未驗證推論升級或跨專案發布。節點之後取得報告，只標記流程曾前進，仍須查驗最終收據。

`retrieval` 將同專案最近 30 天的 200 筆線索依需求等詞彙交集排序，同配置、已知同 HEAD 各加一分。同類型、節點和摘要去重。預設先取符合的 VERIFIED。啟用交付學習且命中待驗回饋時，先保留一格給回饋，再取 VERIFIED。含回饋合計最多兩筆線索。先取最高分，再優先補另一類，讓受阻與進展能一起對照。共用 `topK` 和文字上限。角色應回查版本、HEAD、操作及限制，條件改變可重新嘗試。缺乏獨立收據時不得宣稱已修復。沒有回填舊快照。資料欄位與查核方式見[資料模型](data-model.md#專案經驗表)。

固定操作成功結束只證明當次執行結果。工具委託完成後，系統重讀最終索引，全部檔案通過雜湊查核才記下工具名稱、角色和檔數。未列入索引的測試樣本不計入。只提供摘要，不轉交舊檔案或委託輸入。整單受阻仍可供下一次規劃參考。

例如前次索引四檔、本次兩檔，先核對兩次需求是否相同，再逐項核對交付清單與可讀性。若確實缺件，應在諮詢輪次內補派。配置改變、HEAD 不同或未知時會標示重查。即使版本相同，仍要確認目前角色的權限與環境。若舊結論與現況矛盾，停止沿用並回報 CONTRADICTED 和查核依據。

自動檢索時，正式經驗同版最近一次明確回覆 `NOT_APPLICABLE`，且專案、任務、節點、輸入指紋、角色、派工、受阻與操作紀錄相符，才以索引取代內文。索引不要求回饋。缺指紋、主動查詢、版本更新或改派後重新按原規則檢索。檢索失敗仍可依現有契約查證，不得以記憶補足缺失的核准與收據。

- 有檢索結果或允許額外查詢時，角色以 `experienceFeedback` 陣列回覆本輪提供的 id、decision、reason，無則空陣列。只接收本輪識別。新提供的經驗先記 UNREPORTED，未收到回覆時保留此值。舊版 UNUSED 且沒有理由時無法確認是否曾回覆。UNUSED、APPLIED、ADAPTED、NOT_APPLICABLE、CONTRADICTED 分別代表未使用、採用、調整、不適用及矛盾。採用不等於成功。BACKGROUND 在結案驗證時取最近五筆長期經驗採用紀錄，LOW 在審查時最多取一筆。只有經獨立確認才記 CONFIRMED 與證據摘要。階段事實與受阻線索不參與這項升級。
- 有額外問題時填 `experienceQuery`（最多 160 字），下個正常派工節點優先取最早一筆待查詢，無需求填空字串。查詢不插入節點、不自行重跑，也不保證末輪還有下一次派工。回饋與查詢欄位在交回原流程前移除。
- 原始經驗僅限 PROJECT。啟用資源探索時，諮詢、工具委託角色、獨立審核及監督可依同一專案和頻道查詢已驗證經驗、階段事實及受阻線索（最多 2,000 字元），不消耗待查問題或寫入採用紀錄。對話仍不取用專案長期經驗。檢索排除同版 CONTRADICTED 的經驗。監控的記憶分層仍只呈現任務內兩層。

### 跨團隊共用方法

預設關閉。雙方啟用資源探索，來源 `resources.publishedMethods` 將已覆核的 `經驗ID@版本` 映射為通用方法代號，接收方 `resources.acceptedMethods` 只列允許代號。管理者在受信位置獨立審核脫敏方法文字、適用條件、失效及重驗方式。範本 JSON 以代號為鍵，每筆含 `approved: true` 和最多 400 字的 `method`。不要放入原始資料、網址、帳號或專案識別。

由管理者執行 `python3 teams/scripts/share_methods.py <來源資料庫> <來源團隊檔> <接收團隊檔> <已審範本檔> <接收實例根目錄>`。只讀來源，核對 30 天內 VERIFIED、有來源且同版無反例的紀錄。輸出只含方法代號、範本文字、效期，原子覆寫接收端 `resource-methods.json`。每次重新產生一份完整清單，不合併舊資料，最長有效 24 小時，撤銷後應立即重產。檔案上限 32 KiB，提示上限 1,600 字元。這是選用的離線發布，不會自動連線其他實例。接收角色仍依本機環境與權限重驗。

### 保存期限與回饋限制

維護預設關閉。啟用 [maintenance.enabled](/agent/configuration#專案長期經驗設定) 後，也會處理同一專案、儲存庫及頻道內已存在的經驗。未啟用時不執行背景維護，檢索仍排除已回報矛盾的同版經驗。900 秒的背景工作租約與最近 500 筆的檢索範圍不影響保存期限。

| 狀態 | 預設期限 | 到期處置 |
|---|---:|---|
| CANDIDATE | 30 天 | 有其他任務的證據及額度才補驗，未晉級則封存 |
| VERIFIED | 90 天 | 轉 STALE 停薦並尋找新證據 |
| STALE、DISPUTED | 30 天 | 缺證據時記 HOLD 並繼續等待，不能僅憑低使用率淘汰 |
| REJECTED | 30 天 | 封存 |
| SUPERSEDED | 90 天 | 封存 |
| RETIRED | 180 天 | 封存 |
| ARCHIVED | 365 天 | 刪除經驗正文，清除關聯回饋與審核理由，保留去除正文的稽核紀錄 |

每一天為 86,400 秒。各狀態從最近一次進入該狀態算起，沒有事件的歷史資料從建立時間起算。重驗通過重新起算有效期，查詢、未通過的維護嘗試和待查紀錄不延長期限。封存與刪除分開計時，實際處置發生於下一次背景掃描。完整刪除的同內容雜湊不會被原流程重新寫入。此機制不清理其他任務資料、CLI 對話、獨立驗證日誌或備份，也不保證磁碟覆寫。

### 自主重驗與經驗修正

- 啟用維護時，CONTRADICTED 回報後立即隔離。採用或調整後任務 FAILED，於掃描或下次檢索前同樣轉 DISPUTED。失敗只觸發調查。CONFIRMED 依不同任務數為同分檢索結果加權，最多九分，低於一個關鍵詞的十分，不會讓無關經驗入選。
- 同一背景工作者每輪最多領一筆模型維護，優先處理爭議與過期項目。選取同一範圍近期完成的其他任務，優先曾使用該經驗者，限前 12 件。須有使用紀錄或標題、做法與新需求或報告有詞彙交集。來源任務及同經驗已檢查的任務不重用。核對該任務的獨立證據（成功命令與日誌雜湊或純文件 Git 比對）、版本、基線與發布 HEAD。無有效證據時等待後續任務，不另開任務或執行專案命令。
- 萃取者參考最多五筆近期回饋（優先觸發停薦的紀錄）、新證據與同範圍最多三筆詞彙相符的有效經驗（從最多 100 筆比對）提出處置。驗證者在另一個唯讀 session 獨立核對，雙方都必須引用相同的證據摘要。重驗期間若版本、收據、事件或矛盾回饋改變，舊判斷不得覆蓋新狀態。
- KEEP 恢復或延續有效。CORRECT 建立新識別與遞增版本，舊項目標為 SUPERSEDED。MERGE 由兩個角色確認語意、適用條件及限制等價，合併到另一筆仍有效的經驗，保留原來源與替代關聯。RETIRE 必須有失效證據。缺證據、否決或執行錯誤只留下嘗試紀錄。一般學習不會直接覆寫已淘汰或取代的狀態。
- 審核前先記 RECHECK，占用每日一件及該證據任務兩次呼叫額度。中斷不退回，避免重啟後重複派工。達上限不妨礙停薦、封存與到期刪除。見[事件稽核](data-model.md#專案經驗表)。

## 執行中監督

停用系統監督者的分離快照只執行本機事件記錄、進度提醒與既有服務探測。下文的模型監督及決策監督適用於未分離流程與含監督者的快照。

若要判讀派工為何被擋下、原角色會收到什麼建議，請見[受阻後重派與實際案例](pm-triage.md#受阻後重派)。

`LiveSupervisor` 隨靜態、動態、角色對話與 legacy 主階段啟停。角色收到本輪專屬回饋檔位置，遇到矛盾、重複操作或每五分鐘尚未完成時，應在下一步前讀取，無法讀取時自行核對目標與收據。主角色可與複核並行，額外的觀察、諮詢及背景學習不再遞迴啟動監督。等待核准和無模型的系統步驟沿用原流程。

| 訊號 | 執行中處理 | 額外模型呼叫 |
| --- | --- | --- |
| 主呼叫五分鐘尚未複核，或工具活動後三分鐘沒有新的成功操作 | 核對目標、進展及剩餘驗收 | 有新證據且有額度時複核 |
| SERVICE 最新同任務、節點、版本與目標的本輪成功收據與工具失敗並存，或收據後仍執行一分鐘 | 抽查管理者登錄入口，區分角色沙箱、主機及目標端。單項收據不能代表全部通過 | 同上 |
| 同一操作在前八次內失敗後未成功又失敗，或連續三次工具失敗 | 先提示停止重試，核對證據後換路 | 同上 |
| 可取得的本輪未快取輸入與輸出累計增加達門檻 | 本機提醒精簡並檢查剩餘工作 | 單純用量不呼叫模型 |
| 八次工具結果中同一操作至少五次 | 提醒區分正常輪詢與無效重試 | 單純重複成功不觸發 |

每兩秒增量讀取，每個來源單輪最多 1 MiB，單行超過 256 KiB 略過。Codex 看 command_execution，Claude 讀本輪 transcript 的 tool_use 與 tool_result，OpenCode 看工具終態。Antigravity 僅在提供可辨識的 tool_result 時取得工具訊號。Codex 約每 15 秒讀取本輪 token_count，Claude 按訊息識別碼加總含快取寫入的用量。即時值是觸發參考，缺少事件仍有時間檢查。最終用量以 CLI 回報為準。

`AI_TEAM_LIVE_SUPERVISION` 和 `AI_TEAM_LIVE_REVIEW` 預設開啟。可成對指定獨立的 runtime 與模型，未指定時沿用執行角色設定。可由 [Q0 設定](project-understanding.md)按用途指定監督模型與時間，完整分析會提供安全處理後的完整目標及允許唯讀查證。預設每次複核使用全新唯讀 session，提供目標前 800 字及統計、抽查摘要，僅開放 Read、Grep、Glob，請求最多兩回合、60 秒。完整分析的快照依優先度放寬：例行觀察維持 60 秒、2 回合，派工 120 秒、6 回合，事件、最終草稿與升級 300 秒、12 回合；設有 `reviewRouting` 時秒數以該設定為準，只套回合數。實際回合限制依 CLI 能力而定（codex 沒有回合參數，只受時限約束）。若角色先返回，結束時最多等候已啟動的模型複核 65 秒。

預設每任務最多三次。所有監督共用同一組額度，依已用總數判斷。上限為 N 時，五分鐘提醒只能使用前 N−2 次，單純用量提醒不扣額度，普通非唯讀派工只能使用前 N−1 次。重複失敗、收據異常、三分鐘無進展、有受阻紀錄的派工與有佐證的真人升級通常可用至第 N 次。新正式任務採用五問建議時，沿用一般監督額度，不為五問保留最後一席。舊審核流程與獨立測試的五問入口尚未建立基準時，一般觀察及事故監督最多用到 N−1，最後送審前監督與有佐證的真人升級複核（`ESCALATION`）可共用最後一席，先到先用。離開該入口後恢復一般規則。上限為 1 時該入口只保留上述兩種複核，0 時不呼叫監督模型。額度不足仍保留本機監督與派工資格檢查。決策監督分別記錄重複、保留、用完及紀錄異常。嚴格升級複核僅在同一程序、任務、節點及相同監督輸入下沿用既有退回意見，最多保存 128 筆，不快取通過、例外或核准。

配置式流程在派工存檔前提供本輪報告摘要碼、情境操作與摘要，分開列出歷史阻礙、前次派工、系統收據、目標節點的角色預檢操作及合格候選。預檢清單不代表本輪必須執行所有操作。驗收項目負責人與執行角色不同，單憑這點不能判定偏離。一般唯讀交接略過。啟用 autonomousResolution 的真人升級先核對處理證據，再由觀察者檢查是否還有授權內的解法。決策複核判定 DRIFTING 時，送回原角色依既有交接或升級預算修正，不要求已結束的角色讀回饋檔。模型失敗或未複核不代表通過，所有強制閘門仍生效。稽核搜尋「決策監督」。

啟用 `resources.enabled` 時，派工監督可回 `NEEDS_EVIDENCE`，說明由誰補查哪個來源及如何重驗。此時沿用交接修正機會，與偏離、格式錯誤共用上限。一般模式監督者只讀摘要，完整分析另允許在原有唯讀範圍查證。原角色在現有權限內查證或以 `consultRoles` 諮詢，於派工理由提出修正或反證。每次判定獨立記錄，限同一次到訪讀取最近未解除意見。一般派工回應由 Agent 核對，真人升級仍有獨立的強制引用檢查。額度用盡時不保證取得第二次裁定。

共用階段資料列出本版有效計畫核准鍵（以 `PlanApproval.isCurrent` 判斷計畫內容、需求基準、配置版本與驗收負責人都相符；2026-12-24 起即使 `requirePlanApproval=false`，舊版收據也不列入）、本輪起始 HEAD、獨立收據版本與其適用的豁免。缺本輪 HEAD 時只能視為收據當時的事實。輸入退件在受阻報告留下當時的 `decisionFacts`。角色先核對已有產物與替代路線，再決定必要的工作。歷史候選仍需本地重驗。

搭配 `evidencePlanning` 時，重審附上同代最近一次已判題的草稿識別和優先重驗題號。前次未通過、答案不同或可能遭截斷的題目優先。完整歷史保存在快照。審查者仍須比對完整草稿與相依變化，逐題獨立給出本版結論。不得自動沿用通過結果。

用途審查的新快照固定 `review-continuity=1`。搭配決策審查與證據規劃時，主責與審查者取得同配置、同代次的首審條款索引、各版修法與失敗摘要、先前修正的重驗清單。需求入口的諮詢角色及最後送審前監督也會收到嘗試摘要。摘要會截短，須依原文查證。首審草稿不能取代原需求或核准。舊快照沿用最近一輪修正提示與原回報格式。
用途審查的新快照也固定 `link-choices=1`。啟用來源規劃且草稿支援必要性分類時，主責在 `source_plan.links` 每筆新資料只選一個分類鍵。例如 `{"REQUIRED":{"id":"R1","source":"USER_TASK","ref":"需求第 1 段","reason":"使用者明列交付項目"}}`。其餘分類為 `CONDITIONAL`、`OPTIONAL`、`OUT_OF_SCOPE`。系統依選擇寫入 `necessity`，再檢查需求、條款和附件。多選、漏選或改填 `status` 均不推測分類，依既有格式補正額度處理。返工時，上版可重用來源也以本輪分類格式呈現，遮罩位置與索引不變。允許沿用時仍可用 `KEEP:原索引`。舊快照沿用原格式。

- 增量返工提示會從當版 schema 列出 `source_plan` 下各陣列物件的必填欄位。改寫時逐列對照，不能混用不同陣列的欄名。提示不會修正模型輸出或略過驗證。
- 只沿已查證的 `UPHELD` 裁定追蹤同一缺口。相同驗收的回應類型、修法、來源與重驗方法若僅有空白差異，預檢要求先諮詢、補證或重規劃。改寫文字、換工具或同名操作是否真正解決問題，仍由審查者獨立查證。未決證據不當作已證實失敗。
- 重審每項確定缺失須附分類及前後差異。維持退件需對應本輪裁定，回歸須連回先前修正。前審漏查、改稿引入、新證據或正式需求變更需交代原文依據和前次未指出的原因。分類本身不授權變更需求。
- 後續每次審核須對歷次 `FIXED` 逐項提出本版重驗證據。漏答、重複或引用不存在的問題均不接受，使用既有審核重試額度。預檢與實審仍共用歷程上限。

既有背景學習會比較派工監督意見、後續報告與查核結果，針對流程問題記錄觸發條件、影響及重播方法。這些意見不授權派工，也不能升格為驗證收據。純文件成功經驗須另以原始 Git 物件與獨立收據重驗。例行維護和跨專案分享仍由原配置控制。

決策複核的結構化結果含 `verdict`、`concern` 與 `evidence`。偏離時，稽核記載類別，系統依類別提供固定查證指引。類別涵蓋角色資格（`ROLE`）、驗收缺漏（`COVERAGE`）、無效重做（`REPEAT`）、同版規則與收據矛盾（`CONTRACT`）、可行替代（`ALTERNATIVE`）及其他（`OTHER`）。這是待查證的提示，不能取代有效收據。一般查證不轉送原文。啟用資源查核的真人升級另外傳遞遮蔽後的反證與編號，供同一次到訪的角色重評與監督複核。詳見[受阻後重派](pm-triage.md#受阻後重派)。

呼叫前在任務日誌目錄排他建立 `.live-review-used`、`.live-review-used-2`、`.live-review-used-3`。決策複核以階段、優先順序和證據摘要去重，執行中複核以最近失敗、新成功操作、不同成功操作數、收據及用量門檻的摘要去重，不因時間流逝重付。續跑、重啟共用，失敗不退回，舊版空白額度檔保守視為已用完。任務存續期間須保留。啟用統計時記為 LIVE_REVIEW，與動態工作圖完工審閱分列。次數上限不保證固定費用，主角色讀取回饋也會消耗用量。

主角色仍在執行時，判定 DRIFTING 只發固定指示，模型原文不當指令。角色須獨立讀取本輪檔案，接著以另一個已授權的唯讀指令補驗，在指令末端加上檔內指定的註解。稽核 RECOVERY 分列判定、已收訖、已行動。成功讀取須回傳本輪識別碼，之後不同的指令須帶同一識別碼、成功並有輸出。這只能證明工具事件，不能單靠標記判斷業務內容正確。無 shell 權限、工具輸出無法辨識或無可行替代時回報受阻，不為回覆監督而擴權。缺證時配置式節點在報告檢查進入既有受阻處理。啟用 `evidenceRecovery` 的實作段有固定操作紀錄且適用完工核對時，由獨立角色[重判原異議](agent-supervision.md#補證及受阻分流)，保留原始收訖狀態。legacy 主呼叫回報執行例外。監督不強殺程序，不取代核准、驗收、逾時與重試限制。

隔離演練以受控工具故障、真實 Codex 執行與 Claude 唯讀複核驗證收訖及換路，未涵蓋正式 Slack 派工或其他 CLI 作為執行角色的採用率。

## 必要驗收與操作核對

已有需求基準時，系統交付預檢會在正式角色提示及交付核對的監督摘要列出必要項的缺口。資料來自任務快照、工作圖、退件和收據。每類最多列八個不同項目，合計摘要最多 1,200 字元，完整內容仍查原基準。

- 未列固定操作時，角色須回查原始需求與獨立驗收方法。人工檢視可能合理，系統不因空陣列直接退件。
- 尚無工作單且工作圖未展開時，範本操作標記為待展開。取得工作單後以驗收 ID 和實際節點核對，計畫仍須通過操作及情境檢查。
- 未登錄、服務終態不符及計畫退件且無收據分開列出。已綁定獨立路線的完整分階段操作，在準備期間不會因本輪無法執行而誤報終態不符。缺少登錄或將操作派到錯誤節點仍須處理。預檢無提示不代表已核准，也不保證所有路線可達。設定調整或必要準備工作仍走既有核准及獨立驗收。

在 v2 團隊的 `project.autonomy` 設定 `"capabilityPlanning": true`，並保留 `autonomousResolution: true`。此功能預設關閉，內附 gradle-fullstack 範例已開啟。開關會影響需求基準，只能在新任務或承接時切換。

需求負責角色將每個原子驗收 ID 各列一次，存在需求回報的 `delivery_checks`。純問答及尚待釐清的回報可填空陣列。[完整分析](project-understanding.md)解除 `repair`、`recheck` 及詢問分析欄位的字數限制，識別與負責角色仍受限。預設每筆的 `acceptance_id`、`owner`、`repair`、`recheck` 各限 800 字元。另在角色詢問的 `inquiry` 中，`basis` 等說明欄位各限 700 字元。超出欄位限制須修正後再驗證，不能以截斷取代完整證據。下例是一筆核對資料。

```json
{
  "acceptance_id": "AC-DELIVERY",
  "essential": true,
  "owner": "builder",
  "operations": [{"node": "verification", "operation": "test", "proposal": null}],
  "repair": "核對測試服務設定，使用核准的本機測試入口",
  "recheck": "由驗收角色重跑寄送測試，核對收件紀錄"
}
```

- `essential` 標示交付必需的結果，至少一項為 true。PM 應按原始需求判斷，不能因目前缺能力而改成選配。系統檢查宣告的一致性，無法自行推斷未列出的需求。
- `owner` 是團隊內建議負責角色，`repair` 與 `recheck` 說明修復和重驗條件。實際派工仍依節點候選角色、工具授權與既有工作單。這份清單不授予新權限。
- `operations` 列必要的固定操作，無需固定操作才填空陣列。缺少登錄也要提出需求。動態圖以 `template:<範本 ID>` 指向核准後展開且涵蓋該驗收 ID 的工作項。
- 已知操作填 ID 及 `proposal: null`。要提最小配置草案時，填入物件，列出 `directory`、`argv`、`writes`、`scriptSha256`（未釘選填空字串）及布林值 `isolatedBuild`。不得包含憑證。未登錄的操作須填擬議 ID，供 PM 分流，不會執行草案。
- 只有不知道 ID 且具備完整契約時，才可將 `operation` 填空字串。需求定版前，系統逐欄比對同節點快照中的操作，含參數與寫入路徑順序。恰好一筆完全相符時自動填回既有 ID 並記錄 RECOVERY。零筆、多筆或具名操作的契約衝突都不能通過需求核對。此程序不新增操作、不跨節點借權、不改寫團隊設定或既有需求基準。
- 有測試計畫的流程在計畫放行及重驗時核對必要項目。[分階段交付](engineering-workflow.md#分階段交付)僅將完整的獨立終態契約保留到審查前。驗收節點也承認既有的內建查核及專案驗證指令。其餘未登錄、授權節點不符、驗收節點的必要操作未排入同一驗收 ID 的情境，或必要項目被延後，都走計畫節點的 `blocked` 路線。請將它指向具備派工能力的分流節點。計畫送出時另以目前的 runtime 及角色工具政策檢查必要操作所在節點是否有合格候選，沒有候選也會受阻。執行前檢查和獨立驗收仍照常進行。無測試計畫的維運路線沿用服務契約與收據檢查。
- 角色可經 `collaboration` 與 `consultRoles` 在額度內唯讀詢問 PM。未開啟 `agentDecisions` 時，需求及服務分流的自動詢問同樣要配置可諮詢的角色。內附 gradle-fullstack 在 intake、service_triage 沿用 triage 的名單。內附 gradle-fullstack 和 maven-library 的設計、規劃、實作及驗收節點已加入 coordinator。啟用決策監督時，派工與升級複核會附上最多 1,400 字元的交付核對摘要，沿用原有觀察額度。諮詢不會寫入工作區，需追加工作時依[受阻分流](pm-triage.md#受阻後重派)處理。


## 工具與 Skill 委託

省略 collaboration.workshop 時停用。啟用範例如下，三個角色須不同，製作者不可兼任節點或一般諮詢。製作者的模型、推理強度和唯讀工具由 roles 設定。內附 Gradle 和 Maven 範例使用 Codex low。

~~~json
{"maker":"toolsmith","tester":"tester","inspector":"inspector","isolatedFilters":true}
~~~

正式 AGENT 節點可直接填 support_order，包含 key（小寫英文開頭，共 2 到 48 個小寫英數或連字號）、markdown（最多 4,000 字的目標、輸入、限制、反例與驗收）、version 和 input。新製時後兩欄填空字串，重用時提供完整版本與去識別 JSON 輸入。平時整欄為 null。集中協調的專業角色也可委託，不能同輪發 consult 或控制路由。對話與腳本預審不開放。沿用原任務的諮詢輪次，每次提出時須有至少三次呼叫額度，製作、獨立安全審查、獨立測試各耗一次，最多兩版，退回時交還前版及原因。規格不清用 QUESTION 交回委託人。

### 隔離執行與交接

- `SKILL` 只登錄已審文件，不安裝到全域環境。`FILTER` 是無模組的 jq 資料轉換，需 `isolatedFilters`、`/usr/bin/jq` 和 systemd 使用者服務，限制 128 MiB、5 秒、16 KiB。
- `SOURCE` 由預先安裝的固定解譯器處理 JSON 陣列或物件。只執行受信的解譯器，不把模型提供的文字當 shell 或 JavaScript 執行。未配置解譯器、非 JSON 程式草案，以及未啟用隔離的 `FILTER`，審查後只留 `handoff.json`（`PENDING_AUTHORIZATION`），沒有執行或入庫。
- 製作者及測試者分別給出不同輸入與預期結果。兩組都要由系統隔離執行並比對 JSON 結果。失敗會保留反證，額度許可時退回製作者。執行器限制私有網路、唯讀環境、1 GiB 記憶體、160 個行程或執行緒、兩核心、45 秒和 4 MiB 標準輸出。無法隔離就停止。
- `flow-assets/<task>/<revision>/` 下的委託目錄保存原始委託、候選、兩份審查及執行收據。正式節點、一般唯讀諮詢與決策監督共用已完成委託的 `outputs.json` 路徑及重新核對的 SHA-256。失效檔案不提供路徑，提示角色重驗。系統提供交接資料，不會自行寫入產品。
- 每次 `ToolLibrary.expose` 都會重寫該委託的整份 `outputs.json`。新製 `SOURCE` 通過兩組測試後，索引列出兩組 `sample-*` 的檔案。若重用歷史或匯入版本，第一版重驗通過、入庫並接著執行重用時，系統會以委託的單次 `input` 執行工具，成功後索引只列出這次 `use-*/output/` 的檔案。兩組測試收據仍在原目錄。檢查交付完整性時，應逐項比對需求和最終索引，並在諮詢輪次內為缺少的輸入安排委託。一般唯讀諮詢不會執行工具或補登產物。
- 來源維持唯讀。共用提示要求實作角色在核准範圍排除連結與越界，未要求轉換時原樣複製。來源、目的與交接清單的完整 SHA-256 須相符，重製後內容相似也不能通過。目的檔比對由角色執行，仍須獨立查核變更清單、內容與引用。產圖不等於 QA 讀圖、部署或發布核准。
- 委託的唯讀限制先加入，最後統一附上語言規則。`prepared` 和 `started` 只表示已準備，`dispatched` 表示已通過核對並準備呼叫，實際結果查 `stage_result`。同一委託已存有 `delivered.json` 時直接回傳。舊委託須有同輪第一版派工全部遭拒的輸入紀錄，才能免扣額外重試額度。

### 安裝受信執行器

在服務家目錄的 `support-runners/<sha256>/` 放置管理者審查的獨立執行環境。只放一般檔案與目錄，不含連結、憑證、產品工作區或登入狀態。系統每次核對完整目錄後，在唯讀的 `/mnt` 執行 `/mnt/node /mnt/run.cjs`。標準輸入為 `{"source":"…","input":{}}`，標準輸出為 `{"result":…,"files":{"檔名":"Base64"}}`。最多八個非空產物，檔名只允許英數、底線、連字號和單一副檔名。目錄雜湊的 Linux 計算方式如下。

~~~python
from hashlib import sha256
from pathlib import Path
root = Path("profile")
h = sha256()
for file in sorted(root.rglob("*"), key=str):
    assert not file.is_symlink()
    if file.is_file():
        h.update(str(file.relative_to(root)).encode() + b"\0" + sha256(file.read_bytes()).digest())
print(h.hexdigest())
~~~

在 `collaboration.workshop` 設定 `lifecycle: true`、`runnerSha256` 完整小寫雜湊及 `instructions`（最多 2,000 字，列出允許的格式、環境版本與限制）。隨附 `teams/scripts/workshop-browser.cjs` 可作為 `run.cjs`，搭配已核准的 node、playwright-core 目錄、browser/chrome-headless-shell 及相依檔案、public 靜態資產和 site.json。site.json 的 pages 列出允許的站內路徑，responses 以路徑對應模擬 JSON。步驟陣列支援 open、visible、button、ready、save，參數可用 `$欄位` 取輸入值。只提供離線資料，版本變更須重新建立並釘選環境。

### 任務結束後的工具保存與重用

選用 `lifecycle`，預設關閉。開啟且額度足夠時，Inspector 在測試後另用一次諮詢額度判定分類。只使用一次或綁定環境不足以判定一次性。

| 判定 | 保存與驗證 |
|---|---|
| TASK | 需有一次性理由，只留本次委託 |
| PROJECT | 同專案可重用，其他配置須重驗 |
| SHARED | 須同版、不同儲存庫識別、雙方各兩組實測及核准的外部收據 |
| UNCLASSIFIED | 未開啟、額度或分類證據不足，限同範圍待觀察 |

除 TASK 外，交付時以硬連結將 `receipt.json` 登錄到 `support-library/<範圍雜湊>/<key>-<版本雜湊>`。範圍由團隊 ID、配置版本和儲存庫決定。系統依需求、節點、受阻資訊和已完成節點排序，提示最多 16 筆摘要。指定完整版本後重核產物雜湊與審查。同團隊同儲存庫的歷史 PROJECT／SHARED 版本可作為候選，需重新審查和測試。

跨環境只接受經授權審查且不含敏感資料的完整收據。放入接收端 `support-imports/<收據檔 SHA-256>`，將該雜湊列入 `imports`（最多 32 筆）。同時保留原始產物版本，接收端需重新審查和實測。沒有自動跨實例傳輸或權限繼承。[跨團隊共用方法](#跨團隊共用方法)仍只傳遞方法文字。

每版旁的隱藏目錄記錄使用、失敗及封存事件。重用失敗會隔離版本。已啟用經驗學習與維護時，由原有背景工作者每小時至多巡查一次當前範圍，檢查收據與執行環境。Inspector 提出同名替代版本時，還須通過舊版兩組案例重播，才可由維護流程封存舊版。工作區回收不刪除工具庫或委託證據，未使用不會自動淘汰。

## 跨主機管理身分

[統一管理中心](/docs/management-center)使用全域唯一 ID、每實例憑證與連線世代。同機的 AI_TEAM_INSTANCE 仍用於工作單元名稱，不能代替遠端授權。
