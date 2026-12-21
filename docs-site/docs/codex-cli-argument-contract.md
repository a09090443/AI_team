# Codex CLI 參數契約與「未呼叫模型」的失敗處理

本文記錄 `CodexRuntime`／`CodexLocalTestPolicy` 依賴的 CLI 行為（皆為實機測試，非推測）。

:::warning

首次於 codex-cli 0.153.4 實測，2026-09-25 升級到 0.156.1、2026-11-04 升級到 0.166.0、2026-11-26 升級到 0.172.0 時重驗（0.172.0 僅本機網路項 local-http 失敗，0.166.0 在同一 VM 結果相同，屬既有未解問題）。**換 CLI 版本時要重跑下方的契約測試再上線。**

:::

選用 [驗收附圖](configurable-team.md#五問與實作監督) 時，`exec` 和 `exec resume` 在 session ID 及 stdin 標記前各以一個 `--image=<檔案>` 傳入每份系統封存的附件。舊快照不附檔。參數組裝由測試核對，CLI 說明與參數解析不證明模型已讀圖，正式啟用前仍須在目標沙箱以非敏感正反樣本驗收。

## 1. `codex sandbox` 與 `codex exec` 的參數不對稱

| | `codex sandbox` | `codex exec` |
|---|---|---|
| `-P` / `--permission-profile` | **必填** | **不接受**，結束碼 2（`unexpected argument '-P' found`） |
| `-c permissions.<名稱>={...}` | 接受 | 接受，但單獨給會被拒絕 |
| 指定要套用哪個 profile | 由 `-P` 指定 | `-c default_permissions="<名稱>"` |

```
$ codex exec --strict-config -c 'default_permissions="no_such_profile"' -C <dir> x
Error: default_permissions refers to undefined profile `no_such_profile`

$ codex exec --strict-config -c 'permissions.x={...}' -C <dir> x
Error: config defines `[permissions]` profiles but does not set `default_permissions`

$ codex exec --strict-config -c active_permission_profile='"x"' -C <dir> x
Error loading config.toml: unknown configuration field `active_permission_profile`
```

預檢走 `codex sandbox`、正式派工走 `codex exec`，所以同一組參數會讓預檢通過、派工才失敗。
`CodexLocalTestPolicy` 因此拆成 `sandboxArguments()` 與 `execArguments()`，共用同一份 `permissions.<名稱>` 定義，只有指定方式不同。

## 2. `codex exec resume` 的選項必須放在子指令

:::danger

權限 `-c` 選項若放在父層 `codex exec` 與 `resume` 之間，CLI 接受語法，但 resume **不會套用**，
靜默退回 `:read-only`（`turn_context` 顯示 `active_permission_profile=:read-only`，Maven 無法寫入 `target` 與 `/tmp`）。

:::

- resume 形式：`codex exec resume <子指令選項> <session-id> -`，所有選項放在 session id 之前。
- permission profile 定義、`default_permissions`、schema、model 與 reasoning 都放在 `resume` 之後。
- 一般 workspace-write 續跑使用 resume 接受的 `-c sandbox_mode="workspace-write"`，不用只屬於父層 exec 的 `-s`。

## 3. 提示一律由 stdin 傳入

長任務累積的需求基準、測試計畫、交接紀錄與受阻發現會讓提示超過 Linux 單一參數上限
`MAX_ARG_STRLEN`（131,072 位元組），`systemd-run` 以 `Argument list too long` 失敗且重試無效。因此提示不放 argv：

- Claude Code：`claude -p ...`（不帶提示引數），啟動後把提示寫入 stdin 並關閉。
- Codex：`codex exec ... -` 與 `codex exec resume ... <SESSION_ID> -`，啟動後寫入 stdin 並**必須關閉**，否則 codex 會等 EOF 直到逾時。
- 外層 `systemd-run --user --wait --pipe` 會轉接 stdin。`systemd-run` 不帶入呼叫端的 `PATH`，codex 啟動腳本需要 `node`，由 `ExecutionSandbox` 設定環境。
- 實測：Claude Code 441,104 位元組、Codex 151,331 位元組的提示皆由 stdin 正確送達。
- **opencode 仍以 argv 傳遞提示**，其 stdin 行為未實測。

## 4. Structured Outputs 只支援 JSON Schema 子集合

Codex API 會在建立 thread 前以 `invalid_json_schema` 拒絕 `uniqueItems`。
團隊快照保留原始 schema，`CodexRuntime` 只在送出的副本遞迴移除 `uniqueItems`，舊任務不必遷移；
需求／驗收 ID 的唯一性仍由 `Traceability` 閘門檢查，驗收不因此放寬。新版 `plan.json` 已不產生 `uniqueItems`。

## 5. 未呼叫模型的失敗不計次

`RuntimeUsageError` 只在三項條件全中時成立，寧可少判不可誤判：

1. 事件流為空（有任何一行 JSONL 就代表模型端已開始）
2. 結束碼為 clap 的用法錯誤碼 2
3. stderr 有明確的用法錯誤字樣

明確的 `invalid_json_schema` 且尚未出現 `thread.started`／`turn.started` 時，同樣歸類為啟動前的請求契約錯誤。

`FlowEngine` 收到這類例外時，把本輪的節點次數、`transitions` 與一次性受控恢復授權
（`recoveryGrants`／`recoveryRevisions`）原樣還原，清空 `activeNode`，並在 Slack 明說「本次未呼叫任何模型」。
理由：系統自己的參數缺陷不該吃掉真人核准。額度（`QuotaExceeded`）走等待與自動續跑，兩者不共用。

## 6. 模型串流停滯提早中止（2026-12-05）

**現象**：codex 0.172.0、`gpt-5.6-sol` 的 deploy 節點，session 紀錄（`~/.codex/sessions/**/rollout-*.jsonl`）最後一筆是
`response_item reasoning`，之後沒有工具呼叫、訊息或錯誤事件；`codex exec --json` 的事件流同樣停住，CLI 程序閒置（狀態 S、CPU 約 1%），
直到節點時限 PT30M。接回同一 session 再跑，第一次也是推理後停住，第二次才正常完成。

**已確認的事實**：

- 官方原始碼（`codex-rs/model-provider-info`）的預設：`stream_idle_timeout_ms` 300000、`stream_max_retries` 5、
  `request_max_retries` 4。內建 `openai` provider 不吃使用者設定：`model_providers.openai` 只會沿用 `model_catalog_url`，
  其他欄位被靜默捨棄，所以 `-c model_providers.openai.stream_idle_timeout_ms=...` **不會生效**；也沒有頂層設定鍵。
- 內建 `openai` provider 宣告 `supports_websockets: true`；二進位檔中 SSE 與 WebSocket 都有各自的 idle timeout 錯誤字樣。
- ubuntu-dev 上 2026-11～12 的 296 份 session、326 個 turn 中，有 5 個 turn 沒有結束；其中 4 個是本現象（同兩個 thread 各兩次）。
  約 2 萬個「模型思考」間隔裡，正常的最長約 5.7 分鐘；另有一次 15.3 分鐘的停頓之後自行恢復完成。
- 卡住期間 stdout 與 stderr 都沒有任何重試或錯誤事件（stderr 只有與此無關的 skills 目錄唯讀錯誤）。

**根因（待查假設，未證實）**：上游回應串流在推理項目後停止送資料。若 CLI 依 300 秒閒置逾時重試 5 次，每次都再停住，
總計約 6×5＝30 分鐘才放棄，剛好與節點時限相同，所以看起來像「白等到逾時」；15.3 分鐘那次符合重試 3 次後成功。
但 `--json` 事件流沒有看到重試通知，CLI 是否真的在重試、或 WebSocket 半開連線未觸發閒置逾時，目前沒有日誌可確認。
沙箱網路（雙層沙箱、proxy）造成半開連線也未排除。追查時可在下一次發生時看 `RUST_LOG` 詳細日誌或連線狀態（`ss -tnp`）。

**處理（`CodexStall`，所有團隊配置的 codex 節點都適用）**：

- 執行中每次輪詢比對事件流與 session 紀錄的大小；**沒有未完成的 item**（`item.started` 後尚無 `item.completed`，
  長指令執行中不算停滯），且兩者都超過 `AI_TEAM_CODEX_STALL_MINUTES`（預設 12，`0`＝停用）沒有變化，
  就中止 unit，丟出 `RuntimeTimedOut`（`phase=STALLED`）。12 分鐘約為兩輪 CLI 閒置逾時，遠大於實測的正常思考間隔。
- `STALLED` 與一般模型逾時走同一套處理：長作業對帳、`project.autonomy.modelTimeoutRecoveries` 自動重試（共用次數與「無進展就停」規則），
  未開自主恢復時停給人；Slack 說明為「模型連續 N 分鐘沒有任何回應，改開新對話重試」。
- 續跑（自動重試或真人按繼續）時，`ConfiguredExecutor` 以 `AgentRuntime.sessionStalled` 檢查舊 session：
  最後一個 turn 沒有結束、最後一筆不是等待結果的工具呼叫、且紀錄已閒置達門檻，就**不接回**，
  改開新 session 並沿用[長時間中斷後改開新 session](quota-continuation.md#長時間中斷後改開新-session2026-11-07)的交接方式
  （舊紀錄複製到 `.ai-team-context/`）。被時限砍在長指令或剛輸出的 session 不符合，照常接回。
- 只有程式測試（`CodexStallTest` 等）；真實任務中的停滯偵測與新 session 重試效果待觀察。

## 契約測試（升級 CLI 必跑）

opt-in `AI_TEAM_CODEX_SANDBOX_SMOKE=true` 的 `CodexSandboxVmTest`，**零模型呼叫**：

- 在非 git 目錄跑 `codex exec --strict-config`，參數全被接受時會停在 `Not inside a trusted directory`；
  並反向驗證把 sandbox 專用旗標交給 exec 仍會出現 `unexpected argument`。
- 以不存在的 session id 驗證 resume 的選項可被解析，在本機查找 session 時就停止。
- 驗證本機 TCP 與可寫路徑（見 [本機測試能力](local-test-capabilities.md)）。

fresh 與 resume 都要通過。另有 `OperationPreflightVmTest`、`LinuxVerificationSmokeTest` 等 opt-in 實機測試。
