# AI Team 專案導覽

## 專案 Skill 選用

每次接到需求，先依下列用途比對任務目標，包含使用者未點名 Skill 的情況。讀取適用的
`.agents/skills/<名稱>/SKILL.md` 並依其流程執行。若工具只列名稱或未提供原生 Skill 入口，
直接依專案相對路徑讀取。存取環境用的 Skill 不取代分析或驗證用的 Skill。無法使用時說明限制與替代驗證。

<!-- BEGIN GENERATED SKILL INDEX -->
- **context-compression**　This skill should be used when long-running agent sessions need context compression, structured summarization, compaction, token-per-task optimization, or durable handoff summaries that preserve decisions, files, risks, and next actions.
- **design-import**　使用者提供一份已設計好的頁面（claude.ai 設計 artifact、網頁網址、Figma、截圖、HTML 或其他工具匯出檔），要交給前端／UI agent 實作時使用。把任何來源整理成同一格式的「設計包」放進目標專案 repo，讓各 runtime 的 agent 都能讀，再產生派工訊息。
- **docs-sync**　在 AI Team 專案中開始任何工作、回答專案問題、或完成任何程式／配置／部署修改時使用。依 AGENTS.md「文件優先」規則找出並閱讀相關文件，發現文件缺漏或與程式不符時補寫或修正文件，最後以 docs-site build 驗證。
- **five-question-test**　依任務編號逐題測試 AI Team 需求分析與五問，支援指定題號、選模及預覽。適用於「測五問」「沿用原單模型」「指定主責或審核模型」等要求。查歷史裁定、續跑正式任務或修改團隊預設模型另循原流程。
- **sandbox-setup**　在 AI Team 專案建立、重建共用沙箱 VM，或讓某個 orchestrator 實例（專案）接上沙箱，使該專案的 Slack agent 能在沙箱部署服務供本機測試。使用者提到「建沙箱」「讓 <專案> 接沙箱」「重建沙箱」「沙箱部署失敗」時使用。
- **service-build**　由 Slack agent 在已授權主機準備環境、建置既有系統、啟動、檢查並修復一般部署問題；更換主機時沿用流程與更新主機設定。
- **slack-agent-registration**　在 AI Team 新增 Agent 或配置式角色時一併檢查 Slack 身分。建立、續辦或驗證角色 Slack App、設定直接 @、準備角色 manifest 或排查註冊失敗時使用。一般 Slack 訊息、主 App 初始安裝及單純模型切換不適用。
- **task-efficiency**　分析 AI Team 任務從建單到交付的完成度、各階段 Token、執行與等待耗時、錯誤退回次數、每次重跑的額外 Token 和耗時。適用指定任務或最近數筆比較，不用於單純查模型價格、執行任務或核准發布。
- **virtualbox-control**　建立及管理本機 VirtualBox VM，以 Vagrant 建立 Ubuntu 開發／測試環境，並以 VBoxManage 管理電源、快照、資源及複製／匯入匯出；新 VM 預設 SSH 金鑰免密碼登入並停用非必要主機共享。適用於 Ubuntu VM 建立／重建與既有 VM 管理，不涵蓋 Windows 自動安裝或正式環境自動部署。
<!-- END GENERATED SKILL INDEX -->

## 專案終極目標（所有修改的判斷基準）

**讓 AI agent 能跨專案自主協作，從理解需求到驗收交付，全程自行發現、診斷、修復錯誤並重新驗證，
無須真人介入排錯。每項任務都要提供清楚、完整且可追溯的流程紀錄，讓使用者能查驗做法是否正確、操作是否安全、結果是否符合需求。**

- **自主排錯**：在授權與預算內自行調查、改派、返工並重驗受影響項目。若無法安全繼續，保留進度與證據，
  明列受阻原因及恢復條件。需要真人決策時只提出必須由人決定的事項，排錯與修復仍由 agent 負責。
- **任務失敗診斷**：查詢任務失敗、受阻或反覆返工的原因時，依下列順序處理，即使只回答問題也適用。
  1. **查核任務紀錄**。依原始需求與該次任務快照，按時間比對派工、角色輸入與輸出、監督與交接紀錄、
     稽核事件及執行收據，找出最早偏離預期的環節。不得只憑最後一則錯誤、Slack 摘要或角色自述認定根因。
  2. **定位原因**。核對需求分析與任務指派是否正確、角色提示詞是否清楚、交接是否遺漏關鍵資訊、
     監控者是否依職責及時發現並回報、應有的介入是否執行並生效。評估模型推理能力是否足夠前，
     先查明當時可用的資訊、工具、權限與環境限制。引用紀錄位置，區分起因、未能攔截或修正的原因及後續影響。
     證據不足時標明未知與待驗假設，先在授權內補查，不逕自歸因於模型能力不足。
  3. **分析通用解法**。針對有證據支持的原因，先評估既有機制能否處理，再說明如何讓其他專案也能自主發現、
     修正並重驗同類問題，列出原失敗情境與另一專案情境的驗證方式。
- **完整流程紀錄**：先摘要任務結果、未完成項目與剩餘風險，再按時間列出各階段的負責角色、操作、依據、
  變更、狀態與結果。保留失敗嘗試、修復前後差異及重驗結果，讓使用者能從每項需求追溯到交付物與驗收證據。
- **資安與正確性可查驗**：逐項對照授權範圍、核准紀錄與實際操作，提供可重現的驗證步驟、版本、預期與實際結果。
  紀錄與附件限授權者存取，遮蔽敏感資料，不記錄憑證。缺少證據時明列未驗證範圍，不宣稱通過或零風險。

- **自主優先**：遇到受阻、缺資訊、驗證失敗或角色間有疑問時，優先設計成由 agent 之間詢問、派工、
  返工與驗證自行收斂，而不是新增真人停止點。新增任何需要真人的步驟都要說明為何無法自動化。
- **Q0 專案理解**：參與分析、派工、諮詢、監督、實作、審查及驗收的角色，先依職責查證專案目的、現況、限制與需求關係。
  引用可重查的版本與位置，有缺口或矛盾時自主補查、交叉驗證、修正及重驗。不得將未證假設或技術偏好當成退件依據。
  優先沿用同範圍仍有效的事實，集中查證異動、相依與反證。審核者獨立查證並重判五題，不以節省 Token 降低品質或驗收標準。
- **完整性與 Token 使用**：一般分析、判斷依據、反例與重驗說明依內容需要寫完整，不用固定字數要求省略證據。
  先減少重複讀取、重送及無效返工，保留可回查的完整資料、已試方法、失敗原因及新舊差異。
  識別、引文、權限、安全與總資源界線仍須遵守。缺漏、截斷或額度耗盡不得視為通過。
- **流程重構原則**：Agent 負責探索、技術判斷、規劃與修復。規劃時先逐項確認驗收入口、權限、相依環境及替代方案；
  受阻時先在授權內自行調查、諮詢、改派或重規劃，交真人前交代證據、已嘗試方案、剩餘選項與必須由人決定的原因。
  Java 只管通用執行契約、狀態、證據、權限、核准與預算。新增流程分支前先檢查既有機制能否處理，
  禁止依個別技術問題、專案名稱、錯誤訊息或模型措辭增加特例。必要的相容邏輯集中隔離並測試舊快照。
  流程重構要同時核對引擎與整個流程套件的分支變化，分開說明真正移除的判斷與移交的職責。
  不以搬移檔案或改寫條件語法當成刪減，並用受阻案例驗證 agent 能依證據自行處理及重新驗證。
- **持續淘汰舊判斷式**：新增或維護相容分支時先確認能否直接刪除。需要保留的技術特例要記錄穩定識別、
  使用次數、替代路徑與退場條件。由系統依觀察期、不同任務數及實際使用紀錄建立候選清單，無樣本不算沒人使用。
  Agent 依可追溯的決策與獨立重驗收據評估替代能力，主動以獨立任務重播舊快照、其他團隊與失敗情境，
  確認相容後才移除冗餘判斷、補回歸測試、更新文件並循原有核准流程交付。證據不足須保留並列明缺口。
  權限、沙箱、核准、證據完整性與防循環上限不得因低使用率淘汰。不得用搬檔、改寫語法、調高 CI 上限或削弱測試通關。
  維護任務不得遞迴派工；保留候選、派工與驗證紀錄，遵守既有預算。流程 CI 同時檢查整套件分支及新增的字串特判。
- **自主不等於擴權**：自動化必須建立在可驗證的證據、明確的權限邊界與防無限循環的上限上；
  agent 自陳不能取代驗證證據，也不可藉自動化繞過沙箱、權限與核准機制。
  現有的真人閘門（計畫核准、未授權自動發布的 PR 核准、OAuth 等）在有同等安全的自動機制取代、且經使用者同意前維持不變。
- **通用性**：專案特有的指令、路徑、工具與流程放在配置（`orchestrator/teams/`、manifest、team.env），
  不寫死在 Java 程式、共用 prompt 或 schema；新功能預設對所有團隊配置可用，以配置開關啟用，
  並以至少一個與原需求不同專案的情境檢查是否仍成立。只為單一專案寫特例時，必須在決策紀錄說明理由。
  文件也一樣：`docs-site` 只寫通用的功能、配置欄位與設計理由，不以某個專案代表系統，也不寫個人實例的紀錄
  （專案名稱、任務編號、內網位址、部署版本與 PID）；舉例用 `<project>` 或內附的 node-web 範例。
  各實例的啟用狀態、配置取捨與部署紀錄是個人環境的紀錄，記在本機 `.ai/records/`（不進版控）。
- **任務效率**：派工的 agent（含 orchestrator 的分類／分流角色與開發本專案的 AI 工具）要先確認能否縮短任務執行時間：
  選最短可行路徑、合併同類工作、只跑與變更相關的驗證、重用仍有效的結果；
  不為簡單任務加入不必要的節點、角色、文件、測試或抽象化。精簡以不降低驗收標準與安全邊界為前提。
- 提出計畫或回報完成時，要說明此修改如何推進「自主」「通用」與「效率」，或為何本次不適用。

- 回應與 commit 使用台灣繁體中文；commit 格式遵循使用者提供的全域規範。
- **本檔是所有 AI 工具的唯一規則來源**（Codex、Claude Code、Cursor、opencode、Copilot、Gemini CLI 等）。
  `CLAUDE.md` 只含 `@AGENTS.md` 一行，不得在其他工具專屬檔案另寫規則；skills 與 MCP 的單一來源見下方「AI 工具設定」。
- **跨工具交接**：每個 session 開場先讀 `.ai/context.md`（當前工作）、`.ai/progress.md`（近期進度），
  再依「文件優先」找到相關文件，之後才動手；不要重問已寫在裡面的脈絡。`.ai/decisions.md` 開場只看開頭索引，需要時再讀對應條目。
  各工具的對話 session 不互通，這三份檔案是唯一的交接面。`.ai/` 是開發者個人的交接紀錄，**只留本機、不進版控**
  （已列入 `.gitignore`，2026-10-24 前的版本仍在 git 歷史）；不存在時自行建立，不要提交。保存規則（本機 `docs-site` build 會檢查）：
  - `context.md` **覆寫**：只寫現在的狀態、進行中工作、待處理事項、已知未解與環境備忘，上限 60 行；
    中斷、卡關或換手時改寫成最新狀態，已完成的移到 progress，不在這裡累積流水帳（舊版查 git 歷史）。
  - `progress.md` 完成工作單位時在**最上方**新增條目（`## YYYY-MM-DD 標題`），每則盡量 10 行內；主檔上限 300 行，
    超過時執行 `node docs-site/scripts/check-handoff.mjs --fix`，最舊日期的條目會整天移到 `.ai/archive/progress-YYYY-MM.md`。
    歸檔只供查詢（grep），開場不讀；文件引用舊紀錄時寫歸檔路徑。
  - `decisions.md` 做出架構或選型決策時追加條目（不覆蓋舊條目，保留全文），再執行同一指令重產開頭索引。
- `.ai/` 是給人與 agent 看的交接紀錄，不是 orchestrator 執行時讀的設定；orchestrator 給下游 agent 的規範在
  `orchestrator/teams/prompts/`（配置式）與 `orchestrator/prompts/`（legacy），不是本檔。
- 大範圍修改先提出計畫讓使用者確認再實作（有 plan mode 的工具使用 plan mode）。
- **分支／worktree 完成即合併**：開發本專案時若為修改另開分支或 worktree，任務完成且驗證通過後，
  直接合併回 `main` 並 push `origin main`，不另開 PR、不需再詢問。合併前先同步最新 `main`、解決衝突並重跑相關驗證；
  只合併該任務的 commit，不夾帶主工作目錄其他未提交變更；不得 force push，push 被拒時先整合遠端變更再推。
  此規則只適用開發本專案的 AI 工具，不授權下游 agent 自行推送。配置式任務依使用者同意的 `project.autonomy.autoCreatePullRequest` 快照授權，由 orchestrator 在發布檢查通過後自動推分支開 PR，不自動合併。未啟用時保留原核准流程。
- 快速理解專案：[docs-site/agent/index.md](docs-site/agent/index.md)（系統全貌、Slack 指令、設定參考、依任務找文件）；
  找檔案先查專案目錄樹 [docs-site/agent/project-tree.md](docs-site/agent/project-tree.md)；
  每份文件的狀態（現行／紀錄／決策／歷史）與用途登錄在 `docs-site/catalog.mjs`。
  新增、搬移、刪除文件或程式檔時要同步更新 catalog 與目錄樹，否則 `docs-site` 的 build 失敗。
- 從零建置的唯一入口：[docs-site/docs/INSTALL.md](docs-site/docs/INSTALL.md)。
- 建置演練證據與未完成事項：[docs-site/docs/rebuild-verification.md](docs-site/docs/rebuild-verification.md)。
- Linux 能力與驗證矩陣：[docs-site/docs/linux-support.md](docs-site/docs/linux-support.md)；未實測不可標成已支援。
- Java 實作：`orchestrator/src/`；外部角色契約：`orchestrator/prompts/`、`orchestrator/schemas/`。
- QA 流程：[docs-site/docs/qa-scenario-workflow.md](docs-site/docs/qa-scenario-workflow.md)。
- QA 受阻與 PM 派工：[docs-site/docs/pm-triage.md](docs-site/docs/pm-triage.md)。
- 直接對角色提問／派工：[docs-site/docs/direct-agent-requests.md](docs-site/docs/direct-agent-requests.md)。
- 配置式團隊與舊任務相容：[docs-site/docs/configurable-team.md](docs-site/docs/configurable-team.md)；新角色／流程改 `orchestrator/teams/`，不要再擴充 legacy role switch。
- **新增 Agent 的 Slack 交付要求**：每次新增角色時，完成回報必須一併提供如何把該角色加入 Slack，至少包含角色 manifest
  路徑、建立／安裝 App、Bot Token 與 App-Level Token 對應的環境變數、邀請進目標頻道、服務重啟及直接 `@`／流程身分驗證；
  詳見 [建立 Slack App](docs-site/docs/slack-agent-apps.md#新增配置式角色)。若刻意不建立獨立角色 App，也要明示會由主 App 代發且無法直接 `@`。
- 跨專案操作、沙箱預檢、真人計畫核准與配置遷移：[docs-site/docs/cross-project-execution.md](docs-site/docs/cross-project-execution.md)；操作宣告不是自動擴權，舊快照不自動更新。
- v2 需求追溯／返工／系統驗證／PR 狀態：[docs-site/docs/engineering-workflow.md](docs-site/docs/engineering-workflow.md)。
- 資料表與欄位說明（含四張 JSON 快照表的結構）：[docs-site/docs/data-model.md](docs-site/docs/data-model.md)；
  DDL 以 `orchestrator/src/main/resources/schema.sql` 為準，改 schema 或 `FlowRun`／`Checkpoint`
  等序列化型別時要同步更新本文，並注意沒有遷移機制、舊資料解析失敗會直接拋錯。
- 現行 VM 部署版本與實測：本機 `.ai/records/deploy-log.md`；各實例配置與啟用狀態：本機 `.ai/records/instances.md`（都不進版控，新機沒有時自行建立）。
- 唯讀監控頁（選用、預設關閉、只綁本機）：[docs-site/docs/monitor-dashboard.md](docs-site/docs/monitor-dashboard.md)；改 `monitor-ui/` 後要 `npm run build` 重建並提交產物。
- 失敗與發布閘門：[docs-site/docs/failure-reporting.md](docs-site/docs/failure-reporting.md)、[docs-site/docs/review-gate.md](docs-site/docs/review-gate.md)。
- Session 與用量：[docs-site/docs/quota-continuation.md](docs-site/docs/quota-continuation.md)。
- 真人計畫核准與 Slack 按鈕：[docs-site/docs/plan-approval-buttons.md](docs-site/docs/plan-approval-buttons.md)；核准收據綁版本，計畫核准不等於核准 PR。
- Codex 執行前置（三者都會讓 QA 整段跑不起來，換 CLI 版本要重驗）：
  雙層沙箱掛載點 [docs-site/docs/codex-nested-sandbox.md](docs-site/docs/codex-nested-sandbox.md)、
  本機測試網路能力 [docs-site/docs/local-test-capabilities.md](docs-site/docs/local-test-capabilities.md)、
  `codex sandbox` 與 `codex exec` 參數契約 [docs-site/docs/codex-cli-argument-contract.md](docs-site/docs/codex-cli-argument-contract.md)。
- opencode runtime（第三個 runtime，選用）：[docs-site/docs/opencode-runtime-report.md](docs-site/docs/opencode-runtime-report.md)；
  旗標與事件流已實測（1.18.19，1.19.5 重核）；2026-11-04 起 VM 沙箱下的**唯讀角色對話**已有真實 Slack 端對端紀錄，
  寫入工作區的正式階段與結構化 schema 仍未驗證，不可標成已支援。
  模型名格式 `provider/model`，與 claude／codex 都不通用；它是唯一會回報實際金額的 runtime。
- 服務部署規格與一次性 SSH 登錄：[Agent VM 直連部署](docs-site/docs/direct-ssh-deployment.md)；規格來源為 service-build skill，日常操作不依賴 Windows broker。未完成 VM 直連實測不可宣稱已切換。
- 建置工具：`deploy/bootstrap/`。`deploy/deploy-orchestrator.sh`、`deploy-jar-safe.sh` 只用於升級既有 VM，不用於新機。
- 變更角色、runtime、schema、teams 或其他設定後，執行 `bash deploy/bootstrap/check-source.sh` 與 Maven 測試。
- 不讀出憑證、不把 env.sh／CLI 登入檔放進一般發行包。OAuth 由使用者本人操作。
- 不在服務執行的 target/ 做 clean/build；用隔離來源與建置目錄。
- 不得把舊 VM 的 warm cache 測試寫成乾淨 VM 驗收成功。
- 更新狀態文件時保留歷史證據，明確區分「程式測試通過」與「真實端對端通過」。

## 文件優先（強制）

適用於所有 AI agent 的所有工作，包括回答問題、查錯、修改程式、部署與維運，不限功能修改。

### 一、先讀文件，再動手

1. 開始任何工作前，先從 [docs-site/agent/index.md](docs-site/agent/index.md) 的「依任務找文件」、
   [文件目錄](docs-site/catalog.mjs) 與 [專案目錄樹](docs-site/agent/project-tree.md) 找到相關文件並閱讀，
   以文件建立理解後再讀程式。不得跳過文件直接從程式推測行為後就行動或回答。
2. 引用文件時注意狀態：`現行` 可據以行動；`紀錄`、`決策` 是證據與理由；`歷史` 不可照做。
3. 文件是理解的起點，**程式與 schema 是行為的最終依據**；讀程式時要同時核對文件說法是否仍然成立。

### 二、文件缺漏或與程式不符時，一定要修正文件

- **文件查不到，但程式存在**：在同一次工作中補上文件說明——放進主題最接近的 `現行` 文件；
  沒有合適文件時新增 `docs-site/docs/<主題>.md` 並登錄 catalog；新檔案同步加入專案目錄樹。
  即使本次任務只是回答問題或查錯，也要補，不得只在回答裡說明。
- **功能與文件有落差**：以程式實際行為為準修正文件。若判斷是程式錯了（文件描述的才是原本意圖），
  不可只改文件把錯誤合理化：先向使用者回報落差並確認要修程式還是修文件；在修好之前，
  文件要如實寫出目前行為並標明是已知問題。
- 補寫或修正都要在回報與 `.ai/progress.md` 中列出「發現的缺漏／落差」與「已修正的文件」。

### 三、任何功能異動都要核對文件

任何功能異動（`orchestrator/src/`、`orchestrator/teams/`、`orchestrator/prompts/`、`orchestrator/schemas/`、
`schema.sql`、`deploy/`、`deploy/env.sh.template`、Slack manifest、`docs-site/` 的程式）在回報完成前，**都必須**確認文件是否仍然正確；
不符合就在同一次修改中修正文件，不得留到之後、不得只在回報裡註記「文件待更新」。

1. **找出受影響的文件**：
   - `docs-site/catalog.mjs` 中 `code` 列到被改檔案或其所在目錄的文件；
   - 在 `docs-site/docs/` 與 `docs-site/agent/` 搜尋被改的類別名、方法名、設定鍵、環境變數、Slack 指令與按鈕文字、狀態值；
   - 行為改變影響使用者操作時，一律檢查 `docs-site/agent/operations.md`；設定欄位或環境變數改變時檢查
     `docs-site/agent/configuration.md`；流程、狀態或程式碼位置改變時檢查 `docs-site/agent/system-map.md`。
2. **逐一核對內容**：預設值、上限、欄位名、指令格式、按鈕文字、狀態轉移、權限、錯誤訊息是否與新程式一致。
3. **修正方式**：
   - `現行` 文件：直接改成正確內容；同一文件中被新行為取代的舊段落要改寫或標明已被取代，不可讓新舊說法並存而無標示。
   - `紀錄`、`決策`、`歷史` 文件：不改寫歷史證據；需要時追加帶日期的更新段落，並在 `docs-site/catalog.mjs` 調整狀態
     （例如被取代時改為 `historical`）。
   - 新增或刪除 `docs-site/docs/` 文件時同步更新 `docs-site/catalog.mjs`；新增程式對應關係時補 `code` 欄位。
   - 新增、搬移或刪除檔案時同步更新 `docs-site/agent/project-tree.md`（含一句用途說明）。
4. **驗證**：`cd docs-site && npm run build` 必須通過（含文件目錄、專案目錄樹與斷鏈檢查）。
5. **回報**：完成回報與 `.ai/progress.md` 須列出「已核對的文件」與「已修正的文件」；確認無需修改時也要寫明核對過哪些。

### 四、前端文件必須附實際畫面

- 新增或更新介紹前端頁面、功能或操作流程的文件時，**每個主要頁面都要在對應說明旁嵌入實際執行畫面的截圖**。
  操作會改變畫面時，須呈現關鍵操作結果，例如篩選後的清單、展開的明細或錯誤提示。僅有文字、連結、設計稿或示意圖不算完成。
- 由 agent 在授權環境開啟對應版本的介面，操作到要說明的狀態再截圖。可使用範例資料或模擬回應驅動實際前端，
  並在圖說標明資料來源，不得將模擬結果宣稱為正式環境實測。截圖前先排除憑證、個資、內網資訊與實例專屬內容。
- 每張圖附替代文字及簡短圖說，指出操作位置與可觀察的結果。圖片隨文件保存，使用相對路徑引用。
  介面變更時同步更新受影響的截圖，仍相符的圖片可沿用。交付前開啟建置後的文件，確認圖片可讀且與步驟一致。
- 無法安全取得實際畫面時，先自行排查並嘗試本機範例環境。仍受阻時，列出缺圖的頁面、原因、已嘗試方法及補拍條件，
  將該部分標為未完成，不得以生成圖片或占位圖代替。

## AI 工具設定（單一來源）

### 長任務自動整理上下文

- **交接任務時必須使用 `context-compression`**：包含換 agent、換 AI 工具、換 session 或承接成新任務。
  交出方先更新結構化摘要與既有交接檔，接手方先讀摘要並核對現場，再繼續工作；不得只轉貼完整對話。
  即使任務很短也適用，但摘要可保持簡短；突發中斷來不及整理時，接手方須先重建並核實摘要。
- Agent 應自行判斷並使用 `.agents/skills/context-compression/SKILL.md`，不必等待使用者下指令。
  觸發時機：長任務階段完成且累積大量探索內容、交接／中斷前、對話開始重複查找或出現新舊結論混淆，
  或工具明確提示上下文容量不足。短任務與沒有新增重要資訊時不要反覆摘要；不可臆測工具未提供的 token 使用率。
- 採結構化增量摘要，保留原始目標與完成條件、使用者最新修正與限制、已核准範圍、版本／commit、
  檔案異動、決策理由、驗證證據等級、未解問題、已排除方法及下一步。每次只合併新增資訊，避免反覆重寫造成遺失。
- 沿用 `.ai/context.md`（目前狀態，覆寫）、`.ai/progress.md`（完成紀錄，超過上限歸檔）、`.ai/decisions.md`（追加決策）保存交接，
  不新增另一套記憶檔；保存規則見上方「跨工具交接」。改寫 context.md 時保留仍有效的限制、未解問題與下一步，
  只移除已完成或已被取代的內容。歷史 log 與報告以路徑索引按需查詢，不把全文再貼進摘要；
  歷史證據移到 `.ai/archive/` 或留在 git 歷史，不自行刪除。
- 摘要後核對能否回答「目標是什麼、哪些限制仍有效、改了哪些檔案、驗證到哪一級、下一步是什麼」。
  整理完成後繼續已授權工作，不因摘要停下來要求確認。
- 此規則是 agent 的行為要求，不代表已啟用 CLI 原生 compaction；不可宣稱寫出摘要就已移除舊對話。
  不自行切換 session、修改 Slack 任務快照或繞過既有核准與權限機制。

所有 AI 工具共用同一套規則、skills 與 MCP；只改單一來源，再以同步腳本產生各工具需要的檔案。
詳細說明與各工具支援狀態見 [docs-site/agent/ai-tools.md](docs-site/agent/ai-tools.md)。

| 項目 | 單一來源（只改這裡） | 產生／入口檔（不要手改） |
|---|---|---|
| 規則 | `AGENTS.md` | `CLAUDE.md`（`@AGENTS.md`）、`.gemini/settings.json` 的 `context.fileName`、`.vscode/settings.json` 的 `chat.useAgentsMdFile` |
| Skills | `.agents/skills/<名稱>/SKILL.md` | 本檔開頭的用途索引、`.claude/skills/` 鏡像 |
| MCP | `.agents/mcp.json` | `.mcp.json`、`.cursor/mcp.json`、`.vscode/mcp.json`、`.gemini/settings.json`、`opencode.json`、`.codex/config.toml` 的標記區塊 |

- 修改 skills 或 MCP 後執行 `node .agents/sync-agent-config.mjs`，並把產生檔一起提交。
  `cd docs-site && npm run build` 前會以 `--check` 檢查一致性，不一致則 build 失敗。
- 不要在 `.claude/skills/`、各工具的 MCP 設定檔或 `CLAUDE.md` 直接新增內容；會被判定為不一致。
- MCP 設定不得寫入憑證值；需要金鑰時由工具從環境變數讀取。
- `.codex/` 是本機檔（不進版控）：同步腳本只改其中的標記區塊，保留個人設定；Codex 只在受信任的專案載入它。
- 新增工具支援時，先查證官方文件並在 `ai-tools.md` 標明是否已實測，再擴充同步腳本；未實測不可標成已支援。
