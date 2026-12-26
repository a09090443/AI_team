# 需求追溯、獨立驗證與交付邊界

共用計畫提示要求用現有入口驗證需求。涉及新增共用資產、持續維護或外部操作時，在原方案交代必要驗收、較小做法的不足與重驗方式。實作者發現監督前提有誤時，將同版原件與反證放入既有摘要交獨立核對。以上不增加五問輪次或核准權限，既有任務沿用快照內的角色提示。

純建議不新增阻斷驗收條件。啟用問題追蹤時仍依請求類型分類，`OBSERVATION` 僅限唯讀請求。工作型請求不可將待修問題降為觀察，也不能自行改判既有 `DECISION`。

## 狀態

僅適用配置式 `version: 2` 流程，內附 teams 配置皆為 v2；既有 v1 快照及 legacy 任務不自動升級。

## 需求基準與責任

新 v2 五問任務使用[技術問題交接](configurable-team.md#技術問題交接與防止重派)。入口可封存尚有操作缺口的需求，後續計畫仍須逐項核對可用入口和驗收證據。禁止把封存、五問建議或工作單當作核准操作的收據。

啟用 [Q0](project-understanding.md) 時，角色先查證專案及職責範圍。知識差異只提示優先查證項目，每輪仍須重判五題，再核對原有基準與獨立驗收收據。

啟用[來源查核](configurable-team.md#任務與附件來源)後，需求角色記錄每項交付的依據及必要性。架構、實作與驗收角色共用該版來源，發現推論不成立時交回重評，不能自行刪除已核准的驗收條件。

### 跨專案問題完整性（2026-10-11）

新版 `TeamCatalog` 對所有新 v2 團隊快照加入 `contracts/issue-tracking-v1` 共用契約，與角色名稱、語言、專案名稱無關。
既有快照沒有此標記則維持舊契約。程式測試通過，尚未執行新契約的真實模型端對端驗收；不能把程式測試當成模型端對端成功。

2026-12-11 的選填 `coordination.dispatcher` 模式將新問題分類與派工集中到同一協調角色：專業角色只回報證據，`issue_updates=[]`，仍填有效 issue_revision／issue_checks；待決分類由總控核對全隊能力後登記。非空控制欄位會先被拒絕，不登錄問題也不觸發跨角色諮詢；舊模式維持下述各階段登錄契約。詳見[單一協調角色派工](configurable-team.md#單一協調角色派工2026-12-11)。

- 每階段回傳 `issue_updates`（新發現／更新）、`issue_revision`（輸入清單版本）、`issue_checks`（逐項檢查）。
  需求階段另有 `work_intent=WORK|READ_ONLY` 與 `intent_evidence`。共用提示要求目標內查核問題自動派修；明確只讀或知識問答維持唯讀。
- 每項有穩定 `id`、`description`、`evidence`、`scope`、`reason`、`requirement_ids`。範圍為 `REPAIR`、`DECISION`、`EXCLUDED`、`OBSERVATION`。
  系統加上來源任務與節點；需求必須重列完整已知清單，REPAIR 必須對應需求（service 路線例外）。WORK 不可把問題只列為 OBSERVATION 或以 question 結束。
  共用契約要求區分「本角色不能做」與「團隊需要新權限」：既定需求內的測試、證據或操作契約缺口先列 `REPAIR`，
  交分流核對其他配置角色的既有能力；確認必須新增權限、擴大授權或作產品取捨才列 `DECISION`，並附已核對的限制與路線。
  這是提示層分類要求，不是系統已自動驗證角色能力，也不允許自行更改既有 `DECISION`；既有待決仍走負責人回覆與需求階段確認。
  更新共用契約只影響載入新快照的任務，既有快照不自動套用。
- 完整清單另存 `FlowRun.issueInventory`，不隨對話摘要截斷；空更新不刪既有問題。ID 重複、改寫既有描述、未授權降為排除、過期清單均被拒絕。
  需求草稿的結構／分類錯誤先交回原節點自修，沿用有界重試；後續問題依原配置 blocked 路由交責任角色，無路線或預算用盡才停下。
  **記帳格式錯誤自動修正（2026-10-15 已部署）**：任何節點只因改寫既有 description、清單版本過期或缺問題追蹤欄位被拒時，
  系統附上清單原文／目前版本，請同一節點重送一次，還原本輪計數、不消耗自動交接預算；連續第二次仍錯才走原 blocked 路由。
  降級未解問題、未經真人改待決項等原則類錯誤不自動重送。新快照的共用契約另明寫「description 逐字沿用，進度與決定寫 evidence／reason」。
  起因：分流把負責人決定寫進既有 description，整份被退回、直接停給人。
  **改既有需求對應也自動修正一次（2026-11-02 起）**：需求階段以外的節點更動既有問題的 `requirement_ids`，
  仍整份不採用（`IssueTracker.MAPPING_CHANGED`），但系統附上原本的對應請同一節點重送：達成既有需求所需的修正（含改產品程式）對應既有需求，
  不新增需求 ID；真的超出範圍就寫在 reason。重送必須還原原對應，不授予改基準的權限，重新訂基準仍要負責人核准需求變更。
  起因：service_triage 判斷部署被產品缺陷擋住要改走開發，卻替既有問題多掛一個基準沒有的需求 ID，直接停給人。
- verification／review／service 必須針對全部 REPAIR／DECISION 回 `issue_checks`，每项有 id、PASS／OPEN 與非空證據。
  DECISION 不能靠 PASS 自行放行，須收到新的真人回覆後由需求階段確認；明確核准需求變更才可將待處理問題排除。
  新增或更動清單會使舊的逐項驗證版本失效。缺對應、漏驗、待決／OPEN 都不能完成或發布，既有需求→情境→驗收檢查照常。
  **例外（2026-10-17 起）**：驗收之後，如果只在清單尾端新增了不需處理的項目（`OBSERVATION`、`EXCLUDED`），拿掉這些尾端項目後的版本又正好等於驗收當時的版本，
  舊的逐項驗證仍然有效（`IssueTracker.checkedRevisionStillValid`，發布閘門與摘要共用）。REPAIR／DECISION 只要有任何新增或改動，就照樣失效。
  起因：QA 全部 PASS 後，審查把 LOW 提醒記成 OBSERVATION，發布閘門判定「問題清單仍有待處理／未驗證項目」，按續跑也一直擋。
  **待決說明更新（2026-10-23 起）**：清單變動只是既有 DECISION 項目更新 evidence／reason（仍是 DECISION、描述與需求對應不變）時，
  系統記錄版本別名 `FlowRun.issueRevisionAliases`，舊驗收仍有效；DECISION 本來就不能靠 PASS 放行，說明更新不改變已驗證的內容。
  **說明更新擴及待修項目（2026-11-02 起，取代上段「只限待決項目」）**：既有項目的範圍、描述、需求對應都不變，只改 evidence／reason 時，
  REPAIR 也記別名、舊驗收仍有效（`IssueTracker.notesOnly`）。改程式會換 HEAD 使收據失效、新問題要開新 ID，部署與審查仍逐項要求 PASS，
  所以說明更新不會讓錯誤成果通過。起因：分流在服務問題補一句「start job 仍在執行」，驗收就失效，部署被退回重驗。
  **服務問題交部署確認（2026-11-02 起）**：服務建置節點（`Gate.SERVICE`）登記的 REPAIR 問題要實際部署後才能確認。
  流程有要求此驗收的開發後部署節點時，驗收可把這類問題填 OPEN，其餘條件通過就採用（`IssueTracker.deployAfter`），
  並直接交該部署節點（`IssueTracker.deferredDeploy`），部署完回審查。部署與審查仍要求全部 PASS，整體完成判斷不變；
  其他節點登記的問題依下述例外處理，DECISION 仍須走決策流程。起因：部署要求驗收有效、驗收又要求服務問題 PASS，
  兩者互等，驗收與部署之間來回重做到上限。

  **擴及審查登記的問題（2026-11-03 起）**：審查節點（`Gate.REVIEW`）登記的 REPAIR 問題比照辦理。審查排在部署之後，
  它登記的問題常要看部署結果才能確認（例如「交付網址連線失敗」）；驗收無從確認只能填 OPEN，卻不能交部署，
  就在驗收與分流之間來回到換手上限。是否真的要部署才能確認由驗收判斷，能當下核實的照樣要求 PASS；
  部署與之後的審查仍要求全部 PASS。實作、驗收等其他節點登記的問題維持原規則。

  **部署回 RUNNING 時同樣可留（2026-11-03 起）**：系統的交付網址實測在部署回報之後才跑，部署角色無從先填 PASS。
  開發後部署節點回報 `service_status=RUNNING` 時，服務或審查登記的 REPAIR 問題可留 OPEN（`IssueTracker.reportReason`），
  系統實測通過後交審查，由審查引用實測收據確認；審查仍要求全部 PASS。服務沒在跑時照舊擋下。

  **部署後沙箱 QA 的待修項目**。新版 v2 快照允許部署把核准計畫完整涵蓋的 REPAIR 交給直接相接的沙箱 QA。
  文件或測試需求可由獨立情境核實。舊快照仍須至少一項需求由沙箱 E2E 覆蓋。缺少需求、未覆蓋、核准失效或待決時不適用。
  QA 與審查仍須完整通過。詳見[沙箱驗收](browser-e2e.md#使用已部署的沙箱驗收)。

  **需求階段或分流登記的待修問題**：若有開發後部署目標，且有效計畫在 `deferred_acceptance` 列出問題所連結需求的項目，驗收通過計畫內情境後可保留 `OPEN`，直接交部署。分流節點須為配置中的受阻去處，且有通往該部署節點的路線。部署的 `health` 必須涵蓋這些項目並逐項確認問題修復，發布核准會重查部署結果與 commit。若部署反覆收到同一 commit、需求與計畫下相同的問題清單阻擋原因，系統只自動退回驗收一次，避免分流原樣反覆重派。

#### 負責人裁定待決問題（2026-10-23）

若負責人確認待決問題已在原範圍內完成，且原 QA 報告逐項通過，系統重新核對同一提交、需求與計畫版本及獨立驗證紀錄，沿用原驗收結果送審。改動範圍或缺少有效紀錄時依原流程處理。

起因：驗收全部 PASS，只剩一個 DECISION 問題（例如「部署後網址能否打開」）擋住發布。負責人選「移到後續任務」，
原本只能借道「核准需求變更」回需求階段整輪重跑；換手次數已超過上限時會立刻停回等待真人，沒有 agent 啟動。

- 驗收或審查節點的受阻報告，在同一個乾淨 commit（`attemptHeads`）上，把全部 DECISION 試算移出範圍後
  除了問題清單版本與未核實事項之外都通過時，停止訊息為每個 DECISION 附「移出範圍」按鈕（`HumanOptions.issueDecisionOptions`）。
  按鈕送 `負責人裁定問題 <ID> 排除 <授權碼>`；授權碼綁定配置、清單版本、問題與 HEAD，處理後清單版本改變即失效。
- 只限需求負責人。項目改為 EXCLUDED，description 不變，reason 記裁定人與時間；原項目存 `issueEvidence["owner-decision:<ID>"]`。
  驗收版本比對會把裁定過的項目還原成裁定前內容再比，裁定本身不使驗收失效。尚未執行的需求變更核准由這個裁定取代。
- 全部 DECISION 都裁定後依試算結果（`OwnerIssueDecision.Mode`）：
  `REUSE` 報告直接通過，寫入 receipts 並接著跑下一個節點；`WAIVE` 只剩未核實事項，不排入執行，改出「開 PR」由負責人逐項放行；
  `RERUN` 驗收之後清單又被改過、無法證明是同一份，在同一個 commit 只重跑該節點，不回需求到實作。
- 往 PR 核准走的固定步數（沿 `next` 的 agent 節點）另給一次有界額度（`systemRetries` 的 `owner-forward-cap`／`owner-forward-path:<節點>`），
  不重設 `transitions`；任何節點受阻即收回。負責人「開 PR」補跑審查也用同一套額度。
- 只要還有其他未通過項目（OPEN 的 REPAIR、失敗情境、HEAD 改變或工作區不乾淨），按鈕就不出現，照舊重跑或核准需求變更。
- 分流的共用提示（`FailureReport`）同步說明：只差待決問題時系統會附按鈕，選項不必再提供「移到後續任務」。

#### 分階段交付

v2 靜態團隊啟用 `autonomousResolution`、`capabilityPlanning` 與 `requirePlanApproval`，且有唯一計畫與驗收節點時，開發需求可先做可獨立驗證的準備工作。集中調度及動態工作圖不適用。現有終態契約為服務停止與獨立查核這一對操作，兩者必須同屬一個必要驗收項目，且另有必要的驗收節點工作。

1. 成對操作須指向同一服務節點。已設定 `routes.stop` 時，計畫會核對這個節點就是該路線的目的地。測試計畫的 `remaining_delivery` 精確列出這些終態 ID。不得重複、移入延後清單或以一般情境抵銷。其餘項目仍須驗收情境、反例及已授權的操作。
2. 直接依賴該計畫的實作先經原有計畫核准規則。驗收依原有流程執行。預檢、監督與角色提示皆保留終態，準備成果不代表已驗完。
3. 準備工作在同一提交通過驗收後，進入審查時先按需求節點的 `routes.stop` 派給獨立服務節點。沒有此路線時保存進度，管理者須核實執行入口、已提交腳本雜湊及授權。若原需求節點已可到達該獨立服務節點，可經[配置預覽和核准](cross-project-execution.md)新增停止入口。配置不會自動套用。
4. 取得兩份可驗證的實際作業收據後回審查，發布前再核對提交、計畫與作業有效性。資料過期時拒絕發布，不會直接重送成功的副作用。獨立服務節點不能繞過審查結案。

#### 延後驗收與沿用前次結果（2026-10-23）

測試計畫若把同一驗收項目同時放入 `deferred_acceptance` 與情境，系統先請原計畫節點自修一次，不計節點次數，也不消耗分流交接額度。
系統不自行移除驗收項目或選擇是否延後；修正版仍須通過完整計畫閘門。再次矛盾時依原 `blocked` 路線處理，權限與語意缺口不適用這個重送。

起因：一個只改部署設定與文件的任務花了約 48 小時，需求、設計、計畫、實作與驗收各重跑 8～19 次。

- **延後驗收**（`project.autonomy.deferUnverifiable`，`DeferredAcceptance`）：開啟時測試計畫 schema 多必填陣列 `deferred_acceptance`
  （acceptance_id、reason、needs）。啟用 [capabilityPlanning](configurable-team.md#必要驗收與操作核對) 時，需求基準標為 essential 的項目不得延後。其他需要驗收節點操作契約沒有的能力才能驗的項目列入其中，`Traceability.planReason` 算作已涵蓋；
  ID 必須存在、reason／needs 不得空白、不得同時有情境。驗收提示說明它們不屬本次驗收、不列 uncertainties；核准 PR 訊息與 PR 說明逐項列出。未開啟的團隊不變。
  延後的是計畫中的驗收項目。問題清單的 `issue_checks` 仍依上方規則獨立核對，驗收應分開記錄當階段已取得的修復證據與留待部署確認的實機項目。
- **沿用前次結果**（`ReceiptReuse`，所有團隊）：`Traceability.invalidate` 與需求重訂清掉收據前先存進 `FlowRun.priorReceipts`。
  啟用[全流程查證](configurable-team.md#全流程查證)後，還須是 SUBMIT 且所引來源鍵都仍有效，含非固定前置的引用。若啟用 `purposeReview`，重用時還要符合目前的任務理解或其版本，理解改版後須重驗受影響工作。返工時可在同一契約內沿用草稿資料，合併後仍須重驗。新契約把正面證據、已證缺失、尚待查證分開，排除舊驗收還須逐條獨立確認。`PREFLIGHT` 只記系統送審前問題。詳見[返工規則](configurable-team.md#全流程查證)。異議回覆綁到訪次數，換輪須再查證。
  主線節點（entry 沿 next）要啟動時，配置版本相同、工作區乾淨且（工作區節點）HEAD 相同、前置結果（需求以外）摘要相同、報告重新通過閘門時，
  直接恢復收據、往下走，不呼叫 agent、不計換手。另外：設計（唯讀 REPORT）與實作要求需求基準相同或只刪減、沒有新增待處理問題；
  實作還要求目前 HEAD 上沒有 REPAIR 被驗收或審查判為 OPEN；計畫要求需求基準完全相同。分流不沿用。沿用時稽核與 Slack 會註明。
  沿用後仍經系統獨立驗證、驗收與審查；實作其實要改時會在那裡被抓到，直接退回實作（此時收據有效、不會再沿用）。
  2026-12-07 起，節點一旦真的開始重跑，就移除它自己的 `priorReceipts`：之後格式自動重送、拒答換新 session、逾時恢復等以新執行重新進入同一節點時，
  不會把剛被取代的舊結果判成「輸入沒變」而沿用（先前分流退回計畫補驗收操作，計畫格式重送時沿用了舊計畫，多跑一整輪且同因再失敗）。
  限制：需求重訂時模型改寫措辭也會使基準摘要不同，此時只有「只刪減」的比對能沿用設計，計畫與實作照常重跑。
- **沿用沙箱部署**（`SandboxE2e.carryDeployment`，2026-12-08 起，需配置 `serviceTarget.deployUnaffectedPaths`）：部署節點本身是 SERVICE，不走上一項；
  沙箱 QA 前的部署節點要啟動時，若新 commit 相對服務實際部署的 commit 只改了宣告路徑（例如驗收腳本 `qa/**`），沿用前次部署與部署代號，直接進 QA。
  條件全部由系統查得：配置版本與需求基準相同、問題清單通過下列核對、工作區乾淨、`git diff --no-renames` 的每個檔案都在宣告路徑內、
  前次啟動作業之後沒有任何其他作業（含其他任務，部署後 QA 作業除外）動過同一目標、舊報告重新通過閘門；Runner 釘選仍照常核對。
  舊快照遇到新增待處理問題仍須部署。新快照（`approved-qa-handoff=v2`）可將新增的 QA 補驗項留在部署報告副本中，狀態為 `OPEN`。
  系統核對同一需求與計畫的受阻報告、問題版本及 `issue_updates`，每個新增項都須為核准計畫可接手的 `REPAIR`，
  需求引用須相符。扣除新增項後的清單摘要須吻合原部署報告，舊報告本身不變。待決事項、無來源的新增項或失效核准都不能靠此機制沿用。
  所有路徑從**實際部署版本**累計比對。沿用只省下部署，不能將舊的逐案結果當作新提交已通過，也不能略過明定須重新部署的操作。
  任一項不成立就照常部署。QA 仍須以新 commit 執行 sandbox-e2e，同版本、同次部署的收據規則不變。分流明確派回部署時不沿用。
  （先前只改 `qa/` 的返工也各重跑一輪 prepare、start、health 與部署 agent，每輪約 6～10 分鐘。）
- **驗收引用系統收據**（`ConfiguredExecutor.receiptReuseNotice`）：驗收提示列出系統在目前 commit 已以結束碼 0 執行或重用的固定指令，
  要求同一工作直接引用收據（command 寫「receipt：<指令>」），不在沙箱重跑。
- 承接完整複製清單與 `issueEvidence` 歷史證據，不複製有效驗收／核准；新任務先核實已有成果，再補未完成項。
  明確從唯讀問答挑選單項建立的子任務仍是局部範圍，顯示來源總數與未涵蓋項數，不假稱整體完成，也不擅自擴張授權。
- 最多 100 個問題、清單 96000 字元；提示中的清單與歷史證據最多 128000 字元。超限明示停止，不截斷後宣稱全部處理。

機械檢查保證已登錄問題的結構、連續性與覆蓋，不保證模型找出所有問題、判斷範圍正確或證據文字真實；仍須 QA、Review、獨立操作收據與真實任務驗證。

:::info

未登錄只寫在自然語言摘要的發現，系統不能可靠地自行解析，不能宣稱「任何漏項都不可能發生」。

:::

- 入口使用工作契約 `REQUIREMENTS`，不綁定角色名稱。
- 每項需求保存 `id`、`kind`（FUNCTIONAL／NON_FUNCTIONAL）、描述、可觀察的 `acceptance` 與 `source`。
- 新任務另將驗收拆成 `acceptance_items`；每項有全域唯一 ID、`criterion` 與 `dimension`。
  需求與驗收項目 ID 須符合 `^[A-Za-z][A-Za-z0-9_-]{0,63}$`（不可含句點）。2026-10-28 起 `teams/schemas/requirements.json` 以同一 `pattern`
  限制模型輸出（`Traceability.ID`），Claude CLI 實測會直接輸出合規 ID；之前只在系統檢查時才擋，需求節點得多跑一輪重寫。
  「每個／全部／各種」操作、角色、輸入、狀態及失敗模式必須逐項展開，不能以代表性路徑代替。
- 保存排除範圍 `out_of_scope` 與待確認問題 `open_questions`；有未解問題不得進實作。
- 純詢問仍可結束而不建立工作基準；不會為了回答問題強迫執行開發流程。
- 任務提出者是預設真人需求／驗收負責人。這表示責任歸屬，**不表示他已逐條核准模型第一次整理的需求**。
  保留原先全自動策略：清楚的需求自動前進，歧義與產品取捨才停下。若需要每次都人工確認需求，需另加明確需求核准閘門。
- 基準 SHA-256 由系統計算，不接受模型自訂。PM 對使用者原意的語意理解仍須角色審查與真人確認，機械檢查不能保證理解正確。

QA 測試計畫必須引用 `baseline_revision`，每個情境的 `requirement_ids` 必須存在且不重複；
所有需求都至少被一個情境涵蓋。新任務還必須以 `acceptance_ids` 覆蓋每個原子驗收項目，
並提供 `counterexample`，說明哪種錯誤實作可能通過弱測試，以及本情境如何使它失敗。
系統會列出漏掉的需求或原子驗收 ID，不只顯示「覆蓋不足」。
驗收結果再引用相同需求版本與系統計算的 `plan_revision`，逐一對應 scenario ID、指令、實際結果與證據。
即使情境 ID 沒變，預期結果改了也會使舊驗收失效。

這仍是結構追溯，不是語意正確性的證明。Reviewer 必須檢查測試內容真的驗證 acceptance，
不能只看 ID 對上。QA 可以讀程式做白箱測試，但不能只做 Code Review 或採信開發者說通過。
既有任務使用建立當下保存的 schema 與 prompt；不會在中途被新版欄位破壞，也不會自動補寫新版計畫。

## 分流重派前的檢查

啟用 `capabilityPlanning` 時，若有工作區的執行節點在相同提交、配置、基準、補充次數、問題清單及單一計畫下，兩次收到相同閘門退件，指定的分流節點不能再直接派回該節點。系統重查上次報告，仍是同一阻礙才攔截，透過既有交接補正額度要求改派前置工作或重規劃。這項檢查在模型複核前執行，不消耗監督模型額度，也不增加重試次數上限。不同閘門原因分開計數，工具失敗不適用。

## 返工與需求變更

每個節點的 `requires` 宣告前置契約；啟動驗證會拒絕相依循環、略過必要前置契約或不完整的 PR 核准清單。
重做需求、計畫、實作或驗收節點會撤銷所有相依報告／版本收據與獨立驗證，
既有歷史 stage/audit 不刪除。進入純唯讀 Review 不會撤銷 QA 前已產生的系統收據。

| PM 分流 | 行為 |
|---|---|
| implementation | 既定需求內修正實作，再驗收與審查 |
| verification | 補測試／證據，再獨立驗證與審查 |
| plan | 修正既定需求的測試計畫，再重跑下游實作／驗收／審查 |
| design | 修正設計，再測試計畫與下游；只有配置含此路線時可用 |
| requirements | 提議變更需求，停止等待原需求負責人明確核准 |
| human | 環境、權限、產品取捨或原因仍無法核實；明示目前沒有 agent 處理 |

需求變更的 Slack 回覆範例：

```text
@主機器人 補充 #編號 核准需求變更 SMTP 逾時時禁止自動重送，改回報結果未知
```

只有原需求負責人且仍在白名單內能授權；「好」或一般補充不會核准變更，也不會核准 PR。
系統保留舊基準於 `flow_run.baselineHistory`，稽核記錄核准者、具體變更與原版本。
重新建立基準後清除有效下游收據，重新跑配置流程，不清掉原工作區或既有 Git 紀錄。
重試上限不因重新規劃而歸零；用完仍需人工檢查／另建任務。

## 系統獨立驗證

測試情境可引用已授權的專案建置／測試入口 `project-verification:<配置序號>`。系統必須產生該指令的有效通過收據，純文件與 `commandScopes` 的略過規則不會略過計畫已引用的指令。相同配置及輸入指紋的有效結果可重用，QA 核對實際輸出與情境條件。需要依序執行的前置指令也要在計畫列出。

計畫引用 `compare-unchanged-files` 時，系統先比較本任務實作前版本與最終 commit 的指定檔案，
通過才執行建置或依純文件規則略過建置。差異交回實作修正，查不到基準則停止；
比對收據綁定完整計畫與固定 Git 基準，發布前重驗紀錄。詳見 [QA 情境流程](qa-scenario-workflow.md)。

計畫引用 `compare-json-additions` 時，系統也在建置前比較 Git 中的 JSON。只移除計畫允許新增的陣列項目，
既有結構不同就交回實作。承接任務沿保存的承接鏈取最初任務的 Git 比較基準，發布前核對計畫、版本與收據紀錄。

在 Code Review **之前**，系統從工作區的最終 commit 建立另一個全新 clone，不重用 QA 的產物／node_modules。
管理者在 `project.verification` 固定 argv 與整輪期限，例如：

```json
"verification": {
  "commands": [["mvn", "-B", "clean", "verify"]],
  "timeoutSeconds": 1800
}
```

Node 範例依序 `npm ci`、`npm test`、`npm run build`；需依實際 repo 選定非互動測試指令。
固定指令不能由 agent 的 `command` 欄位提供，不插入需求文字，不以 shell 字串執行。
這不代表建置工具不會執行 repo 裡的腳本；它們仍是需要沙箱約束的不可信程式。

- 必須通過既有沙箱自檢；使用受限 systemd user unit，2 核 CPU 配額、4 GB 記憶體與整輪最多 1800 秒。
- **專用相依套件快取（2026-10-17 起）**：配置的檢查指令（不含 clone／checkout）共用 `<安裝目錄>/verification-cache`，
  以 `GRADLE_USER_HOME`、`npm_config_cache`、`MAVEN_OPTS=-Dmaven.repo.local=…` 指過去（`IndependentVerifier.dependencyCache`／`cacheEnvironment`）。
  2026-11-14 起另設 `PLAYWRIGHT_BROWSERS_PATH=<快取>/ms-playwright`，讓瀏覽器 E2E 指令的瀏覽器跨任務沿用（見[瀏覽器 E2E 驗收](browser-e2e.md)）。
  HOME 仍是每輪全新的空目錄，原始碼仍釘成唯讀；只有下載快取跨任務沿用，agent 的沙箱碰不到這個目錄。
  已知取捨：被驗證的專案程式在執行期間仍可寫入快取。路徑含空白、引號或反斜線時不設定（退回不用快取）。
  維運端可另外使用[共用依賴與工具庫](INSTALL.md#共用依賴與工具庫)準備獨立副本。獨立驗證仍沿用實例自己的快取，不能將可寫快取直接跨站共用。
  起因：每輪都從空的 HOME 開始時，第一個 Gradle 指令就要 16～19 分鐘，每次驗證貼著上限。
  第一次使用要建立快取，仍然會慢；之後的效果要以 VM 實測為準。
- **超時不算測試失敗（2026-10-17 起）**：超過期限時拋出 `IndependentVerifier.VerificationTimeout`，交給真人處理，不交回實作。
  2026-10-22 起，配置啟用 `project.autonomy.verificationContinuations` 時，本輪有通過的指令就在同一個 clone 從被中止的指令接著跑，
  不開新 clone、不以重用代替（指令之間有依賴，例如 npm ci 裝的 node_modules）；沒有進展或輪數用完才交給真人（見[失敗回報](failure-reporting.md)）。
  指令非零結束時，如果剩餘時間已不到 3 秒（systemd `RuntimeMaxSec` 以整秒向下取整，可能早約一秒砍掉），也一律算超時。
  修正前，被 systemd 砍掉、log 是空的指令會被當成測試失敗，派回實作多跑一輪。
- 只開放獨立驗證目錄，釘住新 clone 的所有版控檔與 `.git`；不開放原任務工作區寫入。repo 含 symlink 暫時拒絕，需管理者評估。
  檔名含空白時，交給 systemd 的路徑整段加雙引號（`ExecutionSandbox.pathProperty`；VM 實測確實唯讀，`\x20` 跳脫實測仍可寫，不採用）；
  含雙引號、反斜線或控制字元的路徑直接拒絕。未加引號時，檔名含空白（例如「General rule.pdf」）會讓獨立驗證以
  `Invalid ReadOnlyPaths` 在啟動前失敗。

**純文件變更略過建置測試（2026-10-03 起，逐專案啟用）**：`project.verification.docOnlyPaths` 有設定時，系統以
`git diff --name-only --no-renames <工作區基準>..HEAD`（`WorkspaceManager.changedPathsSinceBase`）自行列出變更，**不採信 agent 自陳**。
一般純文字路線由 `DocOnlyChanges.qualifies` 核對下列條件。另有[五問與實作監督](configurable-team.md#五問與實作監督)搭配核准純文件計畫的指定 PNG 路線，由 `DocumentImages` 重驗。計畫指定的必要指令仍須執行。
- 變更清單非空，且每個檔都符合 `docOnlyPaths`；2026-10-12 起來源另外只接受 .md、.mdx、.txt、.rst、.adoc，SQL／腳本／設定／網站程式等即使在 docs 目錄也全跑；
- 沒有任何檔落在程式強制的全跑名單（配置無法覆蓋）：路徑任一段是 `src`；`pom.xml`、`build.gradle(.kts)`、`settings.gradle(.kts)`、
  `gradle.properties`、`gradlew(.bat)`、`mvnw(.cmd)`、`package.json`、`package-lock.json`、`yarn.lock`、`pnpm-lock.yaml`、`Dockerfile*`；
  或位於 `gradle/`、`.mvn/`、`.github/` 之下。
- `--no-renames` 讓「程式檔改名搬進 docs/」同時列出刪除端，不會被當成純文件。

略過時不 clone、不跑指令，收據 `commands=[]`、`docOnlyChanges` 列出檔案，仍綁定 HEAD、需求與配置版本；`blockingReason` 會重驗清單仍符合配置。
Slack 會說明「只改了文件，依專案設定略過建置與測試」，QA／審查收到的收據說明這是配置設計而非查無證據，PR 說明列出檔案。
**QA 逐項驗收（`inspect-content`）、程式審查與 PR 發布檢查照常。** `docOnlyPaths` 不可為 `*`、`**`、`**/*`、絕對路徑或含 `..`、`.git`。
內附配置均啟用文字路徑；設定屬新快照，既有任務不自動更新。
實作節點（`IMPLEMENTATION` 閘門）在專案有 `docOnlyPaths` 時，系統會在脈絡加一段「純文件變更規則」（`DocOnlyChanges.implementationNotice`）：
變更全部符合上述條件時不執行後端／前端編譯與測試操作，也不因缺建置證據回報 BLOCKED；有任一檔不符合就照建置規範完整執行
（2026-10-04 起；否則只改一行 Markdown 時，改派的 Codex 角色仍可能自行跑 Gradle 而受阻）。這是給角色的指示，略過與否仍以系統 git diff 判定為準。
2026-10-28 起說明也寫明：判定範圍是整個任務分支（含改派段等其他角色已提交的檔案），符合時 `quality_gate.verify_passed` 依實際做的文件檢查
（例如 `git diff --check`、計畫要求的文件站建置）判定，通過就填 true。起因是角色照規則略過建置後如實填 false，被實作閘門擋下，
分流又要求補跑完整建置；另一次則是沒跑也填 true，兩種填法不一致。內附 maven-library 的 `docOnlyPaths` 同時加入 `.claude/**/*.md`、`.agents/**/*.md`，
讓 agent 規則與 skill 文件也算純文件（`.claude/settings.json` 等非文字檔仍不符合）。

**依變更檔案只跑相關指令、重用相同輸入的結果（2026-10-17 起）**：起因是只改文件、網站與設定範本的任務，
每輪仍跑 23～30 分鐘的後端與前端全套測試，回到驗收階段時同一個 commit 也重跑一次。規則在 `VerificationPlan`，不綁專案名稱：
- 配置選填 `verification.commandScopes`（與 `commands` 一一對應，每個指令負責的路徑）與 `verification.qaOnlyPaths`
  （系統沒有對應指令、由 QA 固定操作或內容檢視驗證的路徑，必須和 commandScopes 一起設定，而且不能與任何指令範圍重疊；重疊用固定前綴保守判斷）。
- 變更清單同樣來自 `changedPathsSinceBase`。每個檔案歸成：純文件（沿用 docOnlyPaths 加純文字規則）／QA 專屬（qaOnlyPaths，**包含其中的建置檔**，
  例如 `docs-site/package.json` 由 QA 的 qa-docs-* 安裝建置）／屬於某些指令範圍（範圍內的 package.json 等建置檔只觸發該範圍的指令）／都不屬於。
  只要有一個「都不屬於」，或查不到變更清單、清單為空、沒設 commandScopes，就**全跑**。
- 需要跑的指令，若同一任務、同一配置版本、同一 argv 以相同**輸入指紋**通過過，而且紀錄檔仍在、雜湊相符，可以重用。
  指紋取 HEAD 的 `git ls-tree -r`：有範圍時是「該指令範圍內的檔案＋共用檔（不屬於任何範圍、也不是純文件或 QA 專屬）」，共用檔一變所有重用失效；
  沒設範圍時是整棵樹，所以只有「同一份內容再驗一次」才會重用。歷史存在 `FlowRun.verificationHistory`（最多 20 筆），
  每個指令通過就記下。所有需要的指令都可重用時，不建立副本。只要仍有指令要跑，系統會在新副本依序重跑
  排在同群組最後一個待執行指令之前的已命中指令，確保相依套件與建置產物在該副本內可用。
  預設所有指令屬同一群組。選填 `verification.commandGroups`，例如 `["web","web","api"]`，
  須和 commands 一一對應，名稱限 1 至 64 個英數字、底線或連字號。只在各群組不依賴其他群組的輸出時拆分。
  新副本需要重新準備 API 時，已通過且輸入不變的網頁驗證可重用。仍在同一副本依原順序執行，群組不隔離檔案。
- 選填 `verification.junitDirectories`，例如 `["","reports/unit",""]`，逐一指定 JUnit XML 目錄，空字串停用。
  使用乾淨副本內的相對目錄，指令執行前不得已有 XML。執行後只讀該層的普通 XML 檔，不接受轉址或 DTD。
  每檔最多 2 MiB、合計 16 MiB、512 檔、10,000 案。缺漏、無已執行案例、解析錯誤或有 failure／error 時不產生成功收據。
  系統在指令 log 尾端寫入 `[case-index-v3]` 與 JSON，再計算整份 log 雜湊。每個 `index.reports[]` 以 `xml` 保存來源 XML 的 SHA-256，
  `cases` 保留該檔案內的案例順序。每筆是三欄陣列，依序為 `classname` 與 `classname#name` 的 UTF-8 SHA-256 和 `skipped` 布林值。
  重用、交接與驗收各自重新讀取，單次讀取同時核對任務目錄、整檔雜湊、JSON 格式與收據摘要。舊文字索引必須重新產生。
  指令決定記錄耗時與案例摘要。QA 核對本版獨立收據和內部建置產物雜湊，不從已清除的工作副本找 XML，
  也不能把案例筆數當成行為覆蓋或正式交付的證明。

- 沙箱路線依原始指令位置保留範圍、群組、報告目錄與內部交付對應。兩條 E2E 路線都保留 `allowDocumentPlan`。
  本機新加的指令不要求 JUnit 報告，未宣告相依群組的新增指令需要重跑時，保守地在同一副本重建前置操作。
  已設定逐案目錄的指令把報告路徑、索引版本及驗證器環境識別納入輸入指紋。舊空摘要、缺索引或雜湊不符不能沿用。
  指令本身成功但報告無效時，保留實際退出碼 0，按獨立驗證失敗路線處理，不能據此宣稱產品測試失敗。
- QA 與審查可依當輪提示的路徑及 SHA-256 查閱 `verification-evidence.json`。檔案在角色呼叫目錄內，
  由系統從本任務、本版收據產生，適用有逐案目錄設定或內部建置紀錄的非純文件決定。查閱時先核對
  `task`、`head`、`configuration`、`baseline`，再按 `checks[].id` 與 `sourceHead` 區分實跑與重用。
  對預期類別與案例名稱計算上述雜湊，逐筆核對狀態與重複次數。索引不保存測試輸出或參數原文。
  對不上動態名稱、缺少反例或證據受限時保留缺口，不能用總數替代。
- 內部產物的 `name` 是建置時的相對路徑。查閱和交付均重新查驗私有區的收據、路徑、大小與 SHA-256。
  新配置預設提供名稱、大小與 SHA-256。選用 `ZIP_DIRECTORY` 才提供中央目錄 `zipEntries`，不解壓、不開放儲存區。
  無法解析的封裝標記 `archiveStatus: unreadable`，不可視為清單驗收通過。中央目錄限合計 10,000 項，每個名稱至多 512 字元，整份交接索引上限 16 MiB。
  清單能核對項目名稱，無法證明內容行為。原始 XML 隨成功的驗證副本回收，QA 不應依賴其舊路徑。

#### 如何判讀成果差異

工作規劃與測試計畫要指出比對雙方、適用的驗收項目、可查驗位置及足以推翻結論的反例。區分三種問題，避免把為某項成果補證的方法擴大到整批。

| 要查核的問題 | QA 應保留的依據與處置 |
|---|---|
| 本次成品符合本次受信收據嗎？ | 核對來源、版本與原始成品。衝突時保留原件並阻擋交付，不能重寫收據或用處理過的摘要取代原始值。 |
| 跨次重建必須逐位元一致嗎？ | 先查需求、已核准條件和適用規範。若明訂一致，行為相同也不能豁免。未要求時仍須查明差異及影響。 |
| 必要內容、行為和安全條件成立嗎？ | 獨立驗證反例。已證實違反必要條件才判該項失敗。證據不足先在權限內補查或諮詢，仍無法確認則情境標為 `BLOCKED`，整體不得通過。 |

QA 在 `scenario_results` 的 `actual_result` 和 `evidence` 記載比較依據、差異與受影響範圍。只在必要條件均核實後，把不影響驗收的差異列為觀察。審查者雙向核對退件有無依據、放行有無漏證。這些是角色判讀指引，不改變既有完整性檢查或發布核准。

- 收據新增 `decisions`（每個指令一筆 RUN／SKIP／REUSE、原因、命中檔案、指紋、紀錄路徑與雜湊、重用來源 commit）、`changedFiles`、`taskId`；
  `commands` 只列本輪實際執行的結果。發布前 `IndependentVerifier.decisionReason` 會**重新從工作區**算變更與指紋：
  略過的指令重算後必須仍不需要跑；執行與重用的指令指紋要相同、紀錄要在且雜湊相符，否則擋下並在續跑時重驗。
- Slack 會貼「依變更檔案判定：執行 X、略過 Y、重用 Z」；QA／審查收到的收據說明略過與重用是系統依實際變更的決定，不是查無建置證據，
  QA 專屬路徑仍須依計畫驗證；PR 說明分列執行、略過（原因）與重用（來源 commit）。QA 逐項驗收、程式審查與 PR 發布檢查照常。
- 設定例：後端 Gradle 指令範圍 `service/**`、前端指令範圍 `ui/**`，`qaOnlyPaths` 為文件網站、SQL、部署定義（例如 `docs/docker/**`）與 `.env.example`；
  部署定義若不列入，只改 compose 檔也會因不屬任何範圍而全跑。未列入任何範圍的目錄（例如 `scripts/**`）改到時全跑。
  設定屬新快照，既有任務仍用舊快照（但重用是程式行為，所有任務都適用）。
- 指令使用空白環境加少量明確變數、獨立 HOME，不把 Slack/GitHub token 或 CLI session 透過環境傳入。
- 不讀個人 Maven/npm 設定；相依套件下載快取只用下方的獨立驗證專用快取，第一次建置仍可能很慢。私有依賴可能受阻，不可用複製整包憑證來解決。
- 記錄系統觀察的結束碼、argv、起訖時間、commit、配置與需求版本；log 存在可寫目錄外，單指令輸出超過 8 MB 即停止。系統追加逐案索引後核對上限為 9.5 MB。
- 可執行 Git 提交的 Claude Code 實作角色須提交核准範圍內的變更，才交給驗收。若回報成功但工作區不乾淨，系統先交回同一角色補交一次，再依工作區狀態決定能否往下執行。限寫 QA 補測試時由系統另行核對可提交的路徑。可有多個限寫驗收節點。當前為驗收時只採用該節點，審查時只採有收據且直接接到目前審查的驗收前驅。全部變更須符合唯一候選的寫入範圍，排除 Git 與保護路徑。無法唯一判定時不代提交。提交後清除系統驗證結果，回到該節點重驗。
- 獨立驗證回報 `CheckFailed` 時，`FlowVerification` 留下操作參數、結束碼、commit、失敗摘要與紀錄路徑。
  啟用 `project.autonomy.autonomousResolution` 且 `blocked` 指向具路由的其他 REPORT agent 時，
  `WorkScheduler` 先交該角色判讀，依快照選擇返工或重驗。若專案規則與文件、實際行為不一致，須提出有證據的修正要求。
  未啟用或無上述出口時，沿用 `implementation` 路由或唯一可寫的實作節點，找不到負責節點就停止。
  受阻發現保留到通過為止。實作無法在授權內修正時須回報 `BLOCKED`、`verify_passed=false` 及原始錯誤。
  重驗仍受節點、事件與交接上限約束，分流與自陳都無法取代系統驗證。
- **硬閘門說明（2026-10-18 起）**：受阻發現的 `source` 是 `系統獨立驗證`（`IndependentVerifier.FINDING_SOURCE`）時，
  `ConfiguredExecutor.appendBlockedFindings` 會在下游所有節點的脈絡加上固定系統說明：指令通過前驗收、審查與發布都不會開始，
  可行出路只有範圍內修正、需求負責人核准擴大範圍、`close`、`successor`，配置問題寫進 `also_needed`，
  不得提供「接受失敗／記為無法核實後繼續」的 `decide` 選項（負責人選了只會讓 agent 空轉）。
  這是依實際狀態注入的事實，但選項內容仍由模型產生，系統沒有逐字語意檢查。
- **實作自陳與指令紀錄交叉核對（2026-10-18 起）**：實作節點回報 `SUCCESS` 且 `verify_passed=true` 時，系統讀取 CLI 自己寫的紀錄
  （Claude Code：`~/.claude/projects/*/<session>.jsonl` 的 Bash `tool_use`／`tool_result`，失敗時 `is_error=true`、內容以 `Exit code N` 開頭，
  只取本輪開始後的紀錄；Codex：`logs/<任務>/<角色>.codex.jsonl` 的 `command_execution`，帶 `exit_code`／`status`，指令外層的
  `/bin/bash -lc '…'` 會還原）。只要某個本節點的配置操作在本輪**最後一次**執行失敗，系統就不採用這份成功回報，
  記 audit `REJECTED`、寫入脈絡並走受阻路線，不跑獨立驗證（`runtime.CommandRuns`、`flow.CommandEvidence`）。
  比對刻意保守：指令要與操作 argv 完全相同，後面只允許接重導向、管線或指令分隔；子集測試（加 `--tests`）、`cd … &&` 開頭等都不算；
  同一操作先失敗、修好後重跑成功以最後一次為準；讀不到紀錄時不判定（空清單不代表沒執行）。
  格式於 2026-10-18 以 VM 真實紀錄（Claude 實作與 Codex 事件）核對；
  CLI 版本更新改變紀錄格式時，這項檢查會靜默失效（退回只看自陳），換版要重驗。起因是實作 `gradle … test` 結束碼 1 卻回報成功，
  系統因此跑了約 16 分鐘注定失敗的獨立驗證。
- clone／checkout 失敗、超時、輸出過大，以及 log 顯示環境缺件（相依套件抓不到、磁碟滿、找不到指令、
  沙箱啟動失敗等）、紀錄遺失／雜湊改變、版本不同，都阻止審查或 PR；失敗現場保留並明示等待人工。
- 發布前再驗收據、log 雜湊及同一最終 commit，不因模型回報 PASS 就跳過。

**基準驗證（2026-10-18 起）**：服務啟動（配置或基準 commit 改變時）與 Slack「基準驗證」指令會在基準分支先跑同一批指令，
失敗時警告管理者並把已知失敗告訴之後的任務，不阻擋任務。見 [基準驗證](baseline-verification.md)。

:::warning

收據是「配置的指令真的在該版本成功執行」的證據，**不是每項情境均正確的證明，也不是 GitHub CI Check**。

:::

例如 `npm test` 被 repo 寫成 no-op 仍可能 exit=0，必須由 Reviewer 查核；JUnit 報告解析、測試案例到機器產物的逐項對照與外部 CI adapter 尚未加入。
目前既有沙箱網路未隔離、唯讀檔案不等於隱藏檔案，不能宣稱完全隔絕同機憑證；仍建議專用非敏感測試環境。

收據與現場在 `$AI_TEAM_HOME/verification-runs/<task>/run-*`；應用備份包含系統 log 與資料庫收據，
不複製獨立 clone／HOME 快取（可能包含大量依賴與 node_modules symlink）。原任務工作區仍依既有備份策略保存。

**驗證現場的保留（2026-11-01 起，`VerificationScenes`）**：收據、重用與發布前核對只讀 `run-*/` 下的 log 與比對檔（雜湊核對），
`run-*/work/`（全新 clone、HOME、建置產物，每份約 1 GB）結束後只剩診斷用途。

- 驗證成功：立即刪除該輪 `work/`，log 保留。
- 驗證失敗：保留 `work/` 作為失敗現場；同一任務開新一輪驗證前刪除舊輪的 `work/`，只留最新一次失敗現場。
- 開新一輪前檢查可用空間，低於 1 GiB 時先依[工作區佔用控制](#工作區佔用控制2026-11-05)自動回收；回收後仍不足才不開 clone，任務以「磁碟空間不足」停下等人，不再寫到磁碟滿、資料庫也寫壞而卡在執行中。
- 服務啟動時整理一次：仍在等待或 FAILED、且未被承接的任務保留最新一份現場；其餘（結案、PR_CREATED、已被承接、查無任務）與基準驗證全部只留 log。

起因：2026-11-01 VM 根分割區被歷次驗證現場佔滿，任務驗收時 git checkout 失敗並撞上 SQLITE_FULL。
收據含絕對路徑，搬到不同安裝位置後需要重新驗證，不手動竄改資料庫讓舊證據過關。

## 工作區佔用控制（2026-11-05）

任務工作區（`workspaces/task-<id>`）的整個目錄只在服務啟動清理時刪除，而且只刪已結束且不必保留的任務；
PR_CREATED、等待真人、FAILED、負責人結案等保留中的工作區會一直留著。實測一個 Next.js＋Gradle 專案的保留工作區約 1.9 GB，
其中 `.git` 約 60 MB、版控檔約 100 MB，其餘約 1.8 GB 是 `node_modules`、`.next`、`build`、`.gradle` 等可重建產物；
一個實例累積 12 GB 後根分割區只剩 410 MB，任務在獨立驗證前以「磁碟空間不足」停下等真人。

`WorkspaceReclaimer` 以兩條路徑讓系統自己收斂，不新增真人停止點：

| 時機 | 做什麼 |
|---|---|
| 可用空間低於 1 GiB（每個工作區節點開始前、獨立驗證開新 clone 前） | ① 以啟動清理同一套保留規則刪除已結束任務的整個工作區 ② 仍不到 2 GiB 時，從最久沒有狀態變更的閒置任務開始刪建置產物，回到 2 GiB 就停。獨立驗證回收後仍不足 1 GiB 才停下等人 |
| 服務啟動清理後、工作區節點開始前（每小時至多一次） | 保留中的閒置任務超過 `AI_TEAM_WORKSPACE_RECLAIM_IDLE_HOURS`（預設 24）小時沒有狀態變更，刪建置產物 |

**刪什麼**（`WorkspaceManager.removeBuildOutputs`）：只刪 repo 內 `.gitignore` 判定為忽略的**整個目錄**
（`git ls-files --others --ignored --directory --exclude-per-directory=.gitignore`）。以下不刪：

- git 工作樹、`.git`、commit、未提交與未追蹤（未被忽略）的檔案；HEAD 與 `git status` 不變，所以部署前後的工作區比對
  （`deploy/bootstrap/workspace-check.sh`）、發布前的乾淨工作區檢查都不受影響；
- 零散的被忽略檔案（多半是本機設定）與頂層隱藏目錄（`.claude`、`.codex`、`.venv`…）；
- 系統寫進 `.git/info/exclude` 的操作輸出目錄（服務部署請求與收據），即使 `.gitignore` 也忽略它；
- `.gitignore` 本身有未提交修改的工作區整個跳過，不依可能被改過的規則刪除。

**不碰的任務**：執行中、排隊中（QUEUED／RESUME_QUEUED／TRIAGE_QUEUED）、正在執行該節點的任務自己、
被執行中角色對話讀取的原任務，以及新配置下的歷史模式任務。刪除前會再讀一次狀態，剛被續跑的任務不刪。
只處理本實例的 `workspaces/`；同一台主機的其他實例各自回收自己的。

**代價**：被回收過的任務續跑時要重建依賴（例如 agent 或獨立驗證重跑 `npm ci`、Gradle 重新編譯），換來不必停下等人清磁碟。
`AI_TEAM_WORKSPACE_RECLAIM=off` 可整個關閉，回到舊行為；設定見 [設定參考](/agent/configuration)。
回收結果寫在 `orchestrator.log`（「磁碟可用空間 … 已自動回收」「工作區閒置回收」），不發 Slack 訊息。

## 服務長作業與模型回合

固定部署工具是模型回合之外的持久作業：executor 保存實例 home/operation-jobs 的 journal，遠端 root systemd job 以原請求 ID 執行、查詢結果。client 每次最多等待 100 秒（`WAIT_PER_CALL`）後回 OPERATION_PENDING；`next=call_again` 時模型再執行同一指令接著等，同一 job 滿 300 秒（`WAIT_PER_JOB`，`next=handback`）才以 BLOCKED 結束本輪（2026-12-04 更正：原文的「預設 30 秒即以 BLOCKED 結束」是 a9d16a1 之前的行為）。此狀態表示待對帳，不表示部署失敗或需要重新核准。

FlowEngine 在一般受阻路由前讀取同 task／activeNode／HEAD 的有效 journal，等待期間釋放模型但保留中央執行槽。結果就緒或到 deadline 後，注入系統檢查點續同 activeNode，不增加節點／重跑／transition 次數，也不重置既有計數或代造完成報告。真正模型 timeout 只有在 RuntimeTimedOut 的 MODEL 或 STALLED 階段且 cgroup cleanup=CONFIRMED 時才可走相同恢復。結果／timeout 指紋限制重複恢復，避免無限重開模型。

如果工具先回 `OPERATION_PENDING`，服務回報 `BLOCKED` 時應在失敗報告或檢查證據附上原 job ID。即使收據在模型回報前就已寫入，系統也會核對該 ID、目標、任務、節點與 HEAD，依成功收據接續剩餘步驟，或依失敗收據的結束碼分流。報告同時引用多個 job（例如檢查證據列出已成功的 prepare 與前一次失敗的 start）時，先採 failure_report 指名的 job，仍有多個則取最新仍在執行的、沒有就取最新結束的（`OperationJobs.reported`；先前多於一個就不對帳，失敗結果不會交給分流）。

prepare/start 只有固定執行器 verified 的同 HEAD、同 task／node／target 成功結果可重用；health 仍須核對該 start release，不得把舊 HTTP200 當成新版本驗收。服務重啟可依有效 journal 排回原 task；舊 AWAIT_HUMAN 需管理者先核實原收據，再以單次 AI_TEAM_RESUME_OPERATION_TASK 指定恢復，不修改任務快照或核准。

模型逾時與斷線不取消遠端 job。真人明確中斷時才產生本輪取消要求，目標對精確 job 清理；終止任務也由 executor 收斂。詳見[SSH 直連部署](direct-ssh-deployment.md)。既有成功的 start 必須保留，不可重建。

## PR 與產品交付

:::info

若需求已鎖定下列內部交付路線，PR 設定不生效。其餘配置式團隊可在 `project.autonomy` 設定 `"autoCreatePullRequest": true`。首次發布通過檢查後直接轉 `PUBLISH_RUNNING`，由系統稽核記錄配置版本與 commit，免按 Slack 核准。未設定、關閉及缺欄位的舊快照保留人工流程。這個開關不授權推回既有 PR 或合併，也不改計畫與工作圖核准。

推送前再查驗收與審查證據、工作區、commit、遠端、分支與基準。成功後保存 URL 與 `publishedHead`，狀態為 `PR_CREATED`。Slack 更新狀態並在原討論串通知任務已完成、已建立 GitHub PR，附上連結與適用的延後驗收、看板和審查建議。這裡完成的是開發任務，合併、發布及產品驗收另行確認。

:::

重啟不重播發布；保留 PR_CREATED 工作區供後續查核。
開啟 `project.projectSkills.proposals` 的團隊，首次開出 PR 後系統會把審查報告中的 skill 提案另開成獨立任務（推回既有 PR 時不會），
不影響本任務的狀態與 PR，見[專案 skill 索引與提案](configurable-team.md#專案-skill-索引與提案)。
推送或開 PR 本身失敗（token、權限、網路）時留在 `AWAIT_PR_APPROVAL` 並貼出錯誤原文，修好後再按核准即可；
發布核准階段因證據或 Git 目標不符而停下時，可按「重新進入核准 PR」，詳見 [失敗回報](failure-reporting.md)。

PR 開出去之後若與基準衝突，可以由原任務自動同步，見下一節。PR 合併後任務轉 `COMPLETED` 並刪除工作區；
關閉未合併只停止追蹤、任務維持 `PR_CREATED`，見 [PR 合併後結案](#pr-合併後結案2026-11-06)。
每個任務各自從最新基準開分支、各開一個 PR，系統不排定 PR 之間的合併順序，也不支援宣告任務相依；
先合併的 PR 造成後者衝突時，由後者的[衝突同步](#已開-pr-的衝突同步2026-10-23)處理。
尚未串接合併事件、發布版本、產品驗收結果、回滾或部署監控；沒有可靠來源就不產生 MERGED／RELEASED 等成功狀態。
導入這些功能前需先定義目標 repo 的發布方法與真人責任，不自行新增自動合併或部署權限。
舊版本 jar 不認得 PR_CREATED；產生新版任務後回退須用升級前備份，不讓舊 jar 直接讀新版資料。

### 實作前同步最新基準（2026-10-24）

起因：工作區只在第一個工作區節點建立時 fetch 並從最新的 `origin/<基準分支>` 開分支（`WorkspaceManager.provision`）。
之後等計畫核准、返工、續做可能隔好幾個小時，期間別人合併的修改都看不到，實作角色在舊程式上改，到開 PR 才發現衝突。
沙箱裡的 agent 連不到遠端、也不該自己 pull，所以由系統在派工前處理（`BaseSync`、`FlowWorkspace.syncBase`）。

**時機**：`kind=AGENT`、`scope=WORKSPACE` 的節點每一輪**新開始**時（同一輪的續跑不做）。以下情況略過：
- 這一輪剛建立工作區（已是最新）；
- 角色對話、PR 衝突同步進行中（同步本身就在合併）；
- 上一次同步的衝突還沒解完（`FlowRun.baseSync` 有值，不重複合併）。

**承接任務建立時**（2026-10-30）：「改用新任務繼續」從原任務 commit 開分支，原本要到實作節點才同步，
intake、設計、計畫都在舊程式上判斷（例：基準新增的 skill 在承接任務的前段看不到）。現在建立工作區後立即以同一個 `mergeBase` 併入：
沒有衝突就提交合併 commit、脈絡告知已同步；有衝突就放棄合併並還原基準記錄、維持原任務 commit，脈絡列出衝突檔，
留到實作節點動手前照下表處理；fetch 失敗不擋承接。`comparisonBase` 仍是原任務 commit。

**主 repo 的唯讀節點**（2026-10-31）：一般新任務的 intake、設計、計畫在主 repo 執行，沒有任務分支可合併；
派工前系統 fetch 後，在主 repo 位於基準分支且沒有修改時快轉到 `origin/<基準分支>`，條件與提示見
[配置式團隊](configurable-team.md) 的「主 repo 執行的節點先更新遠端記錄」。

`LIMITED`（QA 補測試、服務建置）與唯讀節點不同步：它們只改限定路徑或不改，驗的是實作節點交出的版本。

**做法**：與 PR 衝突同步共用 `WorkspaceManager.mergeBase`：fetch 主 repo 後以 `git merge --no-ff --no-commit` 併入最新基準，
不 rebase、不改寫既有 commit，之後推分支仍是 fast-forward。基準已包含在 HEAD 裡時不做事。
`comparisonBase` 原本等於工作區記錄的基準（`ai-team.base-sha`）時改成新基準 commit，驗收範圍與檔案比對只看本任務對新基準的差異；
承接任務的 `comparisonBase` 是原任務 commit，維持不變。

| 結果 | 處理 |
|---|---|
| 沒有衝突 | 系統提交合併 commit，本輪起始 commit（`beforeHead`）就是合併後的 commit；脈絡告知角色已同步到哪個 commit |
| 有衝突 | 保留合併中的狀態，記 `FlowRun.baseSync`，脈絡列出兩側 SHA 與衝突檔，要求本輪角色**先解衝突再做原本的工作**；討論串貼一則說明 |
| 工作區有未提交修改、fetch 或合併失敗 | 不擋派工（與建立工作區時 fetch 失敗相同），放棄合併中的狀態，脈絡告知角色工作區可能落後、涉及他人近期修改的判斷要標明無法確認，並留稽核 |

**有衝突那一輪的核對**（不採信自陳）：
1. 本輪的寫入稽核與改派核對以 git 自動合併結果為起點（`pathsChangedFromAutoMerge`），基準帶進來的變更不算角色的修改。
2. 角色結束後仍在合併中（沙箱不能寫 .git）且衝突檔沒有衝突標記時，系統代為提交合併 commit（`WorkspaceManager.finishMerge`）。
3. `WorkspaceManager.syncProblem`：合併已完成、合併前 commit 與基準 commit 都在 HEAD 的歷史裡（沒有 rebase、reset 或放棄合併）、
   衝突檔在 HEAD 沒有衝突標記。與 PR 衝突同步不同，合併 commit 之後可以有本輪工作的其他 commit。
4. 不通過時照一般受阻路由處理，`baseSync` 保留，下一輪不重新合併，由同一節點接著解；通過後清除。

### 已開 PR 的衝突同步（2026-10-23）

起因：使用者先合併另一個 PR 後，系統已開的 PR 跟基準分支衝突。原本的流程只能另開任務、另開新 PR，原 PR 一定解不了，最後交給真人。
PR 是系統自己開的，分支與工作區都還在，因此改由原任務接著處理（`PullRequestSync`、`FlowEngine.checkPullRequest`）。

**開關**：`project.autonomy.pullRequestSyncRounds`（0～3，0 或缺欄位＝停用）與 `pullRequestSyncAutoPush`。
開關讀管理者**目前**的配置，因為舊任務快照沒有這兩個欄位；同步開始時把當下的授權記在同步輪（`FlowRun.pullRequestSync.autoPush`）。
配置驗證要求主線（entry 沿 next）上有 gate=IMPLEMENTATION 的節點。

**偵測**：
- `PullRequestMonitor` 每 10 分鐘（服務啟動 10 分鐘後第一次，避開部署的前後一致比對）以 `AI_TEAM_GITHUB_TOKEN` 查一次 `PR_CREATED` 任務的 PR（`PullRequestPublisher.status`，GitHub `GET /pulls/{n}`）；
  衝突同步或[合併追蹤](#pr-合併後結案2026-11-06)任一開啟就查，兩者都沒開時不呼叫 GitHub；
- 需求負責人也可以送「同步 PR #編號」立即觸發，兩者走同一套判斷（`PullRequestSync.assess`）。

| GitHub 狀態 | 處理 |
|---|---|
| 已合併 | 記 `pullRequestClosed`；任務轉 `COMPLETED` 並刪除工作區（見 [PR 合併後結案](#pr-合併後結案2026-11-06)） |
| 已關閉（未合併） | 記 `pullRequestClosed`，之後不再查；任務維持 `PR_CREATED`、保留工作區 |
| mergeable 為 null（GitHub 還在計算） | 下次再查 |
| 可合併 | 不處理；上一輪推回後第一次確認可合併時，通知一次「不再衝突」 |
| 衝突（mergeable=false、dirty），且來源分支、head 與基準都和系統紀錄相同 | 開始同步，見下方 |
| 衝突，但分支或 head 被其他人動過，或 base 不同 | 說明一次，不自動處理，不蓋過他人的推送 |
| 衝突，但這個 PR 的同步輪數已用完 | 說明一次，請真人處理 |

**同步一輪**：
1. 任務 `PR_CREATED → RESUME_QUEUED`。合併前就失敗也計入輪數，排程才不會反覆重試同一個失敗。
2. 系統在原任務工作區以 `git merge --no-ff --no-commit` 併入 fetch 後的最新基準（`WorkspaceManager.mergeBase`），衝突檔由 git 查得。
   不 rebase、不改寫既有 commit。
3. `comparisonBase` 與工作區的 `ai-team.base-sha` 改為新的基準 commit，驗收範圍、檔案比對與獨立驗證都只看 PR 對新基準的實際差異。
4. 從主線第一個實作節點開始。系統在脈絡寫入 PR、兩側 SHA 與衝突檔，要求只改衝突段落、兩側修改都保留。
   能寫 .git 的角色自己 `git commit --no-edit`；Codex 這類沙箱不能寫 .git 的角色只改檔案，由系統代為提交合併 commit。
5. 實作後由系統核對（`WorkspaceManager.mergeProblem`），不採信自陳。不通過就照一般受阻路由處理：
   - HEAD 是「原 PR commit＋基準 commit」的合併 commit；
   - 衝突檔沒有殘留衝突標記；
   - 衝突檔以外的內容與 git 自動合併結果相同。

   這一輪的寫入稽核以 git 自動合併結果為起點（`pathsChangedFromAutoMerge`），基準帶進來的變更（例如別的 PR 改過的 `.claude/**`）不算角色的修改。
   原計畫的受保護路徑分段改派（`protectedPathFallback`）在同步輪不重跑：那些修改已在原 PR 的 commit 裡；重跑時稽核會以原 PR commit 為起點，
   把合併帶進來的基準檔案誤判越權。改派段留下的另一個 runtime 的 checkpoint 也不沿用，以免被跨引擎檢查擋下。
6. 沿用原任務的需求基準、測試計畫與計畫核准，接著照主線重跑系統獨立驗證、QA 驗收與審查。
   每輪另有固定的 8 次換手額度（`FlowLimits` 例外），整輪上限已用完的舊任務也能完成一輪；歷史計數不重設。
7. 到 approval 節點時，證據全部通過才會往下：
   - `pullRequestSyncAutoPush=true`：直接推回；
   - 否則停在「核准 PR」，訊息寫明會推回既有 PR。

   推回（`PullRequestPublisher.update`）前會再查一次 PR，要求仍開啟、來源分支相同、遠端 head 仍是上次推的 commit；
   推送是一般 push、不加 force，不呼叫開 PR 的 API。
8. 推回後回到 `PR_CREATED`，`publishedHead` 改成新 commit；GitHub 確認可合併後通知一次。

**邊界**：
- 首次開 PR 讀任務快照的 `autoCreatePullRequest`，與同步開關無關。
- 自動推回是使用者在 2026-10-23 同意的例外：只限同步輪、需求與計畫沒變、證據全部通過，而且只推到原本開出的那個 PR。
- 延後驗收項目與原 PR 相同，因為計畫沒有變。
- 衝突檔位在受保護路徑時，實作角色改不了，會照一般受阻路由停下。
- 已開過 PR 的任務一律推回同一個 PR，不會再開新 PR。
- 只處理系統開出的 PR（`flow.prUrl`），不處理真人開的 PR。

## PR 合併後結案（2026-11-06）

起因：一個只開了 PR、沒開衝突同步的實例，六個 PR 都已在 GitHub 合併，任務卻全部停在 `PR_CREATED`：
排程只在開了 `pullRequestSyncRounds` 的實例查 PR，查到合併也只記 `pullRequestClosed`，不改狀態；
啟動清理保留 `PR_CREATED` 的工作區，累積到 13 GB。

**開關**：`AI_TEAM_PR_TRACKING`（env.sh／team.env，預設 `on`，所有實例與團隊配置通用），與衝突同步分開。
`off` 且未開衝突同步時不查 GitHub；若 `pullRequestSyncRounds` 仍大於 0，衝突同步仍會查詢，
查到合併時也會結案並刪除工作區。此開關不是「保留已合併工作區」的總開關；
它也控制舊版已標記關閉任務的補查，關閉後不執行下述補查。

對含有 `taskPins` 的任務，系統在確認 PR 合併後、清理工作區前重查發布證據與腳本內容。核對失敗時把原因寫入稽核與結案通知，PR 合併事實和共用配置更新結果分開記錄。若兩種追蹤皆停用，系統不會自動更新共用腳本。詳見[腳本核准](browser-e2e.md#釘選腳本改版的核准)。

**處理**（`FlowEngine.checkPullRequest` → `pullRequestFinished`）：

| GitHub 狀態 | 處理 |
|---|---|
| 已合併 | `PR_CREATED → COMPLETED`（以 `claimState` 原子轉換），audit 記狀態變更與「PR 已合併，任務結案」，立即刪除工作區並在原討論串通知一次；刪除失敗留給下次清理（`COMPLETED` 本來就會被啟動清理與[工作區佔用控制](#工作區佔用控制2026-11-05)刪除）。任務來自 GitHub issue 時再留言並關閉該 issue（2026-11-08，見 [GitHub issue 接單](/docs/github-issues)） |
| 已關閉未合併 | 只記 `pullRequestClosed`，任務維持 `PR_CREATED`，保留 git 工作樹；建置產物照工作區佔用控制回收 |
| 開啟中 | 沒開衝突同步時不處理、不發言；有開時照上一節 |

**舊版已標記關閉的任務**：舊 JAR 偵測到合併只記 `pullRequestClosed`。新版排程對這類任務每個服務程序補查一次 GitHub，
已合併就照上表結案；關閉未合併的不再重複查詢（重啟後才會再補查一次）。

**設計取捨**（決策紀錄見本機 `.ai/decisions.md`）：
- 合併沿用 `COMPLETED`，不新增狀態值：DB 沒有遷移機制，部署後回退舊 JAR 讀到不認得的列舉會直接拋錯；
  是否「因合併而結案」看 audit 與 `pullRequestClosed`。
- 已合併的 commit 都在基準分支，工作區沒有用途，直接刪除；關閉未合併時 GitHub 可能一併刪掉遠端分支，
  工作區可能是那些 commit 唯一的副本，所以保留 git 工作樹，不轉 `ABORTED`（`ABORTED` 會在下次啟動被刪）。
  要放棄這類任務由負責人另行中止；重新開啟的 PR 不會再被追蹤。
- 排程第一次查詢在啟動 10 分鐘後，不會在部署的前後一致比對期間改動任務。

## 尚待真實端對端驗收

:::info

程式測試以子行程模擬獨立驗證，不代表 systemd 與實際建置都已在各環境通過。

:::

2026-09-06 上線時列為待真實環境驗收的項目：Linux 的全新 clone／唯讀釘選／逾時與子行程終結、真實專案的固定驗證指令、
Slack 的需求變更核准及 PM 返工、額度續跑，以及 PR 人工核准。之後的實測狀態以 [從零重建驗證紀錄](rebuild-verification.md) 為準，未列為通過者不可宣稱已驗收。

## 內部交付

v2 團隊先啟用真人計畫核准、獨立驗證與來源規劃。在 `project.autonomy` 加入以下設定即可允許內部交付。省略時維持舊流程。

```json
{
  "internalDelivery": {
    "requireForAttachments": true,
    "artifacts": [
      { "commandIndex": 1, "directory": "dist", "glob": "*.js", "inspection": "DIGEST" }
    ]
  }
}
```

範例假設第二條獨立驗證指令會在新副本產生 `dist`。索引從 0 起算，目錄相對於驗證副本，檔名 glob 遞迴比對。只交付已提交的變更與報告時設定 `artifacts: []`。產物指令依原驗證範圍決定是否執行，需交付的產物應在計畫明列對應指令。執行時重建實體檔，不能只重用成功紀錄。未命中範圍的指令不交付產物。拒絕連結、空的指定輸出、驗證輪次或雜湊不符。單檔上限 64 MiB，未壓縮內容總計上限 256 MiB。

若指令產生 ZIP 相容封裝且驗收需要檢查清單，將對應規則設為 `"inspection": "ZIP_DIRECTORY"`。同一檔案命中多條規則時須全部允許才提供清單。
可選的另一個值為 `DIGEST`，不接受自訂指令。未含 `artifact-inspection-v1` 標記的舊快照沿用原先依檔頭提供 ZIP 預覽的行為。設定變更僅套用新快照。

需求角色在 `source_plan.delivery` 填 `INTERNAL` 或 `PULL_REQUEST`，在 context 和計畫說明用途、接收範圍與驗收方式。內部使用也要具備授權。`requireForAttachments` 啟用時，收到附檔就鎖定內部。即使全部被拒收也只留討論串標記，不下載檔案。發布前再核對新登錄的附檔。關閉此選項時由角色按資料限制選擇。角色一旦在需求回報選擇內部，後續改需求及承接不可解除。內部限制優先於自動開 PR、同步與手動開 PR，也禁止透過 GitHub issue 對外提問。關閉自動 PR 本身只會改為人工核准。

沿用需求基準、計畫核准、獨立驗證、審查及發布前查核。同版通過後原子寫入 ZIP，記錄 SHA-256 和版本後進入 `COMPLETED`。完成通知不附檔。具主機權限的管理者以任務收據定位 `<實例根目錄的上層>/.ai-team-internal/<實例目錄名>/deliveries/<任務編號>-<摘要>.zip`。上層須為服務帳號控制的私有目錄。目錄 0700、ZIP 0600，執行沙箱遮蔽共同保存區，建置副本另存 builds。依內部保存政策管理兩者。先核對 ZIP 與收據摘要，再於空目錄解壓並執行 `sha256sum -c checksums.sha256`。僅限核定收件人使用。

交付包是相對 manifest 所載 base 的變更集。source 保留變更檔原路徑（含文件和範例），manifest 記錄刪除及執行權限。artifacts 收錄指定建置檔，test-reports 與 review 保存驗證及流程收據。封裝成功不代表收件人已下載。既有 Slack 討論串、模型服務、監控與測試環境仍需事先符合資料使用範圍。內部模式未提供額外傳輸授權或獨立作業系統帳號。

### 依內容決定交付方式

公開文件可以經由附件上傳，受限資料也可能只出現在文字訊息。要依實際使用範圍判斷，將 `project.autonomy.internalDelivery.requireForAttachments` 設為 `false`，並在同一個 `internalDelivery` 物件加入 `deliveryPolicy`。保留已核准的 `artifacts` 清單。以下範例不收集額外建置檔。

```json
{
  "internalDelivery": {
    "requireForAttachments": false,
    "artifacts": [],
    "deliveryPolicy": {
      "mode": "AGENT_DECISION",
      "allowedDestinations": [
        "PULL_REQUEST",
        "INTERNAL"
      ],
      "unknownClassification": "INTERNAL",
      "requireClassificationEvidence": true,
      "requireIndependentReview": true,
      "allowAutomaticRestriction": true,
      "allowAutomaticDeclassification": false
    }
  }
}
```

缺少 `deliveryPolicy` 時沿用原快照規則。只關閉 `requireForAttachments` 不會開啟逐項分類。新模式必須允許內部交付，可移除 `PULL_REQUEST` 限縮為僅限內部。其餘政策值固定如上，不接受取消查證、放寬既有限制或同時啟用附件強制分流。需求角色與審查角色的候選名單不得重疊。

1. 需求角色依使用者訊息、補充及附件原件，在 `source_plan.disclosure` 記錄交付意願、內部處理授權與接收範圍。分開查證當步處理與後續交付的環境、用途及接收者。假設與監督意見都不能當成授權，當步依據不得延伸到未查證的操作。逐項分類需求、附件、來源連結及預計交付成果。每項說明依據及使用範圍。使用者可要求僅內部使用。要求公開仍須查證適用授權。
2. 納入的來源及成果均為 `PUBLIC` 才能提議公開。若納入資料為 `INTERNAL`、`CONFIDENTIAL` 或 `UNKNOWN`，或使用者指定內部，會鎖定內部交付。內部使用沒有授權依據時須先補查。未使用的來源要列為 `EXCLUDED` 並交代如何隔離。角色不能自行解除已鎖定的限制。
3. 審查角色依同版需求與實際提交重新查核。公開文件夾帶私有範例時，須證實該部分未進入變更、建置產物及待推送的任何提交。若有憑證殘留，須退回修正並重驗。正式判定改為內部時，沿用同輪獨立驗證保留的指定產物。有效的技術審查、核准和驗收仍為必要條件。
4. 發布前核對需求摘要、同版審查、來源逐項判斷及原件。收到未審附件、拒收標記、缺件或原件雜湊不符會阻止推送。已有 PR 的任務若新增內部限制會停止後續推送，既有公開內容不會自動撤回。啟用新模式時不自動在 GitHub issue 轉貼釐清問題，PR 標題及內文只帶系統產生的任務編號、完成說明與 commit。

例如公開授權允許重製的 API 文件可以走 PR。只在 Slack 文字提供的內部規格即使沒有附檔，也能在獲准的環境完成內部交付。模型負責解讀授權與實際內容，系統核對欄位、引用完整性、版本與一致性，無法自動證明外部授權文件的真偽。
