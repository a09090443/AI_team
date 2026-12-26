---
sidebar_position: 3
title: 專案目錄樹
description: repo 每個目錄與檔案的用途，以及「我要找某樣東西該去哪裡」的對照表。
---

# 專案目錄樹

找檔案時先查本頁，再用搜尋。本頁由 `npm run build` 前的檢查機械驗證：
樹中列出的路徑必須存在；`orchestrator/src/main/`、`orchestrator/teams/`、`orchestrator/prompts/`、
`orchestrator/schemas/`、`deploy/`、`docs-site/`（`docs/` 子目錄除外，由[文件目錄](/catalog)涵蓋）、`.agents/`、`.claude/`
底下每個受版控的檔案都必須出現在樹中，否則 build 失敗。新增、搬移或刪除檔案時要同步更新本頁。

## 我要找……

| 要找的東西 | 位置 |
|---|---|
| 專案規範、agent 必讀規則 | `AGENTS.md` |
| 共用 skills、MCP 設定 | `.agents/`（說明見 [AI 工具設定](ai-tools.md)） |
| 目前進行中的工作、進度、決策 | 本機 `.ai/context.md`、`.ai/progress.md`、`.ai/decisions.md`（舊紀錄在 `.ai/archive/`；不進版控，不列在下方目錄樹） |
| Slack 指令怎麼被解析 | `orchestrator/src/main/java/com/zipe/aiteam/slack/SlackListener.java` |
| 按鈕版面與 action_id | `slack/SlackBlocks.java`、`slack/HumanGate.java`、`slack/HumanInput.java`、`slack/PlanReview.java`、`slack/SpinoffButtons.java` |
| 配置式流程怎麼走、停止與承接 | `flow/FlowEngine.java`、`flow/WorkScheduler.java`、`flow/FlowCommands.java`、`flow/FlowSuccessors.java` |
| 團隊 JSON 的欄位定義與驗證 | `flow/TeamDefinition.java`、`flow/TeamCatalog.java` |
| 各節點如何組 prompt 並呼叫 runtime | `flow/ConfiguredExecutor.java` |
| 驗收契約（需求、計畫、驗收、審查）的檢查 | `flow/FlowGates.java`、`flow/Traceability.java` |
| legacy 固定管線、狀態機、佇列 | `task/TaskOrchestrator.java`、`task/Task.java` |
| CLI 參數怎麼組 | `runtime/ClaudeCodeRuntime.java`、`runtime/CodexRuntime.java`、`runtime/OpenCodeRuntime.java` |
| 沙箱怎麼包 systemd unit | `sandbox/ExecutionSandbox.java`、`sandbox/SandboxPolicy.java` |
| 資料表 DDL | `orchestrator/src/main/resources/schema.sql` |
| 唯讀監控頁 | 後端 `orchestrator/src/main/java/com/zipe/aiteam/monitor/`、前端 `monitor-ui/`、產物 `orchestrator/src/main/resources/static/monitor/` |
| 環境變數如何讀取與驗證 | `config/AiTeamProperties.java`；範本 `deploy/env.sh.template` |
| 團隊配置與角色 prompt | `orchestrator/teams/*.json`（內附通用範例；各專案實例的配置放在實例 `team-overlay/`，不進 repo）、`orchestrator/teams/prompts/` |
| 新機安裝與維運腳本 | `deploy/bootstrap/` |
| 文件原文 | `docs-site/docs/`（索引見[文件目錄](/catalog)） |

表中 Java 路徑省略前綴 `orchestrator/src/main/java/com/zipe/aiteam/`。

## 目錄樹

```text
agent_team/
├── AGENTS.md                         # 所有 AI 工具的唯一規則來源
├── CLAUDE.md                         # 只有 @AGENTS.md 一行（Claude Code 入口）
├── README.md                         # 專案簡介與快速指令
├── .gitignore
├── .github/
│   └── workflows/
│       ├── flow-guard.yml            # 跨檔分支預算、字串比對與流程回歸
│       └── docs-pages.yml            # 驗證文件後以 GitHub Actions 發布 Pages
├── .agents/                          # AI 工具共用設定的單一來源（見 AI 工具設定頁）
│   ├── sync-agent-config.mjs         # 由單一來源產生各工具設定；--check 只檢查一致性
│   ├── mcp.json                      # 共用 MCP server 單一來源
│   └── skills/                       # 共用 skills 單一來源（Codex、Cursor、opencode 直接讀）
│       ├── context-compression/      # 長任務上下文摘要與交接（上游原版）
│       │   ├── SKILL.md              # 結構化壓縮策略與保留資訊
│       │   ├── LICENSE               # 上游 MIT 授權與著作權聲明
│       │   ├── references/
│       │   │   └── evaluation-framework.md # 摘要品質評估參考
│       │   ├── scripts/
│       │   │   └── compression_evaluator.py # 摘要品質評估工具
│       │   └── tests/
│       │       └── test_compression_evaluator.py # 上游評估工具回歸測試
│       ├── design-import/            # 任何來源的設計稿整理成設計包，交給前端 agent 實作
│       │   ├── SKILL.md              # 取得來源、設計包格式、提交目標 repo 與派工訊息
│       │   └── references/
│       │       └── sources.md        # 各來源（Design 畫布、網頁、截圖、Figma）的格式注意事項
│       ├── five-question-test/
│       │   └── SKILL.md              # 依任務編號預覽模型及隔離測試五問
│       └── docs-sync/
│           └── SKILL.md              # 文件優先核對流程
│       ├── sandbox-setup/            # 共用沙箱 VM 建立、專案接入、重建與排錯步驟
│       │   └── SKILL.md
│       ├── service-build/            # 可攜式服務建置 skill（來源／同步鏡像）
│       │   ├── SKILL.md              # 環境檢查、建置、啟動與有界修復流程
│       │   ├── references/
│       │   │   ├── project-template.md # 專案部署參考的撰寫範本（實際參考放實例 overlay）
│       │   │   └── host-setup.md     # SSH／VirtualBox 主機設定與換機
│       │   ├── assets/
│       │   │   ├── host.example.json # 無憑證的主機設定範本
│       │   │   ├── direct-ssh.example.json # Agent VM 直連設定（金鑰引用與 source_paths）
│       │   │   ├── target-service.example.json # 目標 VM 的產品配置（目錄、Compose 專案與服務）
│       │   │   ├── target-sandbox.example.json # 可拋棄沙箱目標的配置（只有 mode）
│       │   │   └── ai-team-ssh-deploy.service # Agent VM 自動部署服務範本
│       │   └── scripts/
│       │       ├── ssh_client.py     # Agent VM 固定 SSH 直連操作
│       │       ├── ssh_executor.py   # 同機 systemd 執行器（不連 Windows）
│       │       ├── support.py        # 系統受控入口探測與既有版本自動修復
│       │       ├── ssh_target.py     # 目標 VM 的受限 SSH 入口
│       │       ├── install-ssh-target.sh # 一次性目標公鑰與固定 sudo 設定
│       │       ├── test_direct_ssh.py # 直連授權、收據與重試測試
│       │       ├── test_service_support.py # 網址更正、追問授權與修復回歸測試
│       │       ├── service_fixture.py # 測試共用的通用產品配置與任務工作區
│       │       ├── test_sandbox.py # 沙箱 exec、入口升級與執行器收件測試
│       │       ├── client.py         # Agent 固定操作入口與任務授權
│       │       ├── broker.py         # 主機連線與固定操作執行
│       │       ├── guest.py          # 目標環境安裝、建置、啟動與檢查
│       │       ├── enroll.py         # 管理者固定來源雜湊
│       │       ├── login.ps1         # Windows 遮蔽輸入與私人登入檔
│       │       └── test_service_agent.py # 執行工具測試
│       ├── slack-agent-registration/ # 管理端角色 Slack App 註冊
│       │   └── SKILL.md              # 角色配置、授權、續辦及身分驗收
│       ├── task-efficiency/          # 任務全程效率分析
│       │   ├── SKILL.md              # 用量、等待、進度與收據核對
│       │   ├── agents/
│       │   │   └── openai.yaml       # Skill 顯示資訊與呼叫範例
│       │   └── scripts/
│       │       └── measure.mjs        # 彙整各階段用量、耗時和完成度
│       └── virtualbox-control/       # 本機 VirtualBox VM 建立與管理（上游原版）
│           ├── SKILL.md              # 目標確認、電源／快照／資源操作與破壞性操作授權
│           ├── agents/
│           │   └── openai.yaml       # Codex 介面顯示名稱與預設提示
│           └── references/
│               ├── operations.md     # VBoxManage 操作範本與資料遺失操作
│               ├── ssh.md            # 新 VM 的 SSH 金鑰登入佈建與驗證
│               └── ubuntu-create.md  # 以 Vagrant 建立 Ubuntu 開發／測試 VM
├── .claude/
│   └── skills/                       # 產生檔：.agents/skills 的鏡像（Claude Code 只讀這裡）
│       ├── context-compression/      # 共用上下文整理 skill 的同步鏡像
│       │   ├── SKILL.md              # 結構化壓縮策略與保留資訊
│       │   ├── LICENSE               # 上游 MIT 授權與著作權聲明
│       │   ├── references/
│       │   │   └── evaluation-framework.md # 摘要品質評估參考
│       │   ├── scripts/
│       │   │   └── compression_evaluator.py # 摘要品質評估工具
│       │   └── tests/
│       │       └── test_compression_evaluator.py # 上游評估工具回歸測試
│       ├── design-import/            # 設計稿匯入 skill 的同步鏡像
│       │   ├── SKILL.md
│       │   └── references/
│       │       └── sources.md
│       └── docs-sync/
│           └── SKILL.md
│       ├── five-question-test/
│       │   └── SKILL.md              # 五問選模與測試 skill 鏡像
│       ├── sandbox-setup/            # 沙箱建立與接入 skill 的同步鏡像
│       │   └── SKILL.md
│       ├── service-build/            # 可攜式服務建置 skill（來源／同步鏡像）
│       │   ├── SKILL.md              # 環境檢查、建置、啟動與有界修復流程
│       │   ├── references/
│       │   │   ├── project-template.md # 專案部署參考的撰寫範本（實際參考放實例 overlay）
│       │   │   └── host-setup.md     # SSH／VirtualBox 主機設定與換機
│       │   ├── assets/
│       │   │   ├── host.example.json # 無憑證的主機設定範本
│       │   │   ├── direct-ssh.example.json # Agent VM 直連設定（金鑰引用與 source_paths）
│       │   │   ├── target-service.example.json # 目標 VM 的產品配置（目錄、Compose 專案與服務）
│       │   │   ├── target-sandbox.example.json # 可拋棄沙箱目標的配置（只有 mode）
│       │   │   └── ai-team-ssh-deploy.service # Agent VM 自動部署服務範本
│       │   └── scripts/
│       │       ├── ssh_client.py     # Agent VM 固定 SSH 直連操作
│       │       ├── ssh_executor.py   # 同機 systemd 執行器（不連 Windows）
│       │       ├── support.py        # 系統受控入口探測與既有版本自動修復
│       │       ├── ssh_target.py     # 目標 VM 的受限 SSH 入口
│       │       ├── install-ssh-target.sh # 一次性目標公鑰與固定 sudo 設定
│       │       ├── test_direct_ssh.py # 直連授權、收據與重試測試
│       │       ├── test_service_support.py # 網址更正、追問授權與修復回歸測試
│       │       ├── service_fixture.py # 測試共用的通用產品配置與任務工作區
│       │       ├── test_sandbox.py # 沙箱 exec、入口升級與執行器收件測試
│       │       ├── client.py         # Agent 固定操作入口與任務授權
│       │       ├── broker.py         # 主機連線與固定操作執行
│       │       ├── guest.py          # 目標環境安裝、建置、啟動與檢查
│       │       ├── enroll.py         # 管理者固定來源雜湊
│       │       ├── login.ps1         # Windows 遮蔽輸入與私人登入檔
│       │       └── test_service_agent.py # 執行工具測試
│       ├── slack-agent-registration/ # Slack 角色註冊 skill 的同步鏡像
│       │   └── SKILL.md              # 由單一來源產生
│       ├── task-efficiency/          # 任務效率分析的同步鏡像
│       │   ├── SKILL.md              # 查核及計算步驟
│       │   ├── agents/
│       │   │   └── openai.yaml       # 呼叫資訊
│       │   └── scripts/
│       │       └── measure.mjs        # 計算腳本
│       └── virtualbox-control/       # VirtualBox 控制 skill 的同步鏡像
│           ├── SKILL.md
│           ├── agents/
│           │   └── openai.yaml
│           └── references/
│               ├── operations.md
│               ├── ssh.md
│               └── ubuntu-create.md
├── .cursor/
│   └── mcp.json                      # 產生檔：Cursor MCP
├── .gemini/
│   └── settings.json                 # 產生檔：Gemini CLI 讀 AGENTS.md 與 MCP
├── .mcp.json                         # 產生檔：Claude Code MCP
├── opencode.json                     # 產生檔：opencode MCP
├── .vscode/
│   ├── settings.json                 # 編輯器設定；chat.useAgentsMdFile 讓 Copilot 讀 AGENTS.md
│   └── mcp.json                      # 產生檔：VS Code Copilot MCP
├── orchestrator/                     # 主程式：Java 21／Spring Boot 3.5，Maven 專案
│   ├── pom.xml
│   ├── src/main/java/com/zipe/aiteam/
│   │   ├── AiTeamApplication.java    # 進入點；支援 --validate-team 靜態驗證與 --test-five 獨立五問
│   │   ├── agent/                    # legacy 固定管線的階段定義與執行
│   │   │   ├── StageRunner.java      # 通用階段執行器：組 prompt／schema、呼叫 runtime
│   │   │   └── StageSpec.java        # 各 legacy 階段的工具、權限、逾時、回合上限
│   │   ├── config/
│   │   │   └── AiTeamProperties.java # 從環境變數讀取並驗證所有設定
│   │   ├── experience/               # 專案長期經驗
│   │   │   ├── ArtifactTrace.java    # 由採用紀錄回查同範圍工具收據、來源檔與 Git 變更物件
│   │   │   ├── LearningBatch.java    # 多筆提案、逐筆審查與遺漏檢查契約
│   │   │   ├── LearningEvents.java   # 整理原始事件、核對逐組覆核及檢索依據
│   │   │   ├── LearningFollowup.java # 結案缺項、檢索重驗、補學習預算與停止通知
│   │   │   ├── MemoryPolicy.java     # 快照設定與角色、預算驗證
│   │   │   ├── SharedContext.java # 工作區記憶與技能版本及讀取證據
│   │   │   ├── SkillReads.java       # 從四種 CLI 的本輪工具事件核對專案技能讀取
│   │   │   ├── SkillLearning.java    # 追蹤專案 skill 版本與使用回饋，組合審查歷史
│   │   │   ├── ProjectMemory.java    # 專案隔離、檢索、查詢與運用回饋
│   │   │   ├── InlineLearning.java   # 低用量模式沿用驗收與審查回合並核對來源
│   │   │   ├── MemoryMaintenance.java # 停薦、證據重驗、修正合併及保存期限
│   │   │   └── ExperienceLearner.java # 結案補單、萃取、獨立驗證與保存
│   │   ├── agents/                   # 系統角色與工作能力配置
│   │   │   ├── AgentPolicy.java      # 編譯角色及專業資格，套用到任務快照
│   │   │   ├── DispatchRecovery.java # 派工異常的修正單、證據、檢查點及重驗
│   │   │   ├── AgentRouting.java     # 工作選模、續跑固定與稽核原因
│   │   │   ├── EvidenceWork.java     # 建立獨立唯讀補證單與查重
│   │   │   └── ModelPolicy.java      # 驗證模型、推理強度及環境覆寫
│   │   ├── flow/                     # 配置式（v2）流程引擎與工作契約
│   │   │   ├── AutonomousResolution.java # 工作圖驗收預檢與真人升級前的證據核對
│   │   │   ├── ReportRecovery.java   # 隔離既有回報補件契約、重送鍵與優先順序
│   │   │   ├── BranchRetirement.java # 相容分支觀測、候選與自主重構任務
│   │   │   ├── FlowEngine.java       # 流程入口、節點執行、交接與計次
│   │   │   ├── FlowNotices.java         # Slack 狀態、停止說明與計畫卡片
│   │   │   ├── FlowCommands.java        # 核准指令、負責人操作與續跑排隊
│   │   │   ├── FlowPublication.java     # PR 核准、發布、衝突同步與 GitHub issue 回覆
│   │   │   ├── FlowWorkspace.java       # 工作區稽核、委派實作、合併與提交
│   │   │   ├── FlowSuccessors.java      # 承接新任務、結案與衍生需求
│   │   │   ├── FlowReports.java         # 驗證角色回報、保存契約與受阻後的轉移
│   │   │   ├── FlowVerification.java    # 驗收腳本、執行前驗證及失敗證據交接
│   │   │   ├── FlowRecovery.java        # 中斷、執行錯誤與受控恢復
│   │   │   ├── FlowDialogue.java        # 角色對話、收件檔案與 issue 請求
│   │   │   ├── FlowServiceArtifacts.java  # 部署輔助檔的保存、還原與範圍檢查
│   │   │   ├── FlowRun.java          # 每任務的流程快照（存於 flow_run 表）
│   │   │   ├── AgentDispatch.java    # Agent 選擇角色、派工契約驗證與歷史保存
│   │   │   ├── WorkGraph.java        # 任務導向工作圖：把 nodes 投影成帶依賴工作項，readyItems／拓樸排序／環偵測
│   │   │   ├── WorkItem.java         # 工作圖的一個工作項（配置節點的投影：角色、依賴、目標、驗收連結）
│   │   │   ├── WorkScheduler.java    # 工作圖依賴、報告路由與驗證失敗的受阻出口
│   │   │   ├── DynamicPlan.java      # 動態拆解（project.dynamicPlan）：planner 計畫驗證、範本實例化成合法定義、重生快照
│   │   │   ├── GraphApproval.java    # 工作圖真人核准收據（仿 PlanApproval，綁計畫 digest／基準／配置／負責人）
│   │   │   ├── WorkObserver.java     # 工作圖觀察者：每項狀態／進度摘要（決定性）＋語意偏離判定與 budget（opt-in 唯讀 AI）
│   │   │   ├── Consultation.java     # 角色互相諮詢：暫停提問、唯讀回答、原 session 接續與額度
│   │   │   ├── TeamBoard.java        # 團隊共享看板：決策／假設／問題／風險，承接時帶走
│   │   │   ├── Attachments.java      # 報告宣告的附件：schema 注入、路徑與機密檔檢查，供上傳到討論串
│   │   │   ├── TeamRoster.java       # 給需求／分流節點的全隊名單：能力、runtime、負責階段與寫檔權限
│   │   │   ├── FlowLimits.java       # 防循環上限的唯一判斷（引擎與按鈕共用）
│   │   │   ├── FlowGates.java        # 依工作契約（gate）驗證節點報告
│   │   │   ├── FlowContext.java      # 滾動的交接紀錄 flow.context
│   │   │   ├── HandoffContext.java   # 依交接來源與階段契約挑選提示報告
│   │   │   ├── ResumeFreshness.java  # 長時間中斷後改開新 session，舊模式可交接對話副本
│   │   │   ├── ConfiguredExecutor.java # 執行配置節點與角色對話：組 prompt、呼叫 runtime
│   │   │   ├── DispatchInput.java    # 最終派工輸入核對、相容契約與每次呼叫的獨立留存
│   │   │   ├── CentralDispatch.java  # 配置式單一協調角色、版本綁定工作單與派工權限核對
│   │   │   ├── WorkBrief.java        # 將本輪目標、驗收條文、交付物與系統邊界固定注入提示
│   │   │   ├── TeamDefinition.java   # 團隊配置 JSON 的型別與驗證
│   │   │   ├── TeamCatalog.java      # 載入團隊配置與 prompt／schema 資產；共用腳本更新後核對預期版本並重新載入
│   │   │   ├── TeamMigration.java    # 舊任務的受控配置遷移（僅執行能力設定）
│   │   │   ├── AutomaticHandoff.java # 有證據的受阻事件自動交接與延長授權
│   │   │   ├── AutonomousRecovery.java # project.autonomy：逾時自動接續、驗證續驗、需求變更按鈕與指令導回
│   │   │   ├── ContractRecovery.java # 恢復被系統規則誤判的前置契約
│   │   │   ├── DocOnlyChanges.java   # 純文件變更判定（略過建置測試）與強制全跑名單
│   │   │   ├── ProtectedPathFallback.java # 受保護路徑改派實作者：判定、禁止清單與事後核對
│   │   │   ├── RulesProposal.java        # 已授權 rules 的原文雜湊、提案驗證與安全目錄相對套用
│   │   │   ├── VerificationRecovery.java # 配置核准後授予一次驗收重跑
│   │   │   ├── StagedDelivery.java   # 準備計畫、獨立終態驗收與發布前的收據核對
│   │   │   ├── Traceability.java     # 需求基準、原子驗收項目與覆蓋對照
│   │   │   ├── IssueTracker.java     # 跨專案問題清單、需求對應、逐項驗證與承接完整性
│   │   │   ├── GitHubIssueFlow.java  # GitHub issue 接單：需求文字、intake 提示與 github_issue_request、提問留言、回覆判定與承接連結
│   │   │   ├── IndependentVerifier.java # 系統獨立驗證：全新 clone 執行固定指令並產生收據
│   │   │   ├── VerificationScenes.java # 驗證現場回收：成功即刪 clone、失敗留最新一份、啟動整理與空間檢查
│   │   │   ├── VerificationPlan.java # 依變更檔案決定獨立驗證指令要執行、略過或重用
│   │   │   ├── CommandEvidence.java # 實作自陳成功與 CLI 指令紀錄的結束碼交叉核對
│   │   │   ├── BaselineVerifier.java # 基準分支上先跑驗證指令：接入／部署時警告管理者並告訴任務
│   │   │   ├── FileComparison.java # 指定舊檔比對的計畫契約、路徑驗證與能力說明
│   │   │   ├── JsonAdditionsComparison.java # 依原任務 Git 基準驗證 JSON 只新增指定陣列項目
│   │   │   ├── OperationJobs.java   # 跨專案持久作業日誌、檢查點與明確取消
│   │   │   ├── ServiceDelivery.java # 服務建置目標、可用性檢查與完成契約
│   │   │   ├── ServiceArtifacts.java # 交付成功的部署檔保存到實例目錄、下次部署還原
│   │   │   ├── ServiceDeploymentContext.java # 同目標部署歷史與非機密宿主恢復入口
│   │   │   ├── DialogueReferences.java # 角色對話前代查配置的固定參考網址（服務清單、OpenAPI）
│   │   │   ├── ServiceSupport.java # 持久診斷等待、結案後證據與回覆檢查、沙箱交付網址實測
│   │   │   ├── OperationContract.java # 專案操作契約（operations）
│   │   │   ├── OperationPreflight.java # 各階段沙箱內的操作預檢
│   │   │   ├── SystemOperationRunner.java # 實作節點 systemOperations：模型送操作 ID、系統在外層沙箱代跑並寫收據
│   │   │   ├── PathRules.java        # 專案相對路徑與 ** 比對
│   │   │   ├── PlanApproval.java     # 測試計畫核准收據及版本檢查
│   │   │   ├── HumanOptions.java     # 停止時「現在可以做什麼」的選項
│   │   │   ├── TaskGoal.java         # 停止訊息／狀態卡開頭的一行任務目標
│   │   │   ├── OwnerPublish.java     # 驗收負責人命令開 PR 的條件判斷與審查提醒等級放行
│   │   │   ├── OwnerIssueDecision.java # 負責人裁定待決問題移出範圍，沿用驗收往 PR 核准走
│   │   │   ├── ReceiptReuse.java     # 流程重走時沿用前次仍有效的設計、計畫、實作結果
│   │   │   ├── ReviewCoverage.java   # 審查逐項交代所有驗收項目、再次審查帶入上一輪判定（autonomy.reviewCoverage）
│   │   │   ├── DeferredAcceptance.java # 驗收環境驗不了的驗收項目在計畫延後、PR 列出
│   │   │   ├── ProjectSkills.java    # 專案 repo 內 skill 的派工索引與審查提案（另開任務）
│   │   │   ├── BrowserE2e.java       # project.browserE2e：展開固定 E2E 操作、就緒判定、計畫詢問與安裝任務文字
│   │   │   ├── SandboxE2e.java       # 部署後 QA 路線與同部署的瀏覽器驗收收據
│   │   │   ├── ScriptPinChange.java  # 釘選驗收腳本改版時停下請負責人核准，核准後修補任務快照
│   │   │   ├── ScriptPinReview.java  # 送負責人核准前由訂計畫的角色唯讀預審新版驗收腳本（autonomy.scriptPinReview）
│   │   │   ├── PinnedConfigUpdater.java # PR 合併後核對腳本及遠端基準，備份並更新兩份共用配置
│   │   │   ├── PullRequestSync.java  # 已開 PR 與基準衝突時回原任務解衝突、推回同一個 PR 的判斷與核對
│   │   │   ├── BaseSync.java         # 實作節點每輪動手前併入最新基準：衝突交該輪角色解的紀錄與提示
│   │   │   ├── NodeInput.java        # 節點輸入指紋（判斷是否為相同輸入重跑）
│   │   │   ├── ToolTrust.java        # 工具被拒卻宣稱完成時作廢結論
│   │   │   ├── SystemFailure.java    # 區分系統沒跑起來與工作本身有問題
│   │   │   ├── ErrorExplainer.java   # 依近期紀錄說明停止原因和下一步，完整模式附維護者摘要
│   │   │   └── PrReport.java         # PR 內文的驗收紀錄 Markdown
│   │   ├── publish/
│   │   │   ├── GitHubIssues.java     # 讀取 GitHub issue／留言、系統留言與關閉 issue（不給 agent）
│   │   │   ├── GitHubRepo.java       # 由 origin 位址解析 GitHub owner/repo
│   │   │   ├── DeliveryPolicy.java # 資料分類、獨立審查與公開限制
│   │   │   ├── InternalDelivery.java # 內部交付限制、獨立產物與封裝收據
│   │   │   └── PullRequestPublisher.java # 推分支與開 PR、查詢 PR 狀態、推回既有 PR
│   │   ├── support/                  # 直接委託及隔離工具庫
│   │   │   ├── ManagedScript.java    # 系統隨配置提供的腳本以檔名與內容識別
│   │   │   ├── SourceSandbox.java    # 受信解譯器與隔離產物收據
│   │   │   ├── ToolLibrary.java      # 版本搜尋、重驗、交接與封存
│   │   │   ├── Workshop.java         # Markdown 支援單、獨立驗證、版本與交付
│   │   │   └── FilterSandbox.java    # 限制網路與輸出的隔離資料處理
│   │   ├── review/                   # 需求審核契約與文件附圖核驗
│   │   │   ├── DecisionHistory.java  # 同次到訪反證與改判核對
│   │   │   ├── ResourcePolicy.java    # 資源清單、補裝規則與真人升級查證契約
│   │   │   ├── EvidencePlan.java      # 規劃查證來源、退件追蹤及重評證據
│   │   │   ├── FiveQuestionReplay.java # 唯讀取原單、選模、建立隔離環境及保存報告
│   │   │   ├── QuestionReplay.java   # 獨立測試選題、逐題審核、返工與跨題重驗
│   │   │   ├── AcceptanceControl.java # 暫定驗收版本、逐項監督收據及同代變更額度
│   │   │   ├── DecisionReview.java  # 草稿操作資格、條款追溯與異議重驗
│   │   │   ├── AgentInquiry.java # 全流程來源引用、異議與裁定契約
│   │   │   ├── ReviewFields.java # 當版五問候選欄位與局部補正
│   │   │   ├── DraftRevision.java # 同版草稿欄列沿用、引用校正與批次診斷
│   │   │   ├── ProjectKnowledge.java  # 需求前探索、版控引用核對與跨角色知識交接
│   │   │   ├── ProjectUnderstanding.java # Q0 專案理解摘要與來源定位核對
│   │   │   ├── SourcePlan.java        # 需求與附件來源、授權範圍及缺證診斷
│   │   │   ├── EvidenceCycle.java     # 情境證據計畫、逐項重驗與路線相依紀錄
│   │   │   ├── RehearsalEvidence.java # 核對試跑版本、順序與原始紀錄完整性
│   │   │   ├── OperationProof.java    # 固定操作執行前後的來源摘要、收據及日誌完整性核對
│   │   │   ├── CaseEvidence.java      # 檢查 JUnit 報告並保存逐案摘要
│   │   │   ├── CompletionReview.java  # 實作完成後獨立核對契約、差異與建議
│   │   │   ├── RequirementMemory.java # 任務內需求釐清、來源與重用版本
│   │   │   ├── RiskAdvisor.java       # 唯讀五問建議與監督交接
│   │   │   ├── TaskContract.java      # 需求摘要、當步資料邊界與假設核對
│   │   │   ├── RequirementReview.java # 五問審核、重送額度與版本收據
│   │   │   └── DocumentImages.java   # 文件附圖的路徑、Git 物件與 PNG 查核
│   │   ├── runtime/                  # 各 agent CLI 的 adapter
│   │   │   ├── ExecutionMetrics.java # 選用的逐次呼叫統計與歷史回補
│   │   │   ├── ModelUsage.java       # CLI 分項用量，不保存模型輸出
│   │   │   ├── AgentRuntime.java     # 廠商無關的執行介面與能力宣告
│   │   │   ├── RuntimeRegistry.java  # 依 id 取用 runtime
│   │   │   ├── ClaudeCodeRuntime.java
│   │   │   ├── CodexRuntime.java
│   │   │   ├── ResourcePreparation.java # 核對探測、補裝與重驗收據
│   │   │   ├── LiveSupervisor.java   # 主階段即時工具事件、獨立抽查、唯讀複核額度與回饋
│   │   │   ├── CommandRuns.java      # 從 Claude session 紀錄／Codex 事件流讀出本輪指令與結束碼
│   │   │   ├── OpenCodeRuntime.java
│   │   │   ├── AntigravityRuntime.java # agy 本機唯讀執行、JSONL 結果與指定對話續跑
│   │   │   ├── OutputLanguage.java   # 附在所有 agent 系統提示的台灣繁體中文輸出規則
│   │   │   ├── CodexLocalTestPolicy.java # localTestNetwork 的 Codex 權限設定
│   │   │   ├── CodexSandboxPreparation.java # Codex 雙層沙箱掛載點準備
│   │   │   ├── SessionCapture.java   # 從 JSONL 事件流取出 session id，等待結束／逾時／停滯
│   │   │   ├── CodexStall.java       # codex 串流停滯偵測與「停滯 session 不接回」判斷
│   │   │   ├── QuotaExceeded.java    # 辨識供應商額度錯誤
│   │   │   ├── ProviderAccessDenied.java # 辨識帳號／登入被供應商拒絕，產生固定中文說明
│   │   │   ├── ProviderRefusal.java # 辨識供應商安全機制拒答（stop_reason=refusal），流程據此開新對話或換角色
│   │   │   ├── RuntimeTimedOut.java # 模型逾時型別與精確unit清理證據
│   │   │   ├── RuntimeUsageError.java # CLI 參數錯誤（未呼叫模型）
│   │   │   └── Diagnostics.java      # 遮蔽後的診斷輸出與白話原因
│   │   ├── sandbox/                  # 包在 runtime 外層的 systemd 執行沙箱
│   │   │   ├── ArgumentListTooLong.java # 子行程參數超過作業系統上限時附上大小診斷，不重試
│   │   │   ├── ExecutionSandbox.java # 把指令包成受限 systemd user unit
│   │   │   ├── SandboxUnitCleanup.java # 單次runtime unit與子程序的有界清理
│   │   │   ├── SandboxPolicy.java    # 單次執行的隔離條件（可寫路徑、網路、資源）
│   │   │   └── TaskUnits.java        # 停掉某任務正在跑的 agent 與系統驗證
│   │   ├── slack/                    # Slack 進入點、發言與版面
│   │   │   ├── SlackEvents.java      # 角色 HTTP 接收、簽章驗證與 App 分流
│   │   │   ├── SlackListener.java    # 事件入口：白名單、去重、指令解析、按鈕處理
│   │   │   ├── SlackNotifier.java    # 所有對 Slack 的發言（主 App 或角色身分）、下載使用者附檔
│   │   │   ├── InboundFiles.java     # 附檔登錄、任務索引、雜湊驗證、工作目錄副本與共用目錄清理
│   │   │   ├── DocumentMarkdown.java # 附檔 PDF／docx／xlsx／xls／pptx 轉 Markdown 輔助版本（pdf2md、PDFBox、POI）
│   │   │   ├── SlackLinks.java       # 發言前把裸網址包成 <url>，避免全形標點被連進網址
│   │   │   ├── SlackBlocks.java      # 訊息版面與按鈕 action_id
│   │   │   ├── DeveloperMode.java    # 個人開發者模式與僅本人可見的統計通知
│   │   │   ├── RoleProgress.java     # 角色帳號進度、交接與完工核對結果
│   │   │   ├── SlackAudience.java    # Slack 使用者摘要、重複通知及外送內容限制
│   │   │   ├── AttachmentRelease.java # 核對獨立審查收據與附件副本，再送指定討論串
│   │   │   ├── AnswerPolicy.java     # 依團隊授權選擇問答來源、核對可見答案及唯讀工具
│   │   │   ├── SlackAnswers.java     # 已登錄入口查詢、回答交付、計畫預覽與結案摘要
│   │   │   ├── SlackReport.java      # 階段報告的 Slack 呈現
│   │   │   ├── HumanGate.java        # 停下等人時的白話說明與選項按鈕
│   │   │   ├── HumanInput.java       # 要填內容的選項：按鈕打開 Slack 輸入視窗
│   │   │   ├── PlanReview.java       # 測試計畫逐情境呈現與核准按鈕
│   │   │   ├── SpinoffButtons.java   # 純詢問發現的「開成新需求」按鈕
│   │   │   └── StageProgress.java    # 執行中階段的定期狀態卡
│   │   ├── monitor/                  # 選用的唯讀監控頁後端（預設關閉，見監控頁文件）
│   │   │   ├── MonitorSettings.java  # AI_TEAM_MONITOR_ENABLED／PORT：開啟時切 servlet 並固定只綁 127.0.0.1
│   │   │   ├── MonitorController.java # 唯讀 API：任務、時間軸、工作圖、任務內容、提示詞、記憶、來回次數、SSE
│   │   │   ├── MetricsController.java # 本機逐次呼叫及用量 API
│   │   │   ├── MetricsProjects.java   # 同機授權實例分組彙總
│   │   │   ├── QualityEvidence.java   # 按版本關聯返工及重驗
│   │   │   ├── ArchivedInputs.java # 查閱與驗證資料庫封存的派工輸入
│   │   │   ├── MonitorQueries.java   # 共用主服務單一連線的唯讀 SQL（皆有上限）
│   │   │   ├── MonitorEvents.java    # 稽核新增／快照保存的即時事件
│   │   │   ├── MonitorStream.java    # SSE 推送：有上限佇列、背景送出，不拖慢任務執行緒
│   │   │   ├── LoopbackOnlyFilter.java # 非本機來源一律 403
│   │   │   ├── WorkGraphView.java    # 快照配置投影成工作圖與節點狀態
│   │   │   ├── RoundTripMetrics.java # 角色切換、返工、諮詢／總控派工三種來回指標
│   │   │   ├── MemoryLayers.java     # 共同記憶與角色私有記憶（只列 session 中繼資料）
│   │   │   ├── PromptFiles.java      # 角色提示凍結版／現行版與 flow-assets 實際送出檔（白名單、截斷）
│   │   │   └── Redaction.java        # 顯示前遮蔽常見 token 樣式與服務持有的秘密值
│   │   ├── store/
│   │   │   ├── DispatchArchive.java # 依實例範圍壓縮並保存標準派工輸入
│   │   │   ├── DatabaseSettings.java # 選擇預設 SQLite 或指定 PostgreSQL
│   │   │   ├── TaskStore.java        # 雙資料庫存取：任務、階段產出、去重、快照
│   │   │   └── AuditLog.java         # 稽核紀錄（資料庫＋log）
│   │   ├── task/                     # 任務治理：狀態機、佇列、閘門、額度
│   │   │   ├── TaskOrchestrator.java # 管線串接、並行控制、狀態機、審批閘門
│   │   │   ├── WorkLanes.java        # 任務並行：主／唯讀通道、部署／發布／建置資源輪流使用
│   │   │   ├── DeploymentLedger.java # 依作業紀錄判斷部署是否已被其他任務取代
│   │   │   ├── Task.java             # 任務與 Task.State
│   │   │   ├── Checkpoint.java       # 中斷階段的可恢復現場
│   │   │   ├── StageOutcome.java     # 單一階段產出
│   │   │   ├── DirectRequest.java    # 直接對角色對話的唯讀子請求
│   │   │   ├── Remediation.java      # QA 受阻後的派工狀態
│   │   │   ├── FailureReport.java    # 全角色共用失敗回報契約
│   │   │   ├── QaGate.java           # 測試計畫與驗收的情境完整性檢查
│   │   │   ├── ReviewGate.java       # 發布前的審查硬性條件
│   │   │   ├── TriageGate.java       # PM 分流報告的檢查
│   │   │   ├── QuotaAutoResume.java  # 額度用盡後的自動續跑排程
│   │   │   ├── PullRequestMonitor.java # 每 10 分鐘檢查已開 PR 是否與基準衝突，並查 GitHub issue 是否已回覆
│   │   │   ├── IssueCommands.java    # Slack 的 issues／處理 issue #N 指令與清單按鈕：列出 issue、依 issue 建任務；執行 agent 的 issue 請求
│   │   │   ├── QuotaMessage.java     # 額度訊息呈現
│   │   │   ├── QuotaRetryTime.java   # 解析供應商解禁時間
│   │   │   └── TaipeiTime.java       # 給人看的時間換算為台北時間
│   │   └── workspace/
│   │       ├── WorkspaceManager.java # 每任務獨立 clone 工作區
│   │       └── WorkspaceReclaimer.java # 磁碟不足／閒置時回收工作區建置產物
│   ├── src/main/resources/
│   │   ├── system-agents/
│   │   │   └── models.json           # 系統角色各項工作的模型預設值
│   │   ├── application.yml           # Spring 設定：SQLite 路徑、預設無 HTTP server（監控頁開啟時才啟用）
│   │   ├── system-operations/
│   │   │   ├── isolated-build.py     # 在私有暫存區預檢、建置並比對原始碼，產物不回寫
│   │   │   └── system-op.py          # 系統代跑操作的模型端 client（啟動時安裝到 AI_TEAM_HOME）
│   │   ├── static/
│   │   │   └── monitor/              # 監控頁建置產物：由 monitor-ui 的 npm run build 產生並提交，勿手改
│   │   │       ├── index.html
│   │   │       ├── source.sha256     # 對應 monitor-ui 原始碼的戳記，check-source.sh 核對
│   │   │       └── assets/
│   │   │           ├── index-*.js    # 打包後的 React 程式（檔名含內容雜湊）
│   │   │           └── index-*.css
│   │   ├── agent-inquiry.txt # 快照固定的共用角色查證指引
│   │   ├── task-purpose.txt # 任務用途、交付範圍及反證指引
│   │   ├── draft-revision.txt # 審查依據、返工及反證原則
│   │   ├── knowledge-index.txt       # 跨專案知識導航候選檔名，啟用時固定於團隊快照
│   │   ├── project-understanding.txt # Q0 專案理解與引用來源填寫指引
│   │   └── schema.sql                # 資料表基準 DDL，PostgreSQL 建庫工具據此轉換
│   ├── src/test/java/com/zipe/aiteam/ # 測試，套件結構同主程式
│   │   ├── SpringWiringTest.java
│   │   ├── experience/
│   │   │   ├── SharedContextTest.java # 版本、缺檔及事件歸屬
│   │   │   ├── SkillLearningTest.java # 專案技能回饋、隔離及舊快照回歸
│   │   │   └── ProjectMemoryTest.java # SQLite 學習、隔離、維護、預算與刪除回歸
│   │   ├── agent/
│   │   ├── flow/
│   │   │   ├── WorkshopTest.java     # 工具委託、重驗、重用及反證回歸
│   │   │   ├── AgentInquiryTest.java # 查證、額度、版本與舊快照回歸
│   │   │   ├── ProjectKnowledgeTest.java # 知識來源、過期、偽造與獨立審核回歸
│   │   │   ├── DeliveryPolicyTest.java # 分類、混合來源及審查效力回歸
│   │   │   ├── InternalDeliveryTest.java # 角色異議、交付限制與竄改回歸
│   │   │   ├── AcceptanceControlTest.java # 核准、變更預算、重啟與驗收差異回歸
│   │   │   ├── SystemAgentsTest.java # 系統與專案分離、模型快照及跨專案補證回歸
│   │   │   ├── DispatchRecoveryTest.java # 派工異常的跨角色修正、權限及重啟測試
│   │   │   ├── FlowBranchBudgetTest.java # javac 統計流程分支與新增字串特判
│   │   │   ├── FlowEngineTest.java   # 流程、重驗、相容分支評估及派工回歸
│   │   │   ├── RulesProposalTest.java   # rules 提案路徑、原文雜湊、符號／硬連結與 Linux 套用測試
│   │   │   ├── AttachmentsTest.java  # 附件路徑逃逸、機密檔、上限與舊快照不變
│   │   │   ├── ProjectSkillsTest.java # skill 索引上限與目錄、提案 schema／形式檢查、配置驗證
│   │   │   ├── OperationJobsTest.java # 跨專案作業日誌、來源綁定及取消
│   │   │   ├── SystemOperationRunnerTest.java # 代跑只認配置操作、拒絕他任務／symlink／超大請求、收據與清理
│   │   │   ├── SystemOperationRunnerVmTest.java # Linux 實測代跑沙箱：只開 writes、可綁 localhost、逾時停止
│   │   │   ├── ServiceArtifactsTest.java # 部署檔保存排除機密、只補缺檔、竄改與超量
│   │   │   └── ServiceSupportTest.java # 入口對應、對話回覆與交付閘門測試
│   │   ├── review/
│   │   │   ├── CompletionReviewTest.java # Git 取證、監控失敗與偏差證據
│   │   │   └── FiveQuestionReplayTest.java # CLI 隔離、原單唯讀與附件回歸
│   │   ├── runtime/
│   │   │   ├── LiveSupervisorTest.java # 執行中介入、收據矛盾、節流、續跑及隔離
│   │   │   ├── ExecutionMetricsTest.java # 用量、異常、回補與統計故障隔離
│   │   │   ├── RuntimeTimedOutTest.java # 逾時型別與證據保存
│   │   │   ├── CodexStallTest.java # codex 串流停滯偵測與停滯 session 判斷
│   │   │   └── RuntimeCleanupIntegrationTest.java # 三runtime逾時及中斷清理
│   │   ├── sandbox/
│   │   │   ├── SandboxUnitCleanupTest.java # 精確unit清理與失敗狀態
│   │   │   └── SandboxUnitCleanupLinuxTest.java # Linux cgroup實測、不影響其他unit
│   │   ├── slack/
│   │   │   ├── RoleProgressTest.java # 角色身分、改派、通知隔離與受阻測試
│   │   │   ├── SlackEventsTest.java   # 本機實測簽章、時差、工作區與事件分流
│   │   │   ├── AttachmentUploadTest.java # 附件上傳帶討論串、不需 files:read、錯誤不拋出
│   │   │   ├── DocumentMarkdownTest.java # 附檔轉 Markdown：PDF 分頁、掃描檔不產生、Word 標題表格、試算表、投影片
│   │   │   └── InboundFilesTest.java # 接收附檔：上限、檔名清洗、只送 token 到 Slack、exclude、符號連結、轉檔只做一次
│   │   ├── monitor/MetricsControllerTest.java # 用量與彙總查詢
│   │   ├── monitor/QualityEvidenceTest.java # 返工與不明歸屬
│   │   ├── monitor/                  # 監控 API／指標／遮蔽與 DatabaseContractTest.java 遷移測試；MonitorDevServer 以假資料啟動監控頁供本機檢查
│   │   ├── store/
│   │   ├── task/
│   │   └── workspace/
│   ├── teams/                        # 配置式團隊定義（現行模式），修改後重啟、只影響新任務
│   │   ├── scripts/
│   │   │   ├── sync_project_skill.py # 以任務基準核對衝突、同步單一專案技能副本
│   │   │   ├── test_sync_project_skill.py # 同步、衝突與路徑邊界回歸
│   │   │   ├── probe_resource.py    # 唯讀檢查前提檔及安裝標記，分辨缺少與不一致
│   │   │   ├── import_artifact.py    # 核對已審產物收據並原子寫入指定檔案
│   │   │   ├── workshop-browser.cjs # 隔離瀏覽器的離線步驟解譯器
│   │   │   ├── share_methods.py      # 依雙方設定發布已審方法範本
│   │   │   ├── test_resources.py     # 產物驗證與跨專案隔離回歸
│   │   │   ├── verify-gradle-jars.py # 複製配置的範例根目錄、建置 Gradle／Maven plain JAR 並檢查封裝
│   │   │   ├── test_verify_gradle_jars.py # 範例 JAR 空包、Boot layout、損毀與路徑邊界測試
│   │   │   └── test_system_op.py   # 系統代跑 client：等待接續、結束碼透傳、收據不符與離線
│   │   ├── skills/                   # 由 .agents 同步的 Slack runtime skill 套件
│   │   │   └── service-build/
│   │   │       ├── SKILL.md          # 建置流程（不得手改產生檔）
│   │   │       ├── references/
│   │   │       │   ├── project-template.md
│   │   │       │   └── host-setup.md
│   │   │       ├── assets/
│   │   │       │   ├── host.example.json
│   │   │       │   ├── direct-ssh.example.json # Agent VM 直連設定（金鑰引用與 source_paths）
│   │   │       │   ├── target-service.example.json # 目標 VM 的產品配置（目錄、Compose 專案與服務）
│   │   │       │   ├── target-sandbox.example.json # 可拋棄沙箱目標的配置（只有 mode）
│   │   │       │   └── ai-team-ssh-deploy.service # Agent VM 自動部署服務範本
│   │   │       └── scripts/
│   │   │           ├── ssh_client.py     # Agent VM 固定 SSH 直連操作
│   │   │           ├── ssh_executor.py   # 同機 systemd 執行器（不連 Windows）
│   │   │           ├── support.py        # 系統受控入口探測與既有版本自動修復
│   │   │           ├── ssh_target.py     # 目標 VM 的受限 SSH 入口
│   │   │           ├── install-ssh-target.sh # 一次性目標公鑰與固定 sudo 設定
│   │   │           ├── test_direct_ssh.py # 直連授權、收據與重試測試
│   │   │           ├── test_service_support.py # 網址更正、追問授權與修復回歸測試
│   │   │           ├── service_fixture.py # 測試共用的通用產品配置與任務工作區
│   │   │           ├── test_sandbox.py # 沙箱 exec、入口升級與執行器收件測試
│   │   │           ├── client.py
│   │   │           ├── broker.py
│   │   │           ├── guest.py
│   │   │           ├── enroll.py
│   │   │           ├── login.ps1         # Windows 遮蔽輸入與私人登入檔
│   │   │           └── test_service_agent.py
│   │   ├── maven-library.json        # Maven 多模組函式庫範例配置（延後驗收、角色諮詢）
│   │   ├── gradle-fullstack.json     # Gradle＋前端＋文件站範例配置（啟用全部功能開關，含服務建置路線）
│   │   ├── node-web.json             # Node 專案範例配置（功能開關全關，作為對照組）
│   │   ├── node-web-dynamic.json     # 任務導向動態拆解示範配置（dynamicPlan：planner＋範本調色盤＋觀察 budget）
│   │   ├── antigravity-readonly.json # 獨立 Slack 測試實例的 Antigravity 唯讀配置
│   │   ├── prompts/                  # 節點提示
│   │   │   ├── shared.md             # 所有角色共用的工作分類、任務效率與協作規則（sharedInstructions）
│   │   │   ├── coordinator.md        # PM 協調角色的共用提示（需求、分流與直接對話共用）
│   │   │   ├── dispatch-recovery.md # 唯讀派工異常監督指示
│   │   │   ├── requirement-review.md # 唯讀需求審核指示
│   │   │   ├── intake.md             # 需求整理的階段指示（只掛在需求節點）
│   │   │   ├── design.md             # 設計（Architecture）
│   │   │   ├── plan.md               # 測試計畫（QA）
│   │   │   ├── implement.md          # 實作（Backend）
│   │   │   ├── frontend-uiux.md      # UI/UX Agent 角色背景：使用者流程、狀態、無障礙與前端界線
│   │   │   ├── verify.md             # 驗收（QA）
│   │   │   ├── review.md             # 審查（Code Reviewer）
│   │   │   ├── toolsmith.md          # 工具及 Skill 製作規約
│   │   │   ├── infrastructure.md     # Infrastructure Agent：環境設定與核准目標的服務建置
│   │   │   ├── api-guide.md          # API Guide Agent：依實際部署說明 API 呼叫方式（唯讀對話）
│   │   │   ├── service.md            # 服務建置、啟動後檢查與自修
│   │   │   ├── service-triage.md     # 服務受阻分流
│   │   │   ├── triage.md             # 受阻分流（PM）
│   │   │   └── planner.md            # 任務導向動態拆解 planner 的規劃提示（dynamicPlan）
│   │   └── schemas/                  # 節點輸出 JSON schema
│   │       ├── dispatch-recovery.json # 監督者指派修正工作的契約
│   │       ├── service.json          # 服務目標與逐項可用性證據
│   │       ├── requirement-review.json # 五問逐題判定與查證依據
│   │       ├── requirements.json
│   │       ├── analysis.json
│   │       ├── plan.json
│   │       ├── implementation.json
│   │       ├── verification.json
│   │       ├── review.json
│   │       └── work-plan.json        # planner 工作計畫輸出 schema（dynamicPlan）
│   ├── prompts/                      # legacy 五角色提示（未設 AI_TEAM_DEFINITION 時使用）
│   │   ├── pm.md
│   │   ├── pm_triage.md
│   │   ├── architecture.md
│   │   ├── qa_plan.md
│   │   ├── backend.md
│   │   ├── qa.md
│   │   ├── code_review.md
│   │   └── direct.md                 # 直接對角色的唯讀對話
│   └── schemas/                      # legacy 階段輸出 schema
│       ├── task-schema.json
│       ├── adr-schema.json
│       ├── qa-plan-schema.json
│       ├── impl-schema.json
│       ├── qa-schema.json
│       ├── review-schema.json
│       ├── triage-schema.json
│       └── direct-schema.json
├── management-agent/                # 選用的每實例維運連接程序
│   ├── agent.py                     # 出站 mTLS、心跳、受限操作與收據補送
│   ├── ai-team-management@.service   # 使用者 systemd 實例樣板
│   └── test_fleet.py                # 合成多主機、動態登錄、隔離、撤權與斷線演練
├── management-center/               # 多主機統一管理中心
│   ├── ai-team-center.service        # 中心 systemd 使用者服務樣板
│   ├── pom.xml                      # 獨立 JAR，打包管理 UI
│   └── src/main/
│       ├── java/com/zipe/management/
│       │   ├── Center.java          # 金鑰、憑證及授權檔驗證
│       │   └── Registry.java        # 實例生命週期、工作佇列、收據與 SSE
│       └── resources/
│           ├── application.properties # TLS 與獨立 JDBC 設定
│           └── schema.sql           # 中心狀態、撤銷、工作與稽核表
├── management-ui/                   # 多主機管理 React 介面
│   ├── index.html                   # 網頁入口
│   ├── package.json                 # 建置命令與依賴
│   ├── package-lock.json            # 鎖定前端依賴
│   ├── tsconfig.json                # TypeScript 檢查
│   └── src/
│       ├── main.tsx                 # 登入、主機篩選、批次操作與紀錄
│       └── style.css                # 管理中心版面
├── monitor-ui/                       # 唯讀監控頁前端原始碼（React＋Vite）；npm run build 輸出到 orchestrator 靜態資源
│   ├── .gitignore
│   ├── package.json                  # 指令：dev、typecheck、build（含寫入 source.sha256）、check
│   ├── package-lock.json
│   ├── index.html
│   ├── tsconfig.json
│   ├── vite.config.ts                # base /monitor/、輸出目錄、開發時轉送 API
│   ├── scripts/
│   │   ├── taskPlan.test.mjs         # 本次規劃的角色與分支篩選回歸
│   │   ├── history.test.mjs          # 歷程分頁、資料缺口與匯出安全回歸
│   │   ├── readable.test.mjs         # 代碼翻譯、事件分級與系統固定格式改寫回歸
│   │   ├── replay.test.mjs           # 回歸測試：重播倒退、配置版本與返工辨識
│   │   └── stamp.mjs                 # 計算原始碼戳記；--check 核對產物是否過期
│   └── src/                          # 監控總覽、任務列表、任務詳情與十一個分頁
│       ├── Metrics.tsx               # 效能、Session 成本、用量、比較與跨專案彙總
│       ├── Robot.tsx                 # 工作圖與動態流程共用的復古角色造型及工具
│       ├── tabs/WorkflowEvents.tsx   # 工作圖即時事件、角色統計與雙向定位
│       ├── taskPlan.ts               # 依任務計畫、派工與進度篩選工作圖
│       ├── history.ts                # 彙整任務事件、標明資料缺口與產生離線報告
│       ├── readable.ts               # 可讀化規則：代碼／欄位中文名、雜湊縮短、事件分級
│       ├── ReadableView.tsx          # 結構化顯示元件：中文欄位、卡片、長文字收合與原始 JSON
│       ├── tabs/KnowledgeTab.tsx     # 專案知識來源、需求對應與五問審核
│       ├── tabs/HistoryTab.tsx       # 執行歷程、查詢篩選與 HTML / JSON 下載
│       ├── replay.ts                 # 合併稽核與階段回報，依重播位置還原節點紀錄
│       ├── tabs/Replay.tsx           # 工作圖播放控制、事件時間軸與單步明細
│       └── tabs/Trace.tsx            # 自主排錯歷程與需求驗收證據對照
├── deploy/                           # 部署相關
│   ├── README.md                     # deploy/ 目錄說明與 Slack 主 App 設定
│   ├── env.sh.template               # 環境變數範本（複製為 ~/ai-team/env.sh，權限 600）
│   ├── service-context/              # 管理者提供的非機密部署恢復說明範本
│   │   └── example-dev.example.json  # service-context 範本（需核對環境後安裝）
│   ├── slack-app-manifest.yaml       # 主 App manifest
│   ├── agent-manifests/              # 角色 Slack App manifest（其他實例的 App 組由各實例自行保存）
│   │   ├── pm.yaml
│   │   ├── architecture.yaml
│   │   ├── backend.yaml
│   │   ├── qa.yaml
│   │   ├── code-review.yaml
│   │   ├── toolsmith.yaml           # 工具製作角色 Slack 身分
│   │   ├── infrastructure.yaml       # Infrastructure Agent：部署、健康檢查與清理身分
│   │   └── api-guide.yaml            # API Guide Agent：回答已部署服務的 API 呼叫方式
│   ├── bootstrap/                    # 從零建置工具（新機只用這裡），安裝後位於 ~/ai-team/
│   │   ├── provision.sh              # 以已核實 checksum 的官方封存檔安裝工具鏈
│   │   ├── toolchain.tsv.example     # 工具鏈 URL／checksum 範本
│   │   ├── cli_update.py             # 固定版本候選快取、內容比對、單一 CLI 交換與回復
│   │   ├── test_cli_update.py        # 模擬下載與 npm，驗證去重、交換、損壞拒絕及回復
│   │   ├── register_slack_agent.py   # 註冊角色 App、驗證 OAuth、HTTP 或 Socket Mode、自動邀請
│   │   ├── test_register_slack_agent.py # 模擬授權、重試、身分與復原測試
│   │   ├── install-app.sh            # 隔離建置、測試並安裝應用
│   │   ├── artifacts.py              # 依內容去重隔離建置產物，驗證區塊與整檔並還原
│   │   ├── dependency_pool.py        # 管理已審查工具和依賴的目錄清單，建立獨立副本
│   │   ├── test_dependency_pool.py   # 驗證去重、跨工作隔離、異動拒絕與回收
│   │   ├── build-orchestrator.sh     # 全新隔離建置、測試暫存與耗時，選用封存主 JAR
│   │   ├── test-deployment.sh        # 工作目錄回收與保護、建置回退、就緒訊號、舊版相容與逾時測試
│   │   ├── ai-team-disk-guard.service # 限制回收服務的可寫路徑與資源
│   │   ├── ai-team-disk-guard.timer   # 每小時觸發容量檢查
│   │   ├── disk_guard.py             # 紀錄容量，依收據回收已交還的工作暫存
│   │   ├── test_disk_guard.py        # 測試占用、鎖定、延遲、竄改及重跑
│   │   ├── workdir.py                # 建立私有維運工作目錄，驗證收據後回收本次暫存
│   │   ├── model-catalog.json        # 範例模型分數、角色需求與專案辨識檔
│   │   ├── recommend_models.py       # 預覽三種模型排序，可限次驗證並產生新團隊配置
│   │   ├── test_recommend_models.py  # 跨團隊排序、CLI 契約、預算與輸出保護測試
│   │   ├── copy-runtime-teams.sh     # 複製來源 teams 的執行資產，排除來源專用測試
│   │   ├── check-linux.sh            # Linux 能力檢查（tools／runtime）
│   │   ├── linux-platform.sh         # 發行版辨識共用函式
│   │   ├── check-source.sh           # 來源一致性檢查（角色、schema、manifest、Bash 語法）
│   │   ├── preflight.sh              # 啟動前本機檢查
│   │   ├── start.sh                  # 載入 env 後啟動 jar
│   │   ├── service.sh                # 服務 start／stop／status 與獨立 test-five
│   │   ├── audit.sh                  # 唯讀稽核查詢，依實例後端選擇資料庫
│   │   ├── test_database.py         # 資料搬移與備份驗證測試
│   │   ├── postgresql.sql           # PostgreSQL 查詢相容函式
│   │   ├── db_admin.html            # 管理介面與維運紀錄
│   │   ├── db_admin.py              # 獨立本機管理服務與排程
│   │   ├── portable.py              # 分站去重備份、隔離還原與經驗適用性報告
│   │   ├── PortableEvidence.java    # 以可信應用的驗證器重播經驗來源收據
│   │   ├── test_portable.py         # 去重、損壞、跨站拒絕、舊版回復與政策測試
│   │   ├── database.py              # 備份、還原、派工封存與雙向搬移
│   │   ├── database.sh              # 讀取實例設定的資料庫管理入口
│   │   ├── backup.sh                 # 停機備份（排除憑證與 session）
│   │   ├── restore.sh                # 還原到新目錄
│   │   ├── sandbox-onboard.sh        # 一個指令讓實例接上沙箱：快取目錄、overlay 沙箱區塊、大小檢查、登錄、重啟
│   │   ├── sandbox-overlay.py        # 替團隊配置補上沙箱服務路線並設定 serviceTarget（可重複執行）
│   │   ├── sandbox-target.sh         # Agent VM 端：產生沙箱金鑰、把共用沙箱 VM 登錄給實例並啟動部署執行器
│   │   ├── stage-teams.sh            # 部署用 teams：合併 overlay、靜態驗證，核對啟用配置的遠端基準腳本
│   │   ├── test-stage-teams.sh       # stage-teams 合併與擋停規則測試
│   │   ├── workspace-check.sh        # 部署前後逐工作區比對（容許啟動清理刪除已結束任務）
│   │   ├── test-sandbox-overlay.sh   # sandbox-overlay 補區塊、冪等與保留既有路線測試
│   │   ├── test-workspace-check.sh   # workspace-check 比對規則測試
│   │   ├── test-backup-rotation.sh   # 部署腳本 orchestrator-backup 輪替測試
│   │   ├── test-bootstrap.sh         # bootstrap fixture 測試
│   │   └── test-linux-platform.sh    # 平台辨識 fixture 測試
│   ├── sandbox-vm/                   # 在 VirtualBox 主機建立或重建共用沙箱 VM（agent 部署的應用程式跑在這裡）
│   │   ├── .gitignore                # 排除 Vagrant 狀態、安裝暫存、VM 磁碟與 known_hosts
│   │   ├── Vagrantfile               # 沙箱 VM 定義：固定 box 版本、NAT＋host-only、停用主機共享、磁碟放管理目錄
│   │   └── create-sandbox-vm.sh      # 建立／重建（--rebuild）VM、安裝 mode sandbox 受限入口並產生 known_hosts
│   ├── deploy-orchestrator.sh        # 通用受控部署與六表逐列快照（隔離 JAR、src/main、teams＋實例 overlay），成功後輪替備份
│   └── deploy-jar-safe.sh            # 只換 JAR 的受控部署，失敗自動回復，成功後輪替備份
└── docs-site/                        # 文件網站（Docusaurus），主要讀者為 AI agent
    ├── README.md                     # 網站結構與維護方式
    ├── .gitignore
    ├── package.json                  # 指令：start、build（prebuild 跑文件檢查）、check:catalog
    ├── package-lock.json
    ├── docusaurus.config.js          # 網站設定：docs、agent 兩個文件區與 llms 外掛
    ├── docusaurus.public.config.js   # 公開版只載入審閱過的 public-docs
    ├── public-docs/
    │   ├── index.md                  # 公開專案介紹與能力邊界
    │   ├── architecture.md           # 不含私人環境的架構概要
    │   ├── workflow.md               # 公開流程與交接概念
    │   ├── quickstart.md             # 第一個 Slack 任務
    │   ├── usage.md                  # 指令、按鈕與角色對話
    │   ├── troubleshooting.md        # 任務排查
    │   ├── installation.md           # 安裝與分層驗證
    │   ├── configuration.md          # Slack 與團隊設定
    │   ├── development.md            # 開發與文件維護
    │   ├── ai-guide.md               # 公開 AI 閱讀入口
    │   └── img/                      # 教學步驟用 Slack 截圖（已遮蔽專案名、人名、編號、路徑與 token）
    │       ├── demo-task-flow.gif           # 真實任務從建立需求到 PR 核准卡的動畫
    │       ├── task-created-queued.png      # @主 App 後排隊並開始執行
    │       ├── stage-report-pm.png          # PM 階段回報
    │       ├── stage-handoff.png            # 角色完成後 @下一角色接手
    │       ├── plan-auto-approved-qa.png    # 測試計畫自動核准與 QA 驗收
    │       ├── pr-approve-to-merge.png      # PR 核准卡到合併結案
    │       ├── task-stopped-await-human.png # 任務停住等人與恢復按鈕
    │       ├── direct-role-question.png     # 直接 @角色提問
    │       ├── slack-http-registration.png # HTTP 註冊、邀請失敗與續辦（模擬資料）
    │       ├── slack-register-agent.png     # 角色註冊工具實際輸出（模擬 Slack 回應）
    │       ├── slack-create-app.png         # 以 manifest 建立 Slack App
    │       ├── slack-bot-token.png          # Bot User OAuth Token 位置
    │       └── slack-app-level-token.png    # App-Level Token 位置
    ├── public-pages/
    │   └── index.js                  # 公開首頁橫幅與三欄特色插圖
    ├── public-theme/
    │   ├── index.js                  # 公開站專用佈景入口
    │   └── theme/
    │       └── SearchBar/
    │           └── index.js          # 公開文件標題與關鍵字搜尋
    ├── public-manual.mjs             # 公開側欄、搜尋與 AI 索引共用清單
    ├── sidebars-public.js            # 公開文件分類導覽
    ├── sidebars.js                   # docs 側欄（由 catalog.mjs 產生）
    ├── sidebars-agent.js             # agent 側欄
    ├── catalog.mjs                   # 文件目錄：每份文件的分類、狀態、用途、相關程式
    ├── agent/                        # AI Agent 入口頁（/agent/）
    │   ├── index.md                  # 快速入口與依任務找文件
    │   ├── system-map.md             # 系統全貌
    │   ├── project-tree.md           # 本頁
    │   ├── operations.md             # 操作與指令
    │   ├── configuration.md          # 設定參考
    │   ├── contributing.md           # 修改專案的規則
    │   └── ai-tools.md               # 各 AI 工具的規則、skills、MCP 設定與同步
    ├── docs/                         # 所有原始文件（/docs/），清單見文件目錄，img/monitor/ 收錄監控操作截圖（含 advice.png 五問展開、evidence-cycle.png 驗收證據與派工、dispatch-recovery.png 派工異常重驗、recovery-filter.png 排錯事件篩選、robot-live.png 動態流程即時呼叫、graph-plan.png 本次規劃、graph-event.png 事件反查角色、graph-evidence.jpg 補證協作掛回步驟、replay-running.png 重播執行時段、replay-highlights.png 精華重播合併事件、graph-order.png 實際執行順序、graph.png 完整配置圖、metrics-sessions.png 與 db-*.png 本機管理與 fleet-*.png 多主機管理畫面）
    │   ├── agent-troubleshooting.md  # 以換圖案例教學多角色自主排錯與重驗
    │   ├── agent-supervision.md  # 監督機制：比對監督時點、反證轉送與階段定義，確認介入是否改變派工。
    │   ├── agent-memory.md  # 記憶機制：從不完整的產物索引回查來源、版本與使用紀錄，驗證重用成效。
    │   ├── agent-tools.md  # 工具機制：查證工具缺口、製作與測試工具，區分入庫、寫回及交付。
    │   ├── agent-learning.md  # 自主學習：比較受阻線索與正式經驗，驗證角色是否採用並拒絕錯誤經驗。
    ├── plugins/
    │   ├── mermaid-no-elk.mjs         # 讓 Mermaid 流程圖不需安裝選用的 ELK 版面套件
    │   ├── public-llms.mjs            # 僅以公開來源產生 AI 索引與全文
    │   └── llms-txt.mjs              # build 後產生 llms.txt、llms-full.txt 與 .md 原文
    ├── scripts/
    │   ├── check-public-output.mjs   # 發布前掃描憑證樣式與內部產物
    │   ├── check-catalog.mjs         # 檢查文件目錄與目錄樹是否與實際檔案一致
    │   └── check-handoff.mjs         # 檢查 .ai 交接檔上限與索引；--fix 歸檔舊進度、重產索引
    └── src/
        ├── css/
        │   ├── custom.css            # 內部站樣式
        │   └── public.css            # 公開站經典配色與響應式首頁
        └── pages/
            ├── index.js              # 首頁
            ├── index.css
            ├── catalog.js            # 文件目錄頁（/catalog）
            └── catalog.module.css
```

## 不在版控內的本機產物

| 路徑 | 內容 |
|---|---|
| `orchestrator/target/` | Maven 建置輸出；服務正在使用時不可在此 clean／build |
| `docs-site/node_modules/`、`docs-site/build/`、`docs-site/build-public/`、`docs-site/.docusaurus/` | 網站依賴與內部／公開版建置輸出 |
| `monitor-ui/node_modules/` | 監控頁前端依賴（建置產物本身有提交，見上方 `static/monitor/`） |
| `.build-m2/` | 本機離線 Maven repository（可用 `-Dmaven.repo.local=.build-m2`） |
| `.build-cache/` | 本機建置快取 |
| `.codex/` | Codex 本機設定；同步腳本只改 `config.toml` 的 `agents-sync` 標記區塊 |
| `.claude/settings.local.json` | Claude Code 個人設定 |
| `*.tar.gz`、`*.tgz`、`deploy/*.tgz` | 部署用來源封存檔 |
| `env.sh`、`*.db` | 憑證與資料庫；永遠不進版控 |
