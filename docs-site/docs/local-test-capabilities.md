# 本機測試與文件副本建置能力

外層沙箱預設會擋掉兩類驗收常用的操作：建立 localhost socket（例如 GreenMail SMTP 回報
`Operation not permitted`），以及在唯讀的原始目錄執行 `npm ci`／Docusaurus 建置（`EROFS`）。
本文說明系統開放的兩種有範圍能力，以及實作節點改由系統代跑固定操作的選項。

## `localTestNetwork` 節點選項

預設 false。靜態驗證只允許同時符合下列條件的節點使用，否則配置載入就會被拒絕：
Codex runtime、LIMITED 範圍、VERIFICATION 閘門、且宣告 node 工具。其他 runtime 與舊快照不自動套用；
把 QA 改成 claude-code 或 opencode 時必須一併關閉，代價是需要本機 socket 的情境會再度受阻。

啟用後 Codex 使用受限 permission profile 與 network proxy：

- domain 允許清單為空、不使用 upstream proxy、不開放 Unix socket。
- 隔離 namespace 內的本機 TCP 可運作；外部直連與經 proxy 外連實測被拒絕。
- **不**授權連接主機上的既有服務。
- 模型服務連線與指令網路是不同通道，不能把指令網路限制說成整個程序斷網。

內層維持 workspace-write 類型的「根目錄可寫」模型，細粒度寫入範圍仍由外層 systemd 限制。
若把每個子目錄都當成 Codex 可寫根，Codex 會為它們建立 metadata 掛載點，使 `npm ci` 無法移除
`node_modules/.codex`（`EBUSY`）。指令可寫的快取與核准的 `cachePaths` 對齊，不把 runtime 的 `~/.codex` 開放給指令；
產品路徑、Git metadata 與原始文件的限制不撤除。

所有 LIMITED 節點都會為明確（無萬用字元）的可寫目錄準備掛載根，不再限於 `localTestNetwork` 節點
（2026-10-04 起；原本其他節點缺目錄即失敗，見[配置式團隊](configurable-team.md)）。wildcard 不猜測缺少的目錄，
路徑祖先或本身是 symlink 時停止。

**localhost 的 HTTP 要帶 NO_PROXY（2026-10-23）**：Codex 啟用 network proxy 時，指令環境的 `NO_PROXY` 被清空、`NODE_USE_ENV_PROXY=1`，
Node 的 fetch 連 `localhost`／`127.0.0.1` 也會送進 proxy 而被拒（`Network access to "localhost" was blocked`），Vitest 因此每輪中止；
原始 TCP 不經 proxy，所以舊預檢抓不到。`shell_environment_policy` 會被 proxy 覆蓋，只有寫在指令本身的環境變數有效（codex-cli 0.156.1 於 VM 實測）。
因此系統列給 `localTestNetwork` 節點的固定操作一律加上前綴 `env NO_PROXY=localhost,127.0.0.1,::1 no_proxy=localhost,127.0.0.1,::1`（`ConfiguredExecutor.LOOPBACK_NO_PROXY`），
只放行 loopback，外連仍被拒（實測）。配置裡的 argv 不變。VM 的 Codex 網路測試與正式預檢共用 `CodexLocalTestPolicy.LOOPBACK_NO_PROXY`，同時檢查本機 TCP、HTTP、外部直連及代理外連。派工預檢測試使用實例設定產生隔離單元前綴。

**JVM 自我掛載會失敗（2026-12-26）**：本 profile 不開放 Unix socket，而 HotSpot 的 attach 機制要靠它溝通。
Mockito 5 預設的 inline mock maker 若在執行時才自我掛載，會回報 `Could not self-attach to current VM using external process`。
同一份測試在實作節點的系統代跑與獨立驗證會通過，因為兩者都不經過這個 Codex profile，所以那裡通過不能證明 QA 也會通過。
專案端有兩種做法，都不需要開放 Unix socket：

- **測試 JVM 啟動時以 `-javaagent` 載入代理**：保留 final、static 與建構子的 mock 功能。Mockito 5.7.0 的 `mockito-core` 不是 Java agent，要載入的是 `byte-buddy-agent`；其他版本先看 JAR 的 `Premain-Class`。
- **改用 `mock-maker-subclass`**：只需一個測試設定檔，但不能 mock final 類別、final 方法、static 方法與建構子。

`-Djdk.attach.allowAttachSelf=true`、`-XX:+EnableDynamicAgentLoading`、`-XX:+StartAttachListener`，以及只在 `unix_sockets` 放行 `/tmp`，實測都無法解決。`mock-maker-proxy` 只能 mock 介面。

以 codex-cli 0.179.0、OpenJDK 17 與 21、Mockito 5.7.0 於 VM 交叉實測。一般 systemd 沙箱可掛載，套用本 profile 時建立 Unix socket 回 `Operation not permitted`，關閉網路的 Codex 沙箱也無法掛載。

系統代跑的選用準備規則見[資源探索與補裝](configurable-team.md#資源探索與補裝)。每個探測與補裝都沿用該操作自身的沙箱，沒有新增通用安裝權限。

如果 TypeScript 檢查因增量快取要寫入唯讀的來源目錄，可在專案的固定操作中執行
`npm run type-check -- --incremental false`。這會保留型別檢查，並省略 `tsbuildinfo` 快取。
如果 Next.js 建置因遙測連線被阻擋，可將建置操作宣告為 `["env", "NEXT_TELEMETRY_DISABLED=1", "npm", "run", "build"]`，
並在 `requiredTools` 列出 `env`。既有 loopback 前綴會保留，對外網路政策與可寫路徑無需變更。

Next.js 正式建置也可能產生 `next-env.d.ts` 等檔案。遇到這種情況，讓管理者配置的準備操作把目前已提交的前端目錄匯出到
可寫的驗收產物目錄（例如 `target/qa-ui`）。安裝、型別檢查、lint 與正式建置都在同一份副本依序執行。
原產品目錄維持唯讀，副本由固定操作的 `writes` 宣告為驗收產物。

Next.js 的 Turbopack 也可能需要在同一個沙箱內綁定本機連接埠。若建置日誌同時出現 `binding to a port` 與 `Address family not supported by protocol`，應核對驗收節點是否支援並啟用了 `localTestNetwork`。這個錯誤發生在建立本機 socket，停用遙測只處理遙測連線。若該驗收節點使用未支援此設定的 runtime，部署前的離線試跑會停下，須先完成隔離配置的相容性驗證。

呼叫模型前，以相同內外層設定測試 localhost TCP 往返、帶上述前綴以 fetch 連 localhost HTTP（2026-10-23 新增），以及可寫路徑（unit 最長 25 秒、客戶端最長 30 秒），
失敗就停止，不略過不相容的 CLI、不退回無沙箱。於 Codex 0.153.4 實測；未宣稱所有 CLI／OS 版本都支援。

headless Chromium 在這個 profile 內可啟動並連到同一指令啟動的 loopback 預覽伺服器，外部網站仍被拒（codex-cli 0.166.0 實測），
配置方式見[瀏覽器 E2E 驗收](browser-e2e.md)。
官方設定背景：[權限設定](https://learn.chatgpt.com/docs/permissions)。

## 文件副本建置

QA 不在原始文件目錄執行 `npm ci`／build，而是把目前 HEAD 的文件與 llms 檔案複製到 `target/qa-docs`，
在副本安裝與建置。整個 `target` 是可寫的產物範圍，可刪除並重建其下的 `node_modules`／`build`／`.docusaurus`；原始檔保持唯讀。
以文件網站在 `doc-site/`、根目錄有 llms 檔的專案為例：

```sh
mkdir -p target/qa-docs
git archive HEAD doc-site llms.txt llms-full.txt | tar -x -C target/qa-docs
npm --prefix target/qa-docs/doc-site ci --offline --ignore-scripts --no-audit --no-fund
npm --prefix target/qa-docs/doc-site run build
cmp llms.txt target/qa-docs/doc-site/build/llms.txt
cmp llms-full.txt target/qa-docs/doc-site/build/llms-full.txt
```

:::info

這是該專案經實測的操作契約，不代表其他專案都能略過安裝 scripts。

:::

Maven 使用 `-o`；QA 沙箱不為此開放套件站外連。依賴（含升級的新版本）由實作階段下載進共用快取：
實作節點的 Claude Code 操作跑在只限檔案系統的 systemd 沙箱，可以連外，`mvn`／`gradle`／`npm ci` 會寫進團隊配置 `cachePaths` 宣告的快取。
QA 遇到快取缺件時，代表實作階段沒有跑過對應建置，要退回實作補跑，不是維運問題。
（`testInstructions` 應這樣寫；若寫成「快取不足須回報，不得下載」，升級依賴的任務會停下等維運補快取。）

## 實作節點的固定操作由系統代跑（`systemOperations`，2026-12-06）

`localTestNetwork` 只給驗收節點，所以 Codex（以及其他有內層沙箱的 runtime）在實作節點跑不了 Gradle、Next.js 建置這類需要寫共用快取或綁 localhost 的固定操作。
曾有任務的實作角色選到 Codex，`sample-jars-build`、`backend-compile`、`ui-build` 全部失敗（唯讀 Gradle 快取、Turbopack 綁連接埠被拒），由分流換成 Claude Code 角色重做。
實作節點設 `"systemOperations": true` 後，改由協調器代跑本節點的固定操作：

- **模型只送操作 ID**：提示列出的指令變成 `python3 <AI_TEAM_HOME>/system-operations/system-op.py run <操作ID>`，原始 argv 只作說明。
  argv、目錄與寫入範圍一律取自任務的配置快照，模型改不了。client 回 `OPERATION_PENDING`／`next=call_again` 時，再執行同一指令接著等原作業，不會重跑。
- **權限不變**：只代跑角色本來就被授予的操作（`permitsCommand` 以原 argv 判斷），沒授予的操作仍列為配置缺口。
  Claude Code 角色會自動多一條只放行這支 client 的工具樣式；Codex／opencode 不以樣式過濾。
- **在哪裡執行**：與 agent 同一套外層 systemd 沙箱包裝（`ExecutionSandbox.wrap`，網路條件相同），一般模式可寫範圍只有**該操作的 `writes`、核准的 `cachePaths` 與私有 `/tmp`**。
  工作區其他部分、`.git` 與保護路徑唯讀，所以比 agent 自己的外層政策更窄。不經過 runtime 的內層沙箱，也沒有放寬它。
- **收據**：結果寫在模型寫不到的 `AI_TEAM_HOME/system-operations/<task>/<id>.json`（含 argv、結束碼、完整紀錄與 SHA-256），
  稽核多一行「系統代跑固定操作 …」。工作區的 `.ai-team-ops/` 只是請求佇列與給 client 看的輸出副本：已排除在 git 之外，節點結束時清掉，不算證據。
- **核對**：有代跑收據的操作，`CommandEvidence` 以收據的結束碼為準；模型若在自己的沙箱直接跑同一 argv，那些紀錄不再拿來核對該操作。
  本功能沒有新增「必須跑過哪些操作」的規則：操作沒跑仍不會被擋，這是既有限制。
- **代跑器心跳**：輪詢期間由獨立排程每秒更新一次 `runner-heartbeat`，固定操作或佇列等待超過 30 秒時仍能回報存活。client 先查同一請求的結果，尚無結果且心跳不存在或已超過 30 秒時才回 `SYSTEM_OPERATION_RUNNER_OFFLINE`（結束碼 75），保留請求。心跳正常但單次等候達 100 秒時回 `OPERATION_PENDING`。心跳只能證明代跑器存活，操作完成須核對正式收據，節點結束時被停止的操作即使結束碼為 0 也不能算通過。
- **時限與停止**：每個操作的上限是節點逾時；模型回合結束（完成、逾時或「中斷這一輪」）時，正在跑的操作 unit 一併停止。unit 名帶任務編號，`TaskUnits` 停任務時也會停到它。

限制：只支援 `IMPLEMENTATION` 實作節點（需獨立工作區、不可同時開 `localTestNetwork`），專案 `requiredTools` 須含 `python3`。驗收節點仍用 `localTestNetwork`。
內附範例預設不啟用。已在隔離 Linux VM 使用實際 Python client 和 systemd 驗證超過 30 秒的固定操作可取得一份成功收據。尚未驗證心跳修正後的正式 Slack 端對端流程。

### 隔離建置驗證

需要重建整個輸出目錄或在模組根目錄產生暫存檔時，可在單一固定操作設定 `"isolatedBuild": true`。預設關閉。
僅支援啟用 `systemOperations` 的 WORKSPACE 實作節點，不接受釘選腳本。固定 argv、角色授權、時限及資源上限不變。
安裝相依套件或其他需要保留產物的操作請使用一般模式。驗證的輸出不會傳給後續操作。

例如已有固定操作 `build` 的團隊，可在啟用代跑的實作節點配置下使用以下操作片段。`writes` 要列入建置所需的已安裝相依目錄。

```json
{
  "nodes": ["implementation"],
  "directory": ".",
  "argv": ["npm", "run", "build"],
  "writes": ["node_modules", "dist"],
  "isolatedBuild": true
}
```

1. systemd 保持原工作區唯讀，僅開放核准快取和私有暫存區。Python 在同一 unit 檢查原工作區唯讀掛載及 argv 首項，透過 Git 取得追蹤檔與未忽略的新檔。另複製 `writes` 目錄下的相依套件及其他忽略檔，不複製其他忽略檔。
   副本排除 Git 中繼資料、請求佇列、常見憑證檔及目錄（例如 .env、.npmrc、.ssh）。這是寫入隔離，原本可讀的路徑仍可讀，不應在工作區存放密鑰。
2. 在私有副本的執行目錄與宣告目錄實測建立及刪除暫存目錄和檔案，並測試綁定本機 TCP。失敗就停止，成功時日誌記錄 `[isolated-build] preflight passed`。預檢不保證工具的所有相依服務可用。
3. 建置前後比對原工作區和副本的來源清單、模式、SHA-256 或符號連結目標。既有來源遭修改或刪除、在宣告目錄外新增未忽略來源時，回傳 125 並記錄 `source mismatch`。核對通過才沿用指令結束碼。這是最終狀態比對，無法偵測中途改動後還原的內容。
4. unit 結束後私有副本由 systemd 清除，保留原始 argv 的收據和日誌。每次建置都要預留副本空間及複製時間。

## 讓既有任務取得這項能力

既有任務使用建立時的配置快照，不會自動取得新能力。能力遷移可預覽 nodes 的 `writablePaths`／`localTestNetwork`／`timeoutSeconds`／`systemOperations`，
但不得夾帶 runtime、路由、scope、保護路徑或重跑／回合上限變更（同一 runtime 內換模型是允許的）；操作步驟（檢視配置更新 → 核准配置更新 → 核准恢復驗收 → 重新核准測試計畫）
見 [INSTALL §6.1](INSTALL.md#61-真人核准閘門必讀否則全管線驗收會停住) 與 [跨專案執行契約](cross-project-execution.md)。
僅更新服務或核准配置，都不會自動多給一次執行機會；流程總上限仍是硬限制，PR 核准獨立。
