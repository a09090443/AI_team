---
title: 多主機統一管理中心
description: 動態註冊、同機隔離、跨主機監控、授權批次備份、撤銷及離線恢復。
---

# 多主機統一管理中心

管理中心為可選的獨立服務。每個安裝目錄可各自執行一份 Python Agent，主動以 HTTPS 連線。管理中心不掃描主機、讀取其他實例的環境檔或直接登入各實例資料庫。原本的唯讀監控、[本機資料庫管理](/docs/monitor-dashboard#db-admin)及 Slack 核准維持獨立。

## 選擇管理方式

| 模式 | 送出內容 | 允許的遠端操作 |
|---|---|---|
| standalone | 不登錄，沒有心跳 | 無 |
| monitor | 服務狀態、JAR 摘要前綴、資料庫類型及容量 | 無 |
| managed | 同上，另有授權操作及執行收據 | 取使用者、中央規則及本機設定的交集 |

- 同機增減服務時，使用全域唯一的實例 ID 與獨立憑證。主機代號只負責分組。同名實例、相同任務編號及相同連線埠不影響身分。Agent 沒有監聽埠。
- 跨主機只需讓 Agent 能連到中心 HTTPS。主機分組由受保護的中心設定指定，未做硬體身分證明。中心中斷不影響本機接單及本機管理。主機換址而身分不變時，憑證及端點仍須通過驗證。
- 不納管的實例不安裝或不啟動 Agent，即使有安裝也可只配置 `{"mode":"standalone"}`。未提供 AI_TEAM_MANAGEMENT_CONFIG 時程序直接退出。另關閉既有監控彙總與分享，移除其他實例的 peer 設定。需要資料隔離時分別配置 OS 帳號、私有目錄、資料庫角色、Slack 憑證及備份權限，限制同機網路存取。共用 Unix 帳號及 loopback 無法隔離彼此。不同信任域可用獨立 VM。

## 建置與啟動中心

從專案根目錄建置，需 Node.js、npm、Java 21 及 Maven。先建置 UI，Maven 會將 dist 包入 JAR。僅安裝 Orchestrator 不會啟動管理中心。

```bash
(cd management-ui && npm ci && npm run build)
(cd management-center && mvn -B package)
```

在中心帳號的私有工作目錄執行。使用自己的 PKI 或受信任 CA，建立符合中心網址的伺服器憑證、每實例獨立的 clientAuth 憑證。中心金鑰庫和信任庫皆用 PKCS12，共用一組受保護密碼，信任庫只放允許的 Agent 簽發者。Agent 持有自己的 PEM 憑證、私鑰與伺服器 CA。私鑰留在所屬端，不放進工作區、一般備份或版控。範例值必須換成實際資料。

| 中心環境變數 | 用途 |
|---|---|
| CENTER_KEYSTORE、CENTER_TRUSTSTORE | PKCS12 的絕對路徑，不加 file: 前綴 |
| CENTER_STORE_PASSWORD | 只由受保護的環境注入 |
| CENTER_POLICY | 中央授權 JSON 絕對路徑，僅允許管理員寫入 |
| CENTER_BIND、CENTER_PORT | 預設 127.0.0.1、18730。跨機可經受保護的轉送或綁受限管理網路，須驗證主機名稱及防火牆 |
| CENTER_JDBC_URL | 預設 jdbc:sqlite:management.db。選用專用 PostgreSQL 庫時設定 JDBC URL 及 SPRING_DATASOURCE_USERNAME、SPRING_DATASOURCE_PASSWORD。遠端使用 verify-full |

一個中心資料庫僅執行一個中心程序。中心庫與任務庫分開。勿設定停用 TLS、放寬信任或讓公開反向代理代傳身分標頭。伺服器在 TLS 交握時接受選用的用戶端憑證，所有 Agent API 必須另外通過憑證及 DER 指紋檢查。網頁使用 HTTPS Bearer 金鑰。

### 設定個人權限與實例

每人產生獨立高熵隨機金鑰，建議至少 32 個隨機位元組並轉成十六進位字串。原值交給使用者的密碼管理器，中心只存原字串 UTF-8 位元組的 SHA-256 小寫十六進位摘要，不含換行。Agent 指紋可用 `openssl x509 -in client.crt -outform DER | openssl dgst -sha256` 取得。下列兩個摘要欄位須替換為 64 位十六進位。

```json
{
  "users": [
    {"name":"maintainer","hash":"<personal-key-sha256>","role":"admin","instances":["node-web-a"]}
  ],
  "agents": [
    {"id":"node-web-a","name":"Node Web","host":"host-a","fingerprint":"<certificate-sha256>","mode":"managed","actions":["check","backup","verify","restore"]}
  ]
}
```

- viewer 僅看所屬實例與維運紀錄。operator 可執行其範圍內開放的工作。admin 可另外解除範圍內的納管。instances 可指定多個 ID，星號包含將來加入的實例，僅適合全域授權者。monitor 的 actions 必須是空陣列。
- 用同目錄暫存檔完成編輯後原子替換授權檔。新請求重新載入，無須重啟中心。確認更新成功後再啟動新 Agent。錯誤的設定會阻擋授權。不要為了換機或複製而重用私鑰。
- 執行 `java -jar management-center-0.1.0.jar`。也可將 JAR 放在 `~/ai-team-center/`，將受保護的設定存成 `~/.config/ai-team/center.env`，把 management-center/ai-team-center.service 安裝在使用者的 systemd 目錄。確認 user manager 的 PATH 可取得 Java 21。

## 啟用、停用與移機

新安裝包含 management_agent.py。舊安裝需一起更新 database.py、schema.sql 與相容的主服務，先備份。使用 Python 3.11 以上。若實例資料庫為 PostgreSQL，依[資料庫維護說明](/docs/INSTALL#db-management)提供 psycopg、libpq 和該實例專屬的連線環境。Agent 不自行讀取 env.sh 或 team.env。

```json
{
  "id":"node-web-a","mode":"managed","home":"/srv/node-web-a",
  "url":"https://center.example.com:18730",
  "ca":"/etc/ai-team/server-ca.pem",
  "cert":"/etc/ai-team/node-web-a.crt",
  "key":"/etc/ai-team/node-web-a.key",
  "actions":["check","backup","verify","restore"]
}
```

設定 AI_TEAM_HOME 為同一安裝目錄，AI_TEAM_MANAGEMENT_CONFIG 指向上方 JSON。執行 `python3 -B "$AI_TEAM_HOME/management_agent.py"`。也能將 management-agent/ai-team-management@.service 安裝在 `~/.config/systemd/user/`，每份實例配置 `~/.config/ai-team/node-web-a.management.env`，權限 0600。使用 systemd EnvironmentFile 格式，每行一個設定，不加 export。每個實例只啟動一份連接程序。

```bash
systemctl --user daemon-reload
systemctl --user enable --now ai-team-management@node-web-a.service
systemctl --user status ai-team-management@node-web-a.service
```

- 一般停止使用 SIGTERM，中心記為 STOPPED。每 30 秒回報，最後心跳超過 90 秒顯示回報延遲，180 秒顯示離線。斷線不等同移除。重新註冊時產生新世代，若前一個 Agent 仍在正常回報則拒絕接管。服務中斷後 Agent 以退避重試。
- 調整本機配置時 Agent 會退出，套用後重新啟動。切換 standalone 時會嘗試解除納管。若無法連到中心，中心仍可能保有離線紀錄，請在中心執行解除納管及移除舊授權。已開始的作業可能完成，先核對本地收據再處理。不得把先前已分享的紀錄視為可收回。
- 移機先停止舊端及在途作業，確認沒有雙寫，解除舊憑證，備份原實例，再用新的憑證與原 ID 在新主機授權。複製成新服務時另發 ID。中心保留稽核，舊指紋的歷史工作不在新指紋的清單顯示。

## 操作與實測畫面

以下為 Windows 和 Linux VM 經本機轉送使用測試憑證的實際畫面。任務庫為合成資料，測試沒有啟動正式 Slack 服務，因此服務及版本可顯示待查核。

![個人金鑰登入頁](./img/monitor/fleet-login.png)

*在 HTTPS 首頁輸入個人金鑰。登出會重載頁面，金鑰只保留在頁面記憶體。*

![兩台主機各有一個可操作及一個僅監控實例](./img/monitor/fleet-overview.png)

*兩端各另有一份 standalone 設定，總覽只計四個已登錄實例。Agent 已連線與主服務執行狀態分開顯示。*

![主機篩選只留下 Windows 的兩個實例](./img/monitor/fleet-filter.png)

*由主機選單切換，或依名稱、識別及狀態篩選。*

![跨主機批次備份只有獲授權的兩個實例被勾選](./img/monitor/fleet-batch.png)

*選擇立即備份後按「選取可操作實例」。確認視窗列出本次目標，隱藏、未授權與僅監控的實例不會送出。*

![維運紀錄顯示兩份完成的備份與摘要](./img/monitor/fleet-jobs.png)

*維運紀錄列出執行者、工作 ID、時間與收據。備份留在各實例，中央只取得檔名與雜湊。*

![解除納管後原本的實例從總覽消失](./img/monitor/fleet-revoke.png)

*管理者在兩端各移除一個僅監控的實例，總覽剩兩個。解除會阻擋原憑證，保留任務、備份及歷史稽核。*

### 工作語意與故障處理

- check 驗證結構與封存內容。backup 建立可攜式本機快照。verify 和 restore 在執行時選取最新備份，restore 只還原至新的隔離目錄。檢查可用空間並保留其他必要的應用程式備份。
- restart 僅適用於本機明確允許、有 service.sh 的直接執行 Linux Agent。systemd 啟動的 Agent 不提供此操作，避免主服務跟隨 Agent 的程序群組而停止。重啟沿用原停機檢查，成功只代表程序存在，仍須檢查業務健康。正式服務重啟尚未驗證。
- 同一批請求任一目標授權失敗，整批排程回滾。每批最多 100 個目標，入列後各自執行。每份工作綁定唯一請求 ID、實例、執行世代、憑證及發起者。長輪詢最長 20 秒，120 秒內未開始會過期。領取與開始時再次核對權限。收到開始授權後先寫入本機 operations.db 再操作。中心一小時未收到結果標示待查核，不自動重派。
- 回報失敗時下次重連會補送同一工作收據。若只有開始紀錄或 Agent 中途崩潰，先比對實例備份、系統服務與本地紀錄，避免重複操作。瀏覽器只用 SSE 接收更新提示，再重新驗證及查詢。
- 中心僅顯示狀態與工作，不提供通用命令、原始任務內容、跨機複製備份或自動升級。跨機彙總不會取代各實例原本的 Slack 核准。

## 驗證

Linux 隔離測試需 Java、OpenSSL、keytool、Python 3.11 以上。完成建置後執行 `python3 -B management-agent/test_fleet.py -v`。預設建立暫存 SQLite 中心與合成實例。另可指定 TEST_CENTER_JDBC_URL 為本機專用空白 PostgreSQL fleet_test 資料庫及 Spring 連線帳密。測試涵蓋動態增減、跨實例越權、僅監控、同名實例、獨立運作、撤權、斷線重連與回執去重。不能指向真實服務或重用正式金鑰。
