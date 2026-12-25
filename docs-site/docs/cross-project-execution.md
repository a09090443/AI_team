# 跨專案執行契約

新任務在各專案一律保護根目錄及子目錄的 `AGENTS.md`。沙箱對既有規範檔釘選唯讀，寫入後另核對 Git 變更與工作樹，包含新增、刪除及改名。分段改派不授予修改規範檔的權限。詳見[配置式團隊](configurable-team.md)。

## 目標與範圍

不同專案用配置宣告建置、測試、文件操作；引擎不以專案名稱、npm 或特定角色名稱
決定權限。本版涵蓋配置式流程；legacy 管線維持舊行為，不假稱已套用新契約。
採單一中央工作佇列、每任務固定配置快照，沿用 Java／SQLite／外層 systemd 沙箱。

```text
專案操作契約 → 靜態驗證 → 各階段沙箱預檢 → Agent → 版本化交接
                                          ↓
                          計畫核准（依配置）→ 獨立驗證 → QA → 審查 → 依快照自動或人工核准發布 PR
```

工作區與权限是不同維度：已有任務工作區時，唯讀 PM 仍查該副本，但不能寫入。
工作區失蹤、路徑不符、symlink 或舊 session 指向不同目錄時停止，不退回主 repo。
交接包含工作區、目前 commit、配置版本；不是以 agent 自陳判定產物有無。

## 操作契約

`project.operations` 是選填物件；各操作包括 `nodes`、`directory`、`argv`、`writes`，以及選填 `scriptSha256`、`qaRehearsalOrder` 和 `isolatedBuild`。
`isolatedBuild: true` 只用於系統代跑的 WORKSPACE 實作建置驗證，副本可刪除重建目錄，產物不回寫。詳見[隔離建置驗證](local-test-capabilities.md#隔離建置驗證)。
目錄與寫入需求均相對於 repo 根目錄。以下只是配置片段，節點及工具須另有宣告：

```json
{
  "operations": {
    "docs-build": {
      "nodes": ["implementation"],
      "directory": "doc-site",
      "argv": ["npm", "run", "build"],
      "writes": ["doc-site/build", "doc-site/.docusaurus", "llms.txt", "llms-full.txt"]
    }
  },
  "requirePlanApproval": true
}
```

同一形式可宣告 Maven、Node 或其他工具；宣告**不會自動增加角色工具權限**。
`nodes` 可用 `template:<範本 ID>` 指向有工作區的可寫實作、限寫服務或限寫驗收範本。核准工作圖後，操作 ID、指令、寫入範圍與腳本雜湊沿用原值，範本引用換成採用該範本的工作項。操作若同時用於獨立服務與動態部署，可同時列出具名服務節點及部署範本。具名節點的操作只會留在原本保留的節點，模型取相同名稱不會取得該操作。
`requiredTools` 仍列必要執行檔，`cachePaths` 列已核准的快取。
Java＋文件網站與 Node 範例均已加入契約。新專案仍需管理者盤點其必要操作，
本版不會從 README 或模型輸出自動推導、安裝工具、開放權限。

靜態檢查拒絕 shell 表達式、越界路徑、未知節點、唯讀寫入及未宣告工具。
直接執行固定腳本時用 `["bash", "scripts/example.sh"]`，必填小寫 64 位 `scriptSha256`，並於 requiredTools 宣告 bash。[停機與查核](service-delivery.md#停止既有沙箱服務)與沙箱 E2E 可經由既有 Python 執行器驗證指定的已提交 Runner，見[沙箱 E2E](browser-e2e.md#使用已部署的沙箱驗收)。
不接受 `-c`、額外參數、絕對路徑或 `..`。派工前核對腳本實際 SHA256、禁止 symlink，並在可寫階段將檔案釘選唯讀。任務依需求修改了釘選腳本時，agent 不能自行更新雜湊；驗收前會停下請任務負責人核准新版，見[釘選腳本改版的核准](browser-e2e.md#釘選腳本改版的核准)。
負責人核准的驗收腳本雜湊先保存在任務快照，其他新任務須等 PR 合併、發布證據與最新遠端基準核對通過後才使用新版。共用服務節點按[本輪服務目標](service-delivery.md#啟動時為何會檢查停止腳本)選取要核對的操作。仍由同一外層沙箱執行，不擴大權限。
這不改變 project.verification.commands 禁止 shell 的獨立驗證政策。
`project.verification.commands` 也支援 `${teams}` 展開為團隊配置目錄，可指向管理者隨 teams 部署的固定驗證程式；不是模型產生的指令。
規劃與測試計畫先核對目標專案的既有建置或測試入口。情境可在 `operation_ids` 引用系統列出的 `project-verification:1` 等 ID，號碼對應本任務已固定的 `project.verification.commands` 順序。系統從 repo 根目錄依配置執行指令並產生收據，驗收依收據及輸出核對條件。這些 ID 只用於測試計畫引用，角色無法藉此取得執行權限。沙箱 E2E 配置已排除的本機 E2E 指令也不提供此引用。
QA 的本機固定操作可用 `qaRehearsalOrder` 指定試跑順序。試跑沿用該節點的寫入政策，正式驗收仍須跑本任務的測試計畫。見 [QA 配置試跑](baseline-verification.md#接入部署後-qa-時的試跑)。

若計畫指定獨立驗證 ID 且已有執行或重用收據，驗收操作清單會排除未在計畫另列、根目錄及 argv 相同的普通角色操作。
釘選腳本、隔離建置、指定試跑順序、不同旗標或不同工作目錄的操作仍保留。這項篩選不改 CLI 或沙箱本身的授權。
角色環境與獨立環境結果矛盾時，保留各自的版本、工具鏈、沙箱及失敗階段交給分流判斷。不可將建置環境初始化失敗直接當成產品缺陷。

### Gradle／Maven 範例 JAR 驗證

內附通用 `teams/scripts/verify-gradle-jars.py`，所有產品路徑由 argv 提供，例如：
`["python3", "${teams}/scripts/verify-gradle-jars.py", "target/qa-jars", "examples"]`。
它從 Git 追蹤與未忽略的新檔案中找到配置根目錄內的 Gradle／Maven 專案，複製到獨立暫存目錄後逐一執行 `gradle --no-daemon jar` 或 `mvn -B package`，
檢查輸出 ZIP 完整性、至少一個 class，並拒絕 Boot layout。缺專案、缺產物或建置失敗都以非零結束碼停止；不代表已完成上傳或動態呼叫驗證。
需要保留已驗證 JAR 時，在獨立驗證指令加 `--retain`，工具會在輸出目錄的 verified- 隨機子目錄依子專案保留副本，再驗證保留檔。預設會清除暫存建置目錄。詳見[內部交付](engineering-workflow.md#內部交付)。

QA 操作可在相同 argv 加 `--offline`，並將輸出目錄列入 `writes` 與節點 `writablePaths`；實作先跑可連網版本準備依賴快取。
`requiredTools` 仍須宣告 python3、git、gradle、mvn，角色工具白名單仍須授權相同固定操作；JDK toolchain 必須滿足各範例建置設定。
若設 `commandScopes`，範例根目錄對應這條獨立驗證指令，不得只列為 QA 專屬後宣稱封裝已通過。
目前 argv 為簡單、無空白／shell 特殊字元的參數；複雜命令不自行降級成 shell。
`writes` 是操作需求，不是新的權限來源，也不代表列出所有執行中副作用。
建置工具若會刪除並重建整個輸出目錄（例如靜態匯出），只把該目錄掛成可寫仍可能在 `rmdir` 時得到 `EROFS`：刪除目錄會變更其父目錄。
請把同一提交的建置來源放在專用暫存目錄，讓該暫存目錄可寫，依核准順序在其中執行檢查；原始工作區維持既有限權。
驗證配置時至少連續建置兩次，並確認第二次也產出預期檔案，才能覆蓋清理既有輸出的路徑。

操作 ID `inspect-content` 為系統保留：它是所有 v2 測試計畫／驗收可引用的內建「讀已提交檔案內容」驗收方式，
不是指令、不進 `OperationPreflight`，配置宣告同名操作會被拒絕。語意與限制見 [qa-scenario-workflow](qa-scenario-workflow.md)。

`compare-unchanged-files` 同樣為保留的 v2 內建操作，計畫以 `unchanged_paths` 宣告指定檔案，
系統執行 Git 物件比對並產生收據，不授予模型新指令權限；語意與邊界見 [QA 情境流程](qa-scenario-workflow.md)。

`compare-json-additions` 是由 `project.jsonAdditionsComparison` 啟用的保留操作。它只讀固定版本的 Git 檔案，由系統執行，
可在計畫宣告允許新增的 JSON 陣列項目。不可在 `project.operations` 以同名自訂命令覆寫。

## 各階段預檢與證據

`OperationPreflight` 在呼叫模型前：

1. 核對角色 CLI 白名單是否包含已宣告指令（未知 runtime 預設拒絕）。
2. 核對操作目錄、可寫路徑、唯讀 pins、快取目錄及 symlink。
3. 在與該角色相同的 systemd 沙箱政策中執行固定唯讀 probe：Git HEAD、工具存在、
   目錄存在，以及 `test -w`。不執行建置、不呼叫模型、不安裝依賴。
4. 保存工作區、HEAD、配置版本、時間、紀錄檔及 SHA256 至 `flow_run.executionContexts`。

probe 有 20 秒 unit 上限與 25 秒用戶端等待上限；失敗傳回具體操作或證據路徑，
流程停止待管理者處理，未自動放寬权限。缺失快取也明確停止，不默默略過。

:::warning

模型開始前的資訊不等於建置成功、依賴可下載、磁碟空間充足或 CLI 真實操作必然成功。

:::

Claude 全域 deny 規則或版本行為仍可能造成執行時拒絕，必須保留原始失敗證據。
Codex 沒有細粒度 CLI 工具白名單，不能把前置宣告當成命令限制；外層沙箱仍是安全邊界。

未宣告 operations 的歷史快照維持相容，**不宣稱已通過新預檢**。
實際執行與依賴安裝仍由 agent 按既有契約進行，獨立驗證仍使用最終 commit 的新 clone。

## 真人核准與自動測試分離

派工的提示與任務資料另由 `DispatchInput` 在最終請求組好後核對，與上方的操作／環境預檢分工。
新 v2 快照以資產契約標記啟用，舊快照僅記錄問題。查閱檔缺失或損壞可自動重建一次。若可信來源本身無法完整寫入再讀回（`HANDOFF_SOURCE`），略過重建，與其餘失敗一樣走配置原有受阻路由，不新增真人確認步驟。
提示核對不取代沙箱 probe、計畫核准或成果證據。完整輸入與來源保存在每次呼叫自己的 `flow-assets` 目錄，詳見[配置式團隊的最終輸入核對](configurable-team.md#派工前的最終輸入核對)。

`project.requirePlanApproval=true` 時，在進入 VERIFICATION 前以及發布驗收檢查時，
要求 `planApprovals` 收據。收據包含計畫節點、完整 plan revision、需求基準、配置版本、
原需求負責人與時間。不是 agent 報告中的 approved 欄位，也不是 independentEvidence。
計畫內容、需求、配置或負責人改變時，既有收據不再適用。啟用 [自動核准](plan-approval-buttons.md) 後，系統可在核准入口將失效計畫交回重訂，通過檢查才建立收據。
此閘門不禁止 implementation 執行開發所需的單元測試，但禁止未核准就進正式 QA 驗收。

在原 Slack 討論串 @主機器人或角色，使用：

```text
補充 #任務編號 核准測試計畫 計畫節點 plan_revision
```

系統會提示實際節點與完整 digest，必須先審閱該計畫再送出。
只有白名單內的原需求負責人能核准，而且任務必須停止等待人工。
核准保存收據並自動排入對應驗收節點，不需另行補充續跑（見 [計畫核准按鈕](plan-approval-buttons.md)）。PR 發布另依快照設定 `project.autonomy.autoCreatePullRequest` 決定是否等待真人核准。
歷史快照缺少 flag 時維持 false；不能把啟用新服務視為核准舊任務。

## 舊任務配置更新

不使用寫死任務 ID 的維修方式作為日常機制。原負責人在 AWAIT_HUMAN、
無待核准需求變更時，可於原討論串：

```text
補充 #任務編號 檢視配置更新
補充 #任務編號 核准配置更新 預覽所列token
```

預覽比較任務快照與目前服務載入的配置，token 綁定來源、目標與完整目標內容。
固定操作逐項列出新增、移除或變更的內容，未變動的操作不列在差異中。
只允許工具、快取、建置／測試指引、operations、serviceTarget、`jsonAdditionsComparison` 與 autonomy（排除改動需求基準的 `capabilityPlanning`）的設定差異、節點的 `writablePaths`／`localTestNetwork`／`systemOperations`／`timeoutSeconds`
（逾時只是資源上限，2026-10-22 起可遷移），以及同一 runtime 內的角色模型
（2026-09-25 起，例如 `roles.builder.model："sonnet" → "opus"`）；
已保存分階段計畫且尚未派發獨立驗收的任務，可透過原負責人預覽及核准，新增原本不存在的 `routes.stop`。
僅能指向同一需求節點本來就能到達的獨立服務節點，兩支操作須通過固定腳本檢查。仍會失效舊的核准與驗收證據。
角色集合、runtime、其他路由、基準分支、repo、提示／schema、保護路徑與核准政策若改變，
拒絕原地遷移，需另建任務或另行設計受控遷移。大於 5000 字元的差異不截斷求核准。
`nodes` 中實作節點的 `systemOperations` 可透過這個流程更新，僅改由系統代跑已授權的固定操作。動態工作圖的 `project.dynamicPlan.templates` 變更不在這項原地遷移範圍內。
換模型後下一步一律開新對話，不以新模型接續舊模型的 session。

核准後保留原快照於 migrationHistory、原工作區、需求與計畫；不使用舊 session，
失效舊 QA／review 報告及獨立驗證／核准證據，仍停在等待人工，不自動續跑或發布。
不重設節點重試上限，也不猜測返工路由；若目前節點的前置證據已失效，
續跑會明確停止，不能繞過前置契約。管理者需決定返工或另建任務。

新增獨立停止路線的遷移不授予越過重試上限的權限。產生恢復選項時，若歷史快照差異不屬於一般能力更新，
系統不提供這項額外重試，仍可正常續跑。舊版可能在儲存成功後誤報「請另建任務」。
請先核對核准稽核、`migrationHistory` 和目前配置版本。若已套用且仍在等待人工，可於原討論串提及主機器人送出
「補充 #任務編號 續跑」，由引擎重新檢查計畫、核准與前置條件。若版本不符，請先查明差異。

沙箱 QA 若依賴已採納的部署結果，配置遷移後可先授權恢復並重新審閱計畫。
此時只檢查部署報告的完成狀態與服務契約。重新核准計畫後，派工前才完整核對部署報告的問題清單與目前提交的啟動收據。

## 設計取捨與後續

採「明確宣告＋失敗停止」而非自動猜測，以較高的專案導入成本換取可追查與不擴權。
目前一個服務載入一個活動專案配置；不同專案可各自配置，不代表單一 Slack 服務已具
多租戶專案選擇器。未實作自動套件管理、Docker/Kubernetes 沙箱或任意命令的語意分析。
當專案量增加時，可再評估多專案路由、共用契約模板、預檢快取（須綁定環境版本），
以及配置遷移的專用管理介面；不提前引入分散式佇列。

## 驗證範圍

程式測試涵蓋兩種技術棧的同一引擎、CLI 白名單、缺工具、快取缺失、越界／symlink、
唯讀拒絕、預檢失敗不呼叫模型、真人核准版本與不自動排隊、配置預覽及遷移歷史。
VM 上以 opt-in `AI_TEAM_PREFLIGHT_SMOKE=true` 實測工具存在、缺工具及唯讀 pin 拒絕；
測試目錄位於隔離建置的 `target/preflight-smoke`，避免 `/tmp` 被 PrivateTmp 隱藏。

:::warning

這不等於真實 Slack 多專案端到端驗收。

:::

## 服務執行工具（2026-10-10）

內附 service-build 的 service 操作採固定 Python client，工作區只寫 `.agent-service` 佇列；Agent VM 的固定執行器另行驗證即時 SERVICE 狀態與目標。operation 宣告本身仍不授予遠端 root。詳見 [服務建置](/docs/service-delivery)。
