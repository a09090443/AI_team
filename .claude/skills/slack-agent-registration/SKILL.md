---
name: slack-agent-registration
description: 在 AI Team 新增 Agent 或配置式角色時一併檢查 Slack 身分。建立、續辦或驗證角色 Slack App、設定直接 @、準備角色 manifest 或排查註冊失敗時使用。一般 Slack 訊息、主 App 初始安裝及單純模型切換不適用。
---

# 配置 Slack 角色身分

從 repo 根目錄讀 `docs-site/docs/slack-agent-apps.md` 的「新增配置式角色」與「選用自動註冊工具」，以 `deploy/bootstrap/register_slack_agent.py` 為執行入口。先辨別使用者要規劃、修改團隊配置或實際註冊。單純新增程式角色時也準備 Slack 接入資料，僅在授權涵蓋目標工作區建立及更新 App、寫入設定與可能的服務重啟時執行註冊。已指定主 App 代發則略過獨立註冊，說明無法直接 @。

## 核對目標與準備

- 從已授權的非機密配置確認實例根目錄、工作區 ID、目標頻道、啟用中的團隊檔與角色。檢查 `roles` 的實際鍵、`name`、`botTokenEnv`、`appTokenEnv`。例如 node-web 的角色 ID 是 `tester`，manifest 是 `qa.yaml`，變數後綴是 `QA`。不要從顯示名稱推算。多個目標無法判別時只詢問缺少的定位資訊。
- 比對角色專用變數是否唯一、符合工具格式，並確認已部署團隊包含該角色。新角色依 `docs-site/docs/configurable-team.md` 完成團隊、prompt、schema 與節點驗證，按授權部署。舊任務快照保持原樣。
- 選用 `deploy/agent-manifests/` 或實例指定的角色 YAML。缺少時複製最接近的角色範本，更新兩處名稱及用途，逐項核對 scopes、app_mention、Socket Mode、關閉 interactivity 與 token rotation。不要套用主 App 權限。新增共用資產時同步範本、來源檢查與文件，依 AGENTS.md 驗證。
- 用可見的 App 清單、實例紀錄及續辦狀態查重。工具只檢查本機設定與續辦檔，無法搜尋 Slack 同名 App。已有獨立 App 就核對或依手動流程補設定。若建立結果不明，先查 Slack 管理介面，未釐清前勿重新建立。不要顯示 env.sh、私鑰或續辦檔內容。

## 執行與復原

確認管理端有 Python 3、PyYAML、Socket Mode 所需的 websocket-client、受信任的 localhost 憑證與私鑰、權限 600 的 env.sh、可用的 SSH 回呼轉送。先查實際工具路徑及 `--help`，舊安裝可用已核對版本的來源檔搭配明確的 `--home`。依安裝文件替換下列參數，在管理者可直接操作的私有終端執行。遠端使用 SSH TTY 與同埠 loopback 轉送，預設 8443。

```bash
python3 "$tool" "$role_id" --home "$instance" --team "$team_filename" \
  --workspace "$workspace_id" --manifest "$manifest" --cert "$cert" --key "$key"
```

先查實例既有模式與核准的 HTTPS 入口。要求免貼角色 Token 時優先核對 HTTP 前置條件。缺少受信任入口或部署版本時列出缺口，不擅自開放公網或改成需手貼 xapp 的流程。

- HTTP 模式依安裝文件加 `--events-base`、`--events-port` 與 `--config-file`。確認支援 HTTP 的服務已啟動，代理只轉送該實例事件路徑。既有 App 不自動切換。工具用 OAuth 取得 Bot Token、以 signing secret 建立角色路由，驗證錯誤簽章遭拒及正確 challenge 成功後才更新 manifest，不需 xapp。確認 `SLACK_HTTP_<後綴>` 與 Socket 設定互斥。
- 管理者事先以權限 600 提供含 team_id 及 refresh_token 的 JSON，工具按需輪替 Configuration Token。若已授權邀請，先核對頻道與實例一致，再加 `--channel` 和 `--invite-file` 使用獨立邀請者憑證。未授權不傳這兩個參數。
- `--team` 只填實例 teams 內的 JSON 檔名。若已備妥管理者私有的短效 Configuration Token 檔，可加 `--config-file "$config_path"`。不得將值放進命令列、聊天、日誌或團隊 JSON。若工具通道會記錄互動輸入，交由本人在私有終端執行已填妥非機密參數的命令。本人在五分鐘內開啟本次授權網址同意 OAuth。僅 Socket Mode 需於該 App 產生含 `connections:write` 的 App-Level Token 並在隱藏提示輸入。不要轉貼授權網址或代收憑證。

- 等工具核對 OAuth、auth.test 與所選模式的驗證結果 後寫入。兩個變數已有值而略過時仍需驗證。部分設定或覆蓋衝突先查明來源，勿清空後重試。
- 取消、逾時或服務忙碌時保留續辦檔，排除原因再以相同參數續辦。已套用後若訂閱或邀請失敗，保留原設定及續辦檔，核對代理、簽章、邀請權限與頻道成員資格。禁止繞過 service.sh 的任務檢查、強制停機、刪除 App 或盲目重試。啟動失敗核對復原結果和服務狀態。原本停止的服務保持停止，除非已獲啟動授權。

## 交付

列出角色 ID、manifest 路徑、建立及安裝方式、所選模式的環境變數名稱、邀請指令 `/invite @角色名稱`、重啟方式與結果。核對 `bash "$instance/service.sh" status`、本次啟動的角色獨立身分與 Socket Mode 或 HTTP 紀錄。經授權才在目標頻道邀請或發送測試訊息。分別列出直接 @ 回覆與隔離任務節點發言的驗收證據，缺少實測時標示待驗及下一步。
