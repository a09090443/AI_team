---
title: 唯讀監控頁
description: 選用、預設關閉、只綁本機的監控網頁：總覽與九個分頁的資料來源、驗收證據、安全邊界與已知限制。
---

# 唯讀監控頁

用瀏覽器即時看單一任務的現場，不必 ssh 進去查 SQLite、`audit_log` 與 `flow-assets`。
網頁**全唯讀**：只有 GET 與 SSE，不放任何核准或操作按鈕，不寫資料庫、不改快照、不呼叫 runtime。
適用任何團隊配置（固定流程或 `dynamicPlan`），由各實例以環境變數決定是否開啟。

:::info[驗證狀態]

下方總覽與九個任務分頁的操作畫面以模擬資料在 Chrome 或 Edge 擷取。原有六個分頁與 SSE 即時更新曾使用本機假資料開發伺服器（`MonitorDevServer`）在瀏覽器逐頁實測。總覽的任務統計已在瀏覽器對照實際資料。各實例另行授權啟用，驗證範圍見本機部署紀錄。

:::

## 開啟方式

| 環境變數 | 預設 | 說明 |
|---|---|---|
| `AI_TEAM_MONITOR_ENABLED` | 未設＝關閉 | 設為 `true` 才開 HTTP；其他值一律視為關閉 |
| `AI_TEAM_MONITOR_PORT` | `8787` | 1024–65535；格式不對時服務啟動失敗（不會默默改用預設） |

- 關閉時 `application.yml` 維持 `web-application-type: none`，監控 bean 全部標 `@ConditionalOnWebApplication` 不載入，行為與未加此功能前相同。
- 開啟時 `MonitorSettings.apply` 在命令列附加 `--spring.main.web-application-type=servlet`、`--server.address=127.0.0.1`、`--server.port=<port>`。
  命令列優先於設定檔與環境變數，所以**無法經由其他設定改成對外開放**。
- 另有 `LoopbackOnlyFilter`：來源不是 loopback 字面 IP 一律 403，並加上 `Cache-Control: no-store`、`nosniff`、`no-referrer` 標頭（雙保險）。
- 沒有登入機制；從自己電腦連線請用 SSH tunnel：

```bash
ssh -N -L 8787:127.0.0.1:8787 agent@<vm>
# 之後在本機瀏覽器開 http://127.0.0.1:8787/monitor/
```

同一台 VM 有多個服務實例時，每個實例要設不同的 `AI_TEAM_MONITOR_PORT`，否則後啟動的那個會因埠被占用而啟動失敗。

## 跟著畫面查一次商品搜尋問題

以下是 Chrome 實際開啟監控前端的截圖，使用本機模擬 API 與虛構的 node-web 商品資料。畫面中的角色、模型、編號和結果都是示例。若要放大細節，可在 Chrome 對圖片按右鍵，選擇在新分頁開啟圖片。

使用者希望清除搜尋後能看見全部商品。開發者已回報修正，測試角色正在重驗。可以依序確認**誰在執行、哪裡曾經受阻、哪一項還缺證據**。

### 總覽與 Agent 狀態

先看上方的任務總數，再看 Agent 區塊。此例有 3 筆任務、4 個角色，只有 `tester` 正在執行。點執行中那列的任務編號，可直接追蹤 `verify` 階段。

![監控總覽列出三筆任務。測試工程師使用 codex 執行 verify，模型由 CLI 預設。](./img/monitor/overview.png)

*範例資料｜上方表格列出本次呼叫，下方角色卡列出目前配置。「CLI 預設」表示這次沒有指定模型。*

按「本頁有受阻紀錄」縮小範圍，再點任務旁的「受阻紀錄」進入自主排錯。

![開啟受阻篩選後，任務列表只剩一筆，總覽仍顯示三筆。](./img/monitor/filtered.png)

*範例資料｜列表從 3 筆縮為 1 筆。執行中的任務也可能保留尚待重驗的受阻發現。*

### 動態流程

點任務編號後，在「動態流程」搜尋「清除」。從時間軸下方往上讀，就能依序找到退回、重新派工與重驗事件。

![搜尋清除後，八筆事件中有五筆符合，包含退回、總控派工和呼叫 agent。](./img/monitor/timeline.png)

*範例資料｜搜尋只顯示符合的事件。按「清除篩選」可找回未包含該關鍵字的修復紀錄。*

### 五問審核

進入「自主排錯」，展開各輪審核紀錄，比對逐題依據、草稿版本與退回原因。最近一輪預設展開。未啟用或還沒有審核紀錄時不顯示此區。

![監控頁的五問審核區顯示退件與修正後逐題審核結果](./img/monitor/requirement-review.png)

*模擬 API 資料驅動的實際監控頁。展開最新紀錄，對照先前草稿與本輪判定。*

### 自主排錯

在「問題與處理證據」展開「發現依據」，再對照下方的「處理與重驗歷程」。若要追查影響範圍，點「相關需求 R1」。

![問題 I1 的發現依據已展開，下方並列狀態變更、修正回報與派工紀錄。](./img/monitor/recovery.png)

*範例資料｜清除輸入後仍顯示 0 筆商品。開發者雖已回報修正，這項問題仍缺逐項處理證據。*

### 需求驗收

先核對需求 R1 下的兩項驗收條件。展開 A1 的 `verify` 結果，查看執行指令、證據和版本，再比對 A2 的預期結果。

![搜尋商品需求下，A1 展開 PASS 證據，A2 尚無版本相符的情境結果。](./img/monitor/acceptance.png)

*範例資料｜A1 已找到 3 筆符合的商品。A2 要求清除後恢復全部 12 筆，仍待重驗。*

按「只看缺口」，確認接下來還需要補哪一項證據。

![只看缺口已啟用，列表只保留清除搜尋後恢復完整清單的 A2。](./img/monitor/gaps.png)

*範例資料｜上方仍統計 2 個驗收項目，下方只列出 A2。可從「查看排錯紀錄」回查處理經過。*

### 工作圖

點選 `build` 節點，右側會顯示執行角色、造訪次數、收據及工作單。沿著連線找到接手的 `verify` 節點。

![工作圖選取已完成的 build 節點，右側列出工作單，下一個 verify 節點正在執行。](./img/monitor/graph.png)

*範例資料｜前端開發已執行 2 次且有收據。測試節點仍在執行，整體進度為 4 個節點中完成 2 個。*

#### 重播工作圖

想查「測試為什麼又交回前端」時，按「重播工作圖」，再按「下一個異常」。本例會依序停在測試回報失敗、退回、派發返工單。右側可對照事件時間、紀錄者、負責角色、配置與回報內容。

![重播停在第 8 筆事件，紫色路徑從 verify 指回 build，右側顯示 planner 將 A2 交給 builder 返工。](./img/monitor/replay.png)

*Chrome 實際畫面，使用本機模擬資料。第 8 步顯示返工目標為恢復全部 12 筆商品。這時尚無修正後的驗收結果。*

- 按「播放」依事件順序前進，1× 每 1.5 秒一步，可選 0.5×、1×、2×、5×、10×。按「暫停」停留，按「重新播放」從本批第一步開始。
- 拖曳時間軸、按「上一步」或「下一步」會暫停。點節點可跳回截至目前步驟的最後一筆對應紀錄。紫線表示相鄰不同節點的紀錄順序，無法單憑連線證明因果。
- 「下一個異常」會循環找出錯誤、退回、工具被拒、返工單與可辨識的受阻或未通過回報。未使用標準狀態值的回報仍可逐筆查看。
- 重播固定所選工作圖，頁首摘要保持即時。按「返回即時」離開重播，若原先選了遷移前版本，請再切回「目前配置」。全程只讀取紀錄，不重新執行任務或呼叫模型。

**資料範圍**

每批最多 5,000 筆稽核事件，可按「載入下一批」或「回第一批」。另從自主排錯取得最近 50 筆階段回報，按時間插入對應批次，同毫秒先列稽核事件。兩類紀錄的編號各自獨立。切換批次後只呈現該批紀錄。

節點顯示截至這一步的最後一筆可比對紀錄。呼叫與派工依固定格式的節點識別，階段回報依儲存的節點識別。若有配置遷移，只將明確符合所選版本的紀錄標在圖上。缺少依據時顯示「未知」，不以最新收據回填。CLI 和模型來自所選角色配置，無法證明當次實際選用的模型。階段回報與獨立驗收證據請分開判讀。

### 任務內容

從「原始需求」往下對照「工作計畫」的依賴與驗收欄，再查看各節點最新一張工作單。

![原始需求下方列出四項工作、build 返工單及派工紀錄。](./img/monitor/brief.png)

*範例資料｜工作單將修正範圍對應到 A2，完成條件是清除後顯示全部商品。*

### 提示詞

選擇帶星號的角色，按「差異」比對凍結版與現行版。要查該次呼叫收到的內容，到「實際送出」選擇對應檔案。

![測試工程師的提示詞差異以綠色顯示新增行，下方已選取 prompt.md。](./img/monitor/prompts.png)

*範例資料｜現行版新增了核對清單筆數的指示。下方的本輪任務提示可用來查證該次呼叫的輸入。*

### 記憶分層

在共同記憶的「交接紀錄」按「查看內容」，核對角色交接時可見的資訊。

![交接紀錄展開顯示搜尋功能的重驗摘要，旁邊列出工作單和問題清單。](./img/monitor/memory.png)

*範例資料｜上方可讀取共用摘要。下方角色私有記憶只列執行資訊，不提供 CLI 對話全文。*

### 來回次數

在角色交接矩陣由列讀到欄，再以「各節點返工」和「執行序列」確認哪些步驟重跑。

![五張指標卡、角色交接矩陣、節點返工長條與執行序列。](./img/monitor/roundtrips.png)

*範例資料｜從 builder 交給 tester 共 2 次，反向交接 1 次。build 與 verify 各返工 1 次。*

## Agent 效能分析

從頁首選「Agent 效能分析」（`#/metrics`）。下列七張為 Edge 開啟實際建置產物，以合成回應模擬 node-web 資料。模擬串流沒有常駐連線，右上角可能顯示重新連線。這組畫面不代表正式環境效能。

### 總覽

![效能總覽顯示呼叫、涵蓋率、成功率、用量、重工與每日趨勢](./img/monitor/metrics-overview.png)

*模擬資料。上方選期間，卡片下方顯示每個指標的分母或涵蓋率。長條圖列最近 14 個有紀錄的 UTC 日期。*

本機最近 5,000 筆呼叫每分鐘重新讀取，可手動更新。先取得切片、連結判定，再做篩選；達上限時較早資料及跨界工作項可能不完整。歷史回補只有稽核，不補造 Token、模型、耗時或結果。

- 執行成功率計算 OK 除以 OK、ERROR、TIMEOUT、CANCELLED、INTERRUPTED 總數。包含 CLI 內部工具執行時間。P50、P95 採最接近的上排名，只計有耗時的呼叫。
- 首次契約通過率以任務、配置、需求基準、節點分組，略過諮詢，將第一筆可判定的結果歸入首次送審的角色和模型。首次訪問且被接受才算通過。節點契約通過不等同交付成功。
- Token 只加完整回報的輸入和輸出，不重複加計快取與推理。金額與 Token 分開標示涵蓋率。每交付 Token 以篩選集合內總量（含失敗及返工）除以狀態為 COMPLETED 或 PR_CREATED 的獨立任務數，須所有列有用量且任務均已結案、失敗或取消。限定角色時只看該角色消耗。交付時間以任務建立至末次更新近似，含等待；未拆分工具時間、排隊與真人等待。
- 用量涵蓋率的分母為有紀錄的呼叫，包括歷史回補。無法計入完全漏寫的紀錄。若服務記錄警告，請避免比較該區間。

### Session 成本

![Session 成本依 CLI 列出指紋、模型、兩種金額與各自的涵蓋筆數](./img/monitor/metrics-sessions.png)

*模擬資料。在「Agent 效能分析」選「Session 成本」。第一列 Codex 兩次呼叫估算合計 0.09 美元，CLI 沒有回報金額。第二列只有部分呼叫可估價。*

- 依 CLI 與 session 指紋合併續跑，只加總上方篩選後的已知值。每欄分別顯示已知筆數與呼叫總數，沒有資料顯示「—」。期間、角色或最近 5,000 筆限制可能截斷 session。舊紀錄沒有指紋，列入未歸組筆數。
- 預估 API 等值成本使用呼叫當時的 [費率設定](/agent/configuration)。「含指定模型」表示有用量只能採用請求指定的模型，實際路由可能不同。CLI 回報金額取自整次呼叫，不加模型分項，不代表訂閱帳單扣款。兩欄不可相加。

### Agent 分析

![在角色選單篩選協調者後依節點和模型分列](./img/monitor/metrics-agent.png)

*模擬資料。選擇角色，再選節點、模型、配置或工作契約。相同角色在不同節點的呼叫分開統計，模型選單含推理強度。*

### 模型與配置比較

![同一分流節點兩個模型的獨立任務數、用量及通過率差異](./img/monitor/metrics-compare.png)

*模擬資料。在相同角色、節點、呼叫類型及契約下選兩組指定模型或版本。也能輸入切換時間和兩側天數。*

比較受上方期間及篩選條件限制，跨月前可先改選「全部」。排除歷史回補。可限制每組最多最近 30 個獨立任務。百分比指標以百分點顯示差異，其他數值以 A 為分母。樣本提示以較小組的獨立任務數為準，10、30、100 僅是觀察門檻。任務難度、工具、流程與交疊樣本都可能干擾，不能推論因果。動態配置重生後版本可能因任務而異，跨任務可選模型或日期。配置表是服務啟動時的觀察紀錄，第一筆作基準，無法回推早期 CLI 實際選模。

### 返工分析

![品質返工項目與修復呼叫的用量、耗時及追溯入口](./img/monitor/metrics-rework.png)

*模擬資料。從返工分析展開證據，核對原成果、發現、修復與驗收。*

只連結同任務、配置、基準和 HEAD 唯一對應的實作，且驗收或審查者與實作者不同。流程閘門退回的 FAIL 情境或審查 blockers 為發現，須後續同實作節點從該 HEAD 修改並通過實作契約，才計一次品質返工。分母為有此返工或另有相符獨立收據並獲驗收／審查接受的實作工作項。最終重驗通過看最後可判定的版本。這是有證據鏈的指標，無法判斷所有根因；獨立收據按當時欄位關聯，不另執行驗證。單純重試、重驗和歸屬不明都不直接算品質返工。切換模型時，修復呼叫用量算在修復者，工作項返工率算在原始成果。既有「來回次數」仍統計重訪。

### 跨專案

![三個來源分組顯示角色用量、涵蓋率與成功率](./img/monitor/metrics-projects.png)

*模擬資料。選專案、角色和期間，逐一比較相同工作。無法讀取的來源單獨提示。*

各服務的監控埠限同機 loopback。只在信任同機使用者且獲授權的環境啟用。各來源均須開啟監控，使用不同的埠。在僅分享統計的服務同時設定 `AI_TEAM_METRICS_SHARE=true` 和 `AI_TEAM_METRICS_SUMMARY_ONLY=true`，其餘 HTTP 路徑一律 404。主監控設定 `AI_TEAM_METRICS_PEERS=demo-a:18881,demo-b:18882`，以逗號分隔最多八個名稱及埠。重啟後在主監控查核。未設定時僅本機。取消分享後重啟，並停用不需的監控服務。

來源只提供角色、節點、呼叫類型、runtime、指定模型及推理強度的分組計數與加總。節點名稱可能透露工作類別，啟用前確認可分享。無任務編號、需求、提示、報告或逐筆紀錄。主站不代理任意 URL，不追隨重新導向，不落地保存其他實例資料。

### 任務模型用量

![任務用量分頁展開單次呼叫，顯示配置、報告雜湊及證據入口](./img/monitor/metrics-task.png)

*模擬資料。從任務詳情選「模型用量」，展開「證據」查看快取、推理、配置、HEAD 及時間軸等連結。指定值和實際回報分欄，後者未知時不以目前設定補值。*

## 查找任務與事件

- 任務按編號由新到舊排列，每頁 100 筆。狀態由伺服器篩選，切換時回到第一頁。搜尋只比對本頁的編號、需求前 200 字與節點，翻頁會保留關鍵字。已知編號可直接開啟 `#/task/<id>`。
- 動態流程可依角色、事件類型、稽核編號或內容搜尋，並切換各類事件的顯示。類型旁的筆數是搜尋前的數量。「清除篩選」會還原全部已保留事件。
- 時間軸由舊往新讀取、畫面由新往舊排列。每輪最多讀 5,000 筆，滿額時按「繼續讀取較新事件」確認後續資料。畫面只保留已讀取的最後 5,000 筆供搜尋。讀取失敗按「重試」可從最後成功的一頁接續。
- SSE 連線建立或恢復時會重新查詢。若懷疑漏掉推送，可在清單或時間軸按「重新整理」更新該區資料。

## 監控總覽與追溯方式

首頁的 Agent 區塊列出目前載入的專案、角色名稱與 ID、CLI（runtime ID）及模型。執行中角色數依角色 ID 去重，逐次呼叫另列任務連結、階段、CLI、本次指定模型與開始時間。現行配置可能與執行中任務的凍結版本不同。未指定模型顯示「CLI 預設」，無法從配置推斷供應商實際選用的模型。

狀態取自 `ConfiguredExecutor` 的 runtime 呼叫，涵蓋配置式節點、角色對話、諮詢、觀察及規則提案。呼叫返回或拋錯時移除記憶體紀錄，不保存提示、參數或 session。閒置只表示目前沒有這類呼叫，不代表 Slack 連線狀態。legacy 階段與獨立錯誤解說不計入。首頁可見時每 5 秒更新，切回頁面也會更新，短暫呼叫可能落在兩次更新之間。

首頁按 `task.state` 彙總整個實例，執行中含所有以 `_RUNNING` 結尾的狀態，已完成只計 `COMPLETED`。下方狀態按鈕顯示各狀態總數。清單的「本頁有受阻紀錄」只統計本頁快照仍有 `blockedFindings` 的任務。等待真人可能是核准流程，不能直接視為受阻。清單需求摘要與詳情共用遮蔽規則。

- **自主排錯**（`#/task/<id>/recovery`）可從受阻發現、問題 ID 與證據追查派工、諮詢、工作單及現存收據。稽核列出最近 100 筆錯誤、拒絕、退回、派工、恢復或狀態變更。另列最近 50 次階段回報，包含可用的發現及 `resolution` 中的嘗試、協作、替代方案與需真人決定的原因。角色回報、承接證據與最新收據各自呈現，無關聯鍵時不推斷因果。舊任務沒有快照仍可看歷史。
- **需求驗收**（`#/task/<id>/acceptance`）依凍結配置的 gate 取得現存需求、計畫與驗收收據。需求 ID 對照問題和情境，原子驗收 ID 對照工作單與情境。沒有原子項目的舊版每項需求計一次。計畫需符合目前 `baselineRevision`，驗收收據需同時符合基準與所屬計畫的 `Traceability.digest`，不採用歷史收據或受阻報告。
- 「只看缺口」列出沒有情境，或任一對應情境缺結果、未 PASS、缺指令、實際結果或證據的項目。情境報告 PASS 只表示已有上述欄位，不能證明目前 HEAD 已獨立重驗、所有驗收節點已完成或已獲核准。獨立收據與變更檔案僅以任務為單位顯示，未逐檔歸屬到需求。缺需求基準時不推算覆蓋率。

## 九個任務分頁

| 分頁 | 資料來源 | 呈現 |
|---|---|---|
| 自主排錯 | `audit_log`、`stage_attempt`、流程快照 | 歷次處理、諮詢與派工、問題證據和現存收據 |
| 需求驗收 | 凍結節點、`receipts`、`workOrders`、`issueInventory`、`independentEvidence` | 逐項情境、證據、版本及缺口 |
| 動態流程 | `audit_log`（依 id 遞增，`after` 游標分頁，單次上限 500）、`task.state`、`flow_run` 的 `node`／`activeNode`／`lastBlockReason` | 時間軸，可依 action 篩選；SSE 有新事件時自動補拉 |
| 工作圖 | 任務凍結快照的配置 → `WorkGraph.fromDefinition`，狀態用 `WorkObserver.statuses(graph, flow)`；`migrationHistory` 保留重生前的版本 | DAG（dagre 排版），節點顏色＝狀態；點節點看工作單、receipt、blockedFinding、visits。分流節點的控制邊預設隱藏，可勾選顯示 |
| 任務內容 | `task.request_text`、`flow.context` 中的真人補充、`workPlan`、`workOrders`（每節點最新一張）、`assignmentHistory`、`assignments` | 原始需求 → 工作計畫 → 工作單對照 |
| 提示詞 | 凍結版：快照 `assets[role.prompt()]`＋`sharedInstructions`；現行版：`TeamCatalog.snapshot().assets()`；實際送出：`AI_TEAM_HOME/flow-assets/<task>/<rev>/<node>-call-*/` 的 `system.md`、`prompt.md`、`schema.json`、`input.json`、`rejected.json` | 依角色看凍結版／現行版與逐行差異；依呼叫時間列出實際送出的檔案 |
| 記憶分層 | 共同記憶：`context`（顯示對 `FlowContext.MAX` 的使用量）、`workPlan`、`workOrders`、`receipts`、`blockedFindings`、`issueInventory`、`issueEvidence`、`board`、`consultations`；角色私有記憶：`stage_attempt.session_id`、`task_checkpoint` 的 runtime／model／session | 兩層分區。私有層**只列 session 中繼資料**：內容在各 CLI 自己的 session，系統不保存，換 CLI 不延續 |
| 模型用量 | agent_execution、agent_model_usage、agent_outcome_event | 逐次呼叫、覆蓋率與驗收追溯 |
| 來回次數 | 見下節 | 五個指標卡、角色×角色交接矩陣、各節點返工長條、執行序列 |

`/memory` 回應會先移除 `snapshot` 與 `migrationHistory` 再遮蔽，避免整份配置與提示重複送出。

### 來回次數的定義（`RoundTripMetrics`）

| 指標 | 算法 |
|---|---|
| 角色切換 | 取 `RUNTIME_CALL` 中 `actor≠system` 且 `detail` 以「節點=」開頭的紀錄（一般節點執行），依時間排序，相鄰兩筆角色不同算一次。以「回答節點」開頭的諮詢與其他輔助呼叫**不列入** |
| 返工 | 各節點 `max(visits−1, 0)` 合計；另列 `automaticHandoffs`／（6＋`automaticHandoffExtraBudget`）與工作單中 `rework` 不是「首次執行」的張數 |
| 諮詢與派工 | 諮詢＝`consultUsed`（與 `consultations` 筆數）；派工＝`DISPATCH` 稽核筆數。加入此功能前的舊任務沒有 `DISPATCH`，改用 `assignmentHistory` 筆數並標示「推估」 |

`DISPATCH` 是本功能新增的稽核 action：總控每核發一張工作單（已核准佇列的派發，或協調者重新派工）記一筆，
`actor`＝核發者，`detail`＝`節點=…；角色=…；原因=…；返工=…；目標=…`。因為 `workOrders` 只保留每個節點最新一張，
派工次數只能從稽核數。見[資料模型](data-model.md)。

## API

全部在 `/monitor/api/` 下，task id 必須是數字字串（否則 400），不存在回 404。

| 端點 | 內容 |
|---|---|
| `GET /overview` | 本實例各任務狀態筆數 |
| `GET /agents` | 專案、目前配置角色、執行中的配置式 runtime 呼叫 |
| `GET /tasks/{id}/recovery` | 受阻發現、派工、問題及歷史處理紀錄 |
| `GET /tasks/{id}/acceptance` | 需求、工作單、測試計畫、版本相符的情境結果與獨立收據摘要 |
| `GET /tasks?state=&before=&limit=` | 任務列表（含目前節點、承接鏈） |
| `GET /tasks/{id}` | 摘要與 flow 主要欄位 |
| `GET /tasks/{id}/timeline?after=` | 稽核時間軸 |
| `GET /tasks/{id}/graph?history=` | 工作圖（`history` 指定 `migrationHistory` 的第幾版） |
| `GET /tasks/{id}/brief` | 任務內容 |
| `GET /tasks/{id}/prompts`、`/prompts/{revision}/{call}/{file}` | 提示詞列表與單一實際送出檔 |
| `GET /tasks/{id}/memory` | 記憶分層 |
| `GET /metrics?task=<id>` | 本機效能與呼叫，task 選填，無資料回空陣列，省略時附最近 300 筆配置觀察 |
| `GET /metrics/projects?days=30` | 本機及授權來源分組統計，期間 0、7、30、90 天，0 為全部 |
| `GET /metrics/summary?days=30` | 選配分享本機彙總，預設 404 |
| `GET /tasks/{id}/roundtrips` | 來回次數 |
| `GET /stream` | SSE：`audit`（稽核新增）與 `flow`（快照保存）事件，只帶 `taskId`／`action`，前端再拉細節 |

`/monitor`、`/monitor/` 轉到 `/monitor/index.html`；前端用 hash 路由（`#/task/<id>/<tab>`），不需要伺服器端 SPA fallback。

## 安全與效能邊界

- **不另開資料庫連線**：共用主服務的 `JdbcTemplate`（Hikari pool=1、SQLite 沒開 WAL）。另開唯讀連線在非 WAL 模式下會讓主服務寫入遇到 `SQLITE_BUSY`，所以刻意排隊；所有查詢都有上限。
- **即時推送不拖慢任務**：`AuditLog.record` 與 `TaskStore.saveFlow` 成功後才發事件（publisher 是選配，未開監控時沒有接收者）；`MonitorStream` 用有上限的佇列與背景執行緒送出，最多 20 個連線、每 20 秒心跳，佇列滿就丟棄事件而不阻塞寫入端。
- **檔案讀取白名單**（`PromptFiles`）：只列舉 `<node>-call-*` 目錄，只讀上表五個檔名，名稱不可以點開頭，`realPath` 必須仍在 `flow-assets` 內；單檔上限 256 KB（超過截斷並標示），單任務最多列 500 次呼叫。不讀 CLI 自己的對話紀錄（與登入檔同目錄）。
- **遮蔽**（`Redaction`）：顯示前遮蔽 `xox*-`、`xapp-`、`gh*_`、`github_pat_`、`sk-`、`AKIA`、`Bearer`、PEM 私鑰樣式，以及服務實際持有的 GitHub／Slack token 值。這是降低誤露的保護，不是完整的機密掃描；頁面仍只應經 SSH tunnel 給維運者看。

## 前端與建置產物

- 原始碼在 repo 根目錄 `monitor-ui/`（React 19＋TypeScript＋Vite，`@xyflow/react`＋`@dagrejs/dagre` 畫工作圖，未用 UI 框架）。
- `npm run build` 會做型別檢查、把產物輸出到 `orchestrator/src/main/resources/static/monitor/`，並寫入 `source.sha256`（每個原始檔去掉 CR 後取 sha256，清單再取 sha256）。**產物有提交進版控**：VM 的 `install-app.sh` 只跑 `mvn package`，不需要在 VM 上裝 node 或下載 npm 套件，建置維持離線可重現。
- `deploy/bootstrap/check-source.sh` 以 `sha256sum` 重算戳記比對；改了 `monitor-ui/` 卻沒重建產物會失敗（不需要 node）。`npm run check` 是同一檢查的 node 版。
- 本機檢查畫面：`orchestrator` 測試 classpath 下的 `MonitorDevServer` 用假資料（兩個任務、node-web 快照、稽核與一次 flow-assets 呼叫，並每 8 秒追加一筆模擬事件）啟動監控頁，不連 Slack、不讀真實資料庫：

```bash
cd orchestrator
mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
java -cp "target/test-classes:target/classes:$(cat target/cp.txt)" \
  com.zipe.aiteam.monitor.MonitorDevServer target/monitor-dev 18787
# 開 http://127.0.0.1:18787/monitor/ ；Windows 的 classpath 分隔符改用 ;
# 前端開發：另開 cd monitor-ui && npm run dev（Vite 會把 /monitor/api 轉到 18787）
```

## 設計取捨與已知限制

- **內嵌主服務而非獨立程式**：可直接共用單一 SQLite 連線、即時事件與 `TeamCatalog`，不必處理跨程序鎖；代價是主服務多了 servlet 依賴（未開啟時不啟動 web server）。
- 遮蔽規則另建 `Redaction`，沒有把 `PullRequestPublisher.redact` 抽成共用：兩者用途不同（PR 內文 vs 顯示任意檔案），避免改動發布路徑。
- 前端用 hash 路由，沒有引入 react-router。
- 工作圖顯示的是**任務凍結快照**的配置；現行磁碟配置只在提示詞分頁比對差異。
- 任務明細限單一實例。跨專案只讀取選配的同機統計彙總。
- 指標只反映有稽核的事件：舊任務的派工數是推估；諮詢以外的輔助呼叫不列入角色切換。
