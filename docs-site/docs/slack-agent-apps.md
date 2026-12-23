# 建立 Slack App（主 App 與角色 App）

[系統內建角色](configurable-team.md#系統與專案角色分離) 共用主 App，沒有個別 manifest、Bot Token 或 App-Level Token，不能直接 @。安裝主 App 並邀入頻道後，重啟服務，在新任務核對主 App 的職責標示。專案 PM、QA、Code Reviewer 等仍依下方方式設定獨立 App 並測試直接 @。

:::info[「主 App」（也寫作「主機器人」）是哪一個？]

主 App 是用 `deploy/slack-app-manifest.yaml` 建立的 Slack App，每個服務實例（每個專案頻道）只有一個；
內附 manifest 的預設名稱是 `zipe-ai-team`，各實例可改名。文件裡的「@主 App」「@主機器人」「@zipe-ai-team」都是指它。

- 建立需求、`補充`／`處理`／`中斷`／`取消排隊`／`開 PR` 等指令都 @主 App；排隊回覆、狀態卡、按鈕、錯誤與閘門訊息也都由它發出。
- `PM Agent`、`QA Agent` 等是**角色 App**（`deploy/agent-manifests/`），只以角色身分發言與回答直接提問，不能建立、核准或中止任務。
- 名稱由 manifest 的 `display_information.name` 與 `bot_user.display_name` 決定；改名後告知使用者要 @哪一個。

:::

下表列出主 App 與五個常見角色。角色可選用[自動註冊](#選用自動註冊工具)，HTTP 模式免輸入角色 Token。

| App | manifest | 用途 |
|---|---|---|
| 主 App `zipe-ai-team` | `deploy/slack-app-manifest.yaml` | 接收需求、排程、按鈕與流程控制、佇列狀態與錯誤訊息 |
| PM／Architecture／Backend／QA／Code Reviewer | `deploy/agent-manifests/*.yaml` | 以角色身分發言、接收對該角色的直接提問 |

配置式角色沒有獨立 Bot Token 時，階段摘要由主 App 代發，不建立角色進度訊息。已有專屬 Bot Token 的角色可以用自己的身分發言，直接提問另需設定事件入口。詳見[角色進度](slack-progress.md#角色進度)。

上表是現行預設團隊，不是配置式模式的角色上限。要在 `orchestrator/teams/*.json` 新增第六個以上的角色，
依下方「新增配置式角色」辦理；不要把新角色硬加進 legacy role switch。

---

## 1. 以 manifest 建立 App（六個都一樣）

1. 開 <https://api.slack.com/apps> → **Create New App** → **From a manifest**（不是 From scratch）
2. 選擇 workspace，**Next**
3. 把對應 manifest 的**全部內容**貼進去；頁面預設可能是 JSON 分頁，記得切到 **YAML**
4. **Next** → 檢查摘要 → **Create**
5. **OAuth & Permissions → Install to Workspace → Allow**，複製 **Bot User OAuth Token**（`xoxb-`）
6. **Basic Information → App-Level Tokens → Generate Token and Scopes**：名稱隨意，
   scope 選 **`connections:write`**，複製 `xapp-` token。scope 無法事後修改，選錯只能重新產生
7. （選用）**Basic Information → Display Information → App icon** 換頭像；只能上傳圖片

manifest 已包含：Socket Mode、訂閱 `app_mention`、`chat:write`、`files:write`（附件上傳用）、`files:read`（下載使用者附檔用）、`app_mentions:read`；
主 App 另有 `chat:write.customize`、`reactions:write` 與互動元件（按鈕）。
刻意不給 `channels:history`：只處理被明確 @ 的訊息，不讀頻道歷史。

## 2. 填進設定

:::danger

token 只寫進權限 600 的 `env.sh`；**不要貼進聊天、shell 指令歷史、團隊 JSON 或 Git**。

:::

在 VM 用編輯器改 `~/ai-team/env.sh`（權限 600），**不要把 token 貼進聊天或 shell 指令歷史**：

| App | Bot Token（`xoxb-`） | App-Level Token（`xapp-`） |
|---|---|---|
| 主 App | `SLACK_BOT_TOKEN` | `SLACK_APP_TOKEN` |
| PM Agent | `SLACK_BOT_TOKEN_PM` | `SLACK_APP_TOKEN_PM` |
| Architecture Agent | `SLACK_BOT_TOKEN_ARCHITECTURE` | `SLACK_APP_TOKEN_ARCHITECTURE` |
| Backend Agent | `SLACK_BOT_TOKEN_BACKEND` | `SLACK_APP_TOKEN_BACKEND` |
| QA Agent | `SLACK_BOT_TOKEN_QA` | `SLACK_APP_TOKEN_QA` |
| Code Reviewer | `SLACK_BOT_TOKEN_CODE_REVIEW` | `SLACK_APP_TOKEN_CODE_REVIEW` |

角色缺 Bot Token 時發言使用主 App 本身名稱；缺 App-Level Token 且未設定 HTTP 時直接 @ 該角色不會有反應，其餘功能不受影響。

:::warning

每個角色要用自己的 token，不可共用主 App 的。

:::

`AI_TEAM_ALLOWED_USERS` 填 Slack **member ID**（`U` 開頭），不是顯示名稱：
點自己的頭像 → 檢視完整個人檔案 → 右側 `⋯` → 複製成員 ID。

## 3. 六個都邀請進頻道

:::warning

**安裝到 workspace ≠ 加入頻道。** 每個 App 都要用 `/invite` 邀請進目標頻道。

:::

**安裝到 workspace ≠ 加入頻道。** 沒邀請的話主 App 收不到 @，角色 App 發言會得到 `not_in_channel`：

```
/invite @zipe-ai-team
/invite @PM Agent
/invite @Architecture Agent
/invite @Backend Agent
/invite @QA Agent
/invite @Code Reviewer
```

## 4. 重啟並驗證

確認沒有執行中／排隊任務後重啟（stop 被拒絕時不要強制殺服務）：

```bash
bash ~/ai-team/service.sh stop && bash ~/ai-team/service.sh start
bash ~/ai-team/service.sh status
grep -aE "Slack 身分|tag 不到" ~/ai-team/orchestrator.log | tail -2
```

成功時是 `Slack 身分：獨立帳號 [PM ARCHITECTURE BACKEND QA CODE_REVIEW]　共用主 token [無]`。

逐個確認 token 對應到哪個 bot（不會印出 token 本身），五行應對應五個不同的 bot 名稱：

```bash
source ~/ai-team/env.sh
for r in PM ARCHITECTURE BACKEND QA CODE_REVIEW; do
  v="SLACK_BOT_TOKEN_$r"; t="${!v}"
  [ -z "$t" ] && { echo "$r: 未設定"; continue; }
  echo "$r: $(curl -s -X POST https://slack.com/api/auth.test -H "Authorization: Bearer $t" | grep -oE "\"user\":\"[^\"]*\"|\"error\":\"[^\"]*\"")"
done
```

直接 @ 角色的最終驗收見 [直接對角色提出請求](direct-agent-requests.md)。

---

## 第二個以上實例的 App 組

每個服務實例都要有自己的一組 App（不可共用 App-Level Token，原因見
[同一台 VM 多個服務實例](configurable-team.md#同一台-vm-多個服務實例)）。做法是為該實例複製一組 manifest（主 App 取自 `deploy/slack-app-manifest.yaml`、角色取自 `deploy/agent-manifests/*.yaml`），
存放在該實例自己的位置（例如實例目錄或私有 repo，不放進公開 repo），把 App 名稱與顯示名稱加上實例前綴（避免在 Slack 裡與其他實例同名），再依第 1 節逐一建立：

| manifest | Bot Token | App-Level Token |
|---|---|---|
| `main.yaml`（主 App） | `SLACK_BOT_TOKEN` | `SLACK_APP_TOKEN` |
| `pm.yaml` | `SLACK_BOT_TOKEN_PM` | `SLACK_APP_TOKEN_PM` |
| `architecture.yaml` | `SLACK_BOT_TOKEN_ARCHITECTURE` | `SLACK_APP_TOKEN_ARCHITECTURE` |
| `backend.yaml` | `SLACK_BOT_TOKEN_BACKEND` | `SLACK_APP_TOKEN_BACKEND` |
| `qa.yaml` | `SLACK_BOT_TOKEN_QA` | `SLACK_APP_TOKEN_QA` |
| `infrastructure.yaml`（配置有此角色時） | `SLACK_BOT_TOKEN_INFRASTRUCTURE` | `SLACK_APP_TOKEN_INFRASTRUCTURE` |
| `code-review.yaml` | `SLACK_BOT_TOKEN_CODE_REVIEW` | `SLACK_APP_TOKEN_CODE_REVIEW` |
| `api-guide.yaml`（配置有 `api_guide` 角色時） | `SLACK_BOT_TOKEN_API_GUIDE` | `SLACK_APP_TOKEN_API_GUIDE` |

`gradle-fullstack.json` 另含 `api_guide`（API Guide Agent，只用於直接 @ 的唯讀對話，沒有節點）；要直接 @ 它就必須建立這個 App，否則它不會被派工也無從使用。

2026-10-29 起三份內附範例都含 `infrastructure` 角色（服務建置路線，`serviceTarget` 未設定時不會被派工）。沒有建立它的 App 也能執行 service 節點，但由主 App 代發、無法直接 `@` Infrastructure。

App ID 可直接開 `https://api.slack.com/apps/<App ID>`：Bot Token 在 **OAuth & Permissions**，App-Level Token 在
**Basic Information → App-Level Tokens**（名稱 `socket`、scope `connections:write`）。

- 變數名稱與其他實例相同，但填進**該實例自己的** `env.sh`（例如 `~/ai-team-<實例>/env.sh`），值是這組 App 的 token。
- 分段改派段的 Codex 角色（例如 `builder_codex`）通常不另建 App，Bot Token 留空時由主 App 以主 App 身分代發。
- 這組 App 都要 `/invite` 進該實例的頻道，`AI_TEAM_CHANNEL_ID` 填該頻道 ID；不要把其他實例的 App 留在這個頻道。
- 建立後以 auth.test 確認身分，服務啟動 log 應顯示各角色為獨立帳號、選定的 Socket Mode 或 HTTP 皆啟動；直接 @ 與流程身分仍要以真實訊息驗證。
- `SLACK_INGRESS_READY sockets=N` 表示已配置的 HTTP 入口完成本機綁定，且主 App 和所有已啟用的角色 Socket Mode 在同一輪通過 SDK 連線檢查（最多三輪）。N 包含主 App，不含 HTTP 角色。這個訊號無法證明公開 HTTPS 轉送或 Slack 事件已送達。
- 經驗：從瀏覽器自動化帶入 manifest 時，對 CodeMirror 呼叫 `setValue` 不會更新表單狀態，建立出來的是預設 Demo App
  （Slack 會提示 app 沒有 scope）；要以貼上方式（`replaceSelection(..., 'paste')`）帶入，並在 Review 頁核對 scope 數。
  `?new_app=1&manifest_yaml=` 預填網址曾實測無法開啟建立視窗。

---

## 疑難排解

| 症狀 | 原因與處理 |
|---|---|
| manifest 被拒絕：`long_description` | 選填，但填了就必須 > 173 且 ≤ 4000 字元。現有 manifest 都已符合；自行修改時用 PowerShell `$t.Length` 算字數，不要用 Git Bash `wc -m`（非 UTF-8 locale 下會算成位元組） |
| manifest 其他欄位 | `description` ≤ 140 字元；`display_information.name` ≤ 35；`bot_user.display_name` ≤ 80 且不可含空白或句點 |
| 啟動時 `Failed to connect to the Socket Mode endpoint URL (error: missing_scope)` | App-Level Token 的 scope 不是 `connections:write`，要重新產生 |
| `invalid_auth` | 多半是把 `xapp-` 貼到 Bot Token 欄位，或反過來 |
| 五個角色顯示同一個 bot 名稱 | 同一個 token 貼了多次，用上面的驗證指令逐個確認 |
| @主 App 後完全沒反應、log 也沒動靜 | 主 App 沒被 `/invite` 進頻道，Slackbot 會私下提示「他們不在此頻道中」 |
| Bot 在頻道內、@ 後仍沒反應 | `AI_TEAM_CHANNEL_ID` 設錯，訊息被過濾。`grep -a "忽略非指定頻道" ~/ai-team/orchestrator.log` 會印出實際收到的頻道 ID |
| 重啟後仍顯示「共用主 token」 | 改到的是 `deploy/env.sh.template`（範本），服務讀的是 VM 上的 `~/ai-team/env.sh`；或檔案沒存到 |
| 新增 scope 後沒生效 | 需要 **Reinstall to Workspace**；若 Bot Token 因此更換，也要更新 env.sh |
| 討論串出現「附件未能上傳（missing_scope）」 | 該 App 缺 `files:write`，依下一節補上 |
| 討論串出現「附檔下載失敗」且提到 files:read／登入頁 | 接收那則訊息的 App 缺 `files:read`，依下一節補上 |

### 既有 App 補上傳檔案權限

manifest 保留 `files:write`，目前外送規則不傳送未經獨立內容核可的檔案。
2026-11-06 起另含 `files:read`，供系統下載使用者在 @訊息附上的檔案（見[接收使用者附檔](configurable-team.md#接收使用者附檔2026-11-06)）。
之前建立的 App 要由管理者本人逐一補上（OAuth 授權無法自動化）：

1. [api.slack.com/apps](https://api.slack.com/apps) → 選 App → **OAuth & Permissions → Scopes → Bot Token Scopes → Add an OAuth Scope** → `files:write`、`files:read`
   （或在 **App Manifest** 把 scopes 改成 repo 內最新的 manifest）
2. 頁面上方出現提示後按 **Reinstall to Workspace → Allow**
3. Bot Token 通常不變；若有變，更新 `~/ai-team/env.sh` 並重啟服務

沒補權限時功能不會中斷流程：系統只在討論串說明哪些檔案未上傳或未下載。角色沒有獨立 token 時由主 App 代傳，所以主 App 也要補。

---

## 角色 App 拿不到什麼權限

- **不能讀頻道內容**：沒有 `channels:history`，只收得到明確 @ 它的那則訊息
- **被 @ 時只做唯讀對話**：不能因此改動任務或核准 PR；明確派工要用「執行」前綴，見 [直接對角色提出請求](direct-agent-requests.md)
- **不能觸發或中止任務**：沒有互動元件，按鈕與流程控制全部在主 App
- **只能發到被邀請進去的頻道**
- **上傳的檔案由系統挑選**：`files:write` 只用在系統驗證過的附件，agent 本身拿不到 token
- **只下載被 @那則訊息的附檔**：`files:read` 由系統用來下載使用者附檔，不讀頻道裡其他檔案

:::warning

內部交接不再發出 mention；實際執行順序由 orchestrator 驅動，
理由見 [互動模型](interaction-model.md)。

:::

---

## 新增配置式角色

以下流程適用於 `AI_TEAM_DEFINITION` 啟用的配置式團隊，例如新增 Infrastructure Agent。
角色能否執行，與是否有獨立 Slack App 是兩件事：沒有角色 App 時仍可執行節點，但由主 App 代發、無法直接 @ 該角色。

**交付要求**：每次新增 Agent 的完成回報都必須附上本節實際套用後的 Slack 操作方式，包括 manifest 路徑、App 建立／安裝、
Bot Token 和 App-Level Token 或 HTTP 設定的變數名稱、`/invite`、服務重啟，以及直接 `@` 與正式流程身分的驗證結果或待辦。不可只交付團隊 JSON；
若決定不建立獨立角色 App，也必須明示主 App 代發與不能直接 `@` 的限制。

### 1. 先定義角色與流程責任

在目標團隊 JSON 的 `roles` 新增穩定且不重複的角色 ID，並設定 `name`、`runtime`、`model`、`prompt`、`tools`，以及兩個
**環境變數名稱**（不是 token 值）：

```json
"infrastructure": {
  "name": "Infrastructure Agent",
  "runtime": "codex",
  "model": "gpt-5.6-sol",
  "reasoningEffort": "medium",
  "prompt": "prompts/infrastructure.md",
  "botTokenEnv": "SLACK_BOT_TOKEN_INFRASTRUCTURE",
  "appTokenEnv": "SLACK_APP_TOKEN_INFRASTRUCTURE",
  "tools": ["Read"]
}
```

再新增或調整 `nodes`，讓節點的 `role` 指向新角色，或以 `candidateRoles` 納入自主派工候選（須提供 `capabilities`），
並補齊 prompt、schema、轉移、前置契約與權限政策。上面的唯讀範例不足以承接實作；候選角色須另外具備相符工具。
只增加 Slack App、不在團隊 JSON 加角色與節點，不會讓新角色進入正式流程。完整配置規則見
[配置式專案、角色與工作流程](configurable-team.md)。

### 2. 建立角色 manifest

從 `deploy/agent-manifests/` 複製權限最接近的角色 manifest 為新檔，例如
`deploy/agent-manifests/infrastructure.yaml`，至少改掉：

- `display_information.name` 與 `bot_user.display_name`；名稱須符合 Slack 長度限制。
- `display_information.description`／`long_description`，如實描述角色用途。
- 保留 Socket Mode、`app_mention`、`chat:write`、`files:write`、`files:read`、`app_mentions:read`；角色 App 不加 interactivity。

新增受版控檔案時，同步把檔名與用途加入 `docs-site/agent/project-tree.md`。若這是 repo 內正式支援的角色，也要把 manifest、
token 變數占位與角色名稱加入 `deploy/bootstrap/check-source.sh` 的來源一致性檢查；否則 build 不會替你驗證新角色的資產是否齊全。

依本頁第 1 節用 manifest 建立／安裝 App，取得該 App 自己的 `xoxb-` 與 `xapp-`；不同服務實例不可共用同一個
App-Level Token。

### 選用自動註冊工具

已部署配置式團隊、尚未建立該角色 App 時，可用下列方式取代手動建 App 和第 3 步。
先核對實例、啟用中的團隊檔、角色 ID、工作區 ID 與 manifest 的名稱及權限。已有 App 請沿用手動設定，
工具不會搜尋 Slack 上的同名 App。新安裝會附工具及內建 manifest；既有實例也可從來源執行並指定 `--home`。

- Linux 管理端需 Python 3、PyYAML、websocket-client，以及本人擁有、權限 600 的 `env.sh`。
  在獨立管理環境準備瀏覽器信任、涵蓋 localhost 的 TLS 憑證及受保護的私鑰。勿略過憑證警告。
- [Slack App Configuration Token](https://docs.slack.dev/reference/methods/apps.manifest.create/) 用於建立 App。
  預設隱藏輸入，也可用 `--config-file` 指向管理者私有、權限 600 的短效 Token 檔，過期需更新。
  放在發行包、實例及 agent 工作區之外，勿交給服務或下游角色。
- 以下從本機透過 SSH 執行，替換主機、路徑與工作區 ID。範例使用 node-web 的 tester 角色（QA Agent）。
  服務端只監聽 IPv4 loopback，SSH 轉送 [OAuth 回呼](https://docs.slack.dev/authentication/installing-with-oauth/)。
  改用其他連接埠時同步調整轉送兩端與 `--port`。

```bash
ssh -t -o ExitOnForwardFailure=yes -L 127.0.0.1:8443:127.0.0.1:8443 <host> \
  'python3 ~/ai-team/register_slack_agent.py tester --team node-web.json --workspace TXXXXXXXX --manifest ~/ai-team/agent-manifests/qa.yaml --cert ~/.config/slack/localhost.crt --key ~/.config/slack/localhost.key'
```

#### 免輸入角色 Token 的 HTTP 模式

主 App 維持 Socket Mode。新配置式角色可逐一選擇 HTTP，既有角色不自動遷移。HTTP 只接收 `app_mention`，不代替主 App 的按鈕和核准。若沒有可供 Slack 連線的 HTTPS 基址，沿用下方 Socket Mode。第一次先由管理者完成下列準備。

1. 啟動支援 `SlackEvents` 的實例，核對角色存在於啟用中的團隊。為每個實例保留不同的本機埠（預設 8770），同實例的 HTTP 角色共用一個埠。接收端只在存在 HTTP 角色時綁定 `127.0.0.1`。
2. 由已授權的反向代理提供有效 TLS 憑證，把公開基址下的 `POST /slack/events/<App ID>` 原樣轉送至本機同一路徑；基址有前綴時先移除前綴。保留原始 body、兩個 Slack 簽章標頭與 401 狀態，禁止重新導向。限制請求大小至 1 MiB、連線時間與速率，不記錄內文，不公開監控、註冊或 OAuth 本機埠。確認管理端和 Slack 都能到達此入口。
3. `--config-file` 可指向純文字短效 Token，或管理者本人擁有、權限 600 的 JSON 檔。JSON 至少含 `team_id`、`refresh_token`，可附 `token`、`exp`（Unix 秒）。缺 token 或剩餘不超過 300 秒時，工具在建立或更新前呼叫 [tooling.tokens.rotate](https://docs.slack.dev/reference/methods/tooling.tokens.rotate/) 並原子保存新的一對憑證。純文字不自動更新。這是按需更新，沒有背景排程。
4. 選用自動邀請時，另備權限 600 的 `--invite-file`（單一邀請者 Token）。邀請者須已在目標頻道，具備適用的 `channels:write.invites` 或 `groups:write.invites` 等 [conversations.invite 權限](https://docs.slack.dev/reference/methods/conversations.invite/)。`--channel` 須與 env.sh 唯一的字面值 `AI_TEAM_CHANNEL_ID` 相同，不接受 team.env 覆蓋。省略這兩項就手動邀請。管理憑證都放在服務與 agent 工作區之外。

在前述 SSH 命令的遠端參數末尾加入以下選項，替換基址、頻道和檔案路徑。OAuth 本機回呼仍需憑證與轉送。

```bash
--events-base https://events.example.org --events-port 8770 \
  --config-file ~/.config/slack/config.json \
  --channel CXXXXXXXX --invite-file ~/.config/slack/inviter
```

工具先以 Socket Mode 角色範本建立 App。本人核准 OAuth 後，用 `auth.test` 核對 Bot，將 Bot Token 和 `SLACK_HTTP_<後綴>` 寫入 env.sh。後綴取自團隊 `appTokenEnv` 的 `SLACK_APP_TOKEN_` 後段。HTTP 值含本機埠、App ID、工作區 ID 和 signing secret（以冒號分隔），不可展示或提交。同一角色的 App-Level Token 必須留空。

服務安全重啟後，工具要求錯誤簽章得到 401、正確簽章得到原 challenge，才更新 manifest 關閉 Socket Mode 並設定事件網址。接收端在解析事件前依 [Slack 簽章規格](https://docs.slack.dev/authentication/verifying-requests-from-slack/) 核對原始內容及五分鐘時差，再核對路徑、App ID 與工作區。事件沿用原白名單、頻道與去重規則。最後依選項邀請角色。

![HTTP 註冊顯示簽章驗證、邀請缺權限、補足權限後續辦成功](../public-docs/img/slack-http-registration.png)

*實際工具在隔離測試中的兩次輸出。Slack、服務與 HTTPS 探測均使用模擬回應。第一次邀請缺少權限，第二次沿用已建立的 App 完成邀請。未驗證真實工作區。*

回呼、訂閱或邀請失敗時已寫入的設定會保留。核對代理與權限，修正後以相同參數重跑。續辦會核對整份 env.sh 雜湊，變更時停止，避免對錯誤實例操作。確認真實 @ 和流程發言後才能宣告接通。

#### 預設 Socket Mode

在本機開啟工具列出的授權網址，五分鐘內本人同意安裝。工具用一次性 state 核對回呼，
交換 Bot Token 並檢查工作區、App、權限。依第 1 節在該 App 建立 `connections:write` 的 `xapp-`，
貼入隱藏提示。工具用 `auth.test` 及 [Socket Mode hello](https://docs.slack.dev/apis/events-api/using-socket-mode/)
核對 Bot 與 App 身分，再原子更新兩個變數。僅支援標準 `SLACK_BOT_TOKEN_*`、`SLACK_APP_TOKEN_*`
單行設定。兩者已有值會略過，部分設定、重複或被 team.env 覆蓋則拒絕。

![QA Agent 註冊終端機顯示 OAuth 授權網址、App-Level Token 隱藏輸入提示與寫入成功的兩個變數](../public-docs/img/slack-register-agent.png)

*使用 node-web 範例與模擬 Slack 回應執行註冊工具。畫面顯示服務維持停止，兩個變數已寫入測試用 env.sh。圖中網址僅供示範。*

#### 兩種模式的服務與續辦規則

服務執行中會先經 `service.sh stop` 檢查任務，啟動後最多等待 45 秒確認角色啟動紀錄與程序狀態。
啟動失敗時嘗試安全停機並復原舊設定、重新啟動；無法停機時保留新設定。原本停止則保持停止。
仍須核對服務狀態、邀請進頻道並完成第 4、5 步的驗收，已重啟且配置未改時不必重複重啟。

中斷可用相同參數重跑。工具在 `~/.local/state/ai-team-slack/` 依實例與角色暫存 App ID、client secret 及 HTTP 模式的 signing secret
（600，成功後移除，不含兩個角色 Token）。建立請求結果不明時保留空物件並阻止自動重建；
先到 Slack 核對是否已建立，已建立則手動完成，確認未建立才移除對應暫存重試。勿將暫存納入備份發行包。
工具不自動刪除 Slack App，強制中斷後須核對服務與設定狀態。

### 3. 在目標實例設定 token（手動）

把團隊 JSON 引用的變數加入該實例的 `~/ai-team/env.sh`（權限 600）；token 不可放進 JSON、Git、聊天或 shell 歷史：

```bash
export SLACK_BOT_TOKEN_INFRASTRUCTURE=""
export SLACK_APP_TOKEN_INFRASTRUCTURE=""
```

手動模式由使用者本人以編輯器填入。若此角色是 repo 隨附的通用角色，`deploy/env.sh.template` 也要加入空白占位；
只屬於單一部署實例的角色，可只放在該實例的 `env.sh`。`team.env` 原則上放非機密的團隊切換設定，不放 token。

### 4. 邀請、靜態驗證、部署與重啟

1. 在目標頻道執行 `/invite @Infrastructure Agent`。
2. 以 `--validate-team` 驗證團隊 JSON、prompt、schema、節點引用與 repo；它不會驗證 Slack token 或 scope。
3. 執行 `bash deploy/bootstrap/check-source.sh`；若新增了檔案，文件目錄樹與 catalog 也必須一致。
4. 確認沒有執行中／排隊任務，部署 `teams/`、prompt/schema 與必要程式變更後重啟服務。配置修改只影響重啟後建立的新任務；舊任務沿用快照。

### 5. 驗收

- 啟動 log 顯示新角色使用獨立 Slack 帳號，而非共用主 token。
- 在目標頻道直接 `@Infrastructure Agent`，確認唯讀角色對話由正確實例接收。
- 建立隔離測試任務，確認流程真的進入新節點、以新角色身分貼出報告，受阻與續跑路由正常。
- 不把「App 能被 @」當成部署、寫入或發布權限已正確；角色工具、沙箱、外部系統憑證與人工閘門仍須分別驗證。


## 工具與 Skill 委託

角色 toolsmith 使用 `deploy/agent-manifests/toolsmith.yaml`。依新增配置式角色步驟建立、安裝 App，以 `SLACK_BOT_TOKEN_TOOLSMITH` 和 `SLACK_APP_TOKEN_TOOLSMITH` 設定 Socket Mode，邀請 `/invite @Toolsmith Agent` 後於閒置時重啟並核對直接提及與流程身分。未配置時由主 App 代發，無法直接提及。
