# 服務建置與開發分流

日常部署由 Agent VM 經 SSH 公鑰直連目標 VM（見 [SSH 直連部署](direct-ssh-deployment.md)），Windows 不是必要執行節點；
已授權測試環境的正常版本更新不需要逐版人工核准。舊版 Windows broker／Guest Control 執行方式已被取代，不再說明。

配置了 `service` 節點的團隊，`intake` 可選 `route=service`，交給 Infrastructure Agent：

```text
需求整理 → service（建置、啟動、可用性檢查）→ 完成
              ↓ 受阻
          service_triage → service 修正並重驗／plan 改走開發（需改產品程式）／真人補必要資訊
```

這條路線適用部署既有程式、SIT 與測試環境；不先撰寫 QA 測試計畫，不無條件跑完整前後端回歸。
新增功能或修改產品程式仍走 `design → plan → implementation → verification → review → approval`。
服務路線只准寫管理者列出的環境設定與手冊目錄，事後 `auditScope` 核對全部變更；不能以它跳過產品驗收。

:::danger

可提交的設定由系統核對後代為提交；`.env`、真實 `.env.*`、`.secrets`、`.ssh`、`.pem`／`.key` 禁止在此路線修改。

:::

`.env.*.example`／`.env.*.template` 可作不含真實憑證的範本。

服務建置 skill 的固定腳本不含任何產品路徑，產品差異全部來自管理者設定（見下方「產品配置」）。
專案自己的部署參考（`skills/service-build/references/<project>.md`）放在實例 overlay，撰寫要求見 skill 的 `references/project-template.md`。

### 啟動時為何會檢查停止腳本

舊版會檢查同一節點的全部釘選腳本，可能因缺少停止腳本而阻擋啟動。現行 `OperationContract.forExecution` 依已確定的服務目標篩選操作，
讓角色提示、執行前檢查與系統代跑使用同一份清單。一般啟動排除兩個固定停止操作；獨立停機與分階段交付的最後停止只使用這兩項。
已有的非本輪釘選檔仍維持唯讀。這項執行期檢查也適用於舊快照，不寫回快照、不新增操作，固定執行器仍獨立核對授權。

遇到「腳本內容與核准版本不符，禁止執行」時，先核對任務工作區和該次 HEAD 是否有對應的一般檔案，再比對任務快照中的 SHA-256。
缺檔也會出現這個訊息。其他任務分支有檔案，不能證明新任務的基準已包含它。[部署共用配置](configurable-team.md#內附範例與實例-overlay)時會檢查啟用團隊的所有釘選腳本。
模型前的固定診斷可能已經完成，是否實際送出啟動作業仍要查[作業紀錄](direct-ssh-deployment.md)。

## 停止既有沙箱服務

唯讀詢問停機驗收方式時，需求角色也應說明兩份作業收據及獨立狀態查核。單憑連線失敗無法區分服務停止與網路故障。詢問不執行停機，回答本身也不能當作收據。

啟用交付核對時，必要停止操作若只綁到無法驗證停止的 SERVICE 節點，規劃會因服務終態不符退件。即使已登錄同名操作，開發後部署仍須驗證服務運作。混合需求應保留兩項成果，先列出準備工作與各自的驗收入口，不能用停機收據抵銷開發驗收。

這是選用的獨立維運路線。需求節點的 `routes.stop` 指向 `next=end` 的 SERVICE 節點。保留原本 serviceTarget 與啟動檢查，開發後部署仍須啟動。未配置時不可用啟動路線代替停機。既有快照不會自動增加操作。

**開發與停止同時交付**　符合[分階段交付](engineering-workflow.md#分階段交付)時，保留原開發基準，先完成可核准的準備計畫與驗收。只有引擎綁定本次計畫與提交後，才能在獨立停止節點按指定驗收 ID 取得兩張收據，成功後回原審查。固定執行器另查目前節點、提交、計畫核准者與版本、準備驗收報告及指定的返回節點，禁止在終態派工中啟動或執行其他腳本。獨立路線未配置時會保留工作等待授權，可經[配置遷移](cross-project-execution.md)核准新增既有獨立節點的停止入口。其餘情況仍須由需求基準選擇 `stop`，無法把開發後部署當作停止。

1. 在已授權的 sandbox 準備兩個不同的已提交腳本，納入 SSH 設定的 `source_paths`。停止腳本先核對服務身分、狀態，冪等停止指定服務並保留資料。查核腳本獨立確認相同服務已停止且未自動重啟。查無目標、權限不足、網路錯誤或狀態不明必須非零退出。
2. 在 project.operations 宣告 `service-stop`、`service-stopped`。各自 nodes 只列該獨立節點、directory 為根目錄、writes 與既有服務請求目錄一致，scriptSha256 填各腳本的 SHA-256。argv 使用 `["python3","${teams}/skills/service-build/scripts/client.py","exec","ops/stop.sh"]` 與另一個查核腳本。角色須有相同固定入口權限。更新同機 SSH 執行器與團隊資產後，以新任務驗證。
3. 需求基準選 `stop` 後，依序執行兩項，固定執行器只允許本路線兩支腳本，拒絕啟動與其他操作。checks.name 分別填 `stop` 和 `stopped`，各自 evidence 只填對應 job ID。執行器從同一 HEAD 封裝已核准腳本，將核對過的雜湊寫入本機工作紀錄。系統核對本任務、節點、版本、目標最後查核與先前停止作業的成功收據、腳本及先後順序。可只重試同一查核，期間若有其他任務操作同一目標或插入不同操作則不採用。時間相同無法判定時不放行。此路線不做啟動網址探測。
4. 需要修改產品或交付既有開發成果時，仍須完成開發、審查與核准。腳本與操作缺口不得以模擬通過結案。

**停止成功後只補查核。** 固定入口重用同一任務、節點、目標、版本與釘選腳本的[受信收據](direct-ssh-deployment.md)，回傳原 job ID。直連執行器在送出前也會核對作業紀錄，換 ID 不會再執行已成功的停止操作。這項保護適用於獨立停止與分階段交付的最後停止。可重試唯讀的 `service-stopped`。缺少查核收據仍屬未驗證。若舊紀錄在同一批次已有多筆成功的停止作業，`ServiceDelivery.stopEvidence` 會拒絕驗收，即使最後一組收據完整也一樣。

## 部署目標與操作

`project.serviceTarget` 由管理者設定，模型不能自行增加主機。例子只示意欄位，操作須另外宣告與授權：

```json
{
  "serviceTarget": {
    "name": "sit-host",
    "checks": {
      "start": "sit-start",
      "health": "sit-health",
      "login": "sit-login",
      "persistence": "sit-persistence"
    }
  }
}
```

`checks` 必須包含 `start`、`health`，最多 12 項。每個值必須是配置給 SERVICE 節點的 `project.operations` ID。
選填 `deployUnaffectedPaths`（1～20 條路徑 glob，例如 `["qa/**"]`）宣告不屬於已部署服務的檔案：沙箱 QA 前的部署節點遇到只改這些路徑的新提交時，
系統沿用前次部署，不重新部署（條件見[沙箱 E2E](/docs/browser-e2e#使用已部署的沙箱驗收)）。不得涵蓋 `checks` 操作執行的腳本，也不得寫成全部檔案；未設定時一律重新部署。
純測試目錄（例如 `tests/**`）須先核對建置輸入、映像複製範圍及執行期讀取路徑。若服務會載入目錄內的測試資料或腳本，就不能宣告。沿用時由系統保存實際部署的 commit，新提交仍需取得驗收收據。
只宣告確定不會被部署、啟動或服務讀到的路徑；寫錯會讓 QA 對舊服務驗收新版腳本以外的變更。
操作的 argv、工具、腳本雜湊、沙箱寫入權限仍需核對；設定主機名稱本身不會安裝 Docker、建立 SSH 連線或新增系統權限。
目標操作須明確綁定該主機，管理者提供安全的啟動、健康檢查及必要的登入／資料保留檢查；機密透過目標環境供應，不寫進 JSON。

使用內附 `service-build` skill 啟動時，檢查為 `prepare`、`start`、`health`，四個操作由實例安裝目錄下的
`teams/skills/service-build/scripts/client.py` 接受固定參數，另外提供 `diagnose`。
operations 與角色工具白名單裡的 client 路徑是各實例的部署設定，安裝位置不同時要調整。
模型只在工作區的服務部署目錄寫入請求並等待收據，不直接取得管理者權限。

### 產品配置

內附 skill 的產品差異分三處設定，缺任何一項時固定工具明確失敗（`SERVICE_CONFIG_REQUIRED`／`SSH_CONFIG_REQUIRED`），不猜測、不退回舊路徑：

| 設定 | 位置 | 內容 |
|---|---|---|
| 請求目錄 | 團隊配置 `serviceTarget.checks.start` 指向的操作 | 該操作的 `writes` 必須恰好一個目錄（例如 `docs/docker/sit/.agent-service`）；client 與 Agent VM 執行器都從任務快照讀取，四個 service 操作應宣告同一目錄 |
| 封裝來源 | Agent VM 直連設定 `~/.config/ai-team/ssh-targets/<target>.json` 的 `source_paths` | start 以 `git archive HEAD <source_paths>` 封裝；缺件時回 `SOURCE_MISSING_PATHS` |
| 目標佈局 | 目標 VM `/etc/ai-team-service/target.json` 的 `service`（由 `install-ssh-target.sh` 第四個參數寫入，範本 `assets/target-service.example.json`） | `root`（release、機密與快取目錄）、`source_paths`（目標端獨立驗證壓縮檔只含這些路徑）、`compose_file`、`compose_project`（也是資料卷前綴與建置容器標籤）、`app_service`、`database_service`、`app_directory`、`health_url`、`env_file`／`db_password_file`（release 內指向機密的連結名稱） |

兩端的 `source_paths` 要一致；目標端拒收清單以外的檔案，是不信任 Agent VM 的獨立檢查。
建置與機密內容仍是內建配方：`app_directory` 以 `gradle` 容器建置出 `*-runner.jar`（Quarkus uber-jar），
機密產生資料庫密碼與該格式的加密設定 env。建置方式不同的產品要先擴充 `guest.py` 的配方，不能只改上述設定。
既有實例的升級步驟見 [SSH 直連部署](direct-ssh-deployment.md#既有實例遷移到產品配置)。

### 沙箱目標（sandbox）

目標可分兩種信任等級，由管理者在服務配置的 `mode` 宣告（預設 `restricted`）：

| | restricted（預設） | sandbox |
|---|---|---|
| 適用 | 要保護資料、只允許固定操作的主機 | 整台 VM 可拋棄、讓 agent 自行安裝與啟動的測試主機 |
| agent 能做的 | prepare／start／health／diagnose／repair | 以上（有填 service 設定時）＋ `exec`：以 root 執行 agent 寫的腳本 |
| 建置方式 | 內建配方（見上方） | 由 agent 寫的腳本決定，不限技術棧 |
| 固定入口更新 | 管理者重跑 `install-ssh-target.sh` | Agent VM 執行器自動推送（`upgrade`），每 10 分鐘核對一次 |
| 資料 | 不清資料卷、不換密碼 | 管理者已同意可拋棄；不做自動備份 |

- sandbox 時 `service` 設定選填；範本 `assets/target-sandbox.example.json`。是否接受 `exec`／`upgrade` 由**目標端**的 `target.json` 決定，
  Agent VM 直連設定的 `mode` 只決定要不要嘗試自動升級，不能替目標開權限。
- `client.py exec <腳本>`：腳本須在任務工作區、不在隱藏目錄、最多 256 KiB。執行器把腳本（`run.sh`）和 `source_paths` 的**工作樹**
  （含未提交修改，排除 `.env*`、`.secrets`、`.ssh`、`.git`）打包成固定順序的 tar，SHA256 綁定 job；目標在
  `/opt/ai-team-sandbox/<target>/runs/<job>/source` 執行，`AI_TEAM_SANDBOX_HOME=/opt/ai-team-sandbox/<target>/home` 跨次保留，只留最近 5 次執行。
- 收據：成功 `EXEC_PASS`，失敗 `EXEC_FAILED: exit=N`，都附最後 30 行輸出（每行最多 300 字，遮蔽密碼／token 樣式）。
  2026-12-08 起，腳本印出的 `AI_TEAM_EVIDENCE: <內容>` 行另以 `EXEC_EVIDENCE:` 放在尾段之前：從整份輸出挑出、同樣遮蔽與每行 300 字，最多保留最後 120 行；
  目標入口再依回覆上限（56 KB）從最舊的證據行刪起，有刪減時第一行是 `EXEC_EVIDENCE_OMITTED: N earlier lines`。尾段與 `EXEC_PASS` 一律保留。
  完整 log 仍只留在目標（`guest.declared_evidence`、`ssh_target.fit_evidence`；只在 VM 直連入口生效，legacy broker 不支援）。
  沿用既有的 job ID、OPERATION_PENDING、取消與同 ID 對帳；同 ID 重送時工作樹內容不同會判為不確定，不會換內容重跑。
  腳本或子程序被訊號中止（exit 137 或負值）時，收據多一行「疑似記憶體不足、目標總記憶體 N MiB」的提示，agent 應調低建置記憶體後重試；
  作業程序本身被系統停掉而沒有收據時，回 `WORKER_DIED`（見 [SSH 直連部署](direct-ssh-deployment.md#執行方式與權限)）。
- 檢查與完成條件不變：在團隊配置把 `serviceTarget.checks` 的操作 argv 設成 `client.py exec <部署目錄>/sandbox/start.sh`、
  `…/health.sh` 等，腳本由 agent 撰寫與修復。health 由 agent 撰寫，屬自陳證據；sandbox 目標應同時登錄 `access_endpoints`，
  讓系統從 Agent VM 獨立探測。
- 容器一律跑在 rootless Docker（2026-10-29）：sandbox 目標的 prepare 建立鎖定帳號 `aiteam-docker` 與它的 rootless daemon（裝 `docker-ce-rootless-extras`、`uidmap`，Ubuntu 24.04 起加 rootlesskit 的 AppArmor 設定檔，`ip_unprivileged_port_start=0` 讓容器可發布 80 等低埠），
  再停用 root 的 `docker.service`／`docker.socket`／`containerd.service`；收據多一段 `docker=rootless`，原有 root 容器只保留不再執行。exec 時 `DOCKER_HOST` 指向 rootless socket。
  agent 腳本仍以 root 執行（要能自行安裝套件），所以這是「容器被攻破拿不到 root」，不是「整段部署都沒有 root」；不重新啟用 root daemon 靠 skill 規範約束。
- 權限邊界：root 只到這台 VM。Slack token、Agent 私鑰與其他實例資料都不在目標上；目標沒有任何 Agent VM 的登入憑證。
- sandbox 直連設定的 `source_paths` 可寫 `["."]`，exec 送整個工作樹（仍排除 `.git`、`.ssh`、`.secrets`、`.env*`）；restricted 目標不接受。

### 共用沙箱 VM

讓 agent 部署的應用程式跑在另一台可拋棄的沙箱 VM：管理者以 `deploy/sandbox-vm/create-sandbox-vm.sh` 建立（可重建、可多台），
每個實例以 `deploy/bootstrap/sandbox-onboard.sh` 一次接上；容器跑在 rootless Docker，agent 能自行以 `source-paths` 縮小送出的來源。
架構、步驟、首次導入的問題分析與維運注意事項見 [共用沙箱環境](sandbox-environment.md)。

`service-build` 的唯一來源在 `.agents/skills/service-build/`，同步腳本產生 Claude 與 Slack runtime 套件。
`nodes.service.skills` 與 `service_triage.skills` 指定 SKILL.md 及參考檔；載入時固定內容與版本，派工時注入模型提示。

### 內附 skill 的操作行為

- `prepare` 支援程式中的 Ubuntu jammy／noble／resolute 清單，使用 [Docker 官方 apt 安裝來源](https://docs.docker.com/engine/install/ubuntu/)。
  現有衝突容器套件、Compose 低於 2.30 會停止並說明，不擅自移除既有 runtime。這是實作支援範圍，不代表三種版本都已實測。
- `start` 只接受已提交的來源，在容器內建置後啟動 Compose。環境檔與資料庫密碼由工具在目標產生並保存，不輸出到對話。
  每次啟動沿用資料卷與密碼；不得以清除 volume 解決錯誤，未提交修正不會部署。
  建置以 Linux flock 互斥，建置容器使用固定名字與專用 label，逾時早於通道上限並在 finally 清理已核對 label 的容器，保留資料卷、來源與快取；
  記憶體依 MemTotal 保留餘裕並設上限，太小時拒絕建置。退出碼／逾時／OOM 寫入 build-result.json 供 diagnose。
- `health` 核對容器、資料庫健康狀態與應用入口 HTTP 200；**尚未提供使用者登入及資料寫入／重啟保留驗證**。
- `diagnose` 只回傳容器狀態、退出碼、OOM 與 health，不輸出含環境變數的完整 inspect 或原始 logs。

每個請求保存收據，重送同一 ID 不重做；發現中斷的執行紀錄時保留現場，不能盲目重跑。
客體單次操作上限 1200 秒、client 等待 1500 秒，整個 SERVICE 節點仍受該節點 `timeoutSeconds` 限制（節點上限 3600 秒）。
長作業與模型回合分開保存，見 [SSH 直連部署](direct-ssh-deployment.md#持久長作業恢復)。

### 開發後部署（2026-10-31）

同時需要開發與部署時，計畫沿用配置的部署順序。部署角色只處理當前提交的建置、啟動與可用性，交接提示以 `next` 指出下一站。需要已部署環境才能執行 QA 時，部署成功後先交 QA。若還有[分階段交付](engineering-workflow.md#分階段交付)的獨立終態，部署檢查不能填入這些 ID，準備驗收通過後才由引擎派工。

以下是三種配置的交接順序。後兩種在驗收或審查時才派工部署。

```text
… → implementation → deploy → verification（沙箱 QA）→ review → approval
… → verification → review（部署未做，受阻）→ triage → deploy（建置、啟動、可用性檢查）→ review → approval
… → verification（只剩服務或審查節點登記的問題待部署確認）→ deploy → review → approval   （2026-11-02 起，審查登記者 2026-11-03 起）
```

`deploy` 也是 `Gate.SERVICE`，完成條件同下方，差異只在三處。由配置判斷：SERVICE 節點的 `next` 不是 `end` 就屬這種模式（`ServiceDelivery.postDevelopment`）：

- **不提交、不移動 HEAD**：部署腳本照常保存到 service-context 供下次沿用，但不 commit；節點結束（通過或受阻）後
  writablePaths 內的未提交檔由系統移出工作區（`WorkspaceManager.revertPaths`）。PR 不帶部署腳本，
  驗證與審查綁定的 HEAD 和獨立驗證收據仍然有效。前次部署檔只補進工作區、不提交。
  因此開發後部署要用 sandbox 目標的 `client.py exec`（會帶未提交檔）；restricted 目標的 start 要求乾淨且已提交的來源，不適用。
- **不清獨立驗證收據**：SERVICE 節點開始時保留 `independentEvidence`（`Traceability.invalidate`），
  因為完成條件要求 `product_code_changed=false`，部署不改產品程式。
- **驗收涵蓋**：checks 的 `acceptance_ids` 只需對應部署相關的項目，不必涵蓋全部；其他項目已由驗證節點涵蓋，
  是否全部完成由隨後的審查判斷。引用未知項目仍會被擋。
  沒有延後到部署的項目時，`acceptance_ids` 可填空陣列（2026-12-05 起 `teams/schemas/service.json` 不再要求至少一項；
  舊快照仍用舊 schema，所以程式也接受單一空字串）；只部署的 service 路線仍要求每項至少一個編號。
  需求階段或配置了該部署路線的分流節點所登記的待修問題，若依核准計畫延後至本次部署，`health` 必須列出對應的延後驗收項目，問題查核須有實測證據。發布核准會核對部署結果屬於目前 commit。

載入配置時，SERVICE 節點的 `next` 可為 `end`、審查節點，或已配置的[沙箱 E2E QA 節點](browser-e2e.md#使用已部署的沙箱驗收)。開發後部署仍須經審查才會依設定自動開 PR 或等待核准。
啟用瀏覽器 E2E 且有授權 `serviceTarget` 時，驗收優先使用沙箱：部署本次 commit 後才由 QA 執行 `sandbox-e2e`。
須配置上述部署後 QA 路線與固定 Runner，缺件、暫時故障或版本不符不得改用本機測試放行；只有沒有部署目標時才使用本機 E2E。
部署完成後交 QA 的待修問題，依[沙箱驗收的計畫覆蓋條件](browser-e2e.md#使用已部署的沙箱驗收)可留 `OPEN`。
部署角色完成本階段即回 `COMPLETED`，把後續驗收列在摘要與 `issue_checks`；不因自身沒有 QA 操作而填 `BLOCKED`，也不把尚未進行的 QA 填成部署本身的 `uncertainties`。
真正的部署失敗、健康檢查失敗或部署狀態不明仍不得通過；QA 與審查不因此略過。
triage 的派工說明會提示：開發與驗證已完成、只剩部署時選 service 路線；派到實作階段時，部署工具會回 `TASK_NOT_ACTIVE`。

任務已停在 PR 核准才要求預覽時，管理者可在 **單次啟動** 帶入 `AI_TEAM_SANDBOX_PREVIEW=<任務編號>:<完整核准commit>:<沙箱目標>`。
系統檢查尚未開 PR、工作區乾淨、HEAD 與核准提交一致、驗收／審查證據仍有效，以及快照有唯一的沙箱 exec 部署回路。
符合時才把原任務排入部署節點，沿用原目標與角色的權限，由既有執行器啟動及查核。部署成功後回審查與 PR 核准。
來源不符、任務正在執行、同一提交已派過預覽或已有部署報告時不派工。只給部署與審查這條回路兩次總換手額度，原流程計數不重設。
變數只傳給這一次啟動，不應寫入持久設定，也不代表核准開 PR。
需要交接個別版本的部署腳本時，管理者可在實例 `sandbox-preview/<任務>/<commit>/service-context/<目標>.files/` 放置既有部署檔保存格式的檔案與雜湊清單。僅在該提交的預覽部署中取用；完整性不符或與工作區衝突時停止。

### 未交付的修改與部署查出產品問題（2026-10-31）

只部署的 service 路線結束後不開 PR。下面兩種情況會讓開發成果無法交付，系統各補一項處理：

- **intake 看到工作區已有的 commit**：能選只部署路線的節點（例如 intake），如果任務工作區相對基準已有 commit
  （常見於承接任務，帶著前任務的開發成果），派工說明會附上 commit 數、前五筆主旨，並說明「只部署路線結束後不開 PR，
  這些修改不會交付；要交付時走開發流程，部署由開發後部署階段處理」（`ConfiguredExecutor.pendingCommits`、
  `ServiceDelivery.notice`）。只提供事實，路線仍由 agent 判斷；全新任務沒有 commit，不附加。
- **service_triage 可改派開發**：三份內附範例的 `service_triage.routes` 有 `"implementation": "plan"`。部署查出必須改產品程式
  （例如服務啟動後讀不到打包在 JAR 內的資源）時，分流選 implementation，從 plan 進開發流程（未執行的 design 照 light 路線略過），
  之後 `verification → review`；審查發現還沒部署時由 triage 交 `deploy`，再回審查、進 PR 核准。
  2026-11-02 起，服務節點登記的問題在驗收時可填 OPEN（2026-11-03 起含審查登記的問題），驗收通過後系統直接交 `deploy`，不經審查與 triage：
  `verification → deploy → review → approval`；見 [服務問題交部署確認](engineering-workflow.md)。
  分流先登記的待修問題也能留待部署確認。分流必須有通往該部署節點的配置路線，問題須對應有效計畫已核准的延後驗收項目。本機驗收通過後交部署，部署查核仍須取得 PASS。

改派開發時，系統會把只部署階段留下的部署檔移出工作區，部署檔不進 PR（`FlowServiceArtifacts.leaveStandaloneService`）：

1. 工作區的未提交修改以 `WorkspaceManager.revertPaths` 捨棄；
2. 系統為只部署路線提交的路徑（「還原前次部署檔」「服務建置設定」，記在 `FlowRun.serviceCommittedPaths`）
   以 `WorkspaceManager.resetPathsToBase` 改回基準版本並提交「改走開發流程，移出部署檔」。

只處理系統自己提交的路徑，承接來的開發 commit 不受影響。部署階段會從 service-context 的前次成功部署保存還原部署檔。
沒有部署成功的那一輪，agent 改過的部署腳本不寫入 service-context（避免覆蓋前次可用的版本），
但內容留在 git 歷史：交接紀錄會附上移出前的 commit，部署階段可用 `git show <commit>:<路徑>` 取回沿用。

**承接任務**：原任務停在部署階段（SERVICE 節點或 service_triage）時，按「保存未提交的修改並承接」保存的檔案中，
落在任一 SERVICE 節點 `writablePaths` 的部分也記入 `serviceCommittedPaths`。建立承接任務時，原任務這份清單上的路徑
會在新工作區改回基準版本並提交「承接時移出前任務部署檔」（`FlowSuccessors.dropInheritedDeploymentFiles`），
交接紀錄列出移出的檔案與取回方式（原任務 commit）。停在開發節點時保存的修改視為一般成果，不移出；移出失敗不擋承接，交審查確認。
起因：開發流程原本沒有能進 SERVICE 的路線，「做一個 API 並部署」只能在審查後停下等真人改開部署任務。

### 部署檔保存與還原

service 節點通過完成閘門時（`ServiceArtifacts`），系統把本任務相對基準有變更、位於該節點 `writablePaths` 內的檔案
（例如 agent 為 sandbox 目標寫的 `start.sh`／`health.sh`）保存到實例目錄 `$AI_TEAM_HOME/service-context/<target>.files/`
（`manifest.json` 記錄來源任務、HEAD 與每檔 SHA256）。機密路徑（`.env*`、`.secrets`、`.ssh`、金鑰）不保存；超過 200 檔或 2 MiB 不保存並記稽核；
這次沒有符合的變更就保留上一份。保存失敗只記稽核，不影響交付。

下次同目標的 service 節點執行前，系統把保存的檔案補進工作區——**只補工作區沒有的路徑**，repo 已有的版本優先、不覆蓋；
補進的檔案由系統提交（「還原前次部署檔（來源任務 #M）」），所以 restricted 目標要求的乾淨工作區照常成立。
開發後部署只補不提交（見上節）。
同時在角色提示加一段說明，請它先沿用、失敗再依新證據修正。manifest 或檔案雜湊不符時整份不還原。
起因：服務任務完成後工作區會被啟動清理刪除，部署檔若只在工作區，下次就得重寫。

## 完成條件與證據限制

`Gate.SERVICE` 要求：

- 啟動要求 `service_status=RUNNING`，獨立停機要求 `service_status=STOPPED`。`target` 與配置名稱完全一致，`product_code_changed=false`。
- `checks` 完整涵蓋配置的檢查名稱與 operation_id，不重複、不捏造其他操作。
- 每項 `status=PASS`、整數 `exit_code=0`、非空 `evidence`（本次 log 或工具呼叫 ID）。
- 每項列 `acceptance_ids`；全部檢查合計涵蓋需求基準的所有原子驗收項目（開發後部署只需對應部署相關項目，見上節）。
- `uncertainties` 為空；缺項、失敗或僅產出檔案均不能完成。僅將需求基準或配置檢查要求而仍未核實的事項放入此欄；未要求的登入、資料寫入或重啟測試在摘要說明驗證邊界，不自行新增阻擋項。原需求有要求時仍須完成。
- 若 service-context 已登錄 access_endpoints：報告交回時系統（`ServiceSupport.registeredDelivery`）從 Agent VM 以 GET 實測每個登錄的 `probe_url`
  （未填時用 `url`；條件同下段），全部 2xx 且摘要含每個使用者 `url` 完整路徑才交付；不能以 Agent VM 內部根網址交付。
  通過的實測同樣寫入稽核與「系統收據」。2026-12-05 起不再沿用模型前固定診斷的 `current.json`：它只有 10 分鐘有效期，
  部署常超過這個時間，同一輪重跑又會沿用同一份結果，健康的服務會反覆以「缺少本次診斷證據」被退回；而且部署本身會改變服務狀態。
  模型前診斷仍照常執行並注入給角色參考。端點診斷與既有版本自修規範見[直接追問](direct-agent-requests.md)。
- 沒有 access_endpoints、但 service-context 有接沙箱時登錄的 `user_host`（2026-10-30）：service 角色的說明會帶這個位址，
  摘要要寫 `http://<user_host>:<對外埠><應用路徑>`。系統（`ServiceSupport.derivedDelivery`）從摘要取出主機等於 `user_host` 的網址（最多 4 筆），
  從 Agent VM 以 GET 實測（不走 proxy、不跟隨轉址、5 秒逾時），全部 2xx 才交付；摘要沒有這類網址、或任一筆非 2xx／連不上，
  就退回同一節點修正，不停下來等人登錄入口。結果寫入稽核（「系統實測交付網址」），一樣不等於已從使用者電腦驗證。
  2026-11-03 起，通過的實測也以「系統收據」寫入交接紀錄（`ServiceSupport.deliveryReceipt`），審查與之後的部署可直接引用，
  並提醒 agent 沙箱內連不上不代表網址失效；起因是審查在自己的沙箱連不出去、沒看到這份實測，登記「交付網址未驗證」。
  service 角色的說明同時寫明：所在沙箱連不上不代表服務失敗，目標端檢查通過就回 RUNNING、摘要只列應回 2xx 的 GET 網址，
  POST 或預期非 2xx 的路由以目標端實測為證據（`ServiceDeploymentContext.notice`）；起因是部署角色自己 curl 連不出去就回 NOT_RUNNING 停給人。
  其他主機的網址不探測。起因：未登錄入口時，有的任務以 agent 自填網址結案而無人實測，有的則停在 AWAIT_HUMAN 等人登錄。

角色 checks 仍為報告與配置的機械核對；已登錄的入口另有固定工具實測，兩者不能互相冒充。系統 probe 由 Agent VM 進行，不等同已從使用者電腦驗證。
只部署的 service 路線不產生開發流程的 IndependentVerifier 收據、不開 PR（開發後部署則回審查後照常進 PR 核准）；`COMPLETED` 只表示這次服務交付報告通過契約，
不是日後持續健康保證。正式環境的監控、告警、回滾操作需另依目標主機設定。

## 自動修復與舊任務

格式、設定、啟動錯誤先在核准範圍自修並重驗；受阻時交 service_triage 定位，再派回 service。
沿用既有事件／節點／整輪預算，不無限重試。需要新權限、機密、主機或修改產品程式時，清楚說出缺口後等待人處理。
同一輪模型內反覆執行自寫腳本不計入節點次數，因此另以提示原則收斂（2026-12-04，`prompts/service.md` 與 service-build skill）：
修改腳本後同一步驟仍以相同結束碼或錯誤失敗，視為修正沒打中根因，須先讀完整目標 log 與 diagnose 再改；
同一症狀經兩次不同修正仍未解除就以 BLOCKED 交分流，不繼續試錯。這是提示層級要求，沒有程式強制，尚未在真實任務驗證。
起因是實際任務曾在同一輪內以相同結束碼連續失敗 5～10 次。
尚未建立需求基準時，沒有待確認問題、但 ID／欄位／原子驗收結構不合格的草稿會自動交回 intake 修正；
不能擅改已保存的需求基準。文字語意矛盾主要由提示與角色查核，程式不宣稱能完全辨識。

新路線只影響採用新快照的任務。既有需求若排除實際部署，不能只按續跑就變成服務建置；
需以新任務承接成果並明確要求實際啟動，原需求仍完整保留在歷史。
已含 SERVICE 路線的任務可用受控配置遷移核准 `serviceTarget`／operations 能力更新；節點或提示不同仍不得原地遷移。

## 部署歷史與恢復入口

只給 agent 本任務脈絡時，它可能把「本次未執行」誤寫成服務從未部署，因此系統另外注入部署歷史：

`TaskStore.serviceHistory` 讀取同實例資料庫、同頻道、同目標的最近 12 筆 SERVICE 階段報告，排除本任務與分流敘述。
`ConfiguredExecutor` 在有 serviceTarget 的正式節點注入任務編號、時間、角色回報的狀態與檢查結束碼
（啟用 `focusedHandoffs` 時，計畫、驗收、審查改附只含最近一次部署與登錄入口的精簡現況，見[配置式團隊](configurable-team.md)）；

:::warning

這些是歷史角色報告，不代表目前健康或本次檢查通過，也不能當新主機操作授權。

:::

歷史查無資料不等於從未部署。沒有正式階段報告的舊工具收據，可由管理者登錄成帶來源的歷史摘要。

另外讀取實例目錄 `$AI_TEAM_HOME/service-context/<target>.json`，這是管理者維運說明，不是模型生成的操作設定。
允許欄位為 target、host、program、config_file、start_command、notes、history（at/task/outcome/evidence），
以及 access_endpoints（見 [SSH 直連部署](direct-ssh-deployment.md#服務追問與使用者入口)）。
檔案上限 32 KiB，歷史最多 5 筆、文字欄位最多 1500 字元；目標不符、名稱非英數底線連字號或資料損毀時明示缺漏。
所有欄位必須是不含 token、密碼及登入檔內容的資訊；未知欄位不注入。系統只呈現說明，不執行 start_command。
無此檔仍可執行服務任務，但需如實說明恢復入口尚未配置，不可猜指令。
範本放在 `deploy/service-context/`（`*.example.json`）；管理者核對環境路徑後放到實例的 `service-context/<target>.json`。
新 JAR 會在每次執行時讀取此說明與資料庫，既有等待任務續跑亦適用，不改原快照／授權或完成閘門。

## 狀態式決策與持久診斷

- ConfiguredExecutor 依父任務狀態組合對話 system；COMPLETED／PR_CREATED 不產生執行前綴，等待或執行中也不猜測續跑指令。每個角色收到系統 task／state／node／gate／configuration、target 與可用操作摘要；對話明列不能由聊天續跑父任務或改產品。原 job／版本／入口／觀察時間仍取自既有可信證據，不以模型記憶代替。
- service／service-triage／intake 與一般 triage 按「原 job 對帳→來源封裝／建置／資源／SSH 或工具／應用健康／使用者入口→具體修正→重驗」決策；實作／QA／review 補證據位置與範圍原則。提示不新增權限、節點或驗收。
- 固定 support 診斷在 FlowEngine 呼叫模型前執行，StageProgress 回報診斷階段；ConfiguredExecutor 只讀保存結果，不會因答案改寫重做修復。已有 pending 部署先交原 OperationJobs 對帳，不另啟動診斷修復。
- `support.py --job` 為 Linux 固定 worker，以每 task 程序鎖與原子 job.json 保存 generation／phase／deadline；協調器停止等待不殺遠端 job。重啟後只對原 STAGE_RUNNING／RESUME_QUEUED 服務角色對話，或同 activeNode、乾淨且同 HEAD 的 SERVICE 階段；相符 task／parent／target／generation 且未過期限的 job 排回中央佇列；一般對話、已取消／完成任務不因此自動重跑。沿用原修復 ID 及最多兩次預算。
- 相同診斷證據下已失敗的 repair 不原樣再試；repair-policy.json 記錄證據指紋。新診斷證據才可使用剩餘次數，未確認原 repair 結果先對帳。診斷失敗不視為已找到應用根因，也不自動重建產品。
- 正式對話回覆對 COMPLETED／PR_CREATED 父任務檢查不可用執行前綴，涵蓋非網址問題；改寫一次仍不合格則提供可信診斷或誠實說明缺少新證據。
- 中央執行槽仍保留，不新增並行或更換快照；既有任務的角色資產依既有配置遷移流程生效。真實產品故障演練尚未執行。

### 故障評估與證據層級

| 情境 | 目前驗證位置 | 應觀察的結果 |
|---|---|---|
| 模型逾時、遠端晚到成功 | FlowEngineTest／OperationJobsTest 既有回歸 | 同任務接結果、不新增 start、不重設計次 |
| 診斷 worker 中斷及重複呼叫 | test_service_support.py Linux 實際子程序／程序鎖 | 原 deadline 不延長、復原後重複呼叫不再 probe、無 repair |
| 未確認 repair | test_service_support.py | 先查原 repair、不另送 health／新 repair |
| 相同證據下 repair 已失敗 | test_service_support.py | 不原樣重試，保留剩餘預算及原因 |
| 新診斷進行中仍有舊 200 | ServiceSupportTest | 舊端點結果不能成為目前健康 |
| 結案後非網址追問 | ConfiguredExecutorTest／FlowEngineTest | 狀態式指示、攔截不可執行命令，不動父任務 |
| 使用者入口不可達但內部 200 | 既有 probe／入口回歸；曾有真實任務實測 | 說明觀察位置，不重啟健康應用 |

真實產品停機、SSH 斷線與協調器整體重啟的聯合演練尚未執行。評估應記錄原 task ID、終態、人工介入次數、start／repair ID 數、恢復耗時與回覆校正次數；可由既有 audit、operation-jobs、support job 與 Slack 紀錄彙整。不要以固定工具測試通過宣稱全部模型已實測遵守新提示。
