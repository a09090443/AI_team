# AI Team 從零建置唯一入口

配置式團隊（2026-09-06）：安裝包含 `teams/`；要切換專案或增刪角色，請依
[配置式團隊指南](configurable-team.md) 設定 `AI_TEAM_DEFINITION`，先靜態驗證再啟動。
留空仍使用以下 legacy 五角色配置；新模式不需要沿用固定角色清單。

:::warning[目前狀態]

更新：2026-11-06。**目前尚未通過乾淨 VM 重建驗收**；進度、缺口與證據見 [rebuild-verification.md](rebuild-verification.md)。

:::

不是一鍵安裝：安裝媒體、官方工具鏈 checksum、系統套件與本人登入仍需先備妥。
不得把舊 VM clone、暖快取建置或 mock 測試冒充從零驗證。

新機驗收最容易卡住的是 [§6.1 真人核准閘門](#61-真人核准閘門必讀否則全管線驗收會停住)，開始前先讀。

## 使用 AI 建置到指定 Server

可以請具備終端機與 SSH 執行能力的 AI 開發工具，依本文件將 **AI Team 系統本身**建置、安裝並啟動在指定的 Linux Server。
目標可以是實體機或 VM；發行版與能力仍須通過本文件的前置檢查。下節的新 VM 規格是乾淨重建演練方式，並非所有安裝都必須建立 VM。
這是由 AI 執行既有安裝程序，驗收狀態仍以實際證據為準。

開始前提供以下資訊；憑證以本機檔案或安全管道設定，只提供引用位置，不將密碼、token 或私鑰貼進對話：

| 資訊 | 內容 |
|---|---|
| 指定 Server | SSH 主機名稱／位址、連接埠、登入帳號、已核對的主機指紋、可用金鑰引用 |
| 系統與權限 | Linux 發行版／版本、架構、資源，以及可使用的管理權限與允許變更範圍 |
| 安裝來源與位置 | AI Team repo／commit、新安裝絕對路徑；既有安裝則明示為升級並提供備份與復原方式 |
| 團隊與專案 | 目標專案 repo／分支、團隊配置、Slack 頻道／白名單，以及機密設定檔位置 |
| 完成條件 | 要驗到建置、啟動、Slack 回覆或完整流程哪一層；需保留的資料與不可中斷的服務 |

可直接交給 AI 的範例（先替換尖括號欄位）：

```text
請依此 repo 的 AGENTS.md 與 docs-site/docs/INSTALL.md，
將 AI Team 安裝到指定 Linux Server。
SSH：<帳號>@<主機>:<連接埠>；已核對指紋與金鑰設定：<本機引用位置>。
來源版本：<repo／commit>；新安裝目錄：<絕對路徑>。
目標專案：<repo／分支>；團隊與 Slack 設定：<非機密配置及機密檔案位置>。
授權範圍：<可安裝套件、可寫目錄、可啟停服務>；保留項目：<資料與既有服務>。
請先檢查環境，再於授權範圍完成工具鏈、隔離建置、配置、preflight、啟動與驗證。
OAuth／CLI 登入由我本人完成；缺少權限時列出具體缺項，不自行擴權。
完成後回報來源版本、JAR checksum、安裝路徑、服務狀態、驗證證據與尚未通過項目。
```

AI 可在既有授權內執行檢查、傳送來源並比對兩端 SHA256、建置、啟動與一般排錯；
`provision.sh` 不安裝 OS 套件，`install-app.sh` 不覆蓋既有目的地且不自動啟動，仍須依各節接續操作。
OAuth／CLI 本人登入、帳號與 App 授權，以及現有真人計畫／PR 核准閘門仍保留；可由 AI 引導到具體步驟後交回本人操作。
安裝本系統不需要先有可用的 AI Team Slack 服務。

若要讓**已安裝的 Slack agent 將目標專案部署到另一台 Server**，請改依
[服務建置](service-delivery.md)與 [Agent VM 直連部署](direct-ssh-deployment.md)登錄授權目標；這與本節安裝協調器是不同操作。

## 1. 獨立 VM 與系統前置條件

既有 VM 與 SSH 連接埠保持不動。演練使用新 VM、新磁碟、新 OS 安裝；名稱、ISO 路徑與可用轉發埠須先確認。
建議演練配置 4 vCPU／8 GB／40 GB，啟動前確認主機有餘裕。NAT SSH 綁 127.0.0.1:2223，避免衝突。
Linux x86_64／glibc／systemd 是目前建置配置；優先驗證 Debian／Ubuntu 與 Rocky／AlmaLinux，
不限定 Ubuntu。各版本的實測狀態見 [linux-support.md](linux-support.md)。
需由管理員備妥 OpenSSH server、git、curl、jq、SQLite CLI、tar/xz、CA 憑證、
GNU 基礎工具、程序／網路工具、flock／unshare、systemd 與可用的 user bus。
`tar` 不只是解壓來源用：它已列入團隊配置的 `requiredTools`
（目前為 `java, mvn, node, npm, git, tar`），啟動時的沙箱工具鏈自檢會逐一檢查，
缺任何一項服務會直接啟動失敗，不會安靜略過。
套件名稱與安全政策依發行版／版本處理，不假設安裝 ISO 已內建；腳本不自動 sudo／apt／dnf。
解壓 source 後先執行 `bash deploy/bootstrap/check-linux.sh runtime`，缺能力則明確停止。

安裝 SSH 公鑰；使用既有公鑰，不覆蓋控制端既有私鑰。核對新主機指紋後測試：

使用 Vagrant 建立 VM 時，`insert_key = true` 不足以證明映像的公開測試金鑰已移除。
須比對 guest `authorized_keys` 與該 VM 專用金鑰的公鑰指紋，移除已確認的公開測試金鑰後，
重新以專用金鑰與嚴格主機指紋核對登入；Windows 的專用私鑰 ACL 也須限制為本人與必要系統身分。

```powershell
ssh -o BatchMode=yes -p 2223 vboxuser@127.0.0.1 'id; uname -m'
```

原始碼從本機以 `git archive` 打包（只含已提交的版控內容，不帶 env.sh、DB、target 或 CLI 登入資料）。
2026-10-02 新 VM 實測發現兩個坑，所以不要直接用 `tar` 打包工作區：

- 在 `core.autocrlf=true` 的 Windows 上，工作區與預設的 `git archive` 都是 CRLF，
  VM 上的腳本會以 `set: pipefail: invalid option name` 失敗，必須加 `-c core.autocrlf=false`。
- 直接 `tar` 工作區的 `deploy/` 會把 gitignore 的本機舊快照（`deploy/*.tgz`）一起帶進去。

```powershell
git -c core.autocrlf=false archive --format=tar -o ai-team-source.tar HEAD AGENTS.md CLAUDE.md README.md deploy docs-site/docs docs-site/agent orchestrator/pom.xml orchestrator/src orchestrator/prompts orchestrator/schemas orchestrator/teams
$sourceSha = (Get-FileHash .\ai-team-source.tar -Algorithm SHA256).Hash.ToLower()
$sourceSha
scp -P 2223 ai-team-source.tar vboxuser@127.0.0.1:/home/vboxuser/
```

新 VM 先計算 `sha256sum ~/ai-team-source.tar`，人工比對上一步 `$sourceSha`；一致後才解壓：

```bash
mkdir ~/ai-team-source
tar -xf ~/ai-team-source.tar -C ~/ai-team-source
bash ~/ai-team-source/deploy/bootstrap/check-source.sh
```

`.ai/` 是不進版控的本機交接紀錄，不列入 `git archive` 路徑；否則會因 HEAD 沒有該路徑而失敗。
保留兩端 SHA256 與 check-source 輸出作為演練證據。打包清單的 `orchestrator/teams`
不可省略；`check-source.sh` 與 `install-app.sh` 都會使用它。

## 2. 工具鏈（使用者層級）

`deploy/bootstrap/provision.sh` 需要固定版本的 HTTPS URL 與 SHA256；格式見
`deploy/bootstrap/toolchain.tsv.example`。Linux x86_64 的現行驗證基準如下，請以空白分隔
存成 `~/toolchain.tsv`，不要改成 latest：

```text
node https://nodejs.org/dist/v22.21.1/node-v22.21.1-linux-x64.tar.xz 680d3f30b24a7ff24b98db5e96f294c0070f8f9078df658da1bce1b9c9873c88
java https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_x64_linux_hotspot_21.0.12.1_1.tar.gz ce79869e1307ed8ee1e2baa86a412b1eb5b75d10a01006d788a6f968bcfaee94
maven https://archive.apache.org/dist/maven/maven-3/3.9.16/binaries/apache-maven-3.9.16-bin.tar.gz 80ffca22aed9e8b9713a232f3394fd81d7f20322df75efdb2b047dbd3e3a23bb
```

來源證據：[Node.js SHASUMS256](https://nodejs.org/dist/v22.21.1/SHASUMS256.txt)、
[Temurin SHA256](https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_x64_linux_hotspot_21.0.12.1_1.tar.gz.sha256.txt)、
[Maven SHA512](https://archive.apache.org/dist/maven/maven-3/3.9.16/binaries/apache-maven-3.9.16-bin.tar.gz.sha512)。
Maven 的上述 SHA256 是先以官方 SHA512
`831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6`
驗證同一封存檔後計算所得。換版時必須重新從官方 checksum 核實，不能沿用本段數值。

```bash
bash ~/ai-team-source/deploy/bootstrap/provision.sh ~/toolchain.tsv
export JAVA_HOME="$HOME/.local/java"
export PATH="$HOME/.local/node/bin:$JAVA_HOME/bin:$HOME/.local/maven/bin:$HOME/.local/bin:$PATH"
```

腳本校驗 checksum，對已有但非本工具管理的目錄拒絕覆蓋；失敗保留暫存。
它不裝 OS 套件、不設定登入、不改 .bashrc、不啟動服務。啟動腳本會自行設定 PATH。

為了讓人工登入與 `ssh host '指令'` 都能直接找到 CLI，建議在 `~/.bashrc` **最前面**
（Ubuntu 的非互動式 return 之前）加入以下區塊；放在檔尾的話，非互動式 SSH 讀不到：

```bash
# >>> ai-team toolchain >>>
export JAVA_HOME="$HOME/.local/java"
case ":$PATH:" in *":$HOME/.local/node/bin:"*) ;; *) export PATH="$HOME/.local/node/bin:$JAVA_HOME/bin:$HOME/.local/maven/bin:$HOME/.local/bin:$PATH" ;; esac
# <<< ai-team toolchain <<<
```

## 3. CLI 與登入

目前實測版本是 Claude Code 2.1.332、Codex CLI 0.172.0（2026-11-26 由 2.1.317／0.166.0 升級：Codex 契約測試與新舊版結果相同，Claude 用到的旗標逐一實測可解析；2026-11-04 曾由 2.1.282／0.156.1 升級並重驗契約；Codex 0.166.0 起內層沙箱多要 `.aws` 掛載點，需搭配同日之後的 orchestrator）。先確認 registry 有該版本；若無，停止並重新驗證可用版本的契約，不靜默換 latest。

```bash
export MAKEFLAGS=-j1 JOBS=1
unset npm_config_jobs
npm install --global --prefix "$HOME/.local/node" @anthropic-ai/claude-code@2.1.332 @openai/codex@0.172.0
claude --version
codex --version
```

這仍不是完整 npm 相依鎖檔，正式可重建驗收須保存安裝紀錄與依賴完整性資料。
本人完成 Claude 訂閱登入；不設 ANTHROPIC_API_KEY、不用 --bare。
Codex headless 可用 `codex login --device-auth`，需帳號／workspace 允許；不支援時可採官方 SSH callback 轉發。
以 `codex login status` 檢查登入；不要輸出 auth.json。見 [官方認證文件](https://learn.chatgpt.com/docs/auth)。

Codex 有四個實測過的前置條件會讓 QA 整段跑不起來，換 CLI 版本時要重新確認
（細節與證據見 [codex-nested-sandbox.md](codex-nested-sandbox.md)、
[local-test-capabilities.md](local-test-capabilities.md)、
[codex-cli-argument-contract.md](codex-cli-argument-contract.md)）：

- **內層 bwrap 掛載點**：工作區缺 `.agents`／`.codex`（0.166.0 起還有 `.aws`）時，內層沙箱會在執行任何指令前
  以 `Can't mkdir …/.agents: Read-only file system` 失敗。程式已於派工前自動建立空目錄，
  不需手動處理；但若看到這個錯誤，代表跑的是舊版，不要改用放寬沙箱的方式繞過。
- **`codex sandbox` 與 `codex exec` 參數不對稱**：`-P/--permission-profile` 是
  `codex sandbox` 的必填參數，`codex exec` 完全不接受（結束碼 2）；exec 端要用
  `-c default_permissions="<profile>"`。程式已分成兩套參數並有零模型呼叫的契約測試，
  升級 CLI 後請跑 `AI_TEAM_CODEX_SANDBOX_SMOKE=true` 的那組測試再上線。
- **`codex exec resume` 選項位置**：permission profile、sandbox、schema、model 與
  reasoning 必須位於 `resume` 之後、session id 之前。舊寫法雖能啟動，卻會靜默退回
  `:read-only`，使 Maven 無法寫入 `/tmp` 與 `target`。fresh／resume 都必須跑契約測試；
  詳見 [Codex CLI 參數契約](codex-cli-argument-contract.md#2-codex-exec-resume-的選項必須放在子指令)。
- **本機測試網路只支援 Codex**：`localTestNetwork` 節點必須是 codex runtime、
  LIMITED 範圍、VERIFICATION 閘門且宣告 node 工具，否則配置載入就會被拒絕。
  把 QA 角色改成 claude-code 或 opencode 時必須一併關閉此能力，代價是需要本機 socket 的
  情境測試（例如 GreenMail SMTP）會再度受阻。

### 既有 CLI 的版本管理

Linux 服務帳號可用 `deploy/bootstrap/cli_update.py` 管理已安裝的 `claude`、`codex`、`opencode`（npm 全域前綴 `~/.local/node`）及 `agy`（一般檔案 `~/.local/bin/agy`）。先確認服務使用同一路徑。限受信任套件、獨立帳號及支援 `renameat2(RENAME_EXCHANGE)` 的同一檔案系統。切換須維持相同入口，套件內部不得有符號連結。首次安裝仍依各 CLI 安裝程序。

1. 指定已核准的完整穩定版號。例 `python3 -B deploy/bootstrap/cli_update.py prepare codex <版本>`。同版回報 unchanged，已驗證候選回報 cached，兩者均不下載或重裝。新 npm 版本以私有暫存前綴、空白 HOME 和既有 npm 下載快取安裝。只使用受信任的公開套件，安裝腳本仍以目前帳號執行。這不是離線或沙箱保證。
2. agy 新版用 `prepare agy <版本> --url <HTTPS執行檔網址> --sha512 <已核對的官方摘要>`。只接受原始執行檔，不能傳入壓縮包、帶憑證的網址或未查證的摘要。工具不做登入或登出。
3. 每個 CLI 分別上鎖並在 `~/.ai-team-cli/<cli>/history.jsonl` 記錄動作。staged 或 cached 的 slot 指向該目錄下的候選，current 代表現行內容摘要，digest 代表候選內容摘要。以隔離環境完成前述契約檢查，核對授權、各站狀態及登入狀態。版本號與摘要只供比對，不能代替契約驗收。
4. 先排空所有共用該 CLI 的作業並暫停派工，再執行 `python3 -B deploy/bootstrap/cli_update.py switch <cli> <版本> --current <現行摘要> --reviewed <已驗候選摘要> --drained`。`--drained` 是呼叫端確認已排空。工具另查可見的同帳號執行檔，無法涵蓋所有解譯器或不可見程序。工具只交換單一 CLI 的套件目錄或執行檔，保留原入口及登入目錄。交換後版本或摘要驗證失敗會嘗試交換回原版。斷電或程序中斷後須核對實際版本與摘要，不能只憑 switching 紀錄判定成功。
5. 重新驗證 CLI 契約與服務，再恢復派工。依 CLI 使用 `claude auth status`、`codex login status`、`opencode auth list` 或 `agy login --status`，只記錄狀態，不寫出帳號及憑證。提供者清單無法證明遠端認證有效。要回復時以舊版號重新 prepare，確認 cached 後依同一程序反向切換。slot 內容會隨切換改變，不能按目錄名稱推定版本。已驗證版本不自動淘汰，舊式更新目錄不自動匯入或清除。

### 3.1 opencode（選用的第三個 runtime，安裝前先讀完本節）

:::tip

**沒有任何角色指定 `opencode` 時，整段跳過。** 不裝不影響啟動，也不影響既有部署。

:::

```bash
npm install --global --prefix "$HOME/.local/node" opencode-ai@1.19.6
opencode --version
opencode providers        # 別名 auth；本人操作，不要輸出 auth.json
```

憑證與 session 寫在 `~/.local/share/opencode/`，設定與外掛在 `~/.config/opencode/`，
兩處都必須可寫，否則認證或 resume 會其中一項**靜默失效**（程式已在 `statePaths()` 宣告，
不需手動開權限）。

三件與 claude／codex 不同、會直接讓你踩到的事（實測依據見
[opencode-runtime-report.md](opencode-runtime-report.md)）：

- **計費模式不同**：claude／codex 走訂閱制、事件流沒有金額；opencode 接的是
  API key 供應商（例如 OpenRouter），每個 step 都有實際美元金額。它是唯一會回報
  `costEstimate` 的 runtime，也代表誤設一個貴模型的代價是直接的，不是「用掉一點額度」。
- **模型名格式是 `provider/model`**（例如 `openrouter/openai/gpt-oss-20b`），與另外兩家
  完全不通用。把角色改成 opencode 時 `AI_TEAM_MODEL_<角色>` 必須一併換掉，
  留著 `opus`／`sonnet` 會以 error 事件加結束碼 1 收場。
- **參數解析不會對不認識的旗標報錯**，而是印出整份說明並以結束碼 1 結束。程式已把
  prompt 一律放在 `--` 之後並另做用法錯誤判定；但升級 CLI 後旗標若有變動，
  失敗樣態會是「一份說明文字」而不是明確錯誤，請以 `opencode run --help` 重新核對契約。

:::warning[opencode 驗證狀態]

**目前的驗證狀態**：旗標、事件流及 Linux 狀態目錄位置已在 opencode 1.18.19 實測，1.19.5 重新核對旗標與事件流結構一致，1.19.6 只重新核對旗標；
2026-11-04 已有 **VM 沙箱下唯讀角色對話的真實 Slack 端對端紀錄**；這不代表寫入工作區的正式階段、
需求／測試計畫／審查等較大 schema 或提權釘選已驗證。這些用途完成驗證前，不要把正式流程角色切成 opencode。

:::

### 選用 PDF 轉換器

Slack PDF 附檔預設由 PDFBox 擷取文字。若要改善 Markdown 表格、標題與多欄順序，
可在 Linux orchestrator 主機安裝固定版本的 [pdf-inspector](https://github.com/firecrawl/pdf-inspector/releases/tag/v1.25.2)。
使用 Rust 1.88 以上與系統 linker 建置。Ubuntu 的 linker 與 C 執行期檔案來自 `build-essential`（gcc、libc6-dev），
沒有時 `cargo install` 會報 `linker cc not found`；不想在服務主機裝編譯器時，可在相同架構與 glibc 版本的另一台 Linux 建置後複製 `pdf2md` 執行檔。
另確認主機有 `/usr/bin/bwrap`、`/usr/bin/prlimit` 與 `/usr/bin/timeout`。
Ubuntu 若缺少 `bwrap`，安裝 `bubblewrap` 套件。執行服務的帳號須能建立 Bubblewrap 所需的使用者命名空間。

```bash
cargo install pdf-inspector --version 1.25.2 --locked --bin pdf2md --root "$HOME/.local/pdf-inspector-1.25.2"
```

在要啟用的各實例 `env.sh` 加入下列設定並重啟 orchestrator。

```bash
export AI_TEAM_SLACK_PDF2MD_PATH="$HOME/.local/pdf-inspector-1.25.2/bin/pdf2md"
```

以新上傳、含文字層和表格的 PDF 試跑，請 agent 依 `.pdf.md` 回報指定欄位，並和原檔比對。
如服務紀錄出現 `pdf2md …使用 PDFBox`，該檔案已走備援。未設定時維持 PDFBox，既有轉換快取不會重轉。

### 選用瀏覽器 E2E 函式庫

只有團隊配置啟用瀏覽器 E2E（見[瀏覽器 E2E 驗收](browser-e2e.md)）時需要。headless Chromium 需要的系統函式庫由管理者以 apt 安裝，
清單與實測證據寫在該文件；瀏覽器本身由實作階段下載進 `cachePaths` 的 `.cache/ms-playwright`，不需另外安裝。

### Antigravity CLI 選用

要為配置式唯讀角色選用 Antigravity，先從[官方安裝文件](https://antigravity.google/docs/cli/getting-started/)
取得 Linux 發行版，核對官方 manifest 的 SHA-512。設定 `ANTIGRAVITY_BIN`，並由服務帳號本人完成
`agy login --no-browser`，用 `agy login --status` 核對登入。`agy --version` 只驗證安裝。
用服務帳號預先建立專用索引目錄 `mkdir -p -m 700 ~/.gemini/config/projects`。

驗收可使用 `teams/antigravity-readonly.json`，並以測試實例的 `AI_TEAM_REPO` 指向含 `main` 的獨立 Git repo。
使用獨立測試服務目錄、主 Slack App、測試頻道與白名單。若要直接 @ 角色，另沿用 PM 角色 manifest 建立測試 App，
填 `SLACK_BOT_TOKEN_ANTIGRAVITY_TEST` 與 `SLACK_APP_TOKEN_ANTIGRAVITY_TEST` 並邀請進測試頻道。
完成靜態驗證與啟動後，在測試頻道 @ 主 App 或 @ 測試 PM 詢問唯讀問題，核對角色身分、模型呼叫及回覆。
沒有獨立的角色 App 時由主 App 代發，無法直接 @ 測試 PM。既有實例不得共用相同 App-Level Token。

## 4. 沙箱前置條件

```bash
systemctl --user show-environment >/dev/null
unshare -Ur true
```

各發行版的核心、安全政策或登入設定都可能限制必要能力；由管理員依實際錯誤查核，**不自動放寬整台 VM 的安全政策**。
Ubuntu 24.04 起 AppArmor 預設 `kernel.apparmor_restrict_unprivileged_userns=1`，`unshare -Ur` 會以
`write failed /proc/self/uid_map: Operation not permitted` 失敗；此時 systemd 會**靜默略過**檔案系統隔離。
舊 VM 曾以 `/etc/sysctl.d/` 設為 0 放寬，這會放寬整台機器的 userns 限制，須由管理員評估後自行決定。

:::warning

指令成功仍不能證明隔離有效：必須通過 orchestrator 的實際越界寫入自檢與工具鏈自檢。

:::

本工具尚未設定開機自動啟動；登出／重開機後要再次驗證 user manager 與服務狀態。

**必須開啟 linger**（由使用者本人或管理員執行）：

```bash
loginctl enable-linger "$USER"
loginctl show-user "$USER" -p Linger   # 應為 Linger=yes
```

沒開時，user manager 只在有登入 session 時存在。最後一個 session 結束後，systemd 會停掉 `user@<uid>.service`，
服務 JVM 和所有 `systemd-run --user` 沙箱 unit 都會被 SIGTERM／SIGKILL，資料庫連線池先關閉，
進行中的任務因此停在 `STAGE_RUNNING`。新 VM 在 2026-10-07 實際發生過，見 §10。

## 5. 安裝應用與目標 repo

```bash
bash ~/ai-team-source/deploy/bootstrap/check-source.sh
bash ~/ai-team-source/deploy/bootstrap/install-app.sh ~/ai-team-source ~/ai-team
git clone --no-single-branch <目標專案 repo URL> ~/ai-team/<repo 目錄>
git -C ~/ai-team/<repo 目錄> rev-parse --is-shallow-repository
git -C ~/ai-team/<repo 目錄> rev-parse origin/<基準分支>
```

安裝器在獨立暫存目錄建置並跑完整測試，失敗不安裝；成功不啟動、不覆蓋已有目的地。
`check-source.sh` 會執行來源 `teams/` 內的 Python 測試。新安裝與完整升級複製來源 `teams/` 時，會排除
`skills/service-build/scripts/` 下的 `test_*.py` 與 `service_fixture.py`，以及 `scripts/test_verify_gradle_jars.py`、`scripts/test_sync_project_skill.py` 和 Python 位元組碼快取。部署保留 `scripts/sync_project_skill.py` 供啟用鏡像的技能維護任務使用。
實例 overlay 另行合併。既有服務目錄內的舊檔依升級規則保留。
`install-app.sh` 用下述[維運工作目錄](#維運工作目錄)建置。成功後比對安裝的 JAR 與 `build.log`，將 `full-build.log`、`jar.sha256` 和校驗清單留在工作紀錄的 `evidence/`，才回收該次暫存區。失敗時查看輸出的 JOB 路徑與 `work/full-build.log`。安裝和升級使用相同的[隔離建置程序](#升級既有-orchestrator)。
這些目錄目前沒有自動保留期限，不應把安裝成功解讀為暫存資料已清除。
repo 不可 shallow；基準分支在 env.sh 指定。演練記錄基準 SHA。
新 VM 自行下載 Maven 相依並執行 repo verify，記錄冷快取耗時，不複製舊 ~/.m2。

### 5.1 同一台 VM 再加一個專案（第二個服務實例）

取得原始碼後，可先[預覽角色模型建議](configurable-team.md#建立團隊前推薦模型)，再準備 overlay。
若已有專案工作目錄，也可在安裝時使用 `install-app.sh <來源> <新目錄> <overlay 或空字串> <專案目錄> node-web.json`。
第五個參數限英數、底線或連字號加上 `.json`，優先讀取 overlay 同名檔，其次讀內附團隊。
這會在建置前列印預設目錄的三種排序，沿用原配置繼續安裝。省略末兩項維持原流程。

每個專案各跑一個服務（背景與限制見 [同一台 VM 多個服務實例](configurable-team.md#同一台-vm-多個服務實例)）。
以新目錄重複 §5～§7，例如：

```bash
bash ~/ai-team-source/deploy/bootstrap/install-app.sh ~/ai-team-source ~/ai-team-web
git clone --no-single-branch <新專案 repo> ~/ai-team-web/<repo 目錄>
```

- `~/ai-team-web/env.sh` 的 `AI_TEAM_HOME` 改指向新目錄（範本預設 `$HOME/ai-team`），`AI_TEAM_REPO` 指向新 clone。
- `team.env` 設該專案的 `AI_TEAM_DEFINITION` 與 **`AI_TEAM_INSTANCE`**；原本的實例也要設（例如 `projecta`），名稱不可重複。
- 專案自己的團隊配置放在實例的 `team-overlay/`（結構同 `teams/`，不放進公開 repo）；安裝時可用第三個參數帶入：
  `install-app.sh <來源> <新目錄> <overlay 目錄>`，`AI_TEAM_DEFINITION` 指向 `teams/<專案>.json`。見[內附範例與實例 overlay](configurable-team.md#內附範例與實例-overlay)。
- 另建一組 Slack App 與一個頻道；**不可與其他實例共用 App token**。
- 啟停與查詢都用該目錄下的腳本（`bash ~/ai-team-web/service.sh status`）。
- 第一次啟動後，頻道會出現「🔎 基準驗證」：系統在基準分支最新 commit 跑一次配置的驗證指令（2026-10-18 起，見 [基準驗證](baseline-verification.md)）。
  未通過代表配置或環境讓這些指令根本過不了，先修好再開任務；修好後在頻道送 `@主機器人 基準驗證` 重新確認。

### 5.2 Gradle 專案的額外前置

團隊配置以 `gradle` 為工具（見 [配置經驗](configurable-team.md#配置經驗gradle前端與多-runtime-專案)）時，另外安裝與 repo
gradlew 同版的官方 Gradle，並以官方 SHA256 核對（2026-10-03 新 VM 實測 8.14.5）：

```bash
curl -fsSLO https://services.gradle.org/distributions/gradle-8.14.5-bin.zip
curl -fsSL https://services.gradle.org/distributions/gradle-8.14.5-bin.zip.sha256 | sed 's/$/  gradle-8.14.5-bin.zip/' | sha256sum -c -
mkdir g && (cd g && jar xf ../gradle-8.14.5-bin.zip) && mv g/gradle-8.14.5 ~/.local/gradle && chmod +x ~/.local/gradle/bin/gradle
ln -s ~/.local/gradle/bin/gradle ~/.local/bin/gradle
```

Ubuntu 預設沒有 `unzip`，所以用 JDK 的 `jar xf` 解壓。該實例的 env.sh 設
`GRADLE_USER_HOME=$HOME/.cache/gradle`，並在沙箱外先以可連網方式預熱一次（編譯與配置列出的測試），
之後驗收的 `--offline` 才找得到相依。換 Gradle 版本時，要跟著 repo 的 `gradle-wrapper.properties` 一起更新並重新核對 checksum。

若 Gradle 設定指定了 Java toolchain，請一併安裝該版本的 JDK，並確認 Gradle 在驗證環境能偵測到它。
例如，使用 Java 21 執行協調器時，指定 Java 17 的範例專案仍需另裝 JDK 17。這不需要變更協調器的 `JAVA_HOME`。

## 6. Slack／設定

主 App 使用 `deploy/slack-app-manifest.yaml`，五角色使用 `deploy/agent-manifests/`；
配置式角色可選用 [自動註冊工具](slack-agent-apps.md#選用自動註冊工具) 取得 Bot Token 並寫入設定。建立／安裝／加入頻道見 [slack-agent-apps.md](slack-agent-apps.md)。QA 兩階段共用 QA 身分。
演練應使用獨立主 App 與測試頻道，避免與正式服務競爭 Socket Mode 事件。

編輯 `~/ai-team/env.sh`（600），填 app token、主 bot、五角色 token、白名單、測試頻道。
目前 `preflight.sh` 將 `AI_TEAM_CHANNEL_ID` 視為必填；即使 runtime 本身支援不限頻道，
安裝流程仍不可留空，請填獨立測試頻道 ID。
確認 AI_TEAM_HOME／REPO／LOGS／WORKSPACES、CLI 路徑與模型設定；修改後必須重啟才生效。

另有一個**選填**的 `~/ai-team/team.env`（同樣 600）：`start.sh` 與 `preflight.sh` 會在
讀完 `env.sh` 之後再讀它，兩邊都設同一個變數時以 `team.env` 為準，`backup.sh` 也會備份它。
它的用途是把「切換團隊配置」（`AI_TEAM_DEFINITION`）與含憑證的 `env.sh` 分開；
不需要 profile 的部署可以完全不建立這個檔案，直接在 `env.sh` 設定即可。

`AI_TEAM_REPORT_DETAIL` 控制 Slack 階段回報及停止說明的詳細程度，預設 `brief`。
階段回報顯示結果、主要阻礙與下一步。要真人選擇時，顯示問題、各選項的主要影響與建議。
完整報告保存在 `stage_result`，Slack 的「檢視完整報告」僅顯示摘要。full 模式也受[外送限制](slack-progress.md)。

`AI_TEAM_PROGRESS_INTERVAL_SECONDS` 控制 Slack 階段進度卡的更新間隔，
預設 300 秒、最小 30 秒。那張卡只說明目前工作與耗時，
刻意不宣稱工具活動或完成百分比，不能當成驗收通過的證據。

:::warning

數值型設定（`AI_TEAM_MAX_CONCURRENCY`、`*_TIMEOUT_SECONDS`、上面這一項）
**不能設成空字串**——空字串仍算「有設定」，會在啟動轉型時失敗、服務起不來。

:::

不想改就整行註解掉採用預設值，要改就填實際數字。字串型設定（如 `AI_TEAM_BASE_BRANCH`）
留空才是合法的「未設定」。

主 App 保留 Socket Mode。配置式角色可改用[HTTP 自動註冊](slack-agent-apps.md#選用自動註冊工具)，以 `SLACK_HTTP_<後綴>` 取代角色的 App-Level Token，需先部署接收端和公開 HTTPS 代理。下表適用預設 Socket Mode。

| token | 格式 | 變數 | 沒有它會怎樣 |
|---|---|---|---|
| Bot Token | `xoxb-` | `SLACK_BOT_TOKEN_<角色>` | 留空由主 App 代發，無法直接 @ |
| App-Level Token | `xapp-` | `SLACK_APP_TOKEN_<角色>` | 直接 @ 該角色不會有反應（其餘功能不受影響） |

App-Level Token 的 scope 必須是 `connections:write`，且該 App 要開啟 Socket Mode、
訂閱 `app_mention`、具備 `app_mentions:read`。設定步驟與疑難排解見
[建立 Slack App](slack-agent-apps.md)。

`CLAUDE_BIN` 在 Java 啟動檢查中固定必填且須可執行。
`CODEX_BIN` 指向 codex 執行檔；Java 啟動檢查只在有角色的 runtime 設為 codex 時要求它
（legacy Reviewer 預設就是），設定值打錯會直接失敗，不會安靜退回 claude-code。
但 bootstrap 的 `preflight.sh` 固定要求 `CLAUDE_BIN` 與 `CODEX_BIN` 都可執行，不能因團隊只用一種 runtime 就省略。
`OPENCODE_BIN` 同理，只有在有角色設為 `opencode` 時才會被要求，範本裡是註解掉的；
`AI_TEAM_RUNTIME_<角色>` 可填 `claude-code`（預設）、`codex` 或 `opencode`，
留空退回 claude-code。preflight 只在 `OPENCODE_BIN` 有值時檢查它可執行。
Reviewer 預設 codex、AI_TEAM_CODE_REVIEW=on。不要關掉審查來取得綠燈。
前期演練 GitHub token 留空；推送另以測試 repo 與明確人工核准驗證。

### 6.1 真人核准閘門（必讀，否則全管線驗收會停住）

團隊配置設 `"requirePlanApproval": true`（例如內附的 `teams/node-web.json`）時，
QA 驗收**不會自動派工**：系統會先把完整測試計畫貼進討論串，等需求／驗收負責人
（`acceptanceOwner`，也就是開任務的人）核准之後才執行。照舊流程等它自己跑會一直等不到。

在任務原討論串 @主機器人（不是只 tag 角色），指令都是「補充 #編號 …」的形式：

| 情境 | 指令 |
|---|---|
| 想先看計畫 | `補充 #<ID> 檢視測試計畫` |
| 查看階段摘要 | `補充 #<ID> 檢視完整報告 [節點]`（省略節點＝目前節點） |
| 核准計畫並派工 | `補充 #<ID> 核准測試計畫 <計畫節點> <plan_revision>` |
| 一般續跑／回答 PM 提問 | `補充 #<ID> <你的答案>` |

`plan_revision` 由系統在呈現計畫時給出，照抄即可；版本對不上會被拒絕，這是刻意的。
核准也可以用計畫卡上的按鈕，效果與文字指令相同。

專案配置要改在實例的 `team-overlay/`，再複製到 `teams/` 並重啟；只改 `teams/` 會讓下次部署因內容不一致而擋停。

:::warning

改了團隊配置之後，**既有任務不會自動套用**——它跑的是自己的配置快照。

:::

要讓進行中的任務改用新配置，得由同一位負責人在原討論串走一次遷移：

| 步驟 | 指令 |
|---|---|
| 1. 查看變更數量，至受限環境核對差異（不套用） | `補充 #<ID> 檢視配置更新` |
| 2. 套用（token 由上一步給） | `補充 #<ID> 核准配置更新 <token>` |
| 3. 授權一次驗收（若次數已用盡） | `補充 #<ID> 核准恢復驗收 <驗收節點> <配置版本>` |
| 4. 重新核准計畫 | `補充 #<ID> 核准測試計畫 <計畫節點> <plan_revision>` |

若配置恢復已經用過，之後由管理者在原工作區人工修好並建立新 commit，可由原驗收負責人
授權該 commit 一次重驗：

`補充 #<ID> 核准人工修復重驗 <驗收節點> <完整 commit SHA>`

系統會核對工作區存在且乾淨、SHA 等於目前 HEAD、與前次驗收 commit 不同、前置契約仍有效，
並要求重新核准測試計畫。授權不會清空節點或流程歷史計數；同一配置、節點與 commit 不可重用。

若停止原因是獨立受阻事件額度已用完，系統會在最新停止訊息提供綁定目前配置、受阻證據與
HEAD 的授權碼。原驗收負責人確認仍是既定範圍內可修復問題後，可輸入：

`補充 #<ID> 核准延長自動交接 <授權碼>`

每次只增加 2 個事件，最多額外 6 個；相同授權碼不能重放，不會清空 `visits`、`transitions`
或既有事件，也不會略過需求、測試計畫或 PR 核准。舊快照的逐節點交接 key 會先依相同證據
合併為獨立事件；無法辨識的舊格式維持原本較高計數。

三件事先講清楚，免得驗收時誤判成故障：

- 遷移**只接受執行能力設定**（`requiredTools`／`cachePaths`／建置與測試說明／`operations`／
  各角色 `tools`／節點 `writablePaths`、`localTestNetwork`、`timeoutSeconds`、`systemOperations`／`project.autonomy`）與**同一 runtime 內的角色模型**。
  換模型後下一步一律開新對話，不以新模型接續舊 session。改 runtime、路由、角色、
  基準分支或核准政策一律拒絕，訊息是「請另建任務」——這是設計，不是 bug。
- 套用遷移會清掉舊的計畫核准與一次性恢復授權，所以第 4 步不能省。
- 「核准恢復驗收」對**同一個配置版本只能用一次**，而且不重設歷史次數。
  節點重跑上限是 3、流程總轉換上限 24，達上限時系統會停下並附上一次的原始阻礙，
  再送續跑也不會解除——要先修好真正的阻礙。
- 「核准人工修復重驗」只解除節點次數上限一次，不解除流程總上限，也不接受未提交修改、
  舊 commit 或已使用過的 commit。CLI 若在呼叫模型前拒絕參數，系統才會原樣還原該次授權。

:::warning

PR 發布是**另一道獨立核准**，任何計畫核准都不代表核准發布。

:::

## 7. 前置檢查、啟停、查詢

```bash
bash ~/ai-team/preflight.sh
bash ~/ai-team/service.sh start
bash ~/ai-team/service.sh status
bash ~/ai-team/audit.sh list
bash ~/ai-team/audit.sh cost
# 無執行中任務時才可停止
bash ~/ai-team/service.sh stop
```

額度用盡時任務會轉成 `WAITING_QUOTA` 並保存節點、session 與工作區，
由系統依供應商回報的重置時間或退避排程自動續跑；此時**不需要**人工介入。
Slack 會分開呈現兩個時間，不要混為一談：

- **供應商指定解禁**：Claude 的措辭是 `resets 6:30pm (UTC)`；Codex 的是 `try again at Sep 15th, 2026 1:09 PM`
  或同一天的 `try again at 1:09 PM`（訊息不標時區，但系統以 `TZ=UTC` 啟動 Codex，所以是 UTC）。
  兩者都換算成台北時間的口語格式（例如「明天（週一）01:20（台北時間，約 3 小時 50 分後）」）並附原文。
- **下次自動嘗試**：系統自己排的時間，同樣以台北時間口語格式呈現。這只是嘗試，不是解禁保證。

排程規則：解析得出供應商時間就採用該時刻加兩分鐘（遠在 24 小時後也只在那之後試一次，中間不反覆重試）；
解析不出才退回 30 分鐘起、最多 6 小時的退避。細節見 [額度續跑](quota-continuation.md)。

`AI_TEAM_RESUME_APPROVED_TASK=<任務編號>` 是啟動時的**一次性**變數，
用於讓管理者明確指定「恢復某個已有有效核准的任務」，它不會代建核准收據、
也不會掃描所有已核准任務。只在該次啟動生效，**不要**寫進 `env.sh`。

:::info

preflight 本機通過不代表登入或 Slack 成功。核對本次啟動 log、自檢與屬於該 JVM 的 ESTAB:443。

:::

選用：唯讀監控頁預設關閉。要開時在 `env.sh` 加 `AI_TEAM_MONITOR_ENABLED=true` 後重啟，
只綁 127.0.0.1，經 SSH tunnel 開 `/monitor/`；不需要在 VM 安裝 node（建置產物已在 JAR 內）。見[唯讀監控頁](monitor-dashboard.md)。

服務管理拒絕已知的執行中／排隊任務，但不是完整的競態免疫 drain 協定；維護時先停止提交新需求。

## 8. 分層驗收（不能略過失敗）

| 層級 | 必須保存的證據 |
|---|---|
| 基礎 | 新 OS／空快取證據、安裝媒體／工具鏈 checksum、版本與下載 log |
| 應用 | check-source、完整 Maven 測試與 jar SHA256 |
| Runtime | Claude／Codex 結構化輸出、resume、外部沙箱實測；CLI 版本一致。<br>用到 opencode 時另加：預定用途的沙箱實跑、狀態目錄可寫與提權釘選生效；目前只有唯讀角色對話具真實 Slack 端對端證據，正式寫入階段與提權釘選仍待驗證 |
| Slack | 詢問任務正常結束；白名單／去重；五角色正確身分 |
| 完整管線 | PM→可選 Architecture→QA 規劃→**真人核准測試計畫**→Backend→QA 驗收→Reviewer→人工閘門 |
| 核准閘門 | 計畫核准收據綁定 baseline／plan_revision／配置版本／核准人；未核准不得派工 QA |
| 負面案例 | 漏測／無法核實／工具失敗必須向上回報且不能發布；用量暫停續跑 |
| 發布 | 只在隔離測試 repo、人工核准後測試推分支與開 PR |
| 還原 | 停機備份→新目錄還原→DB integrity_check；登入／session 另驗證 |

Reviewer 的 bwrap/.agents 問題已於 2026-09-09 修正（派工前自動建立掛載點，
含兩項實機雙層沙箱測試）；若在新機重現，代表跑的是舊版或掛載條件不同，
必須記錄為阻擋並查明原因，不能宣稱全管線成功，也不可改用放寬沙箱的方式繞過。
不用刻意耗光訂閱驗證 quota；先用模擬錯誤測試狀態機，標明未做真實耗盡測試。

## 9. 備份／還原與憑證

### 共用依賴與工具庫

在 Linux 維運帳號下，同一授權範圍可共用一份已審查的工具目錄或離線依賴。每個版本以清單 SHA-256 識別，清單包含相對路徑、權限、空目錄及檔案內容摘要。內容區塊沿用 `artifacts.py`。同一套 Chromium、Node.js 或 JAR 在多份清單中只需存一次。每個使用者取得獨立的一般檔案，改寫副本不影響其他工作。

1. 準備已確認來源的靜止目錄，例如釘選的 runner、Maven 或 Gradle 離線依賴、npm 發行包。只收可重新分發的必要檔案，排除專案私有資料、登入、日誌、鎖及程序狀態。工具會拒絕符號連結、硬連結、特殊檔及部分敏感檔名，不能代替逐項審查。不要輸入整個 HOME、執行中的快取或未審查的任務輸出。
2. 用 `inspect` 列出 pin 及 runner 摘要。從核准版本與獨立來源核對後才使用 pin。若為 support-runners，還須核對 runner 與團隊配置的 runnerSha256。兩種摘要用途不同，原有執行授權及沙箱驗證仍然適用。
3. 管理者將目錄存入私有庫，為指定工作建立獨立副本。需要支援 Linux renameat2 的檔案系統，目的父目錄須已存在，不能覆蓋既有目錄。

```bash
pool="$HOME/.ai-team-deps"
python3 -B deploy/bootstrap/dependency_pool.py inspect "$reviewed"
# pin 由已核准的清單提供
python3 -B deploy/bootstrap/dependency_pool.py put "$pool" "$pin" "$reviewed"
python3 -B deploy/bootstrap/dependency_pool.py seed "$pool" "$pin" "$new_directory"
```

短期工作可用 `python3 -B deploy/bootstrap/workdir.py --seed "$pool" "$pin" verify -- bash ./verify.sh`，副本位於 `$AI_TEAM_SCRATCH/dependencies`。只有核對完成才啟動命令，成功後依工作目錄契約回收。維運腳本本身須受信任。執行專案程式時只向既有沙箱掛載獲准的副本，工具唯讀，需寫入的快取各自隔離。共用庫不可掛載給 agent，不跨授權範圍共用，不自動讀取或修改各站 verification-cache、cachePaths 或 runner 目錄。

清單與區塊須一起備份，不能按檔齡移除。匯入不會刪除來源，清理歷史副本前須確認沒有引用，並演練還原與離線驗證。

### 維運工作目錄

Linux 上的受信任、同步建置或驗證腳本可執行 `python3 -B deploy/bootstrap/workdir.py verify -- bash ./verify.sh`。
用途名稱限 1 到 64 個英數、底線或連字號。每次建立私有的 `~/.ai-team-jobs/<用途>-<隨機值>/`。
腳本仍從原本的目錄執行，須把可丟棄的副本放在 `$AI_TEAM_SCRATCH`（work），把需留存的收據放在 `$AI_TEAM_EVIDENCE`（evidence）。
先獨立確認要保留的交付物已存到工作區外，再於 evidence 內執行例如 `sha256sum report.txt > SHA256SUMS`。
清單只接受直接子檔，檔名以英數起頭，另允許點、底線與連字號。驗證摘要只能確認檔案內容相符，業務驗收由呼叫腳本負責。

工具只回收自己建立的 work。工作成功、清單和非空一般檔案相符、目錄身分未變、無巢狀掛載且工作 session 無殘留程序時才開始回收。
`events.jsonl` 記錄時間、用途、session、退出失敗（RETAINED）、驗證完成（VERIFIED）及回收完成（RECLAIMED）。`free_bytes_delta` 為回收前後檔案系統可用位元組的差值，其他程序寫入也會影響數值。
缺證、檢查異常或回收中斷時查 INCOMPLETE 或最後事件，先核對現場，不能推定完整刪除或完整保留。
不得將服務、唯一證據或持久資料放進 work，也不能讓其他工作引用它、啟動脫離 session 的程序或交給不受信任的腳本。單獨使用 workdir 不會定期掃描。

### 選用的磁碟監控與排程回收

Linux 使用者層 systemd 可每小時檢查受管工作所在的檔案系統（延遲最多五分鐘，離線錯過會補觸發）。與 df 相同，以已用量除以已用加一般帳號可用量並向上取整。預設 80% 警告、90% 嚴重，`--warn 1..90` 可調整警告值。容量警示及阻擋事件寫入本機 syslog，不發外部訊息。每次套用將用量、前後可用量、與上次的差及各狀態筆數寫入 `~/.ai-team-jobs/capacity.json`，保留最近 720 筆。其他程式也會影響差值。

從來源根目錄以維運帳號初次安裝（需有可用的 user manager 與使用者命名空間，登出後持續執行需已啟用 linger）：

```bash
d="$HOME/.local/share/ai-team-maintenance/disk-guard"
install -d -m 700 "$HOME/.ai-team-jobs" "$d" "$HOME/.config/systemd/user"
install -m 600 deploy/bootstrap/{workdir,disk_guard,artifacts,dependency_pool}.py "$d/"
install -m 600 deploy/bootstrap/ai-team-disk-guard.{service,timer} "$HOME/.config/systemd/user/"
python3 -B "$d/disk_guard.py"  # 預覽
systemctl --user daemon-reload
systemctl --user start ai-team-disk-guard.service
systemctl --user enable --now ai-team-disk-guard.timer
systemctl --user list-timers ai-team-disk-guard.timer
journalctl --user -u ai-team-disk-guard.service -n 10
```

工作預設立即回收。若需延後，在用途前加 `--defer-cleanup`。排程以 `--apply` 執行，每輪最多回收十筆最後狀態為新版 VERIFIED 的 work，平時等 24 小時，達警告值等 1 小時。先核對鎖、目錄身分、收據、時間、擁有者、掛載及 session，拒絕連結與特殊檔。另檢查可見程序及逐檔嘗試核心獨占租約，檔案已開啟或不支援租約即保留。程序可見性受權限限制，租約僅在檢查時取得，工作交還後禁止再次引用。記錄 RECLAIMING 後才動手，完成寫 RECLAIMED。遇到中斷、失敗、舊格式或證據不足均保留待查，不重試部分刪除。

排程不清服務、資料庫、備份、證據、CLI、共用庫或獨立專案快取。其他路徑增長只會反映在整體容量。請沿用前述去重工具和受管工作入口。停用後續排程用 `systemctl --user disable --now ai-team-disk-guard.timer`，讓已開始的服務自然結束。

### 既有升級備份

既有升級腳本由呼叫者提供隔離來源目錄，未統一管理來源包、建置目錄與維護腳本的存放位置及生命週期。
`deploy-orchestrator.sh` 與 `deploy-jar-safe.sh` 會在實例目錄建立 `orchestrator-backup.*`；2026-11-06 起部署成功後只保留最近
`AI_TEAM_BACKUP_KEEP`（預設 5，含本次）份，本次備份（回復點）一律保留，部署失敗不輪替，`0` 關閉輪替。
交接紀錄若引用舊備份路徑，部署前先把需要的備份移出 `orchestrator-backup.*` 命名或調高份數。
直接呼叫建置或升級腳本時，既有隔離來源、備份和部署收據仍由呼叫者管理，部署成功不會觸發工作目錄回收。

:::danger

清理前須確認服務、執行中作業、待回復版本及交接紀錄的路徑引用；不得只按目錄名稱或修改日期刪除。

:::

服務工作區、部署收據、資料庫、實例配置、憑證與工具快取不能與可重建的維運暫存套用同一套刪除條件。

停機後 `bash ~/ai-team/backup.sh ~/ai-team-backup-日期`；還原到不存在的新目錄：
`bash ~/ai-team/restore.sh ~/ai-team-backup-日期 ~/ai-team-restored`。
腳本保存 jar、外部契約、工作區、logs 與一致性 SQLite，含 checksum；不自動啟動。
備份可能有私有程式碼／需求／log，權限 700 仍非加密，需另外受保護儲存。
env.sh、CLI 憑證／sessions、基準 repo、工具鏈不包含於此備份；完整災難復原須另外加密保管與驗證。
沒有 CLI session 不能保證原對話續跑；不可把「應用備份」寫成完整 VM 還原保證。

## 10. 疑難排解（舊 VM 實際踩過的坑）

Slack 相關問題見 [建立 Slack App](slack-agent-apps.md#疑難排解)。

| 症狀 | 原因與處理 |
|---|---|
| SSH 公鑰被拒（`Permission denied (publickey,…)`），客戶端確實有送出金鑰 | 從 Windows PowerShell 管線寫入 `authorized_keys` 時多了 CRLF。`cat -A ~/.ssh/authorized_keys` 結尾是 `^M$` 就是中了，以 `sed -i 's/\r$//'` 清掉；另確認 `chmod 755 ~ && chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys` |
| VM 從網路上消失，但 VirtualBox 顯示 running | 多半是編譯開滿核心導致 soft lockup。用 `VBoxManage controlvm "<VM>" screenshotpng vm.png` 截主控台畫面確認。預防：§3 的 `MAKEFLAGS=-j1 JOBS=1`，必要時加 `nice -n 19` |
| `Native package "@anthropic-ai/claude-code-linux-x64" not found` | 真正的執行檔是 optional dependency，npm 先前失敗就會漏裝。修好 npm（例如 `unset npm_config_jobs`）後重裝即可；安裝中看到其他平台的空目錄是正常的 |
| `ssh host 'claude --version'` 找不到指令 | Ubuntu 的 `~/.bashrc` 開頭對非互動式 shell 會直接 return。自動化一律自行 `export PATH` 或用絕對路徑；bootstrap 的啟動腳本已自行設定 PATH |
| 下載極慢、IP 每次重開機都變 | VirtualBox 橋接到 Wi-Fi 網卡。改用 NAT + 埠轉發（§1 的 `127.0.0.1:2223`）；VM 執行中新增轉發用 `controlvm … natpf1`，`modifyvm` 需要獨占鎖，常出現 `already locked for a session` |
| `Cannot access central in offline mode` | `mvn dependency:go-offline` 只是盡力預熱，不保證抓齊傳遞相依；實際建置不要加 `-o` |
| 兩個實例同時停掉、log 最後是 `HikariPool-1 - Shutdown completed`，任務卡在 `STAGE_RUNNING` | `Linger=no`，最後一個登入 session 結束後 systemd 停掉了 user manager（journal 有 `user@1000.service: State 'stop-sigterm' timed out. Killing.`）。2026-10-07 新 VM 先凍結約 7.5 分鐘（kernel `rcu_preempt kthread starved`），之後 session 被移除就發生了。處理：開啟 linger（§4），再以 `service.sh start` 啟動。啟動時先依有效長作業或持久診斷檢查點受控恢復；沒有可核對檢查點的中斷任務才改成 `AWAIT_HUMAN`，由負責人在 Slack 決定下一步，不能把重啟當成重新部署 |
| 遠端重啟後服務不見了 | 在單一 SSH 指令裡「停舊的再起新的」，中途斷線就只剩停止。分兩步各自確認，或用 `service.sh` 並在啟動後檢查 `status` |

## 文件優先序

本入口與 rebuild-verification 為現況；功能契約見 QA／quota／failure／review 專章。
跨發行版能力與支援狀態以 linux-support 為準，ARM64 與非 systemd 配置目前不放行。

:::warning

舊版安裝手冊已移除（需要時查 git 歷史），不要混搭舊指令。

:::

## 服務執行工具（2026-10-21）

安裝程式也放置 `teams/skills/service-build/scripts/client.py`。啟用服務建置路線的團隊，自動 SIT 建置依[服務建置](/docs/service-delivery)與[SSH直連部署](/docs/direct-ssh-deployment)，由Agent VM的固定執行器經已登錄SSH公鑰直接連到目標VM；日常部署不需Windows broker。一般Linux orchestrator安裝不會自行取得其他VM的登入權限，主機初次設定依上述文件完成。


## 升級既有 Orchestrator

在 Linux **全新的隔離來源根目錄**執行以下指令。每個不同候選來源各建置一次，只有相同來源、相同 JAR 及其完整驗證紀錄才可共用。每個實例仍須分別核對 overlay、任務、工作區與啟動狀態。

```bash
bash deploy/bootstrap/check-source.sh
bash deploy/bootstrap/build-orchestrator.sh orchestrator
```

建置腳本拒絕已有 `target` 或 `full-build.log` 的目錄。它執行完整 `mvn -B package`，將輸出保留在 `orchestrator/full-build.log`，以 `BUILD` 記錄測試暫存方式、總秒數及退出碼。僅在已備齊相依時可加第二參數 `--offline`。若 `/dev/shm` 為 tmpfs、至少剩 256 MiB 且可在私有目錄執行原生程式，測試 JVM 使用該目錄，腳本結束時清理。預檢不符使用 JVM 預設暫存位置。實際測試失敗會保留退出碼，不重跑或跳過測試。

開發期間可用 `mvn -Dtest=類別名稱 test` 先驗受影響的情境。流程測試從相同的空白 SQLite 結構逐例複製，工作區測試共用初始 Git 提交，各例仍使用自己的資料庫、遠端儲存庫及工作樹。局部測試紀錄不得用於發布。

**只保留隔離建置產物時的去重選項**

一般建置仍輸出完整 JAR。已確定不會立即部署或由其他工作直接讀取的建置，可在來源根目錄改用下列指令。若需離線，將 `--offline` 放在 `--archive-only` 前。

```bash
store="$HOME/.ai-team-artifacts"
bash deploy/bootstrap/build-orchestrator.sh orchestrator --archive-only "$store"
```

只使用受信任的隔離來源與本機私有封存庫，指定建置目錄及暫存區外的絕對路徑。每個存取範圍各自建庫，不跨帳號共用。成功時 `artifacts.py` 保留原始位元組，依 ZIP 內大型項目的位置切分，相同 SHA-256 的區塊只存一份。工具重新讀取區塊並核對整檔摘要，建置腳本再核對原檔與 `orchestrator/artifact.sha256` 後才移除本次主 JAR。其餘建置產物及 `full-build.log` 留在原處。包裝或封存失敗時查實際退出碼，不可只看 Maven 紀錄。使用工作目錄工具時，回收暫存前須另保存收據、建置日誌與對應的來源版本。

還原到原隔離來源時，先確認收據對應的來源、版本與用途。還原目的目錄須存在，目的檔須不存在。

```bash
key=$(cut -d' ' -f1 orchestrator/artifact.sha256)
python3 -B deploy/bootstrap/artifacts.py "$store" verify "$key"
python3 -B deploy/bootstrap/artifacts.py "$store" restore "$key" orchestrator/target/ai-team-orchestrator-0.1.0.jar
(cd orchestrator && sha256sum -c artifact.sha256)
```

其他已完成的建置可用 `python3 -B deploy/bootstrap/artifacts.py "$store" put <檔案>`，輸出整檔摘要並保留來源。保管原路徑、版本、屬性和摘要，還原只重建內容。封存不授權清除歷史資料。共用區塊受損可能影響多個版本，須連同清單另行備份，不可按檔齡移除單一區塊。正式服務及各站部署回復點仍使用獨立檔案，不依賴封存庫。

使用`deploy/deploy-orchestrator.sh <隔離來源根目錄>`，以AI_TEAM_HOME指定既有實例。候選JAR、src/main及teams必須來自隔離建置；orchestrator/full-build.log須是該候選來源的完整成功驗證紀錄。不得在執行中target做clean/build，也不打包env.sh或CLI登入檔。部署的teams是來源teams疊上實例team-overlay的合併結果（`deploy/bootstrap/stage-teams.sh`），停服務前以候選JAR逐一驗證。啟用配置含 `scriptSha256` 時，還須能從 `AI_TEAM_REPO` 的 `origin` 取得配置所指定的基準分支，並核對各腳本內容，詳見[共用配置檢查](configurable-team.md#內附範例與實例-overlay)。啟用中的配置不在來源也不在overlay、或線上teams的overlay檔被直接修改時中止，不動線上服務。既有任務仍保留原快照。部署後的工作區比對容許新版啟動清理刪除已結束任務的工作區（`deploy/bootstrap/workspace-check.sh`），其他工作區必須完全不變，否則自動回復。

**已知限制**　`deploy-orchestrator.sh` 不會自動把實例的 `AI_TEAM_SYSTEM_AGENTS`、`AI_TEAM_SYSTEM_PROFILE` 帶入團隊預檢。`stage-teams.sh` 會讓所有配置共用呼叫端的環境。若啟用中的團隊靠環境變數開啟系統角色，預檢可能因缺少派工或證據規劃而失敗。全域設為 `true` 又會讓缺少 `systemAgents` 的 v2 範例驗證失敗。遇到這種組合時，在隔離部署副本中只對啟用中配置的 `--validate-team` 子程序帶入該實例的角色開關與選模方案，其餘配置沿用各自預設。保留差異紀錄並重新執行完整預檢，不可略過範例或更動正式配置來通關。

升級前確認無執行中或排隊任務，備份JAR、teams（含本次合併結果teams.deployed）與SQLite，核對全部任務工作區；切換後檢查Spring、沙箱、角色 Socket Mode 或 HTTP及資料一致性，失敗由腳本回復程式與資產。task/flow_run/task_checkpoint/direct_request/stage_result/quota_retry六表以唯讀交易逐列JSON編碼後雜湊，避免SQLite CLI輸出大型JSON時長時間占用CPU；快照只保存雜湊，不輸出任務或憑證內容。

`deploy-orchestrator.sh` 以 `DEPLOY` 記錄預檢、備份、停止、切換、啟動、比對與輪替的分段秒數及累計秒數。先等沙箱自檢（最多 60 秒）並核對 Spring 啟動，再等 `SLACK_INGRESS_READY`（最多 90 秒）與啟動清理完成（最多 300 秒）。啟動失敗、錯誤或新版缺少訊號會回復。只有候選 JAR 的 `SlackListener` 沒有就緒標記時沿用舊版 15 秒等待及清理逾時後比對，須另驗角色連線。這些計時與就緒檢查不適用於獨立的 `deploy-jar-safe.sh`。

由Windows傳送shell腳本時，先把CRLF正規化為LF並執行bash -n。此流程只升級協調器，不重建目標產品、不續跑任務、不核准新計畫或PR。

遠端部署程序回傳成功後，請另開連線執行 `service.sh status` 確認同一實例仍在執行。若用短期 systemd unit 執行部署，`service.sh start` 啟動的 JVM 仍可能留在該 unit 的 cgroup，並在部署 unit 結束時被系統停止。遇到這種情況，以獨立運作的服務程序執行既有 `start.sh`，再從另一條連線核對 PID、沙箱自檢與 Slack 連線。

## 資料庫管理與移機 {#db-management}

新安裝包含 database.sh 等工具。從原始碼操作時在專案根目錄用 `bash deploy/bootstrap/database.sh`，明確設定 AI_TEAM_HOME。需要 Python 3.11 以上，PostgreSQL 另需 psycopg 3 和 libpq。先備份原應用，避免混用不同版本的工具和資料表。

### SQLite 與歷程封存

未設定 AI_TEAM_DB_TYPE 時仍用 SQLite。升級後啟動會建立缺少的表。每個實例指定固定的 AI_TEAM_ARTIFACT_SCOPE，服務與維護程序使用相同設定。先停止接單並確認沒有背景寫入或尚未核實的遠端作業。於安裝目錄執行下列操作。

```bash
bash database.sh status
bash database.sh import
bash database.sh check
bash database.sh backup
bash database.sh verify <備份檔名>
bash database.sh restore <備份檔名>
```

import 僅匯入有對應任務的 flow-assets 呼叫目錄內固定的提示、輸入、schema、拒絕及交接檔，單檔上限 16 MiB。會跳過不安全路徑及部分金鑰格式，無法保證辨識所有機密，僅處理可信來源。保留原始檔。配置範圍後，ConfiguredExecutor 在呼叫 runtime 前自動封存標準派工目錄。中途拒絕、其他呼叫入口或封存警告須另用 import 補匯，不能假設已全數收錄。

資料庫備份是 `AI_TEAM_HOME/database-backups` 下的可攜式 SQLite 檔與同名 .sha256。移機須一起複製到受保護的新目錄，雜湊只作損壞檢查，不提供加密及來源認證。restore 在該目錄下建立新的 restore-* 目錄及 ai-team.db，不覆蓋使用中的資料庫。正式切換前核對任務、版本、工作區及收據。仍須保留應用備份和實例外的遠端證據，資料庫不含未匯入檔案、CLI session、工具鏈或完整工作區。

### 分站去重備份與隔離移機演練

從來源根目錄使用 `deploy/bootstrap/portable.py`（Linux、Python 3.11+、SQLite）。這個選用工具沿用 database.py 的資料表、附件與完整性驗證，不會啟動應用、套用 DDL、修改任務或切換服務。正式搬遷仍須先排空、凍結寫入及備妥回復點。線上唯讀快照只供演練，外部檔案和資料庫沒有跨檔交易。

```bash
umask 077
# 各實例指定不同的固定識別與獨立私有目錄，庫放在實例目錄之外
python3 -B deploy/bootstrap/portable.py "$vault" "$instance" backup "$AI_TEAM_HOME"
# 從回應取得 pin。目的機使用同版本工具和 schema.sql，還原父目錄預先建立
python3 -B deploy/bootstrap/portable.py "$vault" "$instance" restore "$pin" "$parent" --target "$target"
```

- 以 SQLite backup API 建立一致副本，按 64 KiB 分塊壓縮，以 SHA-256 重用相同區塊。清單包含資料庫及經驗來源指向、位於該任務 verification-runs 下且摘要吻合的命令和比對紀錄。缺件列入 missing。每庫綁實例識別及來源絕對路徑摘要。不可用同庫混存多站。備份由上述指令觸發，不自動刪舊版。
- 將**整個備份庫**用受保護管道送到相同授權範圍的目的機，另以可信管道確認 pin。內容包含完整任務及可能敏感的紀錄，壓縮與雜湊不提供加密或來源認證。不要傳入登入檔或 env。另備 Git 物件、團隊配置、可信應用與外部證據。禁止將庫掛入 agent 沙箱。
- 還原會核對清單、區塊及整檔，在新建的私有 restore-* 目錄產生 ai-team.db、按摘要存放的 verification-runs 和 report.json。舊快照內的路徑不改寫。這是隔離演練，禁止直接用此目錄啟動正式服務。缺少目標描述時只驗資料，符合初步條件的經驗標為 NO_TARGET。

目標描述是維運者從目的機獨立核對的私有 JSON，需有下列欄位。範例的 policy 要換成完整的目標團隊 experienceMemory 物件。目的機需 Git 與可編譯該應用的 JDK，僅執行已信任及核對版本的應用程式碼。

```json
{
  "repository": "/srv/<project>/repo",
  "checkout": "/srv/rehearsal/repo",
  "channel": "<channel>",
  "policy": {"enabled":true,"retrieval":true,"projectId":"<project>"},
  "jar": "/srv/rehearsal/application.jar",
  "jarSha256": "<approved-sha256>"
}
```

repository 是目的機預定使用的完整儲存庫路徑，checkout 是驗證用的獨立可信 Git 副本。路徑、專案或頻道改變會改變經驗識別，不自動轉綁。檢查以提交物件為準，未提交內容不在範圍內。

每筆經驗會核對狀態、內容識別、矛盾回饋、任務、政策、獨立審查及收據。重播只在記憶體替換驗證路徑，以 PortableEvidence.java 呼叫應用內的 IndependentVerifier，檢查發布版本是目標 HEAD 的祖先。純文件另比對收據所列變更與指定檔案，其他命令路線要求目標版本樹沒有差異。未重跑原命令或模型。

只有 EVIDENCE_VALID 表示至少一份歷史來源通過本次證據檢查，仍須依新任務情境判斷適用性。其他狀態都不得視為通過，例如 SCOPE_OR_POLICY、CONFLICT、MISSING_LOG、HISTORY_CHANGED、INPUT_CHANGED、REPLAY_FAILED。依報告補齊證據後重新還原。結果不回寫經驗，也不會自動隔離正式系統已存在的紀錄。若需退回，維持原實例與原資料庫，指定先前的 pin 在另一新目錄重驗。

### PostgreSQL 實驗後端

使用每實例專屬的空白庫、受限角色與可信 schema。由受保護環境提供 AI_TEAM_DB_HOST、AI_TEAM_DB_PORT（預設 5432）、AI_TEAM_DB_NAME、AI_TEAM_DB_USERNAME、AI_TEAM_DB_PASSWORD，避免寫入會被備份的設定。除 127.0.0.1 外使用 verify-full，須事先配置可信 CA。首次空白安裝用 `bash database.sh init-postgresql`。從 SQLite 搬移則跳過初始化，由搬移程序在空白目的庫建表。

1. 維持 SQLite 來源設定，建立停機後的最新備份。執行 `bash database.sh preflight` 檢查來源及目的庫，再用 `bash database.sh to-postgresql <備份檔名>`。工具會檢查備份並在同一交易中建立目的表、匯入及比對資料，拒絕非空目標。
2. 設定 AI_TEAM_DB_TYPE=postgresql，執行 status、check，確認目的庫與任務序號後才啟動。禁止同時啟動新舊接單程序。反向搬移可由 PostgreSQL 執行 backup 再隔離還原至 SQLite。目的庫若已有新寫入，先停止寫入並保存新資料，不能直接切回過期備份。
3. 現階段只驗證隔離資料轉移及部分 JDBC 契約。既有 deploy-orchestrator.sh 與 deploy-jar-safe.sh 僅供 SQLite；不要用於 PostgreSQL。尚未驗證完整 Slack 流程、並行壓力及異機自動續跑。

### 獨立管理服務

僅為管理程序注入所需權限的金鑰，參考[設定欄位](/agent/configuration)。在安裝目錄執行 `bash database.sh serve`，透過本機 `http://127.0.0.1:18731/` 或同埠 SSH 轉送登入。主服務停機時可用。排程需管理程序持續運作，保留份數只提醒，不自動刪除。參閱[管理畫面](/docs/monitor-dashboard#db-admin)。

### 選用的多主機管理

新安裝複製 management_agent.py，應用備份保留程序檔。不自動啟用或攜帶納管私鑰。請另依[管理中心安裝](/docs/management-center)建置獨立中心與授權各實例。
