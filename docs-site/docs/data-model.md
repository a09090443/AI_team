# 資料模型

新版 `audit_log.action` 使用 `SUPERVISION_NOTE` 記錄派工前與未觸發異常或複核的例行提醒，這些提醒不進入結案修復事件清單。既有事件不改寫。純問答無交付收據時，結案學習工作可記為 `SKIPPED`。內部交付核對 `internalReceipt`，不填入對外發布欄位，保留既有工作識別。

新任務快照的 `assets` 以 `repository-instructions-v1` 保存規範檔保護指示，`project.protectedPaths` 包含 `**/AGENTS.md`。啟用 Q0 時另存 `writer-q0-recheck=1`。寫入者缺證時，`FlowRun.understanding` 的原紀錄可含 `recheckHead`，表示選定的補查提交。從後續 `WRITER_Q0_RECHECK` 紀錄核對實際版本、來源及結果。沒有後續紀錄不能當作通過。未變更資料表，舊快照不回填。

`snapshot.definition.systemAgents.inspectorEnabled` 為選填布林值，缺省不序列化並沿用原查核行為。false 時快照沒有 `system_inspector` 角色與提示，保留模型配置及原專案 reviewer。此時沒有五問建議與完工模型呼叫不代表已通過核對。舊任務依原快照執行，無 DDL 異動。

`snapshot.definition.systemAgents.coordinatorEnabled` 與 `supervisorEnabled` 為選填布林值，預設 false 且 false 不序列化。新快照只加入啟用的 `system_coordinator`、`system_supervisor` 角色、提示與工作模型。停用總控時分流節點沿用需求入口的專案 PM。執行時依封存角色判斷，舊快照即使沒有開關仍可使用原角色。`dispatchRecovery` 即使為真，也須快照保有該角色才會建立 `dispatchIncidents`。下述派工監督事件及修正收據供含監督者的快照使用。沒有資料表遷移。

`snapshot.definition.project.autonomy.scopeRecovery` 缺省為 false，關閉時不序列化。啟用後需求收據的 `delivery_checks[]` 多出文字欄位 `product_scope`、`verification_scope`、`authority` 及 `scope_status`（COMPATIBLE 或 CONFLICT）。既有快照不補值。轉交查核沿用 `resolution[].resource_checks`、`routeChecks`。重驗的 `sources` 是唯讀觀察者輸出，稽核保存來源數量及清單摘要碼，原檔內容不寫入該事件。沒有 DDL 變更。

`FlowRun.snapshot.definition.systemAgents.evidenceOutputs` 可缺省，為操作 ID 到相對輸出清單的映射。新版測試情境可含 `proof`。`routeChecks` 以轉移序次與節點為鍵，保存一般派工的候選、必要相依、待補驗項與原因。`evidenceReviews` 以序次、實作節點、輪次及內容摘要碼為鍵，保存來源與契約識別、模型判斷、採納狀態、待驗 ID 及查核依據。兩集合缺省空白，空時不序列化。操作收據可附 `outputs_before` 及 `outputs_after`，`outputs_current` 在重查時取得。沒有新增資料表。

派工初審的 `escalationHistory` 項目可帶 `recovery`（REVISE、REPLAN、EVIDENCE、BLOCK、DIAGNOSE）。舊資料缺值時不推定修復方式。`FlowRun.dispatchReplan` 暫存原事件 `event`、來源 `node`、轉移序次 `transition` 和原提案摘要碼 `proposal`，重驗通過後清除。未設定時省略。修正回覆可帶 `action` 區分套用與退回重規劃。

`FlowRun.dispatchIncidents` 以事件摘要碼保存來源、目標、責任角色、欄位、失敗條件、候選、版本、狀態、修正單與安全處理後的回覆。`pendingDispatchReview` 暫存待驗事件、來源節點、角色、轉移次數、輸入版本、原報告摘要與工具拒絕資料。恢復時比對原階段收據和版本，只自動沿用符合條件的唯讀階段。送達不明不重送。集合為空及待驗欄位為 null 時省略，`project.autonomy.dispatchRecovery` 缺省為 false。沿用 `flow_run`，無新增資料表。

配置式 `FlowRun` 的 `snapshot.definition.systemAgents` 保存編譯後的系統職責、專業、補證對應、模型及升級上限。舊快照缺此欄即沿用原模式。`modelSelections` 以版本、節點、到訪、角色記錄工作、依據與選模結果。`evidenceWork` 以版本、節點、來源、契約記錄主責、查核者、缺口、狀態（PENDING、RETURNED 或 UNVERIFIED）及查證線索。RETURNED 不表示通過。兩個集合預設空白，無新增資料表。

Orchestrator 的持久化結構。主要 DDL 來源是
[`orchestrator/src/main/resources/schema.sql`](../../orchestrator/src/main/resources/schema.sql)，
本文說明每張表的用途、每個欄位的意義與允許值，以及四個 JSON 欄位對應的 Java 型別。

- **資料庫**：預設 SQLite，路徑 `AI_TEAM_HOME/ai-team.db`。PostgreSQL 為選用的實驗後端。
- **建立方式**：SQLite 啟動時執行 `schema.sql`，包含 `quota_retry`。PostgreSQL 須以管理工具初始化空白庫。
- **沒有通用欄位升級機制**：schema 改了不會自動升級既有資料庫；加欄位要自己補 `ALTER TABLE`，
  這也是流程狀態刻意存成 JSON 而非展開欄位的原因（見 [執行現場](#執行現場四張-json-快照表)）。
- **沒有外鍵**：所有 `task_id` 都是邏輯關聯，刪除 `task` 不會連動刪除其他表。
- **時間格式**：除專案經驗表使用整數 Unix 秒外，其餘時間欄位都是 `TEXT`，`Instant.toString()` 的 ISO-8601 UTC
  （例如 `2026-09-10T14:42:16.123Z`），可直接字串排序。
- **金額單位**：`cost_usd` 為美元。只有 runtime 實際回報花費時才有值；
  claude 與 codex 多半回報 `null`，opencode 會回報實際金額（見 [opencode-runtime-report.md](opencode-runtime-report.md)）。

## 儲存版本與派工封存

`storage_revision(version, installed)` 的第一版標記為 1、baseline。啟動核對版本，尚無通用欄位升級器。
`artifact_blob` 以 scope、digest（原始位元組的 SHA-256）去重，保存 codec（gzip 或 none）、raw_size 及 content。
`task_artifact` 的主鍵為 scope、task_id、path、digest，saved 為呼叫目錄修改時間。每次匯入保留不同摘要的內容，原始檔存在時優先讀取。監控按指定範圍讀回缺檔，核對大小、雜湊後套用原有遮蔽與輸出上限。

PostgreSQL 建庫讀取同版 DDL，將整數、浮點數及內容分別轉為 BIGINT、DOUBLE PRECISION 及 BYTEA，另為依賴 SQLite rowid 排序的表保留顯式序號。任務 JSON 維持文字，查詢用相容函式。建立、還原及限制見[安裝文件](/docs/INSTALL#db-management)。

## 全表一覽

| 資料表 | 每列代表 | 生命週期 |
|---|---|---|
| [experience_event](#專案經驗表) | 經驗維護、替代與刪除事件 | 長期保留稽核摘要 |
| [experience_inline](#專案經驗表) | LOW 驗收與審查暫存 | 結案匯入後清除，最長保留至逾 30 天後的學習掃描 |
| [experience_job](#專案經驗表) | 背景工作與呼叫預算 | 依狀態及版本去重 |
| [experience](#專案經驗表) | 專案內經驗 | 依內容去重 |
| [experience_source](#專案經驗表) | 經驗的來源與判斷 | 保留每筆工作關聯 |
| [experience_obstacle](#專案經驗表) | 受阻線索、階段事實及節點後續進展 | 30 天後停止檢索，同專案下次寫入線索時清除 |
| [experience_usage](#專案經驗表) | 檢索、採用或查詢 | 按輪次保留 |
| [`task`](#task) | 一則 Slack 需求 | 永久保留 |
| [`task_sequence`](#task_sequence) | 全域唯一列，任務 ID 發號器 | 永久，只有一列 |
| [`processed_event`](#processed_event) | 一個已處理的 Slack event_id | 保留 1 小時後清除 |
| [`audit_log`](#audit_log) | 一次稽核事件 | 永久保留 |
| [`task_checkpoint`](#task_checkpoint) | 一個任務的中斷現場 | 階段恢復後清空 |
| [`quota_retry`](#quota_retry) | 一個任務的額度退避排程 | 跨重啟保留，只在符合續跑條件時使用 |
| [`direct_request`](#direct_request) | 一次對角色的直接提問 | 永久保留 |
| [`flow_run`](#flow_run) | 一個任務的 v2 流程快照 | 每次狀態變更整份覆寫 |
| [`task_remediation`](#task_remediation) | 一個任務的 PM 派工狀態 | 收斂後整列刪除 |
| [`stage_attempt`](#stage_attempt) | 一次已保存的階段產出（含被覆蓋的） | 永久保留，可查同服務目標的歷史報告 |
| [`stage_result`](#stage_result) | 一個角色的最新產出 | 重做時覆蓋 |

關聯都以 `task.id` 為中心：

```
task (1) ──┬── (0..1) task_checkpoint     中斷現場
           ├── (0..1) quota_retry         額度退避排程
           ├── (0..1) flow_run            v2 流程快照
           ├── (0..1) task_remediation    PM 派工狀態
           ├── (0..1) direct_request      （子請求自己那一列）
           ├── (0..n) stage_result        每角色一列
           ├── (0..n) stage_attempt       每次保存產出一列
           └── (0..n) audit_log           每個事件一列
```

---

## quota_retry

由 schema.sql 建表，更新邏輯見 [QuotaAutoResume.java](../../orchestrator/src/main/java/com/zipe/aiteam/task/QuotaAutoResume.java)，續跑條件見[用量與續跑](quota-continuation.md)。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `task_id` | TEXT PRIMARY KEY | 對應任務 ID |
| `observed` | TEXT NOT NULL | 排程時觀察到的 `task.updated_at`，用於判斷是否需重算 |
| `next_at` | TEXT NOT NULL | 下次可嘗試時間，領取排程時先寫入下一次退避時間 |
| `attempts` | INTEGER NOT NULL | 已領取的自動續跑嘗試次數 |

## task

:::danger[回滾相容性]

**2026-10-11 相容性注意**：新 JAR 可讀取沒有 issueInventory／issueEvidence／issueContext／issueScopeChangeAuthorized 的舊 FlowRun，預設為空／false，
是否啟用問題追蹤仍依快照資產標記。新版將這些欄位寫入 JSON 後，舊 JAR 的嚴格反序列化無法讀取；
回滾應成套還原部署前 JAR、teams 與備份 DB，且不得覆蓋部署後新增的任務／核准紀錄，須先評估並保留現場。

:::

沒有自動資料遷移，也不回溯把舊摘要當成已驗證的問題清單。

任務主表，一則 Slack 需求一列。對應 `com.zipe.aiteam.task.Task`。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `id` | TEXT PK | 序號字串，如 `'1014'`。**是字串不是整數**，排序一律 `ORDER BY CAST(id AS INTEGER)` |
| `slack_channel` | TEXT NOT NULL | 需求所在頻道 |
| `slack_thread_ts` | TEXT NOT NULL | 討論串根訊息 ts，所有回報都貼回這裡 |
| `requester_user_id` | TEXT NOT NULL | 提出者。同時是 `flow_run.acceptanceOwner`，**唯一有權核准計畫／變更／PR 的人** |
| `request_text` | TEXT NOT NULL | 原始需求文字，不做正規化 |
| `state` | TEXT NOT NULL | `Task.State` 的列舉名稱，見下表 |
| `status_message_ts` | TEXT | 狀態訊息 ts，供原地編輯進度；尚未貼出時為 NULL |
| `pm_session_id` | TEXT | **遺留欄位**，v2 後已無任何程式碼讀寫 |
| `pm_result` | TEXT | **遺留欄位**，產出改存 `stage_result` |
| `redo_count` | INTEGER NOT NULL DEFAULT 0 | 重做次數，上限 `Task.MAX_REDO`（3），避免人與 agent 互相消耗額度 |
| `failure_reason` | TEXT | 只有 `FAILED` 時有值 |
| `created_at` | TEXT NOT NULL | 建立後不再變動 |
| `updated_at` | TEXT NOT NULL | 每次 `TaskStore.save()` 覆寫 |

索引：`idx_task_state ON task(state)`——重啟時掃未結束任務用。

注意 `TaskStore.save()` 的 upsert **只更新** `state`、`status_message_ts`、`redo_count`、
`failure_reason`、`updated_at`；其餘欄位建立後不再改寫。

### `state` 的允許值

取自 `Task.State`。三類的判定規則寫在列舉自己的 `isRunning()` / `isWaiting()` / `isTerminal()`。

| 分類 | 值 | 意義 |
|---|---|---|
| 佇列 | `QUEUED` | 已受理，等待排入執行；提出者可「取消排隊」直接轉 `ABORTED`（與下兩個排隊狀態相同） |
| 等待 | `WAITING_QUOTA` | 額度用盡，等待 `QuotaAutoResume` 或人工續跑 |
| 等待 | `RESUME_QUEUED` | 續跑已被領取，等待執行（原子轉換，連按只有一次生效） |
| 等待 | `TRIAGE_QUEUED` | PM 派工已被領取，等待執行 |
| 等待 | `AWAIT_PR_APPROVAL` | 全自動模式下唯一的人工閘門：推分支與開 PR 之前 |
| 等待 | `AWAIT_HUMAN` | PM 把握度低、判定為純詢問，或流程受阻，停下等人決定 |
| 執行中 | `PM_TRIAGE_RUNNING`、`DIRECT_RUNNING`、`STAGE_RUNNING`、`PUBLISH_RUNNING` | v2 配置式流程使用 |
| 執行中 | `PM_RUNNING`、`ARCH_RUNNING`、`QA_PLAN_RUNNING`、`IMPL_RUNNING`、`QA_RUNNING`、`REVIEW_RUNNING` | legacy 固定管線使用 |
| 終止 | `COMPLETED` | 完成。2026-11-06 起，系統開的 PR 在 GitHub 已合併時也由 `PR_CREATED` 轉成這個狀態（`AI_TEAM_PR_TRACKING`，不新增狀態值以免舊 JAR 讀不到；audit 記「PR 已合併，任務結案」） |
| 終止 | `PR_CREATED` | 自動開發管線結束。**不代表已合併、發布或產品驗收**；PR 已關閉未合併時仍停在這裡（`pullRequestClosed=true`），保留工作區 |
| 終止 | `ABORTED` | 中止。注意：下次服務重啟的 `purgeWorkspaces()` 會刪掉這類任務的工作區；例外是 audit 有 `OWNER_CLOSE`（負責人結案）或舊管線審查未通過的任務。已被承接（`flow_run.successor`）的原任務雖停在 `AWAIT_HUMAN`，承接鏈末端終止後同樣會被刪（2026-11-01 起） |
| 終止 | `FAILED` | 失敗，原因在 `failure_reason` |

`findUnfinished()` 以 `state NOT IN ('COMPLETED','PR_CREATED','ABORTED','FAILED')` 判定「未結束」。

## task_sequence

任務 ID 發號器，**永遠只有一列**（`CHECK (id = 1)`）。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `id` | INTEGER PK | 恆為 1 |
| `value` | INTEGER NOT NULL | 最後發出的號碼，初始 1000 |

發號用 `UPDATE ... SET value=value+1 ... RETURNING value` 原子完成。
即使刪掉最高編號的任務也不重用 ID——舊的 Slack 按鈕會指到新任務。
啟動時 `initSequence()` 會把 `value` 拉高到 `MAX(CAST(id AS INTEGER))`，避免還原資料庫後撞號。

## processed_event

Slack `event_id` 去重表。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `event_id` | TEXT PK | Slack 的 event_id |
| `seen_at` | TEXT NOT NULL | 首次看到的時間 |

索引：`idx_processed_event_seen_at ON processed_event(seen_at)`，供清除舊紀錄。
保留時間 `TaskStore.DEDUP_RETENTION_HOURS` = 1 小時（Slack 最長 5 分鐘後重送）。

:::warning

**必須持久化**：服務重啟後若把 Slack 的重送當成新任務，同一個需求會被執行兩次。

:::

## audit_log

稽核紀錄，是 Orchestrator 的三大職責之一（另兩項是任務狀態機與審批閘門），
用來回答「這個任務到底發生過什麼事」。同時寫入資料庫與應用程式 log。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `id` | INTEGER PK AUTOINCREMENT | 也是同一任務內的事件順序 |
| `task_id` | TEXT | **可為 NULL**：任務尚未建立就發生的事件 |
| `at` | TEXT NOT NULL | 事件時間 |
| `actor` | TEXT NOT NULL | Slack user id、`system`（`AuditLog.ACTOR_SYSTEM`）、或角色名稱 |
| `action` | TEXT NOT NULL | 見下表 |
| `detail` | TEXT | 自由文字，**寫入前截斷至 2000 字元**，超出補 `…` |
| `cost_usd` | REAL | 僅 runtime 有回報花費時有值 |
| `session_id` | TEXT | 對應 runtime session，供事後追查 |

索引：`idx_audit_task ON audit_log(task_id, id)`。

`action` 的取值（常數定義在 `AuditLog`）：

| 值 | 意義 |
|---|---|
| `RECEIVED` | 收到需求 |
| `STATE_CHANGE` | 狀態轉換。`detail` 固定格式 `FROM → TO`，由 `stateChange()` 產生 |
| `RUNTIME_CALL` | 呼叫 agent runtime |
| `BUTTON` | Slack 按鈕操作 |
| `ERROR` | 錯誤（同時以 `log.error` 輸出） |
| `REJECTED` | 權限或閘門拒絕 |
| `RECOVERY` | 恢復授權相關 |
| `TOOL_DENIED` | Agent 想用但被權限設定擋下的工具呼叫。不記錄的話會被誤判成 agent 能力不足 |
| `BRANCH_LEGACY`、`BRANCH_AGENT`、`BRANCH_UNAVAILABLE` | 驗證失敗路由採用舊實作、agent 分流或找不到處理者。detail 為規則版本、儲存庫路徑摘要與事件 UUID。 |
| `BRANCH_DECIDED`、`BRANCH_VERIFIED` | 同事件通過選路或新的指令重驗。依 task_id、detail 與事件順序比對。 |
| `BRANCH_REVIEW` | [相容分支淘汰](configurable-team.md#相容分支淘汰)候選的統計快照，尚未代表核准刪除。 |
| `DISPATCH` | 總控核發一張工作單（已核准佇列派發或協調者重新派工）。`actor`＝核發者，`detail`＝`節點=…；角色=…；原因=…；返工=…；目標=…`。`workOrders` 只留每節點最新一張，派工次數以此計（[唯讀監控頁](monitor-dashboard.md)）。2026-12-13 起；舊任務沒有 |
| `OWNER_CLOSE` | 驗收負責人按了 agent 提出的結案選項（`action=close`）。任務狀態同樣是 `ABORTED`，記錄相對任務基準的變更與腳本影響，啟動清理靠這筆紀錄保留工作區（2026-10-06 起；舊版 JAR 不認得，會照一般中止刪除） |

稽核寫入失敗不會讓任務失敗，但會留下 `log.error`。常用查詢：

```bash
sqlite3 ~/ai-team/ai-team.db "SELECT at,actor,action,detail FROM audit_log WHERE task_id='1014' ORDER BY id"
```

---

## 執行現場：四張 JSON 快照表

可選的 [完整分析](project-understanding.md) 快照固定 `complete-analysis=1`。Q0 紀錄可含 requestedModel、reportedModels、effort、elapsedMs、inputChars、outputChars、q0Chars、detectedContractIssues，草稿合併時可含 reusedFields、mergedChars、reusedChars。字元數不能直接當作 Token 或費用。明確額度中斷記為 QUOTA_WAIT，不產生審核裁定。監督分工保存在 projectUnderstanding.reviewRouting。舊快照無須回填。

新建完整分析快照另含 `supervision-context=1`。`FlowRun.understanding` 的 `head` 仍指呼叫開始時的 Git 提交。正式工作區節點提交後經祖先與引用檔案差異檢查通過時，另記 `verifiedHead` 為該次核對的結束版本。舊快照不回填。監督交接在派工時由五問紀錄、Q0 定位、測試計畫與收據索引產生，不新增資料表或核准。

新 Q0 快照的資產含 `revision-recovery=1`，沿用既有 `revisionDraft`、`consultations`、`systemRetries`。諮詢暫填內容不覆寫前版草稿，驗收子項的沿用索引在合併時展開。未帶此鍵的快照保留舊契約，不需回填。

### 驗收變更紀錄

開啟 [驗收變更監督](configurable-team.md#驗收變更監督) 時，需求報告 `task_assessment` 含 level、risk、uncertainty、existing_capabilities、reusable_assets、required_changes、evidence_refs、route_reason、reassessment_conditions、change_basis，路線沿用外層 route。流程快照 `acceptanceChanges[]` 依 generation 分代，保存 task、request 摘要、configuration、draft、at、role、status、previous、version、criteria、changed、decision、assessment（含 selected_route）。`requirement_<id>` 比對需求層、`item_<id>` 比對原子項目、`excluded` 比對整組排除條件。

`INITIAL` 固定首版，`PENDING` 在呼叫前保存，回覆後改寫為 APPROVE、REJECT、NEEDS_EVIDENCE、INVALID 或 ERROR。只有首版與核准版構成版本鏈。正式 `requirementSeal.acceptanceHistory` 綁定同代紀錄摘要。未啟用時不寫空清單或摘要，不新增資料表。

### 需求來源紀錄

新版 Q0 快照另存 `attempt-history=1`。選填的 `FlowRun.recoveryAttempts` 每筆包含時間 `at`、`scope`（配置、需求代次、節點、到訪、角色、階段）、`kind`、`digest`、`issues`。摘要碼對應逾時提示、補正原因或剔除 Q0 的業務輸出。只存 schema 路徑、適用的長度限制與單鍵分類的合法選項，舊版 missing 缺欄路徑仍可讀取，同一中間輸出內去重。已由 CLI 修正的中間錯誤標為 `CLI_CORRECTED`，只有最終有效收據可供驗收。空清單省略，舊資料無須遷移。

[Q0](project-understanding.md) 在快照保存 `knowledgeDiscovery.projectUnderstanding.enabled` 及 `project-understanding.txt`。空的 `FlowRun.understanding` 省略。每筆包含角色、呼叫種類與階段、時間、配置、需求代次、HEAD、輸入與業務輸出摘要碼、用途、範圍、重驗條件、來源路徑／行號／內容摘要碼及查證主張。未通過者可能只有部分欄位及 problem。CITED 表示引文命中，NEEDS_EVIDENCE 表示核對未過。原始引文不存入此清單。唯讀節點缺證時當次報告可含 `q0Correction` 供既有諮詢格式補正。逐項裁定收據的 `sourceVersions` 將知識 ID 對應到來源、查證與前置相依的合併摘要。沿用原表，舊快照不需遷移。

啟用[全流程查證](configurable-team.md#全流程查證)時，`snapshot.definition.collaboration.inquiry` 保存 enabled、pool、methods 與選填的 `purposeReview`，固定查證指引，啟用用途審查時再固定用途指引。`inquiry.purpose` 保存 project、outcome、scope、sources、challenge，下游 `inquiry.purposeRevision` 引用其摘要。五問的 `adjudication` 可含 `purposeRevision`、原回覆摘要 `originalReply`、錯誤路徑 `invalidFields` 及補正路徑 `repairedFields`。節點回報的 `inquiry` 保存 sources、coverage、resolutions 與方法代碼。`consultations` 的 why 以 `inquiry/` 加摘要碼識別異議。啟用逐項裁定時 `requirementReviews[].adjudication.inventory` 記錄獨立來源對照。舊快照不補欄位，無新資料表。

啟用 [專案知識探索](configurable-team.md#專案知識探索) 時，`snapshot.definition.project.autonomy.knowledgeDiscovery` 固定探索設定，`snapshot.assets` 保存候選檔名清單。
啟用用途審查的新快照會固定 `review-continuity=1`。搭配決策審查時，重審的已證實 findings 另含 `origin`（CONTINUED、REGRESSION、INTRODUCED、MISSED、NEW_EVIDENCE、REQUEST_CHANGE）與 `change`（差異及依據）。有歷次修正時，adjudication.regressions 逐筆存原 finding 鍵、本版 proof 與 issue（本輪問題 ID，無缺口填 `-`）。舊快照無須補欄。原始修法仍查各版 repairs。

啟用 `decisionReview` 時，`source_plan.clauses[]` 記錄條款、來源與驗收。`requirementReviews[].adjudication` 保存該版 clauses、facts、findings、rulings 及 verified。facts 含版本、完整報告摘要碼、操作和資格，附件頁數以原檔摘要碼識別。contradicted 記錄與系統值相反的查證鍵。verified 只表示審核回應通過結構和已申報事實核對，仍要看 result 及個別 finding 的 status。舊快照不需要這些欄位。

`stage_attempt.result.source_plan.knowledge` 隨草稿保存，核准的需求收據沿用 `flow_run.data.receipts`，無 DDL 異動。

| 欄位 | 意義 |
|---|---|
| `discovery / entry / fallback` | 查過的導航、查詢及選擇理由。entry 指向被其他項目引用的入口 id。無入口時留空並提供 fallback 查證經過。 |
| `conflicts / gaps` | 矛盾、重驗、仍無法確認的條件與替代證據。 |
| `sources[]` | id（1–40 個英數、底線或連字號）、kind、path、anchor、finding、requirements、depends_on。相依只可指向前列 id，合計需涵蓋全部需求。知識 id 不取代交付分類的來源 id。 |
| `checks` | 系統覆寫。head 是派工及回報時相符的 Git 版本，candidates 與 edges 為候選入口和解析出的相對連結數。proofs 依引用順序存 id、matched，命中時另存首個匹配行 line 與以 Traceability.digest 計算的 UTF-8 文字 JSON 摘要碼 digest。binding 綁定知識本體及核對結果。 |

每筆 anchor 應為 8–120 字的單行非敏感原文。只支援同一 Git 版本內 1 MiB 以內的一般 UTF-8 檔案，不接受路徑跳脫、符號連結或子模組。未啟用的快照不補寫知識資料。


啟用 `sourcePlanning` 後，需求輸出動態加入 `source_plan`，草稿保留於 `stage_attempt.result`，通過後隨需求節點的 `FlowRun.receipts` 保存並納入五問草稿摘要碼。沒有新增資料表。原始訊息及附件索引維持原位置。

- `context` 記錄專案情境、證據及未知事項。
- `files[]` 每份原檔一筆。以 `ref`（訊息 ID、斜線、檔名、井字號、SHA-256）綁定附件，另存 `mode`、使用者授權依據 `basis` 及 `scope`。無附件填空陣列。
- `links[]` 以 `id` 對應需求，`source` 可為 USER_TASK、PROJECT_CONTEXT、PROJECT_RULE、ATTACHMENT、DERIVED、REVIEW。以 `ref` 指向依據，附件須完整對應原檔。以 `reason` 說明必要性及條件。`necessity` 為 REQUIRED 或 CONDITIONAL 時須對應採用的需求，OPTIONAL 或 OUT_OF_SCOPE 另編 ID。每項採用需求至少一筆來源，可有多個來源。只存必要摘要，禁止憑證及附件全文。
  新快照的 `link-choices=1` 只改主責提交方式。系統將唯一分類鍵展開成 `necessity`，儲存、交接與審查維持上述平面格式。

`task_checkpoint`、`direct_request`、`flow_run`、`task_remediation` 結構相同：

```sql
task_id TEXT PRIMARY KEY,
data    TEXT NOT NULL
```

`data` 是 Jackson 直接序列化對應 Java 型別的結果，由 `TaskStore` 讀寫。

:::danger

**這些結構沒有版本欄位**：Java 型別改了欄位名稱，舊資料就解析失敗，
而 `TaskStore` 對解析失敗一律拋 `IllegalStateException`（例如「流程快照損毀，拒絕改用新配置」）
而不是靜默降級——寧可停下來，也不要拿半份狀態繼續跑。改這些 record 前先確認線上沒有進行中的任務。

:::

### task_checkpoint

中斷階段的最小可恢復現場，對應 `com.zipe.aiteam.task.Checkpoint`。
工作樹與未提交檔案不在這裡，另外留在工作區。

派工輸入核對沿用 `snapshot.assets` 的字串 Map，新載入的 v2 快照保存 `contracts/dispatch-input-v1=dispatch-input-v1`，不新增資料表或序列化型別欄位。
無此標記的既有快照維持相容模式，不自動補標記或改寫 revision；新標記納入新快照 revision。
每次最終請求、提示來源與核對結果另外存於 `AI_TEAM_HOME/flow-assets/<task>/<revision>/<node>-call-<unique>/input.json` 及同目錄的提示／schema 檔。
系統獨立驗證失敗的 `blockedFindings` 可含 `argv`、`_branch_trace` 及 `_branch_dispatcher`，供比對重驗指令、事件與負責節點。舊紀錄缺欄位不追補證據。

系統派工拒絕的未解證據沿用 `blockedFindings`，`source=dispatch-input`，不寫成 agent 的 `stage_result`。

| JSON 欄位 | 說明 |
|---|---|
| `taskId` | 對應 `task.id` |
| `role` | 中斷時所在的角色（v2 是節點名稱）。續跑時會比對，不符就拒絕 |
| `runtime` | `claude` / `codex` / `opencode`。與配置不符時拒絕跨引擎續跑 |
| `model` | 當時使用的模型；opencode 是 `provider/model` 格式，與另兩者不通用。同樣會比對 |
| `sessionId` | 供 `--resume` 接回同一個 session。中斷太早可能為 null，此時以新 session 接手同一階段 |
| `upstream` | **兩條路徑意義不同**：legacy 存上游階段摘要，v2 存本次完整任務提示（含交接、系統證據及追加的失敗處理等契約），不是只有 `flow.context`；系統提示與 schema 另存 `flow-assets` |
| `qaHead` | **兩條路徑意義不同**：legacy 存 `task.qaBaseline()`，v2 存 `flow.beforeHead`（限寫階段起始 commit） |
| `reason` | 中斷原因 |

`upstream` 與 `qaHead` 這兩個名字是 legacy 留下來的，v2 借用同一個 record 塞了不同東西——
看欄位名會猜錯，以 `StageRunner`（legacy）與 `ConfiguredExecutor`（v2）的建構處為準。

### direct_request

對話另存的唯讀子請求，對應 `com.zipe.aiteam.task.DirectRequest`。
**子請求有自己的 `task.id`**，這裡的 `task_id` 是子請求本身的 ID，不是母任務的。
用途見 [direct-agent-requests.md](direct-agent-requests.md)。

| JSON 欄位 | 說明 |
|---|---|
| `taskId` | 子請求自己的 ID |
| `role` | 目標角色。序列化為字串（`SYSTEM` / `PM` / `ARCHITECTURE` / `BACKEND` / `QA` / `CODE_REVIEW`，或配置定義的角色名） |
| `parentId` | 母任務 ID |
| `context` | 提問內容 |

只 `INSERT` 不 upsert——一次提問一列，不覆蓋原任務的驗收與 checkpoint。

### flow_run

選用 `internalDelivery.deliveryPolicy` 時，需求收據增加 `source_plan.disclosure`。intent 為 PUBLIC、INTERNAL 或 UNSPECIFIED，internal_use 為 AUTHORIZED 或 UNCONFIRMED，internal_basis 記錄依據。inputs 每列含 ref（REQUEST、原件完整 ref 或 LINK:來源 ID）、use（INCLUDED／EXCLUDED）、classification、evidence、scope；output 另列後三欄。審查收據 disclosure_review 綁 baseline，記錄 classification、scope、evidence、decision（PULL_REQUEST／INTERNAL／BLOCKED）、sources、changes、artifacts、history；verified_inputs 逐項列 ref、finding（PUBLIC／EXCLUDED／INTERNAL／UNKNOWN）與 evidence。沿用 heads 與 internalOnly，審查可收緊需求原先建議的交付路線。無 DDL 異動。

選用內部交付時，快照 project.autonomy.internalDelivery 保存附件限制與產物選取規則。需求 source_plan.delivery 納入基準。FlowRun.internalOnly 鎖定禁止發布，internalBuild 保存獨立建置的 head、run 與路徑對應 SHA-256，internalReceipt 保存 head、baseline、revision、file、sha256。舊快照缺欄位時為 false 或 null。ZIP 不寫入資料表。角色諮詢的 responsibility 保存在 stage_attempt.result，問答文字附職責判斷。

v2 配置式流程的整份執行快照，對應 `com.zipe.aiteam.flow.FlowRun`。
**每次狀態變更整份覆寫**。這是四張表裡欄位最多、也最需要小心的一張。
選填的 `snapshot.definition.nodes.<id>.model` 保存固定唯讀角色在該節點要求的模型。未設定時省略，舊快照沿用角色設定。正式執行的 checkpoint 保存套用後的模型，續跑仍須一致。無 DDL 變更。含新欄位的快照須使用支援它的版本，回復舊版前先確認快照相容性。

自主派工新增 assignments／assignmentHistory，以及 snapshot.definition 中的 candidateRoles／capabilities；
新版寫入後舊 JAR 不能直接解析，回滾需配合升級前的資料庫與配置備份。
2026-12-11 集中派工新增 `snapshot.definition.coordination.dispatcher`、`workOrders`、`pendingDispatch`；未啟用／空值時省略，新 JAR 可讀舊快照，舊任務不自動升級。含新欄位的任務不能交舊 JAR 解析，回滾須搭配升級前備份；沒有新增 DDL。新 v2 資產標記 `contracts/work-brief-v1` 固定注入工作項說明，`workPlan.items` 可選填 deliverables／completion_criteria，缺省沿用既有階段契約。
2026-11-03 起 snapshot.definition 的角色可含 `references`（角色對話的固定參考網址）；含此欄位的快照同樣不能由舊 JAR 解析。
snapshot.definition.project.operations 的 `isolatedBuild` 為選填布林值，預設 false 且不序列化，舊快照沿用原行為。啟用後需使用支援此欄位的 JAR，資料表及收據欄位不變。

2026-12-06 起 snapshot.definition 的節點可含 `systemOperations`（未設定時不序列化，舊快照與配置 revision 不變）；含此欄位的快照不能由舊 JAR 解析。代跑收據不在資料庫，寫在 AI_TEAM_HOME/system-operations/&lt;task&gt;/&lt;id&gt;.json（version、id、task、node、operation、argv、directory、exit_code、started_at、finished_at、verified、reason、log、log_sha256）。

角色諮詢與共享看板（2026-10-17）新增了以下欄位：

| JSON 欄位 | 說明 |
|---|---|
| `board` | 看板，依 `B-<n>` 編號存放 `TeamBoard.Entry`（id、kind、text、to、refs、author、node、status、resolution、supersededBy、origin） |
| `boardSeq` | 下一個看板編號 |
| `escalationHistory` | 選填，配置版本、節點、到訪次數與需求版本對應最近一次嚴格複核的 id、verdict、concern、evidence。另以 `review/配置/節點/需求代次/草稿摘要碼/監督類型` 保存一般五問監督意見，與嚴格複核分開，不能用來核准。派工以 `dispatch/配置/節點/到訪次數/需求版本/識別碼` 分筆保存，含 `NEEDS_EVIDENCE`，不覆蓋嚴格裁定。空值省略，歷程另見 audit_log。 |
| `requirementMemory.consultationVersions` | 新快照啟用受阻交接時，以回答摘要碼索引收到當下的任務及需求版本。摘要涵蓋配置、需求代次與完整問答，版本另核對任務、原文、需求基準、補充、決策與核准。空表不寫入。 |
| `requirementMemory.transfer` | 最近一次直接受阻交接的事件摘要 `incident`、目標節點 `target`、需求狀態摘要 `epoch` 與諮詢摘要碼 `references`。原始問答沿用 consultations。無值不寫入。舊快照無 `scope-handoff=1` 資產，不回填舊問答，不新增資料表。 |
| `consultations` | 已完成的問答，型別是 `Consultation.Answer`，以 node、visit、round、index 定位。交付核對開啟時，需求及分流諮詢的非空 `operation_proposals` 以未授權草案附在 evidence，草案預設最多保留 4,000 字元（完整分析保留經安全處理的全文），完整回覆見 stage_result |
| `requirementMemory` | [任務需求記憶](configurable-team.md#任務需求記憶)。新 v2 正式任務的補充來源及文字存於 `supplements`，`clarifications` 記錄版本、問答索引、能否重用及 `reusedFrom`。索引從 0 開始，指向同一快照的 `consultations`。原文沿用任務的 `request_text`，核准及基準沿用既有收據。舊快照缺省時不回填。 |
| `pendingConsult` | 還沒答完的一輪，型別是 `Consultation.Pending` |
| `consultUsed` | 整個任務已用掉的諮詢額度，含工具委託、審查、測試及選用分類。snapshot.definition.collaboration.workshop 可含 lifecycle、runnerSha256、instructions 和 imports，省略時沿用舊設定。產物與使用紀錄存於檔案，見[工具委託](configurable-team.md#工具與-skill-委託) |
| `serviceCommittedPaths` | 只部署的 service 由系統提交的部署檔路徑（2026-10-31）；service_triage 改派開發時據此移出，空值不寫入 |
| `snapshot.definition.collaboration.agentDecisions`、`decisionRole` | 選用布林開關與協調角色 ID。false 與 null 分別省略，舊快照沿用既有處理。 |
| `snapshot.definition.collaboration`、`nodes.*.consultRoles` | 對應的配置欄位 |

`snapshot.definition.sharedInstructions`（2026-10-23）在 null 時不寫入。內附的 `node-web`、`gradle-fullstack`、`maven-library` 有設定，動態工作圖與唯讀範例未設定。
不支援此欄位的舊 JAR 讀不了帶有此欄位的快照，回滾需搭配部署前的 DB 備份。

`snapshot.definition.nodes.<節點>.protectedPathFallback.programRules`（2026-11-06）為選填 Boolean；null 時省略，不改舊快照版本。
true 啟用受控 rules 提案套用，false／省略維持改派。新欄位出現在快照後舊 JAR 不認得，回滾需與資料備份成套處理。
程式套用沿用 `delegatedParts`：`role` 記原提案角色（既有改派仍記 fallback 角色），`summary` 說明由程式套用，HEAD 與契約指紋的核對方式相同。

這些欄位為空時都不會寫進 JSON，所以沒有用到協作的任務，舊 JAR 仍然讀得到。只有用過協作的任務會受「舊 JAR 不能解析」的限制。

`snapshot.definition.project.focusedHandoffs` 為選填 Boolean，省略時停用且維持原配置版本。啟用後新增的快照可含 `incomingHandoff`；
舊 JAR 無法讀取含新欄位的快照，回滾需搭配部署前的資料庫備份。

最關鍵的性質：`snapshot` 內含「任務開始時」的 teams 配置，
磁碟上的配置改了不會影響進行中的任務。要換配置必須走 `TeamMigration`，
而遷移會清掉 `planApprovals`、`executionContexts`、`recoveryGrants`
並把舊快照整份推進 `migrationHistory`——舊的核准不會自動延用到新配置。

| JSON 欄位 | 型別 | 說明 |
|---|---|---|
| `snapshot` | `TeamDefinition.Snapshot` | 當時的配置：`revision`（雜湊）、`definition`、`repository`、`assets` |
| `node` | String | 目前所在節點 |
| `activeNode` | String | 已進入但尚未結束的節點。**非 null 代表現場還在**，續跑可直接恢復，不需重做配置遷移 |
| `transitions` | int | 一般流程累計轉換次數；受控責任交接可越過 `definition.maxTransitions()`，歷史值不重設 |
| `visits` | Map&lt;節點,次數&gt; | 各節點造訪次數，上限為節點自己的 `maxVisits()` |
| `systemRetries` | Map&lt;鍵,次數&gt; | 系統層自動重試次數。鍵為節點 id 時是環境失敗重試（上限 `SystemFailure.RETRY_LIMIT`，該節點真的跑起來即清除）；鍵為 `<節點>#issue-format` 時表示已對該節點自動修正過一次問題清單格式（2026-11-02 起含改既有需求對應），回報通過問題清單檢查即清除（2026-10-15 起）；鍵為 `<節點>#owner-reply` 時表示已向需求節點說明過一次「待決問題要等負責人回覆」，同樣在回報通過問題清單檢查時清除（2026-11-10 起）；2026-10-20 長作業另使用 operation-checkpoint／operation-timeout／operation-timeout-total 鍵，見下節；2026-10-23 起 `owner-forward-cap`（負責人裁定或開 PR 後往 PR 核准走的換手上限）與 `owner-forward-path:<節點>`（該路徑上的節點），任何節點受阻即清除，見 [工程流程](engineering-workflow.md#負責人裁定待決問題2026-10-23)。沿用既有 Map，無 schema 變更 |
| `automaticHandoff` | String | 尚待使用的受阻證據鍵；含配置版本、來源／目標節點、HEAD 與報告摘要 |
| `automaticHandoffs` | int | 已處理的獨立受阻事件數；基本上限 6；可辨識的舊制逐節點 key 會按證據合併重算 |
| `automaticHandoffExtraBudget` | int | 真人針對目前現場增加的事件額度；每次 2、最多額外 6，不重設既有計數；配置遷移時歸零 |
| `automaticHandoffHops` | int | 同一受阻事件已經過的節點數；固定上限 12，避免同一事件在節點間循環 |
| `automaticHandoffKeys` | Set&lt;String&gt; | 已使用的事件證據鍵，防止同一受阻事件重複消耗事件額度 |
| `automaticHandoffExtensionKeys` | Set&lt;String&gt; | 已使用的人工延長授權碼；綁定配置、受阻證據與 HEAD，永久保留以防重放 |
| `attachments` | InboundFiles.Index | 選填的任務附件索引，含 task、thread、unavailable 與 files（message、name、bytes、sha256、markdown）。不含下載網址、憑證或全文。舊快照未設時為 null，下一次一般節點或對話準備附件時才建立。已寫入此欄位的任務回滾前需確認舊版可解析。 |
| `workspaceReady` / `workspacePath` | boolean / String | 工作區是否已備妥、路徑 |
| `context` | String | 滾動交接紀錄，預設空字串。上限 20000 字元，單筆事件上限 6000 字元；**超量時淘汰最舊的段落而不是截斷新內容**，並在開頭標示已淘汰。舊版以留頭截尾的 `clip` 累加，context 一旦飽和就永久凍結，之後的受阻報告與使用者補充都會被靜默丟棄 |
| `incomingHandoff` | `{source,target}` | 啟用 `project.focusedHandoffs` 時，記錄正常流程換手或沿用有效報告時的來源與目的節點。只在目的節點與本輪相符時用於挑選交接報告；沒有值時省略。僅影響提示內容，不參與報告、核准或權限判定 |
| `lastBlockReason` | String | 上一次受阻原因，回報時附在訊息裡（截斷 4500 字元） |
| `acceptanceOwner` | String | 需求／驗收負責人，來自 `task.requester_user_id`。所有核准都比對這個值 |
| `ownerPublishBy` | String | 負責人以「開 PR」命令發布、但審查還沒跑時記下指令者；走到發布核准節點且檢查全過就直接發布。停下等人時清除。2026-10-08 起。null 也會寫出，所以新版存過的任務舊 JAR 都讀不了（回滾要注意） |
| `baselineRevision` | String | 需求基準摘要。需求節點產出後建立；需求變更會清空並連帶清掉 `receipts`／`heads` |
| `revisionDraft` | Saved | 選填，含 binding（節點、角色、請求、設定、基準、需求代次、上游回報及可沿用規劃欄位 schema 的摘要）、digest 與待查 draft。完整分析的大型草稿改存 segments，按序合併並核對 digest 後使用。部分保留的最外層規劃陣列以 `null` 佔位，`draft._masked` 只記錄未保存的列位置及安全識別，參與 digest，不能作為回報沿用。新版選填 `citations` 記錄當次 Git head 及已命中的 ID 對應（來源身分摘要與可安全保存的原文定位），用於下次重新查核。`checks.proofs` 可含 `reused`、`submittedDigest`、`candidateLines`，五問 `adjudication.reviewedExclusions` 記下獨立複核排除的原條款 ID，`adjudication.independentLookup` 標示最後一次同版唯讀補查。只保留最近一份可用草稿，通過節點登錄收據時清除。不可作為已核准或已驗證證據。 |
| `requirementReviews` | List | 新版用途審查的 `PREFLIGHT` 由 system 記錄，沒有模型與逐題判定，佔歷程總額度。五問歷程，含任務、需求代次、原文摘要碼、配置與草稿版本、審核角色與模型、時間、耗時、結果、原因及逐題回答、裁定和證據。啟用 `requirementReview.evidencePlanning` 後重送時可存 `repairs` 陣列，每筆含 finding（草稿摘要碼加題號或 contract，啟用 decisionReview 時以發現 ID 取代題號）、acceptance_id、method、source（配置版本或諮詢摘要碼）、recheck。同時開啟 `resources.enabled` 或 `knowledgeDiscovery.decisionReview` 時重送項另含 `response`（REVISE 或 DISPUTE），不回填舊項。舊紀錄缺欄位時讀為 null，未提供時不輸出。呼叫前先存未完成的 ERROR，回報後更新該筆。空清單省略 |
| `taskContract` | boolean | 新 v2 正式任務固定為 true，缺省保留舊交接模式。需求收據的 `task_contract` 保存 why、what、done_when、assumptions，禁區沿用 `out_of_scope`。有假設時驗收收據含 `assumption_checks`。不新增資料表 |
| `operationHistory` | 節點及分段對應清單 | 各保留最近 32 筆已寫入的固定操作索引，含 id、operation、contract 及收據 JSON 摘要 digest。舊快照預設空，不從角色自述重建。 |
| `pendingInterventions` | 文字對照表 | 按節點及分段保留尚待獨立核對的介入事件及理由。重判通過後移除，稽核仍保留。舊快照預設空。 |
| `pendingCompletionBases` | 文字對照表 | 首次缺證分流保留節點的原實作起點，分段委派使用獨立鍵。重驗必須比對原起點至當下的差異，通過後移除。舊資料預設空表。 |
| `evidenceRecovery` | boolean | 建立任務時沿用 executionRecovery 的啟用條件。舊 JSON 缺欄位為 false。開啟能力指引、固定操作來源索引及完工缺證分流。同版補證使用 systemRetries 記錄，依節點、起點、差異、契約及配置識別。 |
| `executionRecovery` | boolean | 新 v2 正式任務啟用五問時固定為 true。未寫入時為 false，保留舊快照的技術預檢及重派行為。每步的 `technical_handoff` 由契約、建議及工作單組裝，不是獨立的核准收據。 |
| `advisoryReview` | boolean | 啟用五問的新正式任務寫入 true，缺省沿用全數通過規則。`ADVICE` 只標記紀錄類型，`adjudication.suggestions` 空陣列表示無建議，無資料表示分析未取得有效結果 |
| `requirementSeal` | Object | 取得符合任務規則的審核紀錄後綁定任務、原文、配置、基準、草稿及動態工作圖版本。需求重建時清空 |
| `documentReviewTrace` | String | 文件選路的觀察識別，連結同一任務的決策與新文件收據。舊快照無此欄位 |
| `baselineHistory` | List | 歷次需求基準報告的深拷貝，不覆蓋 |
| `receipts` | Map&lt;節點,報告&gt; | 各節點**通過**時的結構化報告；受阻報告不寫進來。例外：驗收負責人以「開 PR」放行的審查報告會寫進來，帶 `owner_waiver`（放行者、時間、原因），被放行的 finding 改列 `LOW` 並帶 `waived_from` 原等級（2026-10-06 起，見 [review-gate](review-gate.md#負責人命令開-pr-與放行提醒等級2026-10-06)）；放行未核實事項的驗收報告也會寫進來，`uncertainties` 清空、原項目移到 `waived_uncertainties`，帶 `owner_waiver`（2026-10-08 起） |
| `blockedFindings` | Map&lt;節點,報告&gt; | 尚未解除的受阻發現，以來源節點為鍵。受阻時寫入，該節點自己通過時移除。**不受 `context` 長度上限影響**，必定注入下游節點提示（每筆注入時截至 8000 字元，快照內原文完整）；節點受阻證據與 issueInventory 問題清單分別保存。需求變更不清除，採 fail closed |
| `heads` | Map&lt;節點,commit&gt; | 各節點結束時的 HEAD |
| `issueInventory` | Map&lt;問題 ID,JSON&gt; | 新 v2 共用契約的完整問題清單，含 description／evidence／scope／reason／requirement_ids、系統 source_task／source_node；DECISION 額外保存 decision_supplements（登記為待決時該任務的 `supplements`），之後 `supplements` 必須大於它才能由需求階段改成其他範圍，防止未收到新回覆就自行決定。空更新不清除；承接時深拷貝，但 decision_supplements 改記新任務的 `supplements`（新任務從 0 起算，2026-11-10 起），因此承接後仍需一次新的真人回覆，不沿用原任務的決定 |
| `issueEvidence` | Map&lt;問題 ID,JSON&gt; | 通過驗收／審查／服務階段的逐項 id／status／evidence／head／node；承接只作歷史證據，不能取代新任務驗收。另有 `owner-decision:<問題 ID>` 保存移出範圍的裁定（`previous`、`user`、`at`），以及 `owner-confirmed-issue-revision:<驗收節點>` 保存原範圍內確認前後的問題清單版本與回覆次數（`before`、`after`、`supplements`） |
| `priorReceipts` | Map&lt;節點,JSON&gt; | 2026-10-23 新增。被清掉的前次收據（`report`、`head`、`baseline`、`configuration`、`actionable_issues`、`inputs` 前置結果摘要），流程重走時符合條件就原樣沿用（`ReceiptReuse`），沿用後移除；只是候選、不是有效收據。舊 JSON 沒有此欄位時為空；新版存過的任務舊 JAR 讀不了 |
| `issueRevisionAliases` | Map&lt;新版本,舊版本&gt; | 2026-10-23 新增。問題清單變動只是既有項目更新說明時記錄的版本別名（2026-11-02 前只限待決項目，起含待修項目），舊驗收沿用；最多 50 筆。舊 JSON 沒有此欄位時為空；新版存過的任務一律寫出此欄位，回滾到舊 JAR 會讀不了 |
| `issueContext` | String | 單項衍生任務的來源總數與局部範圍說明，承接保留 |
| `issueScopeChangeAuthorized` | boolean | 由原需求負責人明確核准需求變更時給予的一輪排除變更權；建立新基準後清除，不由模型授予、不沿用到承接任務 |
| `origin` / `branch` | String | 工作區的 origin 與分支 |
| `beforeHead` | String | 限寫階段的起始 commit。**缺這個就拒絕核實寫入範圍**（`SecurityException`） |
| `comparisonBase` | String | 工作區建立／承接當下的 Git commit，返工不更換；內建指定檔案比對的基準。舊任務為 null，不允許以目前 HEAD 補造。例外：PR 衝突同步開始時，以及實作節點動手前同步最新基準（`BaseSync`）且原值等於工作區記錄的基準時，改為新併入的基準 commit（實際差異從這裡算） |
| `changeTarget` / `changeAuthorized` | String / boolean | 待核准的需求變更目標節點；核准後才允許回頭改需求 |
| `pendingPlanRevision` | String | 待核准的測試計畫節點 |
| `finalDelivery` | 可省略的物件 | 準備驗收後由引擎寫入。含獨立服務節點 `node`、返回的審查節點 `review`、準備工作提交 `head`、計畫摘要 `planRevision`。舊快照缺值代表未派發。計畫收據的 `remaining_delivery` 保存待驗收 ID；派工紀錄本身不能當作完成證據。 |
| `planApprovals` | Map&lt;節點,`PlanApproval`&gt; | 測試計畫核准收據含 `plan`、`planRevision`、`baseline`、`configuration`、`user`、`at`。由真人核准或配置允許的系統檢查建立。`user` 綁定驗收負責人，實際核准來源查 `audit_log`，不接受 agent 報告裡的 `approved` 欄位 |
| `workGraphApproval` | `GraphApproval` | 工作圖真人核准收據（`project.dynamicPlan` 啟用時）：綁 planner 計畫 digest／基準／配置／負責人。空值不寫入 JSON，舊 JAR 可讀（2026-12-10） |
| `workGraphInstantiated` | boolean | 動態工作圖已核准並重生快照（重生後 `dynamicPlan` 已清空，`enabled` 轉 false）；防重入與稽核用。預設 false 不寫入 JSON |
| `observerChecksUsed` | int | 已用的選用語意偏離觀察者（唯讀 AI）次數，不含實作完工核對；受 `observeDriftBudget` 上限約束（Phase C2b）。預設 0 不寫入 JSON |
| `observeDriftBudget` | int | 語意偏離觀察次數上限，重生快照時從 `dynamicPlan.observeDriftBudget` 複製（重生後 `dynamicPlan` 已清空，故存此）。0＝關閉 |
| `observerRole` | String | 執行語意偏離觀察者的角色 ID（重生時取 planner 的角色）；空值不寫入 JSON |
| `workPlan` | JsonNode | 已核准的工作計畫（planner 產出）：重生後供觀察者取各工作項 `objective` 與 `final_goal`；空值不寫入 JSON |
| `workOrders` | Map&lt;節點,`CentralDispatch.Order`&gt; | 集中派工的最新工作單；含 issuer、node、role、objective、acceptanceIds、deliverables、completionCriteria、reason、rework、baseline、configuration、head、inputs。inputs 綁前置報告、補充、問題版本及受阻發現；沒有有效工作單時先回總控。受保護檔案分段的角色與起始 commit 於呼叫時由原單衍生，原單與稽核起點保留；已完成段落仍用 `delegatedParts` 記錄。空 map 不寫入，舊快照預設空 |
| `pendingDispatch` | String | 交總控整理的專業工作節點，核發工作單後清除；null 不寫入，舊快照預設 null |
| `approvalHead` | String | 核准當下的 HEAD |
| `executionContexts` | Map&lt;節點,`OperationPreflight.Evidence`&gt; | 沙箱預檢證據：`workspace`、`head`、`configuration`、`checkedAt`、`log`、`sha256` |
| `independentEvidence` | `IndependentVerifier.Receipt` | 獨立驗證收據：`head`、`baseline`、`configuration`、`startedAt`、`completedAt`、`commands[]`（每項含 `argv`、`exitCode`、`log`、`sha256`）；`docOnlyChanges`（2026-10-03 新增）非 null 表示純文件變更、依配置略過建置測試，此時 `commands` 為空並列出判定依據的變更檔案。**回滾到舊 JAR 會讀不了含此欄位的任務**。`e2eScreenshots`（2026-11-15 新增，Integer，null 時不序列化）：本輪實際跑了瀏覽器 E2E 時保留的截圖張數，檔案在 `verification-runs/<task>/e2e-screenshots/<head>/`，不是判定依據；舊 JAR 讀到此欄位同樣會失敗。`e2eVideos`（2026-12-04 新增，Integer，null 時不序列化）：同一輪保留的 WebM 影片支數，與截圖放在同一目錄；之前的收據沒有此欄位，讀到時為 null；回滾到舊 JAR 讀到此欄位會失敗 |
| `recoveryGrants` | Map&lt;節點,配置版本&gt; | 一次性的 verification 恢復授權 |
| `recoveryRevisions` | Set&lt;配置版本&gt; | 已用掉恢復授權的配置版本，同一版本不給第二次 |
| `remediationRecoveryGrants` | Map&lt;節點,commit&gt; | 人工修復後尚待使用的一次性 verification 授權；同時以 `recoveryGrants` 綁定配置版本 |
| `remediationRecoveryKeys` | Set&lt;配置版本:節點:commit&gt; | 已授權／使用的人工修復重驗 key，防止同一 commit 重放；CLI 未呼叫模型時才移除並還原授權 |
| `attemptHeads` | Map&lt;節點,commit&gt; | 各 workspace 節點最近一次真正開始執行時的 HEAD；人工修復重驗必須使用不同的新 commit |
| `migrationHistory` | List&lt;Snapshot&gt; | 歷次配置遷移前的完整舊快照（含核准新版釘選腳本前的快照） |
| `pendingScriptPin` | ScriptPinChange.Pending | 等負責人核准的釘選腳本改版：`operation`、`script`、`expected`（舊雜湊）、`actual`（新雜湊）、`head`；空值不寫入 JSON（2026-12-04） |
| `taskPins` | Map&lt;操作,ScriptPinChange.Pending&gt; | 任務專屬的已核准腳本。保留首次共用雜湊 `expected`、最後核准雜湊 `actual`、操作、路徑與核准提交 `head`。回復原值時移除，配置遷移時移除不再相符的候選。僅作版本紀錄，共用發布結果看稽核。舊快照預設空，不從歷史推定核准。空集合不寫入，已有此欄位的快照不可交給不認得欄位的舊版讀取。 |
| `approvedPinHeads` | Map&lt;操作,commit&gt; | 各釘選操作上次由負責人核准的 commit；核准卡的差異統計從這裡算起，Slack 不傳送原始差異。空值不寫入 JSON（2026-12-08） |
| `pinReviewed` | Set&lt;String&gt; | 已預審過的釘選腳本版本（`操作@新雜湊`），同一版本不重審。空值不寫入 JSON（2026-12-08，`autonomy.scriptPinReview`） |
| `pinReviewOutcome` | ScriptPinReview.Outcome | 最近一次預審結果（`ready`、`summary`、`gaps`、`coverage`），附在核准卡上；核准後清除。空值不寫入 JSON（2026-12-08） |
| `dialogue` / `dialogueRole` / `parentId` | boolean / String / String | 對話模式旗標與目標角色、母任務 |
| `assignments` | Map&lt;節點,Assignment&gt; | 目前有效的自主派工或同一固定角色交接；Assignment 含 source、node、role、reason、instruction；續跑沿用，不修改配置原 role |
| `assignmentHistory` | List&lt;Assignment&gt; | 依序保存每次自主派工決定，最多 256 筆；缺欄位的舊快照初始化為空 |
| `successor` / `continuationOf` | String / String | 承接成的新任務／本任務承接自哪個任務 |
| `spinoffs` | Map&lt;項目序號,任務編號&gt; | 純詢問結束後以「開成新需求」按鈕從最後報告的 `out_of_scope` 開立的任務（序號從 1 起，最多 5）。用來防止同一項重複開立（2026-10-03 新增） |
| `spinoffOf` | String | 本任務由哪個任務的純詢問發現開立；不沿用該任務的核准、工作區或結論（2026-10-03 新增） |
| `githubIssue` | object | 2026-11-08 新增，null 不寫入。來源 GitHub issue 與釐清狀態（`owner`、`repo`、`number`、`url`、`author`、`awaitingReply`、`askedCommentId`、`askedTransitions`、`clarifyRounds`、`closed`），見 [GitHub issue 接單](/docs/github-issues) |
| `skillProposal` | object | 2026-11-11 新增，null 不寫入。本任務是由哪個任務的審查提案開立的 skill 任務（`sourceTask`、`name`）；有值時本任務的審查不再提案，並計入 `maxOpenProposals`，見 [專案 skill 索引與提案](configurable-team.md#專案-skill-索引與提案) |
| `skillProposalTask` | String | 2026-11-11 新增，null 不寫入。本任務的審查提案已開立的 skill 任務編號，防止重複開立 |
| `browserE2eSetup` | String | 2026-11-15 新增，null 不寫入。本任務是由哪個任務的瀏覽器 E2E 詢問開立的安裝任務；有值時不再詢問，並用於避免同時開兩個安裝任務，見 [瀏覽器 E2E 驗收](browser-e2e.md) |
| `browserE2eOffer` | object | 2026-11-15 新增，null 不寫入。測試計畫的瀏覽器 E2E 詢問（`reason`）；`setupTask` 有值代表負責人已同意並開出安裝任務 |
| `roleOverrides` | Map&lt;節點,角色&gt; | 整節點改派（舊行為）實際執行的角色；同一任務重跑沿用。分段改派上線後新任務不再寫入（2026-10-04 新增，回滾風險同上） |
| `delegatedParts` | Map&lt;節點,DelegatedPart&gt; | 分段改派的候選收據：`role`、`startHead`、`head`、`files`、`summary`（最多 2000 字）、`inputDigest`（2026-11-06 新增，相關需求／配置／計畫／問題與真人補充的指紋）。返工保留收據，指紋相同且 Git 物件內容不變、目標無未提交變更才沿用。舊資料無指紋時維持同輪續跑行為。新版寫入此欄位後舊 JAR 無法解析，回滾須保存新增資料並成套處理備份 |
| `prUrl` / `publishedHead` | String | 發布結果。PR 衝突同步推回後，`publishedHead` 改成推回的 commit |
| `pullRequestSync` | `PullRequestSync.Round` | 2026-10-23 新增，空值不寫入 JSON。進行中的 PR 衝突同步輪：`round`、`prNumber`、`baseBranch`、`baseSha`、`parentHead`（上次推上 PR 的 commit）、`conflicts`、`trigger`、`autoPush`、`transitionsAtStart`、`startedAt`；推回後清除 |
| `baseSync` | `BaseSync.Round` | 2026-10-24 新增，空值不寫入 JSON。實作節點動手前同步最新基準時有衝突、尚待該節點解完的合併：`node`、`baseBranch`、`baseSha`、`parentHead`（合併前的 commit）、`conflicts`、`startedAt`；系統核對通過後清除，重新建立工作區時清除。新版存過有值的任務回滾到舊 JAR 會讀不了 |
| `pullRequestSyncRounds` | int | 2026-10-23 新增，0 不寫入。已開始過的同步輪數（合併前失敗也算），上限為目前配置的 `pullRequestSyncRounds` |
| `pullRequestClosed` | boolean | 2026-10-23 新增，false 不寫入。GitHub 回報 PR 已合併或關閉，之後不再查詢。2026-11-06 起已合併的任務同時轉 `COMPLETED`；舊版只設此旗標而停在 `PR_CREATED` 的任務，新版每個服務程序補查一次 |
| `pullRequestNotice` | String | 2026-10-23 新增，空值不寫入。已說明過的 PR 狀態（`pushed:`／`confirmed:`／`mismatch:`／`exhausted:`／`failed:` 開頭），同一狀態只發言一次 |

2026-10-17 `IndependentVerifier.Receipt` 新增可為 null 的 `decisions`、`changedFiles`、`taskId`（見 [engineering-workflow](engineering-workflow.md)「依變更檔案只跑相關指令」）：
`decisions[]` 與配置指令一一對應，每項含 `index`、`argv`、`action`（`RUN`／`SKIP`／`REUSE`）、`reason`、`matched[]`（最多 20 個命中檔案）、
`fingerprint`、`log`、`sha256`（RUN／REUSE 才有）、`sourceHead`（REUSE 的來源 commit）；有 `decisions` 時 `commands[]` 只列本輪實際執行的結果。
`changedFiles` 最多 500 個；`taskId` 供發布前重算。舊收據三者為 null，沿用 `commands[]` 逐一核對。
新版 v2 快照以 assets 的 `approved-qa-handoff` 標記交接契約。verification 可附 commandGroups 與 junitDirectories。歷史項目可附 caseSummary，逐案摘要存於雜湊涵蓋的驗證日誌。

逐案索引 v3 的 JSON 以 `checks[].index.reports[]` 對應各份報告，每份包含 `xml` 雜湊及 `cases` 三欄陣列清單（類別雜湊、案例雜湊、是否略過）。啟用時會改變對應指令的指紋，舊文字索引與空摘要不沿用。
驗收與審查的 `verification-evidence.json` 是從收據、日誌與內部產物產生的查閱檔，不新增資料表。
啟用內部交付的新快照在 assets 保存 `artifact-inspection-v1=1`。`project.autonomy.internalDelivery.artifacts[].inspection` 可省略，省略時不序列化。新快照預設 `DIGEST`，明列 `ZIP_DIRECTORY` 可提供中央目錄。舊快照未帶標記時保留既有檔頭辨識。
其中 `verifierProfile` 描述獨立執行器的隔離方式、作業系統、架構與服務 JVM，不能用來推定專案實際選用的 JDK 或套件版本。

`FlowRun` 新增 `verificationHistory`：List&lt;`VerificationPlan.HistoryEntry`&gt;，每項 `argv`、`fingerprint`、`configuration`、`head`、`log`、`sha256`，
最多 20 筆；缺欄位的舊資料初始化為空。**回滾到舊 JAR 會讀不了含這些欄位的任務**，須配合部署前 DB 備份。

2026-10-10 `IndependentVerifier.Receipt` 新增可為 null 的 `fileComparison`：
`base`（固定 Git 基準）、`head`、`planDigest`（所有已保存測試計畫的雜湊）、`files[]`（`path`、`before`、`after`，後兩者為 Git mode／blob ID）、
`log`（系統比較結果 JSON）及 `sha256`。未引用內建比對的舊計畫保持 null。
計畫情境新增 `unchanged_paths` 字串陣列，配合 `operation_ids` 的 `compare-unchanged-files` 使用；舊計畫缺欄位仍可讀取。

`snapshot.definition.project.jsonAdditionsComparison` 為選填 Boolean，省略時停用。
`IndependentVerifier.Receipt.jsonAdditionsComparison` 包含 `base`（承接鏈最初任務 ID 與固定 Git commit）、`head`、
`planDigest`、`checks`、`log` 及 `sha256`；未用此操作時省略。保存新設定或收據後，回滾前須核對舊 JAR 是否能讀取新欄位。

:::danger

**新版保存 `comparisonBase`／`fileComparison` 後不可直接換回不認識欄位的舊 JAR**；回滾須配合升級前 DB 備份評估，不覆蓋升級後任務。

:::

:::danger

**回滾風險**：`TaskStore` 以預設 ObjectMapper 讀 `flow_run.data`，未知欄位會拋錯。新版寫入的欄位
（例如 `spinoffs`、`spinoffOf`）對舊資料相容（缺欄位取預設值），但**回滾到不認得這些欄位的舊 JAR 後，
讀這些任務會解析失敗**。回滾前先確認沒有任務寫入新欄位，或一併處理資料。

:::

相關文件：[configurable-team.md](configurable-team.md)、[engineering-workflow.md](engineering-workflow.md)、
[plan-approval-buttons.md](plan-approval-buttons.md)、[cross-project-execution.md](cross-project-execution.md)。

### task_remediation

QA 受阻後的 PM 派工狀態，對應 `com.zipe.aiteam.task.Remediation`。
不取代原本的 PM 與 QA 計畫。流程見 [pm-triage.md](pm-triage.md)。

| JSON 欄位 | 說明 |
|---|---|
| `taskId` | 對應 `task.id` |
| `phase` | 目前派給誰。`active()` 認得的值：`pm_triage`、`backend`、`qa`、`code_review`；其他值視為已結束 |
| `repairs` | 已修復次數，上限 `Remediation.MAX_REPAIRS`（2） |
| `context` | 派工說明 |

收斂後由 `clearRemediation()` **整列刪除**，所以沒有紀錄不代表沒發生過派工——
要查歷史得看 `audit_log`。

---

## 階段產出：stage_attempt 與 stage_result

兩張表都由 `TaskStore.saveStage()` 在同一次呼叫裡寫入，差別是保留策略：

- `stage_attempt`：**每次保存階段產出**都新增一列，含被後續重做覆蓋的產出。執行在交出結果前就中斷時，依稽核、派工紀錄與 checkpoint 查核。
- `stage_result`：只留**最新**一次，`(task_id, role)` 唯一。

用獨立資料表而非在 `task` 加欄位，這樣新增角色不需要改 schema。

### stage_attempt

| 欄位 | 型別 | 說明 |
|---|---|---|
| `id` | INTEGER PK AUTOINCREMENT | 也是執行順序 |
| `task_id` | TEXT NOT NULL | 對應 `task.id` |
| `role` | TEXT NOT NULL | 角色名稱，取值由 teams 配置決定 |
| `session_id` | TEXT | 該次執行的 runtime session |
| `result` | TEXT | `structured_output` 的 JSON 原文 |
| `completed_at` | TEXT NOT NULL | 完成時間 |

保留歷次產出供事後查核。`TaskStore.serviceHistory` 也會查詢同頻道、同服務目標的 `SERVICE` 節點歷史報告，
排除本任務並最多取最近 12 筆。這些歷史報告提供服務脈絡，當前流程是否可往下走仍由 `flow_run` 裡的有效證據判定。

### stage_result

`result` 保存節點建立當下 schema 的完整結構化報告。新建 v2 任務的需求報告含
`requirements[].acceptance_items[]`（`id`、`criterion`、`dimension`）；測試計畫情境含
`acceptance_ids[]` 與 `counterexample`。舊任務的配置快照仍依舊 schema 解析，資料庫不回填
這些欄位；若要採用新版規畫契約，必須建立新任務或走正式配置遷移，不能直接改歷史 JSON。

| 欄位 | 型別 | 說明 |
|---|---|---|
| `task_id` | TEXT NOT NULL | 與 `role` 合為主鍵 |
| `role` | TEXT NOT NULL | legacy 為 `pm` / `architecture` / `backend` / `qa`；v2 由配置決定 |
| `session_id` | TEXT | 供重做時 `--resume` 續接 |
| `result` | TEXT | `structured_output` 的 JSON 原文。還原成 `JsonNode` 放進 `Task.stages` |
| `cost_usd` | REAL | 該階段花費（USD）。`Task.totalCost()` 把非 null 的加總後顯示在 Slack |
| `elapsed_sec` | INTEGER | 該階段耗時（秒） |
| `completed_at` | TEXT NOT NULL | 完成時間 |

這張表保存每個節點最新的完整回報，包含尚未被流程採納的結果。`stage_attempt` 保留歷次回報；
`flow_run` 的 `receipts` 和 `blockedFindings` 則用於目前的流程判定與交接。
Slack 的階段回報預設只貼判定／摘要／阻礙／建議後續，可用「補充 #&lt;ID&gt; 檢視完整報告 [節點]」讀取最新回報，
或設 `AI_TEAM_REPORT_DETAIL=full` 顯示完整內容。見 [INSTALL.md](INSTALL.md)。

---

## 直接查資料庫

```bash
sqlite3 ~/ai-team/ai-team.db ".schema"
sqlite3 ~/ai-team/ai-team.db "SELECT id,state,updated_at FROM task ORDER BY CAST(id AS INTEGER) DESC LIMIT 10"
sqlite3 ~/ai-team/ai-team.db "SELECT at,actor,action,detail FROM audit_log WHERE task_id='1014' ORDER BY id"
sqlite3 ~/ai-team/ai-team.db "SELECT role,cost_usd,elapsed_sec,completed_at FROM stage_result WHERE task_id='1014'"
sqlite3 ~/ai-team/ai-team.db "SELECT json_extract(data,'$.node'), json_extract(data,'$.activeNode') FROM flow_run WHERE task_id='1014'"
```

服務執行中請只做唯讀查詢。直接改 `task.state` 或 `flow_run.data` 會繞過狀態機與閘門，
記憶體中的任務也不會同步——要改狀態請用 Slack 指令。


## 2026-10-10：服務建置與指定腳本快照

TeamDefinition.Project 新增選填 serviceTarget：name（目標名稱）與 checks（檢查名稱 → operation_id）。Operation 新增選填 scriptSha256。
舊快照缺欄位解析為 null，既有開發流程維持不變。新節點 Gate.SERVICE 與 schema service.json 保存在 snapshot.definition／assets，
報告仍寫 stage_result 與 flow.receipts；沒有新增資料表或改寫舊需求。
服務報告含 target、service_status、product_code_changed、checks（name、operation_id、acceptance_ids、status、exit_code、evidence）、uncertainties，
共用 execution_status／failure_report／human_decision 仍由執行器補 schema。
選用停機路線時，需求 route=stop 對應服務報告 STOPPED。固定執行器將已驗證的提交腳本雜湊寫在 operation-jobs 頂層 runner_sha256。OperationJobs 只從本機紀錄帶入該值，不採信遠端結果中的同名欄位。舊紀錄缺此值不可當作停機證據。
新版本可讀舊資料；舊 binary 不認 SERVICE 與新欄位。新快照寫入後不能只回滾 JAR，必須使用相容程式或在維護期間還原相符備份，且不得覆蓋其後新任務進度。


## 2026-10-10 skill 快照欄位

`flow_run.data.snapshot.definition.nodes.*.skills` 為選填字串陣列；相對路徑與對應的 Markdown 全文分別存於 definition 與 snapshot.assets，納入 revision。旧資料省略時為 null，不需改 DDL。
新快照不能交給不認識 skills 欄位的舊 JAR。部署回滾仍須依既有流程處理 DB 相容性；不能擅自修改任務資料或刪除此欄位。

## 2026-10-12 計畫報告欄位

新 plan schema 的 `protected_path_changes` 是最多 100 個明確相對檔案的陣列，無改派則 []。
保存於 `receipts` 的 TEST_PLAN JSON，納入既有計畫雜湊／核准版本，沒有新增資料表或 FlowRun 欄位。
僅供實作前置計畫宣告需跨 runtime 改派的修改範圍，不包括唯讀與禁止修改檔案；實際變更需同時符合清單與配置白名單。
舊報告缺此欄位仍可解析，但不從文字自動推測新的分段改派；舊快照需更新 schema／計畫或承接新任務。


### 2026-10-19 部署脈絡

stage_attempt 現在也供 TaskStore.serviceHistory 查詢同頻道、同目標 SERVICE 歷史報告（最近 12 筆，排除本任務）；以當時 flow_run 的節點 gate 核對，不把分流摘要當服務收據。未新增資料表或序列化欄位。

## 工作區外的長作業 journal（2026-10-20）

本次不新增 SQLite table、Task.State 或 FlowRun 欄位。OperationJobs 讀取實例 AI_TEAM_HOME/operation-jobs/&lt;task&gt;/&lt;id&gt;.json；標準 workspaces 佈局下 Python executor 由 workspace 的 home 定位同一路徑。journal 在模型工作區外，由固定執行器原子保存；工作區服務部署目錄（例如 docs/docker/sit/.agent-service/）的請求／收據是工具交付通道，不取代可信 journal。

| journal 欄位 | 用途 |
|---|---|
| version／id／task／node | version=1；檔名須等於 32 位小寫十六進位 id.json；綁原任務與 activeNode |
| action／target | 固定操作及登錄目標 |
| source_head／source_sha256 | 當前 Git HEAD；start 封裝 SHA256，其他操作可為 null |
| state | QUEUED、RUNNING、SUCCEEDED、FAILED、UNCERTAIN；前兩者與 UNCERTAIN 均為待對帳 |
| updated／deadline | Unix epoch 秒，與 SQLite 的 ISO-8601 TEXT 時間不同；executor 建立作業時 deadline 為當下加 7200 秒 |
| result／verified／error_kind | 固定執行器的驗證結果、可信標記與結構化原因；SUCCEEDED 必須 verified=true，結果 id／action／target／digest 與 journal 一致，exit_code 為整數且為 0 |
| launched／next_poll_at／cancel_requested | Python 執行器使用的提交、輪詢及取消追蹤欄位；不是新的 FlowRun 欄位 |
| remote_accepted／entry_unavailable_since | 目標受理狀態。新建為 false，執行中或已驗證執行結果為 true，只有未確認回覆時可為 null，舊紀錄缺欄位視為未知。目標確認受理前已取消時為 false。後一欄記錄入口持續無法執行的起始時間。目標從未受理且入口失效滿 60 秒時改 FAILED、error_kind=TARGET_ENTRY_UNAVAILABLE，見 [SSH 直連部署](direct-ssh-deployment.md#持久長作業恢復) |
| cancellation_receipt | 選用。目標確認受理前已取消的回覆，含 id、target、state、exit_code、error_kind 與 accepted。此時作業記為 FAILED、OPERATION_CANCELLED、exit 130、verified=false，不能當作腳本執行證據。 |

OperationJobs 只讀取同 task／node／目前 HEAD 的有效記錄，拒絕 journal 基底／任務目錄 symlink、非一般檔案、非預期檔名、單檔超過 65536 bytes；每次最多讀取排序後 256 個檔案。無法讀取時保留現場並拋錯，不猜測部署結果。FAILED 終態也須有對應且非零的整數 exit_code；UNCERTAIN 不等於已失敗。

沙箱 E2E 使用原有收據與操作 journal。系統在部署收據加 `_sandbox_e2e_deployment`，固定執行器於 QA 作業保存該次 `deployment_generation`。驗收通過時由系統加 `_sandbox_e2e_receipt`，保存作業 ID、部署識別與 HEAD；2026-12-04 起另有 `screenshots`、`videos`（執行器取回到 `operation-artifacts/<task>/<job>/` 的張數，不是判定依據，舊收據沒有這兩個欄位）。操作 journal 的 sandbox QA 作業另記 `artifacts`（取回狀態 `DONE`／`FAILED`／`NONE`、檔名與嘗試次數）。使用既有 JSON，無資料庫遷移。

2026-12-08 起，系統沿用前次沙箱部署時（`serviceTarget.deployUnaffectedPaths`，見[工程流程](engineering-workflow.md#延後驗收與沿用前次結果2026-10-23)），部署收據保留原 `_sandbox_e2e_deployment`，另加 `_sandbox_e2e_carried`：`head`（服務實際部署時的 commit，啟動收據以它查 journal）、`start_job`、`changed`（之後變更的檔案，最多 50 個）；`FlowRun.heads` 中部署節點記目前 commit。部署節點真的執行完成時系統移除此欄位，agent 自行寫入的不算。舊收據沒有此欄位。

`approved-qa-handoff` 值為 `v2` 的新快照可在沿用部署的副本中將符合交接條件的新增問題附加到 `issue_checks`，保留 `OPEN` 及原 `issue_revision` 的證據，副本綁目前問題版本。既有欄位及資料表不變，`v1` 或無標記的舊快照不補列。

流程也用 `systemRetries` 的 `<節點>#rejected:<摘要>` 記錄相同輸入及閘門退件次數，`#document-plan-expanded` 表示實際變更超出純文件範圍，本任務須採完整計畫。團隊快照的 `project.verification.allowDocumentPlan` 未填為 false，預設不序列化。

技術交接沿用 `systemRetries`。鍵 `<節點>#failed-method:<摘要>` 累計已受阻方法，`<節點>#drift:<摘要>` 標記已採納的同版偏差證據。摘要不包含角色名稱或模型判定理由，事件與實際方法另查稽核、派工及階段回報。兩者都不授予額外重試額度。沒有新增資料表。

FlowRun.systemRetries 沿用以下持久鍵。管理者單次沙箱預覽另記 `sandbox-preview:<完整 commit>`，用來拒絕同一任務、同一提交的重複派工；部署與審查使用既有 `owner-forward-*` 回路額度。
開 PR 前每收到一筆有效的問題回報，就遞增 `pr-feedback-revision`，用來辨識過期核准卡與輸入視窗。舊快照無此鍵時從 0 開始。`pr-feedback-pending` 在重新進入 PR 核准前阻止以文字指令直接開 PR。

- `<節點>#resolution` 記錄真人轉交前的技術重評。啟用資源查證時，`<節點>#resolution-format` 獨立記錄結構化資源查核補正。各鍵存在且值為 1 表示已用過，舊快照缺鍵視為未使用。
- `<節點>#requirements-<需求代次>-complete` 和 `<節點>#requirements-<需求代次>-supervise` 分別記錄送審前補件及最後送審前監督偏離後重送。需求代次取 `baselineHistory` 長度，兩鍵各限一次、缺鍵代表尚未使用。兩者不寫入 `requirementReviews`，監督呼叫另受任務共用額度限制。
- operation-checkpoint:&lt;fingerprint&gt;：同一結果只續一次。
- operation-timeout:&lt;fingerprint&gt;：同一逾時觀察只恢復一次。
- operation-timeout-total:&lt;node&gt;：同節點模型逾時恢復總數，上限 SystemFailure.RETRY_LIMIT（2）。
- deploy-verification:&lt;digest&gt;：部署前置驗收因同一問題清單原因受阻時，自動退回驗收一次。摘要包含部署、驗收節點、HEAD、需求基準、計畫與具體原因。
- &lt;審查節點&gt;#review-coverage：開啟 `autonomy.reviewCoverage` 時，審查的 `acceptance_checks` 不完整或不一致，系統已請同節點補齊重送一次；該節點報告逐項判定完整時移除（2026-12-08 起）。審查報告另由系統寫入 `_reviewed_head`（審查時的 commit），存在 `receipts`／`blockedFindings` 的報告 JSON 內，供下一輪列出變更檔案。
- #pin-review：開啟 `autonomy.scriptPinReview` 時，驗收腳本預審發現缺口、交回實作節點的次數（整個任務，上限 `ScriptPinReview.MAX_SEND_BACKS`＝2）；達上限後照原本停給負責人（2026-12-08 起）。
- &lt;QA 節點&gt;#sandbox-e2e-missing：沙箱 QA 回報時，這次部署代號下完全沒有 sandbox-e2e 作業，系統已請同一 QA 節點補跑重送一次（不經分流、不計次）；該節點通過時移除，之後部署再換代可再補跑一次（2026-12-08 起）。
- &lt;節點&gt;#gate-block：該節點最近一次受阻「只」因節點閘門（`FlowGates`）不通過，之後的系統核對都還沒跑（2026-12-07 起）。下游啟動前發現它的原始報告已重新通過閘門、工作區節點的 HEAD 等於它當時執行的 commit 時，系統自動恢復成有效契約（`ContractRecovery.automatic`），不停給人；節點通過、改因其他原因受阻或被恢復時移除。
- &lt;需求節點&gt;#decision-confirm：經系統路線回到需求節點、只為依負責人回覆確認待決問題的這一趟（2026-11-17 起）；存在時不要求核准需求變更、不清除基準與下游收據，完成時沿用原需求報告並移除此鍵。見 [PM 分流](pm-triage.md)。

fingerprint 由作業 id、state、sourceHead、errorKind 組合計算 SHA256，不含更新時間；不能靠 heartbeat／timestamp 變化取得新恢復額度。續原 activeNode 不新計次，原 visits／repeats／transitions 不歸零。

取消要求另存 AI_TEAM_HOME/operation-cancellations/&lt;task&gt;/&lt;id&gt;.json，含 version、id、task、node、requested_at、reason=user_interrupt；只要求取消原 pending job。獨立 heartbeat 為 AI_TEAM_HOME/operation-executor-heartbeat。目標 root 在 /var/lib/ai-team-service/ 保存 id.request、id.source、id.running、id.cancel 與 id.json 等作業證據；不要把 agent journal 與目標收據當同一份資料。

備份／換機須一併考量 journal、取消要求、原 task／flow_run、工作區 HEAD 與目標收據；只備份 SQLite 無法重建長作業證據，本文不宣稱現有備份腳本已自動涵蓋這些新目錄。重啟／取消／晚到收據的所有真實故障組合尚未全面演練。


## 服務追問診斷資料（非DB schema變更）

service-support/&lt;對話或service task&gt;/current.json是本次固定工具診斷：target、parent、observed_at、endpoints、healthy、repair_attempted、operations。endpoint含audience、url、probe_url、probe_origin、user_route_verified（Agent VM probe固定false）、http_status與healthy；operations保存受限SSH收據。health/diagnose/repair.json保存原id/action/target與result，repair另外持久attempts、最多兩次。

dialogue-evidence/&lt;對話task&gt;/deployment-evidence.txt保存已結案來源清理時的歷史脈絡，附明確「非產品repository」說明；獨立.git只供runtime對話資料夾運作，不是原程式或其commit。沒有改Task/FlowRun欄位或原始schema。備份需包含service-support及service-context才能保存診斷與入口對應。


### 持久診斷檢查點

新增非DB檔案service-support/<task>/job.json：version=1、task、parent、target、generation（transitions/visits/supplements，正式SERVICE另含來源HEAD及服務作業指紋）、started_at、deadline、updated_at、state（RUNNING/COMPLETED/FAILED）、phase。job.lock是Linux程序互斥；current.json新增task/generation，完成結果須匹配job身分與generation，進行中的舊結果不能當目前健康。repair-policy.json的fingerprint是diagnose證據SHA256，用於攔截相同證據下已失敗修復的原樣重試；原repair.json的ID/attempts仍是對帳與預算依據。沒有修改schema.sql或FlowRun序列化欄位。備份須包含以上檔案。

## 2026-11-15：project.browserE2e

TeamDefinition.Project 新增選填 `browserE2e`（`directory`、`offer`），寫在 flow_run 的 snapshot.definition；null 不寫入，未設定的配置 revision 與舊快照不變。
設定後快照的 `operations`、`cachePaths`、節點 `writablePaths` 與 `attachments` 已是展開後的內容。FlowRun 可能帶 `browserE2eSetup`／`browserE2eOffer`，
測試計畫收據在未就緒時多一個 `browser_e2e_offer` 欄位。舊 JAR 讀到這些未知欄位會失敗，回滾須搭配部署前 DB 備份。

## 專案 skill 使用觀察

快照 projectSkills 增加選填布林 learning 與選填字串 mirrorDirectory，缺值不寫入。舊版回滾前須留存啟用前的 DB。
`skill_usage` 以 scope、task_id、node、name 為主鍵，同一節點重報同名時保留最後一筆。scope 為團隊 id、專案名、儲存庫、頻道和目錄的 JSON 陣列 SHA-256。version 為 SKILL.md 文字 SHA-256，缺項 GAP 以短橫線表示。result 為角色自報 APPLIED（沿用）、ADAPTED（調整）、FAILED（使用受阻）、MISSED（漏用）、GAP（缺項）。不存正文，無自動清除。skillFeedback 在角色回覆後取出，不加入驗收收據。
`skill_read` 另記相同 scope 下的 task_id、stage、runtime、started（本輪開始時間）、name、version（來源 SHA-256）和 call_result（整次呼叫 OK 或 ERROR）。同一輪同一技能去重，只記索引中名稱符合提案格式且前後內容一致的成功讀取訊號，不保存全文，未設定自動清除。審查附上同範圍最近 8 筆。缺資料、格式不符、未回傳結果或事件檔超過 16 MiB 都可能漏記。讀取不等於採用，也不代表讀完每行。

審查時依 task.id 取當下狀態並彙整 agent_execution，缺紀錄時用量未知。觀察可來自後續未通過的回合，不作為驗證依據。

## 2026-11-11：project.projectSkills

TeamDefinition.Project 新增選填 `projectSkills`（`directory`、`proposals`、`maxOpenProposals`），寫在 flow_run 的 snapshot.definition；
null 不寫入，未設定的配置 revision 與舊快照不變。設定後存回的快照帶 `"projectSkills"` 鍵，FlowRun 也可能帶 `skillProposal`／`skillProposalTask`，
舊 JAR 讀到這些未知欄位會失敗，回滾須搭配部署前 DB 備份。審查收據（`receipts` 中 REVIEW 節點的報告）在開啟提案時多一個 `skill_proposal` 欄位。

## 2026-10-22：project.autonomy 與自主恢復記帳

TeamDefinition.Project 新增選填 `autonomy`（modelTimeoutRecoveries、maxTimeoutSeconds、verificationContinuations、requirementChangeOptions、
channelCommandRouting），寫在 flow_run 的 snapshot.definition；舊快照缺欄位解析為 null（不啟用）。新 JAR 存回的快照一律帶 `"autonomy"` 鍵，
舊 JAR 讀到未知欄位會失敗，回滾須搭配部署前 DB 備份（與 serviceTarget 相同）。2026-10-23 `autonomy` 新增 `deferUnverifiable`（boolean，缺欄位為 false），新 JAR 存回的 autonomy 一律帶此鍵。2026-12-08 同樣新增 `reviewCoverage`、`scriptPinReview`（boolean，缺欄位為 false）。
`snapshot.definition.project.autonomy.autoCreatePullRequest` 是首次自動開 PR 的布林授權。缺欄位為 false，false 不序列化，舊快照不回填。自動發布沿用 `approvalHead` 綁定提交，不建立真人核准紀錄。

2026-10-23 另新增 `pullRequestSyncRounds`（int，缺欄位為 0）與 `pullRequestSyncAutoPush`（boolean，缺欄位為 false），同樣一律帶鍵。
自主恢復的次數放在既有 `FlowRun.systemRetries`（Map<String,Integer>），鍵為 `autonomy-timeout:<節點>:<HEAD:未提交指紋>`、
`autonomy-timeout-total`、`autonomy-timeout-extended:<節點>`、`autonomy-verify:<commit>`；沒有新增 FlowRun 欄位或資料表。

## 2026-11-24：Operation.qaRehearsalOrder

`TeamDefinition.Operation` 新增選填整數 `qaRehearsalOrder`（1–8），保存在 `flow_run.snapshot` 的 definition 內；值為 null 時不序列化。
舊快照缺欄位解析為 null，不觸發 QA 配置試跑。試跑證據寫在 `<安裝目錄>/qa-rehearsal/<輸入摘要>/passed.json`，不進資料庫。
撤銷負責人結案（`TaskStore.reopenOwnerClosed`）沿用 `task.state`／`updated_at` 欄位與 `audit_log` 的 `OWNER_CLOSE`，沒有新增欄位。

## 自主處理紀錄

`project.autonomy.capabilityPlanning` 預設 false 且為 false 時不序列化。啟用後需求收據包含 `delivery_checks`，包含操作提案與比對後的操作 ID，隨基準一併計算摘要。舊收據不要求補 proposal。欄位見[必要驗收與操作核對](configurable-team.md#必要驗收與操作核對)。未改資料表。舊版程式不能讀取帶新設定的快照。

`TeamCatalog.load` 載入團隊檔時為缺少的 `project.autonomy.autonomousResolution` 補上 true。快照中的 true 會保留，false 不序列化。讀回既有快照時，缺欄位仍視為 false。開啟時工作圖報告可含 `preflight`，可升級節點的回報含 `resolution`。沿用 `FlowRun.systemRetries` 的 `<節點>#resolution` 記錄一次技術重評，資源查證的格式補正另記 `<節點>#resolution-format`，續跑不重設。無新增資料表。

## 專案經驗表

載入團隊設定時，若已啟用記憶、學習、檢索與資源管理，省略或設為 null 的 `experienceMemory.deliveryLearning` 會在計算版本前補為 `true`。明確的 `false` 會保留。讀取既有任務快照不補值，缺欄位仍視為關閉。符合條件的角色對話報告增加 `deliveryConcern`，可為 NONE、ACCESS、ACTIVATION、BEHAVIOR、EVIDENCE 或 OTHER。非 NONE 的交付回饋使用既有 `experience_obstacle.kind=DELIVERY_FEEDBACK`。來源為已結案的原任務，head 為交付版本，label 只含對話編號及類別，proof 綁定對話編號、提問摘要值和分類，terms 使用原需求詞彙摘要。沒有新增資料表或回填舊快照。

[分站移機演練](INSTALL.md#db-management)保留整庫及經驗關聯，重驗報告獨立存放，不更新 experience.state、事件、採用回饋或舊任務快照。

團隊快照另可含 `snapshot.definition.resources`，缺值時不序列化，欄位見[資源探索](configurable-team.md#資源探索與補裝)。啟用後階段輸出的 `resolution` 可含 `blocker` 與 `resource_checks`。代跑的探測、補裝與重探各自沿用原系統操作收據。輔助經驗查詢不新增使用紀錄。含新配置的快照不能交給不認識該欄位的舊版讀取。

七張表隨 schema.sql 建立，不回填舊快照。快照新增選填 `snapshot.definition.experienceMemory`，null 不序列化，缺欄位停用。含新欄位的任務不可直接換回不認識欄位的舊 JAR，升級前備份並保護新增任務與核准資料。

- `experience_inline` 每個 task_id 最多一筆，project 為專案範圍摘要，evidence 為獨立收據摘要。draft、review 為限長且過濾的 JSON，新格式含 `items`、`trace` 或 `decisions`、`omissions` 與 `confirmedUsage`，對應的 _node 與 _session 欄位分別保存節點及 session 雜湊，updated 為 Unix 秒。重新提案覆蓋舊審查。PR 等待合併時暫留。啟用學習的掃描會刪除超過 30 天的暫存。快照 experienceMemory.learningMode 缺欄位時沿用 BACKGROUND。LOW 不另存 CLI 對話。
- `experience_job` 的 WAITING 鍵由任務、階段名 WAITING 和事件摘要組成，摘要涵蓋配置版本、節點、轉移及到訪次數、受阻原因與審核版本及時間。沿用租約與兩次嘗試，過期、已離開等待或停用時 SKIPPED。DONE 僅表示完成資料比對，calls 為零。`experience_obstacle.kind=DIAGNOSIS` 保存遮蔽後待驗摘要，proof 對應工作與退件題號或節點。不得升格為驗收證據。
- 一般結案 `experience_job` 的 job 鍵由 task_id、phase、發布 HEAD 組成，project 為設定的 projectId。state 從 READY 到 RUNNING，再到 DONE、SKIPPED 或 EXHAUSTED。attempts、calls 計嘗試與已保留呼叫，lease 為到期秒數，reason 記結果，updated 為更新時間。
- 自動補學習以 `auto:<輪次>:<task_id>:COMPLETED:<HEAD>` 為鍵，phase 為 AUTO。每任務至多兩輪，每輪保留 calls=2，租約 900 秒，中斷不重領同輪。啟用時結案和補學習的 reason JSON 記錄 round、proof、configuration、checks、gaps 和 status（PENDING、VERIFIED、PARTIAL、EXHAUSTED），補學習完成另列 requested，失敗時保留請求及原因。依最高輪次查核，另見 audit_log 的 LEARNING_CHECK。工作 state 記錄排程是否結束，AUTO 停止時即使 state 是 EXHAUSTED 也要讀 reason.status 區分證據不足與預算耗盡。
- `reason.events` 以 A 加 audit_log.id、S 加 stage_attempt.id、U 加 experience_usage.id 保存事件與遮蔽摘要的 SHA-256。A 選 RECOVERY、REJECTED、ERROR、TOOL_DENIED、BRANCH_DECIDED、BRANCH_VERIFIED。S 取非空 JSON summary，排除本次覆核 session。U 只取同專案範圍的 APPLIED、ADAPTED。依識別排序，單項超過 800 字取前 500 及後 290 字。來源查詢逾 128 列、非空事件逾 96 項或文字總計逾 30,000 字時保留 overflow 缺項。
- `reason.coverage` 保存事件組、topic、reason、query、status、提案 index 或 existingId、系統解析的 experience 與 passed。NEW 對應已核准提案，EXISTING 重查既有經驗，SKIP 需具體理由，UNCERTAIN 表示證據不足，MISSING 表示遺漏或部分涵蓋。rechecked 記錄已用另一查詢補驗的檢索缺項。提案的 events 另存於 experience_source.review。
- 歷史補學習另建 `backfill:<task_id>:COMPLETED:<HEAD>`，phase 為 `BACKFILL`，單次直接進入 RUNNING，預留兩次呼叫，增量工作另用 `backfill:incremental:<task_id>:COMPLETED:<HEAD>`，須已有同版來源並另授權兩次。即使無提案仍覆核遺漏。排程不會重領，審查資料的 mode 為 BACKFILL。保留原 COMPLETED 工作。純文件的 evidence 仍為完整獨立收據的摘要，需另核對 Git 差異與檔案。
- `experience` 的 project 是專案 ID、儲存庫與頻道組合的 SHA-256。id 由此摘要與 content JSON 計算，初版 revision 為 1，維護修正會遞增版本並建立不同 id。state 有 CANDIDATE、REJECTED、VERIFIED、STALE、DISPUTED、SUPERSEDED、RETIRED、ARCHIVED，created 為建立時間。
- `experience_source` 以 job、experience_id 關聯來源。evidence 為獨立收據摘要，缺證據為空字串。review JSON 保存角色、session 摘要、HEAD、配置版本、輸入摘要、判斷及理由。新批次以 `index` 關聯各自的提案，`omissions` 保存覆核，`gaps` 記缺項識別、主題、優先度、依據與查詢詞，`query` 和 `resolves` 記逐項查詢和對應缺項，`reuse` 標示是否涉及重用。重用已核對時 `artifacts` 列來源任務、採用紀錄、配置、相對路徑、執行收據 SHA-256、目標及內容 SHA-256，未核對時記 `traceError`。無新增項時覆核結果記於工作 reason。
- `experience_obstacle.kind` 的 `SANDBOX_FAILURE` 表示角色執行紀錄中匹配配置指令且結束碼非零，`SANDBOX_RECHECK` 表示同輪失敗後再次匹配且結束碼為零。`proof` 是配置環境摘要、指令序位及結束碼的雜湊，不能取代測試結果。詳見[記憶機制](agent-memory.md)。
- `experience_obstacle` 與成功經驗分表。以專案摘要、來源任務、節點、配置、HEAD、種類及遮蔽後的 280 字摘要產生 `obs-` 開頭的 id。`terms` 存最多 96 個需求與摘要詞的雜湊，`proof` 是最近一次來源識別或報告的摘要，不能當獨立驗收收據。相同事件連續重送不重計，不同證據累加 `occurrences` 並更新 Unix 秒 `updated`。同任務、節點及配置取得報告後，以其摘要更新 `followup`，不表示問題已驗收。再度受阻會清除此標記。
- 同表的 `EXECUTED` 表示固定操作未被拒絕且結束碼為零，摘要含角色與操作名，proof 來自收據識別。`INDEXED` 表示工具交接的最終索引非空，且檔案全數通過路徑、大小與 SHA-256 檢查。摘要含角色、工具名與檔數，proof 來自索引摘要。兩者皆非交付或獨立驗收，統計失敗次數時須排除。採用紀錄留在 experience_usage，不據此建立 VERIFIED。
- `ADVISORY` 保存監督判定與意見摘要，`DISPUTE` 保存異議、驗收 ID 和該版對應題目的複核結果（契約項沿用整版結果）。兩者都是待查線索，不計為獨立執行失敗或成功驗收。來源回查 `flow_run` 的 `escalationHistory`、`requirementReviews`。
- `PREFLIGHT` 表示需求或操作預檢衝突，`REVIEW` 表示獨立審核退件，`OPERATION` 表示系統代跑非零結束碼，`BLOCKED` 與 `WAITING` 保留受阻及等待時的線索。角色回報中的原因仍是假設。保留原快照、稽核及執行紀錄以便追溯，不回填舊案。回饋記入 `experience_usage`，受阻線索與階段事實 revision 為 0。矛盾回饋停薦該 id，不會轉成已驗證經驗。線索清除後原使用紀錄仍保留。
- FlowRun.pendingExperience 以節點對應待追蹤的採用紀錄 ID 清單，空值省略。新提供的經驗預設 UNREPORTED，明確未使用才記 UNUSED。採用後可追蹤 STAGE_ADVANCED、STAGE_BLOCKED 或 STAGE_WAITING。低用量受阻提案可留 PROPOSAL 線索，不自動升格。
- `experience_usage.outcome` 在同節點再次檢索前，將仍待回寫的採用紀錄標為 `REENTERED_WITHOUT_RESULT`，表示未取得上一輪結果。明確回報 `NOT_APPLICABLE` 且有輸入指紋時可記 `SCOPE:<摘要碼>`，供同條件去重。兩者都不代表成功或失敗，舊資料無須回填。
- `experience_usage` 每次提供經驗一列，含 id、project 摘要、task_id、node、experience_id、revision、decision、detail、outcome、created。查詢以 QUERY、空經驗識別及版本 0 記錄，結果 MATCHES 加筆數。採用確認以 CONFIRMED 加收據摘要記錄。時間皆為 Unix 秒。

- `experience_event` 依 seq 排序，project、experience_id、revision 指定範圍與版本。action、previous、next_state 及 at 記處置與時間，空 next_state 代表嘗試紀錄。related 連到替代識別，usage_id 記最近觸發停薦的使用列，task_id、evidence 與 audit 記驗證任務、收據摘要、決策依據或錯誤類型。DELETE 事件保留內容摘要與識別以防重新寫入。封存期滿的交易刪除 experience 列、清空相關 usage.detail，移除來源及維護決策的理由文字，保留結構化事件與雜湊。維護設定省略時不寫入舊快照。

授權維運者可用唯讀連線依任務或經驗參數查核，不直接輸出來源內容。

```sql
SELECT seq,at,revision,action,previous,next_state,related,task_id,usage_id,evidence
FROM experience_event WHERE project=:project AND experience_id=:id ORDER BY seq;
SELECT j.phase,j.state,j.attempts,j.calls,j.reason,s.experience_id,s.evidence
FROM experience_job j LEFT JOIN experience_source s ON s.job=j.job
WHERE j.task_id=:task ORDER BY j.updated;
SELECT node,experience_id,revision,decision,outcome
FROM experience_usage WHERE task_id=:task ORDER BY id;
```

### 查核自主修正成效

使用唯讀連線綁定工作範圍內的 `:project` 和 `:task`。先依配置版本比較同類任務，再追查原始稽核。下列統計限保留期內有線索的樣本。節點前進、重送或角色採用都不能單獨認定為修復成功。

```sql
SELECT configuration,kind,count(DISTINCT task_id) tasks,
       sum(occurrences) events,sum(occurrences-1) repeats,
       sum(followup IS NOT NULL) advanced
FROM experience_obstacle WHERE project=:project AND updated>=unixepoch()-2592000
GROUP BY configuration,kind;

SELECT u.node,u.decision,u.outcome,o.kind,o.label,o.node source_node,o.configuration,
       o.task_id source_task,o.head,o.proof,o.followup
FROM experience_usage u LEFT JOIN experience_obstacle o
  ON o.project=u.project AND o.id=u.experience_id
WHERE u.project=:project AND u.task_id=:task ORDER BY u.id;

SELECT e.config_revision,e.call_type,e.node_id,e.role_id,count(DISTINCT e.execution_id) calls,
       sum(u.input_tokens) input_tokens,sum(u.output_tokens) output_tokens
FROM agent_execution e LEFT JOIN agent_model_usage u USING(execution_id)
WHERE e.task_id=:task GROUP BY e.config_revision,e.call_type,e.node_id,e.role_id;
```

`LIVE_REVIEW` 也涵蓋獨立五問審核，不可將全部呼叫算成監督介入。依節點、角色、時間及輸入紀錄識別呼叫，用 `audit_log` 比對監督觸發、複核結果、下一版五問判定及等待真人事件。查核介入是否有效時，要看同一缺口是否再次出現、必要操作是否仍衝突及獨立驗收是否成立。用量缺值保留未知，無樣本時不推論改善。

## 模型執行統計

三張表隨 schema.sql 新增，與任務快照分開。每個實例使用自己的資料庫。服務端選用收集，監控查詢唯讀。沿用實例資料存取及備份權限，只存識別、版本與計數，沒有原始回覆、憑證或 session。永久保存至管理者清理。

- `agent_metric_epoch` 的單列 id=1 保存首次啟用 UTC started_at 與 audit_boundary。每次啟動最多回補 5000 筆界線前正式 RUNTIME_CALL 候選，以唯一 audit_id 去重。HISTORY 只代表有稽核，時間是稽核時間、角色是紀錄者。缺欄位留空，不推算模型或耗時。
- `agent_execution` 每次呼叫一筆 UUID execution_id，task_id、node_id、role_id、runtime、requested_model、reasoning_effort、config_revision、call_type、gate、resumed、visit 描述呼叫當下狀態。STAGE、DIALOGUE、CONSULT、RULES、OBSERVER、LIVE_REVIEW（執行中唯讀複核）、LEGACY、EXPLAIN 分列。started_at、finished_at 為 UTC，elapsed_ms 以單調時鐘量測整次 runtime（含工具），reported_cost_usd 只記回報金額。RUNNING 在重啟時標 INTERRUPTED，不捏造結束時間；OK、ERROR、TIMEOUT、CANCELLED 為呼叫結果，UNKNOWN 表示歷史無法判定。只有中斷訊號或取消例外能辨認取消。
- `agent_model_usage` 以 execution_id、ordinal 關聯多模型或步驟。actual_model 只填提供者明示值。input_tokens、output_tokens、cache_read_tokens、cache_write_tokens、reasoning_tokens、model_cost_usd 分開，未知為 NULL。Codex 快取與推理可能已包含在輸入輸出中，請勿重複加總。Claude 優先採 modelUsage；opencode 逐 step_finish；Antigravity 缺用量時只保留呼叫。模型分項金額不與整次呼叫金額相加。
### 成效與配置

- `agent_outcome_event` 的 event_id 遞增，execution_id 唯一。流程完成報告判定後保存 event_type（ACCEPTED、RESEND、CONSULT、BLOCKED）、category（CONTRACT、PROTOCOL、FINDING、UNCLASSIFIED）、baseline、head、before_head、report_sha、independent、next_node 和 created_at。執行失敗未進入判定者不填補。FlowRun.metricExecution 僅在程序內關聯，不序列化。返工來源在唯讀查詢時依版本計算，不回寫原始任務。
- `agent_model_revision` 以 seq 排序。統計元件完成注入後、Socket Mode 開始阻塞前，比對各 role_id 與 node_id（空字串表示角色預設）的 runtime、model、effort，首次或要求值變動記錄 observed_at 與 revision。沒有觀測到的變更不推估。啟用統計及團隊設定後，應確認至少有一筆基準紀錄。
- `agent_price_estimate` 以 execution_id 唯一，保存 pricing_revision、estimated_usd。以回報模型優先，缺少時採指定模型。按 CLI 區分快取及推理計價，非零用量須有完整非負單價，未計入折扣與工具費。既有估價維持寫入時的結果。
- `agent_session_usage` 以 execution_id 關聯呼叫。session_hash 為 CLI 名稱、NUL 及 session ID 的 SHA-256，無識別時為 NULL。pricing_note 記錄估價依據或缺漏原因。原始 ID 不寫入統計，舊資料不回補。

## 獨立管理中心資料庫

[管理中心](/docs/management-center)的 `management-center/src/main/resources/schema.sql` 獨立於任務庫。instance_state 依實例 ID 保留當前世代、憑證與最後心跳，blocked_cert 保存已撤銷指紋，management_job 記錄操作者、目標、世代、期限和收據，management_audit 逐筆保存登錄、停止、撤銷與工作事件。時間使用 Unix 秒。實例端的 database-backups/operations.db 以工作 ID 保存待送或已送結果，與任務庫分開保護。移機前先核對尚未結束的作業。

## 固定操作的來源核對

系統在 system-operations 下保存受保護的 JSON 與日誌。本輪有實作監控起點且啟用 evidenceRecovery 時，已進入執行前取證的操作寫入 version 2，增加 configuration、contract、before、after。前後物件含 head、source，取證失敗時以 unavailable 記錄例外類型。舊版與執行前拒絕的收據不會被補造來源。交接索引從當輪與快照內歷史參照的收據及日誌即時產生。歷史項目標記 previous 並重核摘要與原契約，same_contract 表示契約是否相同。details 的 switches、argc、argv_sha256 與 output_events 僅提供有限的查證依據，不另存入原收據。詳見[判讀方式](agent-supervision.md#補證及受阻分流)。
經驗障礙表 experience_obstacle 的 kind 新增 TOOL_LIMIT，proof 存執行器與工具集合識別的摘要，followup 仍只代表節點前進。沒有新增資料表。
