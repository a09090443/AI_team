# 瀏覽器 E2E 驗收

讓 QA 與系統獨立驗證可以實際開啟頁面、操作並斷言結果，而不是只看建置或單元測試。
能力完全由配置啟用，不新增節點、不放寬沙箱；以 Playwright 為例。

## 測試環境選擇：沙箱優先

已啟用瀏覽器 E2E（`project.browserE2e`，或手寫 `e2e`／`sandbox-e2e` 操作）的團隊，若已配置管理者授權的
`project.serviceTarget`，E2E 必須測試該目標上的真實系統：先部署本次提交，再由 QA 執行 `sandbox-e2e`。
操作索引會排除與部署驗收互斥的本機操作，缺少 Runner 也不會改列本機入口。實作可依快照使用產圖工具，但不能把產圖收據視為獨立驗收。只有沒有部署目標且未登錄沙箱驗收時，才使用本機預覽 E2E。系統以配置判定已授權環境，不掃描網路或自行新增目標。

沙箱暫時無法連線、版本不符或缺 Runner，都不等於「沒有沙箱」：沿既有部署／分流流程處理，不以本機或 Mock 結果替代。
缺少 `sandbox-e2e` 操作時，計畫與發布閘門明確拒絕；須依下節補齊已釘選 Runner 與部署後 QA 路線。
系統不自行產生操作授權、腳本雜湊或改寫任務快照，既有任務也不能把舊本機收據當作沙箱通過證據。

選用沙箱時，獨立驗證不再自動追加本機 E2E，並從固定指令清單排除與已登錄 `e2e`／`e2e-browsers` 操作相同的 argv
（含 `browserE2e` 的固定指令）；其餘建置、單元測試、內容比對與原本的路徑範圍保留。
本機 Playwright 安裝詢問也停用，避免把缺少沙箱 Runner 誤當成本機未安裝。任意其他名稱的自訂測試指令無法僅憑 argv 判斷用途，
管理者須明確登錄操作；這類指令的本機結果一樣不能取代發布所需的沙箱收據。

:::warning

**目前證據等級**：
- **沙箱優先選擇規則（2026-11-22）目前只有程式測試證據**：涵蓋不同類型專案、有／無部署目標、手寫 E2E 操作、缺少 Runner 的計畫及發布拒絕，以及獨立驗證不追加本機 E2E。尚未以真實 Slack 任務驗收這次選擇規則。
- **已就緒專案的路徑有真實 Slack 任務端對端證據**（2026-11-15，一個 Next.js 前端專案）：計畫判定已就緒並排入 `e2e`；
  前端角色（claude-code，權限 `Bash(npm --prefix <前端目錄> *)`）接到實作；系統獨立驗證在全新 clone 追加兩個指令並通過
  （首次下載 chromium，9 個測試在 2 個 worker 下約 59 秒）；QA 以收據引用 `test:e2e` 判定通過，審查無阻擋。
- 同一輪實測先發現並修正兩個問題：操作的工作目錄寫法讓 claude-code 角色被判缺權限、`~/.cache/ms-playwright` 不存在而停在派工前檢查（見下方「一行啟用」）。
- **截圖貼到討論串有真實證據**（2026-11-15，同一專案開啟 `screenshot: 'on'` 的任務）：獨立驗證保留 9 張（每個測試一張）並上傳，收據 `e2eScreenshots=9`。
  實測發現主機沒有 CJK 字型時截圖的中文全是方框，見下方「主機前置」。`screenshot: 'on'` 拍的是測試結束時的畫面，不是每個斷言步驟。
- **詢問按鈕與安裝任務仍沒有真實任務證據**，只有程式測試。
- **沙箱 E2E 的截圖與影片傳回（2026-12-04 起）只有程式測試證據**：沙箱入口的清單與 `artifact` 取檔、執行器取回與核對、QA 收據張數、討論串與 PR 說明都已測；尚未以真實沙箱任務驗證入口自動升級後的取檔、傳輸耗時與 Slack 播放。
- **影片（2026-12-04 起）只有程式測試證據**：收集、上限、討論串說明與 PR 說明已測；尚未以真實任務確認 Slack 能在討論串直接播放 WebM，以及開錄影後獨立驗證的資源與耗時。

:::

## 一行啟用（2026-11-15 起，建議）

管理者在實例配置加一行，填前端目錄（repository 相對路徑，前端在根目錄時填 `.`）：

```json
"project": { "browserE2e": { "directory": "<前端目錄>" } }
```

沒有部署目標時，之後的本機流程如下，不需要再改配置或重新部署；已有部署目標時依上方「沙箱優先」規則，仍須配置 `sandbox-e2e` Runner 與部署後 QA 路線：

1. **載入時展開**：`BrowserE2e.expand` 把固定的一組設定加進配置，再照常經全部安全檢查：
   - `e2e-browsers` 操作（`npm --prefix <前端目錄> exec -- playwright install --only-shell chromium`，給實作類節點）；
   - `e2e` 操作（`npm --prefix <前端目錄> run test:e2e`，給實作類與驗收節點）；
   - `.cache/ms-playwright` 快取、`<前端目錄>/test-results`、`playwright-report` 可寫路徑與附檔允許路徑。

   兩個操作都在 repository 根目錄執行，與系統獨立驗證追加的指令完全相同（前端在根目錄時沒有 `--prefix`）。
   claude-code 角色的權限要涵蓋它們，例如 `Bash(npm --prefix <前端目錄> *)` 或 `Bash(npm *)`；
   涵蓋不到時，派工前檢查會拒絕把實作派給該角色。2026-11-15 之前的版本是在前端目錄跑 `npm exec`／`npm run`，
   只寫 `npm --prefix` 權限的角色因此被拒，已改正。
   `~/.cache/ms-playwright` 不存在時由系統在派工前檢查建立（只限這一個路徑，路徑上有 symlink 時不建立）；其他 `cachePaths` 仍由管理者建立。

   管理者已寫同名操作時以管理者為準；`attachments` 已有 `allow` 時合併，沒有 `allow`（全允許）時不動。
2. **專案還沒有 Playwright 時**：
   - 計畫與驗收階段的提示會告知「尚未加入」，頁面驗收項目照延後驗收或受阻處理。
   - 測試計畫判斷需求有頁面驗收時，在 `browser_e2e_offer` 填理由，討論串會貼一則詢問與「啟用瀏覽器 E2E」按鈕。
   - 這則詢問不擋本任務，只有驗收負責人能按，任何任務狀態都能按。
   - 按下後系統在頻道另開**安裝任務**：加入 `@playwright/test`、`playwright.config.ts`（`webServer` 綁 127.0.0.1）、`test:e2e` script、用 `page.route` 攔截 API 的基本測試。
   - 安裝任務照常走計畫、實作、驗收、審查，PR 依安裝任務快照自動開立或由負責人核准。
   - 同時只會有一個進行中的安裝任務；配置已關閉或專案已就緒時按鈕只回覆原因。
3. **沒有部署目標時，專案就緒後自動生效**：前端目錄有 `playwright.config.{ts,js,mjs,cjs}`，且 `package.json` 有 `test:e2e` script，就算就緒。就緒後：
   - 計畫提示改為引用 `e2e` 操作；
   - 系統獨立驗證在配置指令後追加下載瀏覽器與 `test:e2e` 兩個指令。這兩個指令不佔 `verification.commands` 的 5 個上限；配置有 `commandScopes` 時，只在前端目錄有變更時才跑。
   - 獨立驗證的就緒判定讀任務 HEAD 已提交的檔案，執行與發布前核對用同一個判定。安裝任務本身也會在它自己的 HEAD 就緒後跑到 E2E。
   - 計畫階段（在主 repo 執行、尚無任務工作區）與「啟用瀏覽器 E2E」按鈕讀 `origin/<基準>` 已提交的檔案，不讀主 repo 工作樹；
     工作樹因有修改或分歧而沒快轉時，才不會把已合併的 Playwright 判成未就緒、重複詢問或重開安裝任務（2026-11-15）。

### 截圖與影片（截圖 2026-11-15、影片 2026-12-04 起）

系統獨立驗證本輪實際跑了 `test:e2e`（略過或重用都不算）時：

1. clone 刪除前，系統把 `<前端目錄>/test-results` 下的 PNG 截圖與 WebM 影片複製到 `verification-runs/<任務>/e2e-screenshots/<commit>/`，
   只收一般檔案、不跟隨 symlink。截圖的張數與單檔大小沿用 `attachments` 上限（最多 10 張、10 MB）；
   影片的支數受 `attachments.maxFiles` 限制（最多 10 支），單支 50 MB、總量 200 MB，不受附檔單檔上限限制（影片幾乎都超過 10 MB）。
   每次保留前會刪掉同一任務先前 commit 的畫面（已貼過討論串），只留最新一輪，影片才不會隨返工累積佔用磁碟。
2. 以主 App 貼到任務討論串，截圖在前、影片在後，檔名是 Playwright 以測試標題命名的子目錄加原副檔名。
   都沒有時改貼一行說明，指出專案要開啟截圖或影片。
3. PR 說明「系統獨立驗證」段寫截圖張數、影片支數與「已貼在 Slack 討論串」。GitHub 沒有上傳檔案的 API，所以圖片與影片不放進 PR。
   收據的 `e2eVideos` 是 2026-12-04 新增的欄位，之前的收據沒有，PR 說明也不寫影片那一行。
4. 截圖與影片只給人看，判定仍以測試斷言與 log 雜湊為準；複製或上傳失敗只留稽核與說明，不影響收據與流程。
5. 附檔提示（`Attachments.notice`）會告知各節點：E2E 截圖與影片由系統統一貼出，不要再列進 attachments。
   （#1052 實測：實作與 QA 各自附了同一批截圖，加上系統貼的，討論串共 20 張。）
6. 計畫與驗收階段的系統提示會說明收據的 `e2eScreenshots`／`e2eVideos` 欄位，需求要求「要留下截圖或錄影」時 QA 直接引用，不必另設檢查操作。
   （#1050 實測：提示沒寫時，QA 把這類驗收判成缺工具而停下等人。）

專案的 `playwright.config` 要在 `use` 設 `screenshot: 'on'`（截圖）與 `video: 'on'`（影片），通過的測試才會留下畫面（Playwright 兩者預設都是 `off`）。
安裝任務的固定需求已包含這兩項（影片自 2026-12-04 起）；先前已裝好 Playwright 的專案要另外加上。
只想在失敗時留影片可改用 `video: 'retain-on-failure'`，但系統只在 E2E 通過後才貼畫面，失敗的影片要到驗證現場查。
錄影會增加 CPU 與記憶體用量，第一次開啟時觀察獨立驗證耗時與 `TasksMax` 是否足夠。

### 怎麼確認任務真的跑了 E2E

agent 自陳不算數，以系統紀錄為準：

| 位置 | 看什麼 |
|---|---|
| PR 說明「系統獨立驗證」段 | 指令清單有 `npm --prefix <前端目錄> exec -- playwright install --only-shell chromium` 與 `npm --prefix <前端目錄> run test:e2e`，標 ✅ 執行（exit 0）並附紀錄雜湊；標 ⏭️ 略過時後面寫原因（例如變更不在前端目錄） |
| Slack 討論串 | 「系統獨立驗證」進度卡；跑了 E2E 時系統貼一則「瀏覽器 E2E 已通過」與截圖、影片；有指令被略過或重用時，系統另貼一則「依變更檔案判定」說明 |
| 稽核紀錄（`audit_log`） | `獨立驗證收據：` 開頭的一筆，內含每個指令的 argv、exit code 與雜湊 |
| QA 驗收紀錄（PR 說明「驗收紀錄」段） | 頁面驗收項目引用 `e2e` 操作或獨立驗證收據；有附檔時是 `test-results`／`playwright-report` 下的截圖 |
| 計畫階段提示 | 寫「瀏覽器 E2E 已就緒」；若寫「尚未加入」代表系統判定未就緒，這個任務不會追加 E2E |

以上清單用於確認本機 E2E。選用沙箱時不追加這兩個指令，須改看 `sandbox-e2e` 的同版本、同次部署執行器收據；不能因沒有本機指令就認定沒有 E2E。

不要詢問時設 `"offer": false`（展開與自動生效照舊）。基準驗證（`BaselineVerifier`）不追加 E2E。
需要 `npm`；Codex 驗收節點仍需 `localTestNetwork` 才能連本機預覽伺服器（見下方）。

## 範圍

- **支援**：測試指令自己在本機啟動預覽伺服器、跑瀏覽器、結束時關閉（Playwright 的 `webServer`）。
  系統沒有背景程序機制（每個指令是一個 systemd unit，結束時整個 cgroup 終止），所以伺服器與測試必須在**同一個指令**內。
- **沙箱驗收**：有授權部署目標的 E2E 團隊優先使用此路線，須配置 `sandbox-e2e` 操作，由 QA 先規劃、Infrastructure 部署後，再由 QA 使用固定操作對已部署服務驗收。瀏覽器在授權沙箱執行，收據經既有 SSH 執行器回傳。
- Codex 本機 QA 的網路仍只開放 loopback。沙箱 E2E 的判定依測試退出碼、已部署版本和實際情境數；Runner 放進 `AI_TEAM_E2E_ARTIFACTS` 的截圖與影片由固定執行器取回貼到討論串（見下方「沙箱 E2E 的截圖與影片」），不影響判定。
- **agent 看不到截圖與影片**：Codex／opencode 無法讀圖，也沒有 agent 會看影片。判定一律以測試斷言為準，截圖與影片只是給人看的佐證。

## 純文件計畫

`project.verification.allowDocumentPlan` 預設關閉。啟用前須配置 `docOnlyPaths`、計畫核准與有效的沙箱驗收鏈。舊快照沒有此開關時維持原路線。

1. 靜態流程只有一個固定角色的 QA，實作直接接部署。需求走 `light`，有逐項交付檢查且所有操作清單都是空的。動態工作圖不適用。
2. 規劃角色判斷全部驗收是否可由讀檔完成。只有每個情境都只用 `inspect-content` 或 `compare-unchanged-files`，且未延後任何交付或驗收時，實作才直接交 QA。需要核對執行結果時仍須規劃 E2E。
3. QA 前系統核對工作區乾淨，Git 相對基準的差異非空且全部符合純文件規則。超出範圍時退回完整規劃，原下游結果失效。缺乏可信差異或收據不能發布。
4. 符合時免部署與沙箱驗收，仍需有效的計畫核准、同版本系統純文件收據、獨立 QA、逐項問題查核、審查與發布核准。不能因部署故障而省略既定驗收。

**交接與發布**。舊版曾在引擎判定免部署後，因缺少服務報告以 `REPORT_MISSING` 退回。
目前 `DispatchInput` 與發布閘門都使用 `FlowGates.exemptDependency`。只有核准的純內容計畫仍有效、
獨立收據的 HEAD、需求基準與配置相符，且差異符合文件範圍，才豁免該路線的部署相依。
這也適用於審查間接引用的同一相依。缺收據、版本改變或計畫失效時不適用。
查核時比對免部署稽核、獨立收據、驗收的 `input.json` 與後續派工，保留 QA 和發布核准。

啟用[五問強制審核](configurable-team.md#五問強制審核)且明列 `documentImages` 時，核准的純內容計畫可包含指定文件附圖。系統按實際檔案和 Git 物件重驗。若還需建立測試腳本、執行流程或證明真實系統行為，仍須保留相應驗收。不可用一張合規 PNG 取代執行證據。

## 使用已部署的沙箱驗收

以配置中的 `sandbox-e2e` 操作啟用。實作直接接部署時，在實作前檢查計畫核准，進入部署與 QA 時再核對版本。QA 要規劃真實前後端、資料、預期結果與反例。

除符合上節條件的純文件計畫外，至少一個情境的 `operation_ids` 必須包含 `sandbox-e2e`，且整份計畫的情境都不得列入本機 `e2e`。兩者列在同一情境或拆成不同情境都會退件。實作角色仍可依授權在本機執行 Mock 測試。

有五問強制審核時，需求預檢會先退回與上述沙箱路線互斥的 QA 必要操作。未啟用強制審核、只啟用[必要驗收與操作核對](configurable-team.md#必要驗收與操作核對)時，若需求基準把驗收節點的 `e2e` 列為必要操作，計畫移除它會缺少必要操作，保留它又會被沙箱規則拒絕。即使兩項操作都已登錄，也無法只靠改寫計畫通過。分流角色應循已配置的需求重估路線，區分實作時使用的工具與正式驗收所需的證據，保留原交付目標並重新核對計畫。

路線是 `plan → implementation → deploy → verification → review → approval`。部署節點依賴需求與實作，QA 依賴部署與原測試計畫。審查依賴 QA，發布核准條件包含部署、QA 和審查。部署角色與 QA 角色須分開。操作範例，路徑依團隊實際安裝位置設定。

動態工作圖可在 `sandbox-e2e` 的 `nodes` 填入一個 `template:<驗收範本 ID>`，並將服務目標的操作綁定部署範本。planner 必須安排恰好一個採用該驗收範本的工作項。系統重生工作圖時核對上述依賴，並保留 Runner 的釘選雜湊及原本的發布閘門。

工作圖尚未核准時，Slack 可以顯示工作圖的核准選項，發布會等待實際工作圖與沙箱驗收收據。承接既有任務且工作區已存在時，亦適用此流程。

```json
{
  "sandbox-e2e": {
    "nodes": ["verification"],
    "directory": ".",
    "argv": ["python3", "/opt/ai-team/skills/service-build/scripts/client.py", "exec", "qa/sandbox-e2e.sh"],
    "writes": ["ai-team-sandbox"],
    "scriptSha256": "<管理者核准的 64 位小寫十六進位 SHA-256>"
  }
}
```

操作的寫入位置等於服務 start 的佇列設定。Runner 必須隨同一個 commit 提交，位於管理者允許送往沙箱的來源路徑。操作只接受已登錄的 sandbox 目標及指定腳本，並核對 Runner 的 SHA-256。QA 仍以原有的計畫與逐項驗收格式回報。

部署節點執行部署操作並產生收據。測試計畫用內建 `inspect-deployment-receipts` 規畫 QA 核對前置部署收據的情境，另用 `sandbox-e2e` 規畫 Runner 實跑。QA 取得固定執行器已驗證的部署目標、提交、作業 ID、完成時間與結束碼。計畫引用部署收據時，驗收報告須能對照原部署作業，系統核對後保存 `_deployment_receipts`。若部署使用合法的前版沿用，收據另列實際部署的 `deployedHead`。要求實際部署本次提交的情境須核對 `deployedHead` 與本次 `head` 相同。

動態工作圖送真人核准前，系統先核對部署角色擁有各固定收據操作，驗收角色可讀收據且沒有這些部署操作。啟用專用唯讀觀察者、`observeDriftBudget > 0`，並令骨架分流的 `routes.plan` 指向 planner 時，觀察者也會先審閱草稿文字中的分工。明確偏離走既有分流，由總控選 `plan` 退回 planner。工作圖重生後，`plan` 路線指向測試計畫。核准前呼叫受 planner 與全流程次數上限約束，語意審閱失敗會記錄，結構核對仍是必要條件。

Runner 取得 `AI_TEAM_E2E_EXPECTED_HEAD`。它必須確認服務實際提供同一版本，使用真實前端和後端，不啟動本機預覽伺服器或攔截 API，並執行測試計畫中安排的情境。失敗要回傳非零。成功時最後印出 `AI_TEAM_SANDBOX_E2E_PASS <完整 commit> <通過情境數>`，情境數必須大於零。發布閘門核對執行器收據、原部署識別及版本；同一個 commit 重新部署也須取得新的收據。
VM 直連的固定執行器以 `EXEC_OUTPUT` 保留最後 30 行一般輸出，另從整份輸出擷取 `AI_TEAM_EVIDENCE: <內容>` 標記的逐案結果，寫入 `EXEC_EVIDENCE:`。每行最多 300 字，最多保留最後 120 筆標記，另受 56 KB 回覆上限約束。檢查 `EXEC_EVIDENCE_OMITTED` 和實際保留的欄位，避免重印擠掉其他證據。舊 broker 不支援這項擷取，詳見[服務交付](service-delivery.md)。

### 沙箱 E2E 的截圖與影片（2026-12-04 起）

沙箱裡的畫面要經過固定執行器才能回到 Agent VM，流程如下：

1. 沙箱入口執行 Runner 時建立 `runs/<作業ID>/artifacts/`，以環境變數 `AI_TEAM_E2E_ARTIFACTS` 告訴 Runner。
   Runner 要讓人看畫面時，把 Playwright 的 `.png`／`.webm`（通常在 `test-results/`）複製到這個目錄；不放就沒有，既有 Runner 不受影響。
2. 作業成功（exit 0）後，入口把目錄中的檔案列成清單 `artifacts: [{name, size, sha256}]` 放進作業結果：只收一般檔案、不跟隨 symlink、略過以 `.` 開頭的名稱，
   核對 PNG／WebM 檔頭。上限與本機 E2E 相同：截圖 10 張、單張 10 MB；影片 10 支、單支 50 MB、總量 200 MB。
3. 固定執行器只對部署後 QA 的 `sandbox-e2e` 作業（有 `deployment_generation`）逐檔以 `artifact` 動作取回，大小與 SHA-256 相符才存到
   `<實例 home>/operation-artifacts/<任務>/<作業ID>/`；失敗最多重試 3 次，結果記在 journal 的 `artifacts`，不改變作業成敗。
4. 系統核對沙箱 E2E 通過收據時，在 QA 報告的 `_sandbox_e2e_receipt` 補上 `screenshots`／`videos` 張數，以主 App 把畫面貼到討論串（截圖在前），
   PR 說明的 QA 節點多一行張數。沒有取回畫面時，討論串會說明 Runner 要把檔案放進 `AI_TEAM_E2E_ARTIFACTS`。

專案端要同時：`playwright.config` 的 `use` 開 `screenshot: 'on'`／`video: 'on'`，以及 Runner 跑完測試後複製檔案。
改 Runner 會改變 `scriptSha256`。agent 不能自己更新釘選；任務提交新版 Runner 後，系統在部署前停下，請任務負責人審閱並按「核准新版驗收腳本」，見下方[釘選腳本改版的核准](#釘選腳本改版的核准)。
入口的 `artifact` 動作隨入口自動升級生效（見[沙箱目標與入口自動升級](direct-ssh-deployment.md#沙箱目標與入口自動升級)），不需重跑 `install-ssh-target.sh`。

部署階段先依[啟動收據規則](direct-ssh-deployment.md#遠端受理與可信檢查點)核對目前提交的固定執行器作業，通過才會把部署結果交給 QA。

部署後接沙箱 QA 的路線會在啟動部署前核對 Runner 入口。任務最終提交內的檔案與工作區檔案都必須符合任務快照的 `scriptSha256`。
已提交內容不符時，流程停下請負責人核准新版（下一節）；工作區檔案不符或讀不到時，照舊停止部署並回報錯誤。若只有提交前進而 Runner 不變，
仍須取得該提交的啟動收據，並由 QA 核對同次部署的驗收證據。

例外（2026-12-08 起，選用）：配置 `serviceTarget.deployUnaffectedPaths`（例如 `["qa/**"]`）後，新提交相對服務實際部署的提交只改了這些路徑時，
系統沿用前次部署與部署代號，不重跑部署節點；QA 仍以新提交執行 `sandbox-e2e`。判定由系統依 git diff 與執行器 journal 進行，
條件與限制見[工程流程](engineering-workflow.md#延後驗收與沿用前次結果2026-10-23)。路徑不能涵蓋部署檢查腳本（例如 start／health 腳本），載入配置時會拒絕。

QA 回報時若這次部署代號下完全沒有 `sandbox-e2e` 作業（部署換代後沿用了舊印象而沒重跑），系統直接請同一 QA 節點補跑重送一次，不經分流；
E2E 有跑但失敗或情境數為零時，照原本的受阻路線處理。

### 釘選腳本改版的核准

2026-12-04 起（#1071 之前是一般系統錯誤，停止訊息由說明模型推測，按鈕只有必定再失敗的「繼續執行」）。適用所有 `scriptSha256` 操作：沙箱 E2E Runner 與固定的 bash 腳本。

1. **何時停下**：部署節點（下一步是沙箱 QA）開始前核對 Runner，驗收節點開始前核對本節點的釘選腳本。比對的是**已提交**內容與任務快照的雜湊。
   不符時還原本輪計數與一次性授權（不算一次失敗），記下待核准的變更（操作、腳本、舊／新雜湊、commit），停在 AWAIT_HUMAN。
2. **停止訊息**：系統的固定白話說明，不呼叫說明模型。內容包括改到哪支腳本、為何要負責人確認、新增／刪除行數與 commit。
   按鈕只有：「核准新版驗收腳本」「看差異」（貼出差異）、「告訴它還缺什麼」、中止任務。
   差異的起點（2026-12-08 起）：這支腳本在本任務已核准過時，從上次核准的 commit 算起（`approvedPinHeads`），只看之後的改動；否則從任務起點算起。訊息會註明起點。
   重跑或承接都會因同一個舊雜湊再停一次，所以不提供「繼續執行」與「改用新任務繼續」。
3. **核准**：只有任務負責人能按。指令 `核准驗收腳本 <操作> <新雜湊> <commit>` 綁定版本；commit 或檔案內容已改變時拒絕，請重新整理選項。核准後：
   - 任務快照只改這個操作的 `scriptSha256`，其他設定沿用（舊快照存入 `migrationHistory`）。測試計畫核准改綁新配置版本，同一份計畫不必重核；驗收、審查與獨立驗證證據失效。
   - 新版只在本任務生效。`taskPins` 記住最初共用值和最後一次核准。改用新任務繼續時，系統核對團隊、儲存庫來源、基準分支、操作、共用舊值與核准紀錄。工作區須乾淨，核准提交須為承接提交的祖先或同一提交，腳本雜湊也須相符。條件不符就記錄原因，保留現行配置並依原流程重驗。承接不沿用需求、測試計畫或 PR 核准。
   - 任務直接排回佇列，接著部署與驗收，不必再按續跑。核准驗收腳本不等於核准 PR。
4. **不核准**：在「告訴它還缺什麼」寫修改意見，任務交回實作節點修改；改完提交後，會再請負責人核准一次。

**何時提供給其他任務**　負責人結案、僅建立 PR 或關閉未合併的 PR 都不會更新共用配置。
[PR 追蹤](engineering-workflow.md#pr-合併後結案2026-11-06)確認合併後，系統重查發布證據、PR 來源分支與核准的 HEAD、目標分支及儲存庫。
逐項讀取該次發布和最新遠端基準的 Git 物件，比對已核准的腳本內容。離線快取、模型回報與經驗都不能代替這些證據。

共用更新僅能改既有操作的 `scriptSha256`。`team-overlay/<配置檔>` 與線上 `teams/<配置檔>` 須一致，舊值只出現一次且腳本路徑相同。
整批先核對，再備份到 `$AI_TEAM_HOME/config-backups/pin-<時間>/`。寫入後須通過配置驗證且版本與預期相同，才讓新任務使用；既有快照不變。
核對失敗不寫入，寫入或重新載入失敗會嘗試還原，結果列入稽核與結案通知。PR 已合併仍會結案，未成功的共用更新須依紀錄核對基準與兩份配置後再部署。

#### 核准前的 agent 預審（2026-12-08，選用）

每改一版就要核准一次。#1073 的 Runner 核准了 3 次，其中一次是第一版斷言太弱（只比對部分字串），核准、部署、E2E 跑完後 QA 才對照計畫發現。
配置 `project.autonomy.scriptPinReview: true` 後，上面第 1 步發現新版時，系統先預審再決定要不要停給負責人：

1. **誰預審**：唯一一個已有結果的測試計畫節點（Gate `TEST_PLAN`）的角色，以唯讀（READ_ONLY）在任務工作區執行；
   沒有或不只一個計畫節點時略過預審。提示帶入新版與上次核准版（或任務起點）的差異、同區間變更的檔案，
   以及計畫中使用這個操作的情境全文。預審者對照每個情境的驗收條件、步驟與反例檢查斷言是否做到、證據是否以 `AI_TEAM_EVIDENCE:` 印出，不執行腳本。
   預審須區分一般輸出和標記證據，檢查必要欄位及截斷風險，不能只因標記在前段就要求重印。
2. **回報格式**：`verdict`（READY／GAPS）、`coverage`（每個使用該操作的情境一筆）、`gaps`、`summary`。
   系統只核對結構（情境不缺、不重複、無未知 ID；有缺口時必須是 GAPS），不合格時請同一預審更正重送一次。
3. **有缺口**：交回實作節點（與負責人寫修改意見同一條路），附上缺口清單，不先停給負責人；
   提交新版後再預審。整個任務最多退回 2 次（`#pin-review`），之後照原本停給負責人，卡片列出剩下的缺口。
4. **沒有缺口**：照原本停給負責人，核准卡附「agent 預審（agent 自陳，不是核准）」摘要與逐情境的對應位置，方便審閱。
5. **預審失敗或中斷**：直接照原本停給負責人，不擋流程。同一版本（操作＋新雜湊）只預審一次，續跑不重審。

預審不計入節點次數與自動交接額度，不新增權限；新版仍必須由負責人按「核准新版驗收腳本」才會使用。
實作與計畫節點的提示也會說明：每改一版都要再核准，修改時一次涵蓋計畫要求的斷言、反例與證據輸出，改輔助檔會連帶改到入口腳本。
**證據等級**：程式與流程測試通過；尚未以真實 Slack 任務驗證。

部署版本可用映像 digest 或建置輸入摘要核對，但摘要必須由部署時實際使用的來源產生，隨應用一起交付；
Runner 再與執行器從預期提交封裝的來源比較，不能只讀取模型填寫的版本字串。若已釘選的入口還會載入其他腳本，
入口也須核對這些輔助腳本的雜湊；更新輔助腳本後要重新審閱入口及配置中的 `scriptSha256`。

固定資料量、零筆等情境應使用隔離資料，不能為了驗收清空使用者的既有服務資料。
可以先對已部署主服務做唯讀 UI／API 一致性檢查，再以同一個 immutable 應用映像在授權沙箱啟動獨立資料庫的暫存實例，
執行精確資料量與邊界測試；主服務與暫存實例的結果須分開標記。暫存實例仍須使用真實前後端，不能改成 Mock 或本機預覽。
暫存資源以專案與作業 ID 命名，結束時只清除本次資源，保留原服務、資料卷及可追查的測試產物。

既有任務快照若缺少這條路線，先把 Runner 與配置實測完成，再套用新配置。
既有「核准配置更新」不允許路由與前置依賴變更，這類導入須使用已支援的「承接成新任務」機制保留成果，
重新取得計畫、驗收與發布證據；不可直接修改資料庫快照或把維運實測收據當成新任務的 QA 收據。

部署階段須完成啟動與健康檢查。某個 `REPAIR` 問題的全部 `requirement_ids` 都被同一份有效核准計畫的情境覆蓋，
且至少一項由 `sandbox-e2e` 情境驗證時，部署報告可將該問題留為 `OPEN`，交下一階段 QA 逐項實測。
例如功能需求由沙箱瀏覽器驗證、文件需求由獨立讀檔／文件建置情境驗證；不必把文件需求掛到無關的瀏覽器情境。
只有文件需求的問題、未覆蓋需求、待決問題與過期計畫核准不適用此例外。QA 與審查仍要求問題全部解決，發布仍須同版本、同次部署的真實 E2E 收據。

部署本身成功時回 `COMPLETED`，後續 QA 尚未執行寫在摘要與 `issue_checks`，不列為部署本身的 `uncertainties`。
部署或健康狀態確有未核實事項仍須 `BLOCKED`；不能虛報 `PASS` 或直接改任務快照。
舊判定要求同一問題的全部需求都由沙箱 E2E 覆蓋，會使混合功能／文件的問題卡在部署與 QA 互等；上述判定修正這個循環，部署成功仍不代表 QA 已通過。

## 運作方式

| 執行位置 | 瀏覽器從哪裡來 | 網路 |
|---|---|---|
| 實作／前端節點 | `cachePaths` 的 `.cache/ms-playwright`（Playwright 預設路徑），由 `e2e-browsers` 操作下載 | 依 runtime |
| QA（verification 節點） | 同一份快取，唯讀使用即可 | Codex 開 `localTestNetwork` 時只有 loopback；claude-code 不隔離 |
| 系統獨立驗證 | `<實例 home>/verification-cache/ms-playwright`（`IndependentVerifier.cacheEnvironment` 設定 `PLAYWRIGHT_BROWSERS_PATH`），首次下載後跨任務沿用 | 不隔離 |

QA 與獨立驗證都不能下載時，快取缺件代表實作階段沒有跑 `e2e-browsers`，與其他依賴快取一樣交回實作補跑。
沒有部署目標、採用本機預覽 E2E 時，系統獨立驗證的收據綁定 HEAD，QA 可直接引用，不必重跑同一組本機 E2E。
有部署目標時必須另取得 `sandbox-e2e` 的部署驗收收據，本機收據不能取代。

## 手寫配置片段（進階）

要自訂指令或節點分配時可以不用 `browserE2e`，直接手寫。手寫時系統不做就緒判定，指令一律執行，所以要等專案已有 Playwright 再加。以下片段經 `TeamCatalogTest.browserE2eSnippetFromDocsIsValid` 驗證可載入。專案的 `package.json` 需有 `test:e2e` 腳本（例如 `playwright test`）。

```json
"project": {
  "cachePaths": [".npm", ".cache/ms-playwright"],
  "operations": {
    "e2e-browsers": {"nodes": ["implementation", "frontend"], "directory": ".",
      "argv": ["npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"], "writes": []},
    "e2e": {"nodes": ["implementation", "frontend", "verification"], "directory": ".",
      "argv": ["npm", "run", "test:e2e"], "writes": ["test-results", "playwright-report"]}
  },
  "verification": {"commands": [
    ["npm", "ci"], ["npm", "test"], ["npm", "run", "build"],
    ["npm", "exec", "--", "playwright", "install", "--only-shell", "chromium"],
    ["npm", "run", "test:e2e"]
  ]}
},
"nodes": {"verification": {"writablePaths": ["tests/**", "node_modules/**", "coverage/**", "dist/**", "test-results/**", "playwright-report/**"]}},
"attachments": {"maxFiles": 10, "maxBytes": 10485760, "allow": ["test-results/**", "playwright-report/**"], "deny": []}
```

- 用 `npm exec` 而不是 `npx`，`requiredTools` 不必多加工具，claude-code 角色既有的 `Bash(npm *)` 也涵蓋。
- `verification.commands` 最多 5 個；放不下時保留 `test:e2e`，瀏覽器下載改由專案的 `pretest:e2e` 腳本處理。
- `attachments` 是整個團隊共用的政策：`allow` 只列測試產物時，其他角色也只能附這些路徑；已有附檔設定的團隊要合併。
- gradle-fullstack 類專案把 `directory` 換成前端目錄（例如 `frontend`），`writes` 與 `writablePaths` 跟著加上前綴；
  Codex QA 的固定操作會由系統自動加上 loopback `NO_PROXY` 前綴（見[本機測試能力](local-test-capabilities.md)）。

專案端的 `playwright.config`：

- `webServer` 啟動預覽伺服器並綁 `127.0.0.1`，`reuseExistingServer: false`。
- `use: { screenshot: 'on', video: 'on' }`，系統才有截圖與影片可以貼到討論串。
- 不需要額外的 Chromium 參數：Playwright 預設 `chromiumSandbox: false`，實測在雙層沙箱內可啟動。
- `workers` 從 1 開始；agent 節點 `TasksMax=512`、獨立驗證 `TasksMax=256`，多 worker 前先觀察。

## 主機前置（管理者執行）

headless Chromium 需要系統函式庫，bootstrap 腳本不會用 sudo 安裝。Ubuntu 24.04 上最小清單（實測後 `ldd` 無缺件）：

```bash
sudo apt-get install -y --no-install-recommends libatk1.0-0t64 libatk-bridge2.0-0t64 libatspi2.0-0t64 libgbm1 libxcomposite1 libxdamage1 libxext6 libxfixes3 libxrandr2
```

截圖要顯示中文時另裝 CJK 字型（例如 `fonts-noto-cjk`），否則會是方框。完整清單可用 `npx playwright install-deps --dry-run chromium` 查詢。

## 實測紀錄（ubuntu-dev，Playwright 1.49.1，codex-cli 0.166.0）

最小專案：Node 靜態頁＋`webServer`，一個點擊斷言與截圖。

| 包裝 | 結果 | pids 峰值 | 記憶體峰值 |
|---|---|---|---|
| agent 節點外層 systemd（`ProtectSystem=strict`、`ProtectHome=read-only`、`PrivateTmp`、TasksMax 512） | 通過、產生截圖 | 95 | 約 280 MB |
| 上述＋Codex `localTestNetwork` profile（指令帶 loopback `NO_PROXY`） | 通過、產生截圖；`page.goto` 外部網站被拒 | 114 | 約 310 MB |
| 獨立驗證式 `env -i`＋私有 HOME（TasksMax 256、CPU 200%） | 通過、產生截圖 | 96 | 約 280 MB |

實際專案的 dev server、多個頁面與多 worker 會更重，資源上限是否足夠要在第一個真實任務觀察。
