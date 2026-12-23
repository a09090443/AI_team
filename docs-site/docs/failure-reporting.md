# 全角色具體失敗回報契約

遇到派工退件，依 [派工異常監督](configurable-team.md#派工異常監督) 的 `RECOVERY` 事件 ID 依序比對 `DETECTED`、`DIAGNOSED`、`ASSIGNED`、`RETURNED`、`VERIFYING`、`VERIFIED` 或 `BLOCKED`。只有 `VERIFIED` 表示局部修正通過派工重驗，後續仍須核對正式交接與執行收據。

啟用[技術問題交接](configurable-team.md#技術問題交接與防止重派)的執行者在受阻摘要交代已試方法、失敗證據、替代方案及重驗條件。工作單 `rework` 或派工 `instruction` 應說明有何改變。系統拒絕重複方法時，查 `RECOVERY` 的方法摘要及 `REJECTED` 的原因。一般交接格式補正仍沿用原有上限。

啟用 [Q0](project-understanding.md) 的配置式唯讀節點若引文未通過，可使用原諮詢格式修正機會補查。寫入節點與獨立複核不因 Q0 自動重做副作用，缺證時拒用該次判斷。

適用所有角色（legacy 五角色與配置式流程的每個節點）。
一般階段由 StageRunner（legacy）或 ConfiguredExecutor（配置式流程）在送出前擴充角色 schema 並附加共用指示，包含 resume。
磁碟中的角色 schema 保持各角色職責；實際傳給 runtime 的 schema 另外包含：

- execution_status：COMPLETED 或 BLOCKED。
- failure_report：正常完成為 null；受阻則含八個非空欄位。

角色回報的 `execution_status` 描述本次節點工作。整單狀態由引擎寫入 `task.state`，例如需求草稿已回報 `COMPLETED`，五問審核期間整單仍可處於 `STAGE_RUNNING`。後續實作與驗收要另外查核，不能從草稿的完成標記推定。

`FailureReport.STAGE_STATUS` 共用合法值與階段責任。一般角色須按回報契約填寫，獨立審查、監督和諮詢讀取相同的狀態定義，但只填自己的輸出格式。合法值、階段 schema 與格式檢查共用同一份清單。分流角色依下方分流規則處理。

八個欄位是 operation、observed_error、evidence、impact、cause_status、
cause、next_action、owner。cause_status 為 CONFIRMED 或 UNKNOWN。
只知道「Read-only file system」不能宣稱已確認哪個設定導致錯誤。
agent 自陳與 runtime 實際事件分開標示，不強迫模型杜撰未知根因。

配置啟用 `coordination.dispatcher` 時，專業角色把本輪成果、問題及需協助事項交同一總控整理；不自行填 route／handoff／consult 或登記新 issue_updates。系統仍保留原始受阻報告並依配置回總控，工作單不取代本失敗回報契約，也不新增真人確認。詳見[單一協調角色派工](configurable-team.md#單一協調角色派工2026-12-11)。

共用回報提示要求 summary 先以 2–4 句說明進度、具體原因、對使用者目標的影響與下一步處理者，
再提供路徑、需求編號、節點與證據等技術補充。明確區分檔案產出、測試通過與環境啟動，不能混稱完成。
待決事項以使用者可理解的結果與限制表達；細節見 [真人決定說明](plan-approval-buttons.md#由-agent-本人說明需要你決定的事)。

:::info

這是模型提示要求，不代表程式已能機械驗證回覆是否易懂。

:::

共用驗證會攔下 BLOCKED、缺漏的失敗回報，以及宣稱 COMPLETED 卻仍有
FAILED/PARTIAL/FAIL/LOW、建置未過、越界或 reviewer 阻擋的矛盾結果。
先保留 stage_result，再停止下游、保留現場並向 PM／需求提出者回報。2026-10-20 來源新增的持久長作業例外：若有有效 pending journal，先由中央流程等待及對帳，再續同節點，不把 OPERATION_PENDING 的 BLOCKED 立即當成須人工處理。
另一例外（2026-11-16，2026-11-17 擴及 COMPLETED）：分流節點附完整 failure_report 描述被分流的工作（不論填 BLOCKED 或 COMPLETED）、但已指定非真人 route 且未要求真人決定時，依 route 派工，見 [PM 分流](pm-triage.md)。共用回報契約也提示分流角色：已決定交回誰就填 COMPLETED。注意一般節點填 COMPLETED 但 failure_report 非 null 仍視為受阻。
核准及真正發布前也會檢查各階段報告；舊報告缺欄位需重新核實。

執行例外以底層原因優先呈現並保留證據目錄、影響與處理者。
回合用盡只回報 subtype／回合數，不再猜測任務太大或宣稱未 commit。
stdout 即時落檔，逾時仍可追查部分輸出；stderr 分開保存。

Claude 工具拒絕與 Codex command_execution 失敗附操作、呼叫 ID、
原始錯誤摘要及 session/log 位置。runtime 未提供拒絕理由時明說未知，
runtime 本身不把一般指令非零結束碼當成權限拒絕。工具可透過替代操作恢復，
因此單一工具失敗先回報；角色無法完成時才須 BLOCKED。

**一般指令失敗分類（2026-10-10 起）**：CodexRuntime 在共用 `permissionDenials` 中，
為 `command_execution` 失敗加上 `failure_kind=COMMAND_FAILURE`。ToolTrust 不拿這類事件名稱比對工具白名單；
FlowEngine 以 RUNTIME_CALL 稽核記錄，並把失敗證據帶入後續角色的 context，讓角色查核、修正與重驗。
真正的權限拒絕仍保留原判定；一般指令失敗也不代表測試通過，未解除的驗收阻礙仍須 BLOCKED。
例如 `git diff --check` 因 SQL 檔尾多空白行 exit 2，舊版會誤判成「完全沒有工具權限」而停止。
本修正不會改寫既有任務報告或自動解除等待狀態。

共用提示要求角色先處理既定範圍、既有權限內的程式／設定／格式／測試問題，再重跑失敗檢查。
唯讀角色依配置回報受阻、由分流派工，不自行寫檔，也不請使用者代為轉述。
未知根因先查核或交合格角色定位，不能只因原因未知就要求真人；新權限、產品取捨與無可用路線仍需真人。
這是角色執行契約，不保證模型一定能修好；既有獨立驗證、交接預算與發布閘門不變。

對外診斷遮蔽已知環境憑證與常見 token／密碼格式；原始事件與報告留在
VM 供授權查核。格式檢查保證欄位存在，不保證 agent 自陳內容正確，
也不取代人工或獨立重現根因。

## 系統例外的白話說明

配置流程中任何例外停給人時（agent 執行失敗、CLI 用法錯誤、系統層重試用完、發布前證據或 Git 目標不符、角色對話失敗、
使用者操作時的系統錯誤），停止訊息不貼 `Diagnostics.describe` 的技術內容，而是：

1. 系統確定的事實在前（例如「次數已還原」「不需重新核准」）；
2. `ErrorExplainer` 請 agent（claude-code、預設 haiku、無任何工具）依錯誤紀錄寫「發生了什麼／為什麼／影響／你可以怎麼做」（2026-12-05 起改為「結論／卡在哪裡／下一步」，見下節）。
   原因無法從紀錄確認時標「尚未確認」；「你可以怎麼做」只能引用這次停止訊息實際提供的選項（2026-12-05 前也可寫「通知管理者」，已取消，見下節）。
   2026-12-04 起改為只用一兩句建議最合適的一個選項並說明理由，不逐一重列（訊息下方已列出全部選項）；重跑不會改變停止原因時不建議直接繼續。
   「繼續執行」的系統說明也改為如實描述：照原配置重跑；原因沒變就會停在同一處。
   原因系統已確定的停止不呼叫說明模型，例如[釘選腳本改版](browser-e2e.md#釘選腳本改版的核准)。
3. 完整技術內容一律寫進 audit（ERROR）。

說明失敗（逾時、額度、輸出不完整）時退回固定白話後備文字，不影響停止流程。
後備文字會附上已遮蔽憑證的短原因，內容可能包含英文錯誤、結束碼與 VM 檔案路徑。
`AI_TEAM_REPORT_DETAIL=full` 的後備文字保留最多 300 字的例外摘要。

### Slack 摘要與完整報告

配置式流程的 Slack 通知只顯示可公開的結果摘要、退回原因和決策。五問判定、諮詢、角色交接與逐輪修正留在內部紀錄。預設的摘要模式可按「看結果摘要」，舊指令「檢視完整報告」也只回摘要。完整內容請在受限環境查閱。即使設定 full 也會執行[外送檢查](slack-progress.md)。

### 流程停止也走白話說明、先判斷誰要處理（2026-12-05）

起因：#1071 的停止訊息使用者大多看不懂。說明 agent 只看到最後一行錯誤，不知道部署報告已因同一條規則被退回兩次，只能寫「無法確定原因」；
它叫使用者「通知管理者」，但使用者就是唯一的管理者；而流程規則或角色回報造成的停止（約十處）根本不經說明 agent，直接貼「阻礙：服務檢查引用未知驗收項目」、
英文節點代號或原始 JSON。處理方式（`FlowNotices.waitHumanExplained`、`ErrorExplainer.explainStop`）：

- **同一個出口**：停止原因是系統產生的原始字串時（角色回報受阻、交付前檢查不符、部署重試停止、缺前置結果、完成條件不足、服務重啟中斷、部署目標未配置、PM 提議重訂需求），
  先交說明 agent 翻譯；本來就寫給人看的訊息（角色決策問題、計畫與驗收腳本核准卡、使用者中斷、防循環上限）維持原樣。原始原因另記 audit（`STATE_CHANGE`「停給人：…」）。
- **帶近期經過**：`AuditLog.recent` 取該任務最近 20 筆狀態、退回、錯誤、恢復與按鈕紀錄（台北時間，舊到新）交給說明 agent；
  同一退回或錯誤原因出現兩次以上時，系統另寫一句「同一原因近期出現 N 次」當事實（`ErrorExplainer.repeated`）。系統例外的說明也帶同一份經過。
- **先講誰要處理**：輸出新增必填 `who_acts`，訊息第一行是結論——
  `you`「需要你決定下一步」（建議一個選項並說明理由）；`system`「這是系統問題，Slack 上的選項解決不了，需要修系統」。
  判斷依據是「按現有選項能不能解決」，由說明 agent 依規則判斷（不以程式強制）。
- **系統問題的維護查詢**：在 `full` 模式，`system` 或說明失敗時，訊息最後附「給維護者（可直接貼給 Claude Code）」程式碼區塊，由系統直接組成：
  任務編號、節點代號、原始停止原因、重複次數、近期退回與錯誤（最多 5 筆）、查詢稽核的 sqlite 指令；內容已遮蔽憑證。
- **不再叫使用者「通知管理者」**：說明規則明訂讀者就是唯一的管理者，並禁止內部術語（收據、對帳、快照、指紋、節點代號等）；
  後備文字、`Diagnostics.forUser` 與停止單元失敗提示也改成「交給維護這套系統的人（例如 Claude Code）」。
  停止訊息開頭的固定句改為「請看下方說明。」（原本依原因寫「要等你決定怎麼做」或「請由協調器維護者檢查部署前置條件」）。
- 使用者中斷的訊息改用中文步驟名稱。
- **受阻原因進稽核**：角色報告被系統規則擋下時，另記 `REJECTED`「節點 <id>：<原因>」（交付實測、指令紀錄矛盾、合併核對這幾種已自行記錄的不重複記，避免誤判重複）。#1071 的部署報告兩次被退回，稽核原本只有狀態轉換，經過與重複統計都看不出來。
- **兩段式**（同日實測後修正）：說明欄位只剩 `who_acts`、`what_happened`（卡在哪裡、為什麼，含相關經過）、`cause_confirmed`、`what_you_can_do`（一個下一步），
  訊息為「結論／卡在哪裡（原因尚未確認時標示）／下一步」。原本四段式（發生／為什麼／影響／怎麼做）實測每段都被填滿、常超過十句並混入無關細節。
  規則也明訂讀者就是任務負責人，用「你」稱呼。

實測（2026-12-05，VM 真實 haiku、新版規則、#1071 當時的稽核紀錄並補上新版才會記的兩筆 `REJECTED`）：
「部署逾時」與「部署報告第二次被退回」兩個情境都判為系統問題，並寫出「同一原因已被退回 2 次」；
假設的「需求沒寫通知方式」情境判為需要你決定，建議用「告訴它還缺什麼」補上決定。每則約 4–6 句，單次約 US$0.004–0.007。
原因字串本身的術語（例如逾時訊息的「依原作業收據對帳」）仍會出現在維護者摘要，白話段落偶爾沿用。
程式測試通過（`ErrorExplainerTest`、`AuditLogTest`、`FlowEngineTest.blockedReportStopIsExplainedWithTheTasksRecentHistory`）；真實任務停止時的 Slack 訊息尚待觀察。

### 模型被供應商的安全機制拒答（`ProviderRefusal`，2026-12-06）

起因：一個實作步驟的 Claude Code 回報 `stop_reason=refusal`（供應商的安全機制拒絕回答，建議「在新 session 換個說法或換模型」），
原本照一般失敗停給人，要等人回來才能繼續。拒答時帳號本身正常，別的對話或別的模型通常能完成，所以改成由系統自己處理：

- `ClaudeCodeRuntime` 在額度與帳號判定之後以 `ProviderRefusal.check` 檢查結果 JSON 的 `stop_reason` 欄位；工具輸出與 agent 文字不採計。
  Codex 與 opencode 尚未發現對應欄位，沒有接上。
- 流程節點遇到時，先還原本輪重跑次數、一次性受控恢復授權與自動處理額度，再依同節點已自動恢復的次數（`systemRetries` 的 `<節點>#refusal`）處理：
  1. 第一次：同一角色**開新對話**重做（清掉要接續的 session），Slack 說明「系統已開新對話重試，這一步不需要你處理」。
  2. 第二次：從節點的 `candidateRoles` 依序找第一個 **runtime 與被拒角色不同**的角色，記成派工紀錄（沿用原交接工作）後接手。
     同一供應商通常同樣拒答，所以不換到同 runtime 的角色；沒有 `candidateRoles` 或沒有其他 runtime 的候選時直接停給人。
  3. 仍被拒或沒有可換的角色：停給人。停止訊息寫明模型沒有做任何修改、次數已還原，並請使用者在討論串換個說法補充需求，
     或請管理者把這一步改由其他模型的角色負責，再按「繼續執行」。
- 候選資格完全沿用管理者配置的 `candidateRoles`，不放寬權限、不略過核准；節點成功跑完即清除這個計數。對話模式（直接對角色說話）不自動換角色。
- 按「繼續執行」接回原 session 時被拒答也一樣處理（2026-12-06 修正：最初版本只處理有計次的一輪，續跑時被拒會直接停給人）；續跑本來不計次，改開新對話的重試也抵銷計次。

程式測試通過（`ProviderRefusalTest`、`FlowEngineTest.providerRefusal*`、`refusalAfterResumingTheOriginalSessionRetriesInANewSession`）；真實端對端未驗。

### 帳號或登入被供應商拒絕（`ProviderAccessDenied`）

起因：分析步驟遇到 Claude Code 回報「組織停用訂閱存取」時，說明 agent 也用同一帳號而同因失敗，
使用者只看到含英文原文、結束碼與路徑的後備文字。處理方式：

- `ClaudeCodeRuntime`、`CodexRuntime` 在額度判定後以 `ProviderAccessDenied.check` 檢查**供應商錯誤欄位**；工具輸出、agent 訊息與成功結果不採計。
  - Claude Code（2.1.282 實查，2.1.317 重新核對；`does not have access to Claude` 一句 2.1.317 已移除，保留比對以相容舊版）：結果 JSON `is_error=true` 且 `api_error_code` 為 `oauth_not_allowed_for_organization`、`organization_disabled`、
    `organization_on_hold`、`claude_code_key_creator_not_member`、`ip_not_in_allowed_range`、`oauth_scope_insufficient` → 帳號／組織權限；
    `token_expired` 或 `api_error_status=401` → 登入；另比對 CLI 內建句（Not logged in、Please run /login、OAuth token revoked、Invalid API key 等）。
  - Codex（0.156.1 實查，0.166.0 重新核對）：refresh token 失效與要求重新 `codex login` 的錯誤句 → 登入。泛用的 `401 Unauthorized` 與沒有已知代碼的 403 不判定，照一般失敗處理。
  - opencode 尚未接上 `ProviderAccessDenied`；其 JSONL 錯誤事件已有共用額度判定，實際供應商的額度措辭仍待驗證。
- 流程節點遇到時：還原本輪重跑次數、一次性受控恢復授權與自動處理額度，停在原節點等人；**不排自動續跑、不自動重試**（帳號何時恢復系統無從得知）。
- `ErrorExplainer` 看到這類錯誤時不呼叫說明 agent，直接回固定中文說明：「AI 服務帳號無法使用」、發生位置、原因（組織停用或登入失效）、
  需要系統管理者處理、處理完再用原本的選項繼續。技術原文仍寫進 audit。角色對話、開 PR 等其他走 `ErrorExplainer` 的停止訊息一併適用。
- 原本錯誤不是帳號問題、但說明 agent 自己的帳號被拒時，後備文字改說「產生說明用的 AI 服務帳號目前無法使用」，不再附英文錯誤摘要。

程式測試通過；尚未以真實停用帳號做端對端驗證。

說明 agent 沒有任何工具，只看得到錯誤紀錄本身；紀錄沒寫出根因時，它只能照實寫「目前無法確定原因」。
模型逾時由 typed timeout 與長作業對帳處理，不以「模型未啟動」退還計數；以下啟動／串流系統錯誤重試不能取代部署結果對帳。

**系統層失敗的自動重試**（`SystemFailure.transientFailure`）：錯誤訊息符合已知的暫時性特徵
（例如 `Failed to start transient service`、串流中斷、供應商暫時沒有容量 `model is at capacity`（2026-11-02 起）），
或是任何提到 `systemd-run` 的 IOException，就判定為系統沒跑起來，
還原本輪計數後自動重試，最多 `RETRY_LIMIT`（2）次，用完才停給人。

:::info

**參數過長（`Argument list too long`，E2BIG）不重試**，因為它每次必定重現。runtime、操作預檢與系統獨立驗證都以

:::

`ArgumentListTooLong.start` 啟動子行程；遇到 E2BIG 時，錯誤紀錄會寫出參數個數與總大小、最大的參數是第幾個、多大、開頭內容，
以及沙箱唯讀釘選的數量，說明 agent 和管理者因此看得出是哪裡過長。
2026-10-08 前，只要是提到 `systemd-run` 的 IOException 就重試，錯誤紀錄也不寫診斷；QA 因此可能重試兩次，
每次都先重跑約 25 分鐘的獨立驗證才再失敗，說明 agent 只能寫「無法確定原因」。常見根因見
[configurable-team](configurable-team.md) 的 LIMITED 段落。
額度停止不呼叫說明 agent（同帳號額度已用完）。使用者操作被拒（IllegalArgumentException）仍直接顯示本專案寫好的白話原因。

**推分支、開 PR 本身失敗**（`PullRequestPublisher.PublishException`：token 未設定、權限不足、網路、GitHub API 錯誤）
不呼叫說明 agent，也不停成 `AWAIT_HUMAN`（2026-10-04 起）：

- 任務留在 `AWAIT_PR_APPROVAL`，重新貼出錯誤原文（經 `Diagnostics.safe` 遮蔽）與核准按鈕，修好設定後直接再按核准，不必重跑。
- 原因：錯誤原文本身就是寫給管理者的操作說明（缺哪個變數、填在哪、需要什麼權限）。交給說明 agent 改寫後只剩
  「缺少認證憑證」，看不出是 GitHub token；轉成 `AWAIT_HUMAN` 後也沒有任何按鈕能回到核准 PR。
- 再按核准時仍重新檢查 commit、工作區、證據與 Git 目標；這些不符時才停給人（走上面的白話說明）。
- 已進入發布核准階段且因證據或工作區檢查受阻的 `AWAIT_HUMAN` 任務會提供「重新進入核准 PR」，
  見 [operations 按鈕語意](/agent/operations#按鈕語意)。
舊版管線（`StageRunner`、remediation）目前未啟用，未接上此機制。
設定：`AI_TEAM_EXPLAINER_MODEL`（預設 haiku）、`AI_TEAM_EXPLAINER_ENABLED`（預設 true）。


## 服務建置的失敗

Gate.SERVICE 不能以設定檔產出宣稱完成；啟動或健康檢查失敗時由 service_triage 交回原角色修正並重驗。
缺少目標主機時在模型執行前明確說明，不把權限／環境缺口說成使用者未選擇驗收降級。
機械驗證的欄位與 agent 自陳證據的限制見 [服務建置](service-delivery.md)。


## 部署長作業逾時與對帳

舊版曾先因模型逾時轉 AWAIT_HUMAN，之後遠端才產生 start 成功收據；未接單的 health 又被誤稱執行器離線。不能從模型逾時推論部署失敗，見[SSH 直連部署](direct-ssh-deployment.md)。

1. 工具每次最多等待 100 秒後回 OPERATION_PENDING；`next=call_again` 時模型再執行同一指令接著等，同一 job 滿 300 秒（`next=handback`）才以 BLOCKED 交回（見 [SSH 直連部署](direct-ssh-deployment.md#持久長作業恢復)）。FlowEngine 以工作區外的可信 journal 判定是否等待，不只比對模型文字；保留中央執行槽，沒有模型長輪詢。
2. 真正模型逾時拋 RuntimeTimedOut extends AgentRuntime.RuntimeExecutionException，可由 RuntimeTimedOut.find(Throwable) 取得。只有 phase=MODEL 或 STALLED（codex 串流停滯提早中止，見 [Codex CLI 參數契約](codex-cli-argument-contract.md#6-模型串流停滯提早中止2026-12-05)）且 cleanup=CONFIRMED 才先對帳；PREFLIGHT、清理 FAILED／UNKNOWN 或沒有有效 journal 不走此自動恢復。
3. 對帳綁 task、node、HEAD 及已驗證結果；執行中查原 job，成功只補缺少步驟，失敗先診斷，UNCERTAIN 不改稱成功或另送 start。續同 activeNode 不新計次，不拿部分模型輸出當完成報告。
4. 結果指紋限制同一檢查點只恢復一次；timeout 恢復另受 SystemFailure.RETRY_LIMIT（2）限制，避免未知作業造成無限模型重開。

runtime 清理精確 sandbox unit 的 cgroup，stdout／stderr 及 session checkpoint 保留；獨立部署 executor／遠端 root job 不因模型 timeout 被殺。真人中斷產生精確 job 的取消要求；傳輸中斷或模型回合結束不等於取消，取消未確認則保留未知狀態。執行器獨立 heartbeat 區分任務未啟動與離線；連線使用 closing，避免舊版 SQLite FD 累積。

Linux cgroup 與獨立 SSH 背景 health 已實測，真實模型逾時／重啟／取消的所有故障組合尚未全面演練。

系統有獨立驗證失敗紀錄，且當前的受阻回報已確認需要管理者或維運處理時，Slack 停止卡會先說明由誰接手，
並附上維護完成後回原討論串查看選項的方式。第一次停止與之後查詢狀態都顯示同一段指引。

## 管理者授權的自主恢復（project.autonomy，2026-10-22）

啟用 [Q0 返工接續](project-understanding.md#諮詢後返工與逾時接續) 的新快照，恢復後若仍有同契約草稿，會提示草稿摘要碼與本次到訪已保存的諮詢索引。未完成輸出不能作為成功收據。原有的清理確認、長作業對帳、無進展防護與額度繼續適用。

有 `attempt-history=1` 時，下一次同範圍的呼叫還會取得已記錄的失敗類別與缺欄、長度或單鍵分類違規次數。這些線索只供定位。逾時與缺欄先後發生，仍不能單憑兩者認定逾時根因。

`project.autonomy` 是選填的團隊配置；沒設定（null）時以下行為全部不啟用，照舊停下等人。各欄位可分別開關；只開部分欄位時，其餘欄位為 0／false，行為與未設定相同（見[功能開關一覽](configurable-team.md#功能開關一覽)）。
起因是一個任務一天內停了四次，每次都是系統自己能處理的事。實作在 `AutonomousRecovery`，次數記在 `systemRetries`，不新增 FlowRun 欄位。

| 欄位 | 設定例 | 行為 |
|---|---|---|
| `modelTimeoutRecoveries`（0～3） | 2 | 模型逾時（`RuntimeTimedOut`、MODEL 或 STALLED、cleanup=CONFIRMED）且長作業對帳成功、結果為 `NONE` 時（需要工作區的節點須能取得現況，對帳例外不得直接重跑），自動沿用原 session 接著做（STALLED 改開新 session），等同按「繼續執行」：activeNode 保留、不計節點次數。每任務最多這麼多次；同一節點在同一工作區狀態（HEAD＋未提交指紋）只接續一次，兩輪之間沒有任何變化就停給人。flow.context 會加上「上一輪跑了多久、目前工作區、不要重做已通過步驟」的說明，自動重試只留內部紀錄。 |
| `maxTimeoutSeconds`（0～3600） | 3600 | 自動接續過的節點之後改用這個時限（不會比節點原值短）。 |
| `verificationContinuations`（0～3） | 2 | 系統獨立驗證用完 `verification.timeoutSeconds` 時，在**同一個 clone** 從被中止的那條指令重跑，剩下的指令給新的總時限（`IndependentVerifier.verify` 內）。這一輪至少要通過一條，否則停給人；同一 commit 最多續這麼多輪。2026-10-22 第一版改成「開新 clone、重用已通過的指令」，結果 npm ci 被重用、新目錄沒有 node_modules，build 出現 `vue-tsc: not found` 被誤判為程式失敗交回實作；同日改為同一 clone 續跑。基準驗證同樣在同一次執行內續跑剩下的指令，結果的 summary 註記「自動續驗第 N 輪後通過」。 |
| `requirementChangeOptions` | true | `human_decision` 可提供 `change_requirements`。需求負責人按下會核准畫面上的提案版本，回到需求節點重訂基準。關閉此選項時，停止卡仍可用表單提交需求變更。提示要求範圍變更與一般 `decide` 分開，也不可自行把未解問題改成 `EXCLUDED`。見[計畫核准按鈕](plan-approval-buttons.md)。 |
| `channelCommandRouting` | true | 頻道頂層訊息「#編號 已知指令」或「補充 #編號 …」轉給該任務處理（回覆貼在原討論串），不另開新任務。已知指令：檢視配置更新、核准配置更新、狀態、檢視完整報告、檢視測試計畫、核准需求變更、核准測試計畫。只限同頻道、白名單使用者；別的任務討論串裡的指令照舊拒絕。 |
| `capabilityPlanning`（預設 false，需 v2 及自主排錯） | true | 需求階段列出必要成果，測試計畫核對操作與不可延後項目。此開關須以新任務套用。 |
| `deferUnverifiable`（2026-10-23，缺欄位為 false） | true | 啟用 `capabilityPlanning` 時必要成果不得延後。其餘項目可把「需要驗收節點操作契約沒有的能力才能驗」的驗收項目（實際部署探測、外部系統、真實資料庫、專案外檔案）列入 `deferred_acceptance`，算作已涵蓋、不停給真人；驗收提示說明它們不屬本次驗收，核准 PR 訊息與 PR 說明逐項列出「延後驗收」。見[工程流程](engineering-workflow.md#延後驗收與沿用前次結果2026-10-23)。 |
| `pullRequestSyncRounds`（2026-10-23，0～3，缺欄位為 0） | 2 | 系統開出的 PR 與基準衝突時，回原任務解衝突、重驗並推回同一個 PR，每個 PR 最多這麼多輪。讀目前配置，不需配置遷移。見[已開 PR 的衝突同步](engineering-workflow.md#已開-pr-的衝突同步2026-10-23)。 |
| `pullRequestSyncAutoPush`（2026-10-23，缺欄位為 false） | true | 同步輪的證據全部通過時直接推回原 PR，不停在核准 PR；首次開 PR 另看 `autoCreatePullRequest`（預設 false）。 |

另外 `modelTimeoutRecoveries` 大於 0 時，每個節點的脈絡會加上「本階段時限 N 分鐘，與本次變更無關的長檢查不要執行」，讓 agent 自己安排優先順序（2026-10-23 起只隨逾時接續啟用；只開延後驗收的團隊不加）。

不變的邊界：不擴權、不放寬受保護路徑；需求變更仍要真人核准（change_requirements 只是讓負責人按一次就送出核准；
`pullRequestSyncAutoPush` 只適用於已開出的 PR 的衝突同步輪）；
所有自動動作都有上限並寫稽核紀錄（RECOVERY）。舊任務需經「檢視配置更新／核准配置更新」取得 autonomy（已列為可遷移欄位）。
驗證：程式測試（AutonomousRecoveryTest、FlowEngineTest、BaselineVerifierTest、HumanOptionsTest、TriageRoutingTest 等）通過；真實任務端對端尚未實測。
