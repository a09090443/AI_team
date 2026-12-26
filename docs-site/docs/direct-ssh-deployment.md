# Agent VM 以 SSH 直連部署

## 規格

日常部署路徑為 **Slack → Agent VM → SSH 公鑰認證 → 目標 VM**，不依賴 Windows broker 或 Guest Control。
規格單一來源在 `.agents/skills/service-build/SKILL.md` 及 `references/host-setup.md`，同步到 Claude 與 Slack runtime 套件。
Agent VM 與目標 VM 需要直接互通（例如 VirtualBox 共享 NAT Network、Internal 或 Host-only 網路）；原本的管理入口與產品入口可保留，
但不參與 Agent 日常部署。專用 Ed25519 私鑰只留 Agent VM，目標登錄 restrict／forced-command 公鑰與限定 sudoers；
主機公鑰由可信 VM 管理介面取得並固定指紋。

`ai-team-ssh-deploy.service` 是 Agent VM 的 systemd 使用者服務（需 linger=yes），VM 重啟後自動 active；
orchestrator 實例仍依既有規則以 `service.sh` 啟動。

## 執行方式與權限

角色仍只呼叫固定 `client.py prepare|start|health|diagnose`，寫入原任務工作區的請求。
`ssh_executor.py` 只接受目標相符、正在執行的 SERVICE 節點的新請求；另有獨立 journal，已受理的作業在任務暫停後仍可查詢結果（見下方「持久長作業恢復」）。
它在同一台 Agent VM 執行固定 `ssh_client.py`，直接連目標 VM，不需要 Windows 程式輪詢。
這是為保留角色沙箱與私鑰管理界線；未把角色改成可任意 SSH；只有管理者宣告為 sandbox 的目標，才以固定 `exec` 操作執行 agent 腳本（見[沙箱目標與入口自動升級](#沙箱目標與入口自動升級)）。

SSH 固定 BatchMode、公鑰認證、獨立 known_hosts 與嚴格指紋檢查；沒有 Windows 或密碼 fallback。
目標公鑰帶 `restrict,command=...`；sudoers 只允許 root-owned `ai-team-ssh-service` 固定入口。
角色只使用 prepare/start/health/diagnose（sandbox 目標另有 exec）；受限 SSH 協定另提供 result/status/cancel，供固定執行器管理精確 job ID，sandbox 目標再加 upgrade 與唯讀的 artifact（2026-12-04 起）。目標驗證 target、操作、請求 ID 與 start／exec 內容 SHA256；restricted 目標不接受模型自訂 shell。
部署來源為已授權任務的已提交 HEAD。目標核對傳輸 SHA256 與壓縮檔結構，不使用逐版來源清單，也不另要求管理者核准正常版本更新。
agent 使用已提交且乾淨的工作區自行 prepare、start、health 與修復；只在缺少真正的主機權限、登入或任務範圍時請使用者處理。

請求 ID、target、action、來源 digest 必須與收據完全相符；成功還須有對應完成標記與整數結束碼。
相同 ID 已完成就取回收據，不重建；不確定中斷保留 running 標記與原請求。
目標 job unit 以 `OOMPolicy=continue` 執行：記憶體不足時只停掉吃爆的程序，記錄程序照常寫回收據。若 systemd 已確認 unit 停止（failed／inactive）卻沒有收據，
查詢結果時改記為 `FAILED`／`WORKER_DIED`（附 systemd 結果，exec 另附腳本宣告的 `EXEC_EVIDENCE` 證據行與最後 30 行輸出）並清除 running 標記，不再無限等待；unit 狀態不明或仍在執行時照舊回不確定。
舊 Windows worker 已接單但沒有收據時不能直接換通道重做，須核對舊現場。
歷史成功只作背景，本次需實際啟動與健康檢查；回報列程式／服務名稱、版本、目標、網址和限制。

start 封裝前會預檢版控路徑：缺件回 `SOURCE_MISSING_PATHS`，未提交變更回 `SOURCE_WORKSPACE_DIRTY`，超量回 `SOURCE_TOO_LARGE`，
持久化具體失敗收據且不嘗試 SSH，避免把來源缺件誤報成網路或公鑰問題。缺件時須把經審閱的部署檔加入來源並提交，不能跳過缺少路徑。

## 一次性啟用

可拋棄的沙箱目標改用腳本完成下列步驟（建 VM、受限入口、known_hosts、直連設定與執行器），見 [共用沙箱 VM](sandbox-environment.md)；以下是手動步驟與 restricted 目標的作法。

1. 等現有任務停止執行後安排網路維護。建立 VM 間的 Internal／Host-only 或共享 NAT Network，確認位址不同且互通；保留原有管理入口與產品資料。
2. Agent VM 保留專用私鑰（600），只把公鑰交目標管理者。從目標 VM 本機取得 SSH 主機公鑰並核對指紋，再登錄 Agent VM 的專用 known_hosts。
3. 將工具與 Agent 公鑰傳到目標，依 `assets/target-service.example.json`（或可拋棄主機用 `assets/target-sandbox.example.json`）寫好服務配置，以管理者權限執行
   `install-ssh-target.sh <既有登入帳號> <Agent公鑰檔> <target名稱> <服務配置檔>`。配置不合法時在變更前中止；不新增任意 sudo 或 root shell。
4. 管理者依 `assets/direct-ssh.example.json` 在 Agent VM 放 `~/.config/ai-team/ssh-targets/<target名稱>.json`，填真實互通位址、私鑰與 known_hosts 引用，
   以及與目標相同的 `source_paths`（欄位說明見[產品配置](service-delivery.md#產品配置)）。
5. 依 `assets/ai-team-ssh-deploy.service` 安裝使用者服務，核對實例路徑後 `systemctl --user daemon-reload`、`systemctl --user enable --now ai-team-ssh-deploy.service`。沿用 INSTALL 的 linger 前置條件。
6. 驗證公鑰登入、錯誤指紋拒絕、固定入口拒絕任意命令、傳輸毀損與不合法壓縮檔拒絕，以及重啟後執行器自動可用。此時 Windows broker 應維持停止。
7. 更新服務提示、skill 與非機密恢復說明後，在 Slack 以原任務／受控配置更新或承接完成 prepare、start、health。舊快照若仍要求 Windows，不直接改資料庫或偽造核准。

只有兩台 VM 的上述實測成功才可標為已啟用；Python 單元測試不是網路、公鑰或部署端對端證據。
不在此流程中自動清空資料卷、更換資料庫密碼。
日常維運：`systemctl --user status ai-team-ssh-deploy.service`；需要恢復才 `systemctl --user restart ai-team-ssh-deploy.service`。

## 沙箱目標與入口自動升級

服務配置寫 `"mode": "sandbox"` 的目標（說明見[沙箱目標](service-delivery.md#沙箱目標sandbox)）多兩個固定操作：

- `exec`：只由 Agent VM 執行器送出，內容是 agent 腳本與工作樹 tar（帶 SHA256）。目標端核對 `mode`、digest 與 tar 結構後，照既有 job 機制
  以獨立 systemd unit 執行；`restricted` 目標一律回 `SANDBOX_NOT_ENABLED`。
- `upgrade`：Agent VM 直連設定也寫 `"mode": "sandbox"` 時，`ai-team-ssh-deploy.service` 啟動後與每 10 分鐘把本機 skill 的
  `ssh_target.py`、`guest.py` 送到目標。目標先編譯檢查，內容相同回 `UPGRADE_UNCHANGED`；有 unit 仍在執行的作業時延後（已停止的殘留標記不會擋升級）；否則原子替換固定入口與 guest。
  journal 會出現 `ENTRY_UPGRADE: …`。所以部署新版 orchestrator 並重啟 `ai-team-ssh-deploy.service` 後，沙箱目標的入口自動跟上，不需要再登入目標。
- **CRLF 防護**：`compile()` 接受 CRLF，但 shebang 後的 `\r` 會讓 sudo 回 `No such file or directory`，入口從此無法執行，也就無法再自動升級修好自己。
  所以送出端遇到 CR 直接拒送（journal：`ENTRY_UPGRADE: failed (ValueError: ENTRY_CRLF: …)`），目標端也拒收（`UPGRADE_REJECTED: … CR line endings`），
  `check-source.sh` 另會擋下含 CR 的 `.py`／`.sh`。已被裝壞的入口只能由管理者在目標 VM 去掉 CR（先備份，再以 sha256 對照 Agent VM 的副本）或重跑 `install-ssh-target.sh`。
- journal 持續出現 `ENTRY_UPGRADE: … no confirmed reply` 代表執行器拿不到入口的收據；`ENTRY_UPGRADE: failed (EntryUnavailable: TARGET_ENTRY_UNAVAILABLE: …)` 則是 SSH 連得上但入口本身無法執行，需管理者修入口。

把既有目標轉成 sandbox：在服務配置加 `"mode": "sandbox"`（原 service 設定可保留，固定操作照舊可用），由管理者**最後一次**重跑
`install-ssh-target.sh`；再在 Agent VM 直連設定加 `"mode": "sandbox"` 並重啟 `ai-team-ssh-deploy.service`。
- `artifact <作業ID> <sha256>`（2026-12-04 起，唯讀）：只回傳該 exec 作業成功結果清單 `artifacts` 中、雜湊相符的單一檔案位元組，
  檔案在 `runs/<作業ID>/artifacts/` 下，開啟時不跟隨 symlink，並重新核對大小與 SHA-256；不能指定路徑，restricted 目標一律拒絕。
  只由固定執行器在部署後沙箱 QA 作業成功後呼叫，用途見[沙箱 E2E 的截圖與影片](browser-e2e.md#沙箱-e2e-的截圖與影片2026-12-04-起)。

驗證：journal 有 `ENTRY_UPGRADE: UPGRADE_UNCHANGED`，以固定入口送一個唯讀 exec 腳本得到 `EXEC_PASS`，health 照舊通過。

## 既有實例遷移到產品配置

在產品路徑改由設定提供之前安裝的實例，目標 VM 的 `target.json` 只有 `target`、Agent VM 直連設定沒有 `source_paths`。
新版腳本不會猜測舊路徑，依下列順序升級可不中斷服務、不動資料：

1. **Agent VM 先補設定**（部署新版 orchestrator 前）：在 `~/.config/ai-team/ssh-targets/<target>.json` 加入 `source_paths`，
   填原本固定封裝的版控路徑。新版 `ssh_client.py` 載入設定時會檢查；漏補時 `ai-team-ssh-deploy.service` 啟動失敗
   （`journalctl --user -u ai-team-ssh-deploy.service` 可見 `SSH_CONFIG_REQUIRED`），角色端看到 `SERVICE_EXECUTOR_OFFLINE`。
2. **團隊配置不用改**：既有 service 操作的 `writes` 已是唯一的請求目錄，新舊快照都適用。只有 `writes` 不是恰好一項時才要調整，並依配置遷移流程處理既有任務。
3. **部署新版 orchestrator**：skill 腳本隨 `teams/skills/` 更新，重啟 `ai-team-ssh-deploy.service`。
   目標 VM 上的舊 `guest.py`／`ssh_target.py` 仍可用（SSH 協定未變），所以第 4 步可另排時間。
4. **目標 VM 重新安裝固定入口**：寫好服務配置，**沿用原本的值**——`root` 填原 release 目錄、`compose_project` 填原 Compose 專案名、
   `compose_file` 填原 Compose 檔路徑，資料卷、機密與建置容器標籤才會延續；`app_service`／`database_service` 填原服務名。
   以同一個登入帳號、公鑰與 target 名稱重跑 `install-ssh-target.sh` 並加上配置檔；它保留資料、既有公鑰與 `/var/lib/ai-team-service` 收據。
5. **驗證**：先以固定操作執行 health（不重建）確認讀到既有 active release 且容器相符，再做 start。
   health 失敗就先修正配置，不要 start：`root` 填錯而專案名正確時，start 看到既有資料卷卻找不到機密會拒絕；
   但 `compose_project` 填錯會被當成新的 Compose 專案、建立新的空資料卷，因此必須以 health 先確認。

各實例實際填入的值屬個人環境紀錄，記在本機 `.ai/records/`，不寫進本文。

## 持久長作業恢復

Linux 精確 cgroup 清理、獨立 SSH health 與原收據對帳已實測；所有 runtime／故障組合尚未全面演練。

### 模型回合與部署作業分開

1. client 在工作區的服務部署目錄（例如 `docs/docker/sit/.agent-service/`）保存請求；固定執行器另在實例 home 的 operation-jobs/&lt;task&gt;/&lt;id&gt;.json 寫入持久 journal。後者位於模型工作區外，由執行器保存，不能以模型自陳代替。
2. client 每次呼叫最多等待 100 秒（低於 Claude Code Bash 預設的 120 秒指令逾時）；未有終態結果就回 OPERATION_PENDING（通常工具 exit 0），保留原請求 ID，並附 `next`：
   - `call_again`：同一 job 自請求建立起未滿 300 秒。模型直接再執行同一個指令，client 接著等同一 job，不會重送；
   - `handback`：已滿 300 秒。模型以 BLOCKED 交回，並在失敗報告或檢查證據列出原 job ID，由系統在模型外等待後接續。
   每次呼叫的等待也不會超過 300 秒的上限，所以單一 job 最多讓模型多等約 5 分鐘。Codex 0.166 已實測單一指令可阻塞 250 秒；opencode 的指令逾時未實測，若它先中斷指令，job 仍在背景執行，再呼叫同一指令即可接回。不要用 sleep 自行輪詢、從 prepare 重排或新建相同 start。
   （2026-11-15 前是固定等待 30 秒就交回，建置／啟動類作業常需 2～4 分鐘，每個作業都要重開一輪模型。）
3. FlowEngine 讀取綁定 task、node、目前 HEAD 的 journal。等待原 job 時沒有模型程序，但仍保留中央執行槽，其他同實例工作繼續排隊；完成或到 journal deadline 後，帶檢查點續同一 activeNode，不新增節點造訪、重跑或 transition 計數。
4. QUEUED/RUNNING/UNCERTAIN 都視為尚待對帳；到期不宣稱成功，也不自動重送 start。恢復以結果指紋限次，時間戳更新不產生新恢復機會；失敗／未知仍須診斷或沿既有受阻路由處理。
   journal 的 deadline 是受理後 2 小時；入口一修好且未過期限，執行器會以同一 job ID 送出尚未被目標受理的作業。
   - **入口失效快速結束**：SSH 連得上、但入口沒有回 JSON 收據且 ssh 結束碼不是 255（例如 sudo 找不到入口或直譯器）時，執行器把 job 標成 `UNCERTAIN`／`TARGET_ENTRY_UNAVAILABLE`。
     若目標**從未受理**這個 job（journal 的 `remote_accepted` 為 false），持續 60 秒後改為 `FAILED`（exit 1，證據寫明沒有遠端作業執行），流程立即依失敗分流，不必等滿 2 小時。
     目標已受理（曾回過收據），或舊版建立、沒有 `remote_accepted` 欄位的 job，仍保守等待對帳到 deadline。ssh 自身失敗（結束碼 255，例如網路中斷）也照舊等待。
5. 收據若先於模型回報轉為終態，協調器仍會依回報的原 job ID 與目標核對可信 journal。成功就接續未完成的步驟，失敗則以實際結束碼分流。

模型逾時須為 RuntimeTimedOut、phase=MODEL 或 STALLED（codex 串流停滯提早中止）且 cleanup.status=CONFIRMED，FlowEngine 才啟動逾時對帳。清理只停止本次模型 sandbox unit 的整個 cgroup，保留 stdout／session，不會停止 Agent 獨立 executor 或遠端部署 job。

:::warning

模型逾時不等於部署失敗：外層模型程序停止後，遠端作業可能仍會成功完成，必須以 job ID 對帳。

:::

### 遠端受理與可信檢查點

目標 root 固定入口把請求與來源保存於 /var/lib/ai-team-service/，以獨立 systemd system unit ai-team-service-job-&lt;id&gt;.service 執行 worker，結果原子寫入 &lt;id&gt;.json；SSH 斷線不等於 worker 失敗。固定執行器以 result/status 查原 ID，結果須核對 id、target、action、source SHA256、整數 exit code 與完成標記。只有目標明確回 UNKNOWN、授權仍有效且來源一致，才允許用同一 ID 補送；未確認的傳輸中斷不能換新 ID 重建。

journal 中 verified=true、SUCCEEDED、exit 0，且 task、activeNode、target、目前 HEAD 一致的 prepare/start 可以重用；HEAD 改變不沿用舊成功。health 必須重新核實，並綁定同 HEAD／target 已驗證 start 的 release，收據附 start_id、start_source_sha256。成功 start 不等於完整交付。

**固定停止操作的去重**　`client.py` 先核對授權及受信 journal。對同一任務、執行節點、目標及腳本，`service-stop` 已成功時須核對 HEAD、釘選雜湊、作業與結果身分、來源摘要及成功狀態，直接回傳原收據。尚待對帳時回報原 ID。版本或收據衝突、有多筆不相容紀錄或遠端嘗試失敗時，保留現場，不自動再送。純本機前置檢查失敗可修正後重試。

同一提交已成功的 start 收據可重用；但同一目標之後若被其他任務更動過（prepare、health、diagnose 與綁定部署代號的作業除外），
`client.py` 不再沿用，會實際重新部署，引擎核對部署收據時也會要求重新執行 start（2026-12-26 起）。

工作區佇列可由角色寫入。`ssh_client.py` 在固定執行器內另查受信紀錄，拒絕以新 ID 再次送出同一副作用。同一 ID 的既有遠端對帳流程不變。獨立查核 `service-stopped` 及一般 `exec` 不套用這項重用規則。升級須一併更新角色入口、同機執行器及協調器。舊快照的入口可能仍會建立新 ID，更新後的執行器會攔截並提示核對原作業。

**部署後沙箱 QA 的啟動收據**：部署報告的 `checks` 中，`start` 的 `evidence` 須引用固定執行器的成功 job ID。
協調器採納報告、沿用部署結果或檢查前置結果時，會比對同一任務、部署節點、目標、目前 HEAD、配置的操作與腳本，以及已驗證的成功狀態與來源摘要。
若只做了新提交的健康檢查、仍引用舊提交的啟動收據，就需要執行目前提交的啟動操作。其他服務路線仍使用既有檢查，交付網址與沙箱 E2E 各自有獨立驗證。

executor 的獨立 operation-executor-heartbeat 不依工作區佇列心跳判斷離線；未接單時區分 TASK_NOT_ACTIVE 與 SERVICE_EXECUTOR_OFFLINE。SQLite 使用 contextlib.closing 關閉連線。

### 重啟、指定舊任務與取消

- 服務重啟時，原本執行中或 RESUME_QUEUED、node 等於 activeNode 且有同 HEAD 有效 journal 的配置任務，經中央佇列排回原 task。其他中斷任務維持原本等待人工規則；不是重啟整台 VM 就會自動啟動 orchestrator。
- 舊 AWAIT_HUMAN 不會全面自動恢復。先由管理者使用固定 executor 的 --reconcile 查目標真實成功收據，參數順序為 ssh_executor.py &lt;實例home&gt; &lt;直連設定&gt; --reconcile &lt;task&gt; &lt;id&gt; &lt;HEAD&gt; &lt;SHA256&gt;。核對當前 HEAD 與封裝 digest 後建立 verified journal；不手寫成功收據或改資料庫。
- 再只在該次啟動設定 AI_TEAM_RESUME_OPERATION_TASK=&lt;單一task編號&gt;。入口要求配置流程、非角色對話、AWAIT_HUMAN、node=activeNode、乾淨工作區及同來源有效 journal，通過才排 RESUME_QUEUED。用後移除變數，不寫成每次啟動的常駐開關；它不核准新計畫或 PR。已成功的 start 不得因模型逾時或未接單的 health 而重建，只補缺少的 health 與交付驗證。
- 真人明確「中斷這一輪」才產生本輪 operation-cancellations/&lt;task&gt;/&lt;id&gt;.json 取消要求；模型 timeout、OPERATION_PENDING、SSH 斷線不代表取消。executor 亦對 ABORTED／FAILED 終止任務收斂未完成作業。取消只作用於精確 job unit 與該 job 的 build，不清資料卷；無法確認停止則保留 UNCERTAIN／CANCEL_UNCONFIRMED，不偽造失敗或覆寫已成功結果。

**取消先於目標受理**　固定入口在受理鎖內保留取消標記，阻擋同一 ID 的遲到請求。僅在沒有請求檔、執行標記或結果檔，且 systemd 確認該作業單元不存在、狀態為 inactive 時，才回傳 `CANCELLED_BEFORE_ACCEPTANCE`、`accepted=false` 與結束碼 130。已受理作業沿用原取消及清理流程，已完成的終態結果優先。

Agent VM 只對已要求取消且目標與原 ID 相符的明確回覆結束等待。journal 以 `cancellation_receipt` 保留取消依據，作業記為 `FAILED / OPERATION_CANCELLED`、`remote_accepted=false`、`verified=false`。這代表作業未執行，不能當作服務狀態證據。原請求尚在工作區時，固定入口會先交回這筆取消結果。後續獲授權的唯讀查核可另行提出，取消本身不會自動建立新作業。

舊版目標只回覆 `CANCELLATION_REQUESTED`、結束碼 75，或目標無法確認作業單元時，仍維持 `UNCERTAIN / CANCEL_UNCONFIRMED`。同一 ID 可能等到原本的兩小時期限，期間保留中央執行槽。逾時不表示查核成功。升級須同步更新共用目標的固定入口與所有會自動同步該入口的 SSH 執行器。

## 服務追問與使用者入口

:::warning

使用者取得的網址必須是**從使用者所在位置**可開啟的完整入口（含應用路徑）。VM 內網位址或根路徑在使用者電腦上可能逾時或 404，
不能把 Agent VM 內可達當成使用者可達。

:::

- `service-context` 的 `access_endpoints` 分開使用者完整入口（`url`、`audience`）與 Agent VM 探測位址（`probe_url`）。
  角色沙箱無法連線時，應分開記錄探測位置。目標端必要檢查與收據齊備時回報 RUNNING，摘要列每個完整 url，勿因角色沙箱的單次失敗重複部署。
  啟用[執行中監督](configurable-team.md#執行中監督)後，SERVICE 主階段遇到成功作業收據與工具失敗並存或重複操作警示時，Agent VM 最多依序抽查前四個已登錄入口。只做既有 GET 探測，不跟隨轉址，不採用角色輸出的任意網址，也不因探測結果自動重啟服務。
  ServiceDelivery 完成閘門核對已登錄入口本次 probe 與摘要中的 url；角色對話注入同一資訊並檢查回覆。
- `ServiceSupport` 與固定 `support.py` 在工作區外保存 service-support 診斷紀錄，經同一 SSH 固定通道執行 health／diagnose／repair。
  repair 只以原 active 版本的 Compose 執行 `up --no-deps --no-build` 並重驗，不重新打包或建置、不操作資料庫／資料卷；
  只有登錄明確啟用自動修復（`auto_repair_existing_release=true`）才執行，不會因根路徑 404 重啟健康服務；單次追問最多兩次 repair。
- 沙箱目標沒有 `access_endpoints` 時，`sandbox-target.sh register` 登錄的 `user_host` 讓 service 角色組出使用者網址，系統交付前只實測該主機的網址（見 [服務建置](service-delivery.md)）。
- 任務結案後來源工作區可能已被清理；結案後的追問改用明示的證據資料夾對話，不以主 repo 冒充來源。
  正式的原問題恢復入口為一次性 `AI_TEAM_RESUME_DIALOGUE_TASK`，不修改 DB 或舊快照。
- 回覆不得給出不可執行的指令（例如要求對已結案任務「執行」重派）；缺真實錯誤資訊時只詢問該資訊。
- 其他主機應登錄自己的入口與修復設定，不寫死特定主機資訊到共用 Java 程式。
