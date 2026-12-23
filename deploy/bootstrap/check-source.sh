#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
for file in deploy/bootstrap/*.sh deploy/sandbox-vm/*.sh; do bash -n "$file"; done
# 會在 Linux 執行的腳本不得帶 CR：shebang 後的 \r 會讓目標入口整個無法啟動（sudo 回 No such file or directory）。
crlf=$(grep -rlI $'\r' deploy/bootstrap deploy/sandbox-vm orchestrator/teams/skills orchestrator/teams/scripts --include='*.py' --include='*.sh' || true)
if [ -n "$crlf" ]; then echo "下列腳本含 CRLF，請以 LF 重新打包（Windows 用 git -c core.autocrlf=false archive）："; echo "$crlf"; exit 1; fi
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_database.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_cli_update.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_dependency_pool.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_disk_guard.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_portable.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_recommend_models.py'
python3 -B -m unittest discover -s deploy/bootstrap -p 'test_register_slack_agent.py'
python3 -m unittest discover -s orchestrator/teams/skills/service-build/scripts -p 'test_*.py'
python3 -m unittest discover -s orchestrator/teams/scripts -p 'test_*.py'
bash deploy/bootstrap/test-linux-platform.sh
bash deploy/bootstrap/test-stage-teams.sh
bash deploy/bootstrap/test-workspace-check.sh
bash deploy/bootstrap/test-backup-rotation.sh
bash deploy/bootstrap/test-deployment.sh
bash deploy/bootstrap/test-sandbox-overlay.sh
# 內附的通用範例配置；各專案實例自己的配置放在實例 team-overlay，不在 repo。
for team in node-web maven-library gradle-fullstack; do test -s "orchestrator/teams/$team.json" || { echo "缺少範例配置 $team"; exit 1; }; done
# 下列固定列表僅檢查 legacy 相容資產；動態 roles/nodes 由 TeamCatalog 載入驗證。
for role in pm pm_triage architecture backend qa qa_plan code_review direct; do
 test -s "orchestrator/prompts/$role.md" || { echo "缺少 $role prompt"; exit 1; }
done
for schema in task triage adr impl qa qa-plan review direct; do
 test -s "orchestrator/schemas/$schema-schema.json" || { echo "缺少 $schema schema"; exit 1; }
done
for role in PM ARCHITECTURE BACKEND QA CODE_REVIEW; do
 for prefix in AI_TEAM_MODEL AI_TEAM_RUNTIME; do
  grep -q "^export ${prefix}_${role}=" deploy/env.sh.template || { echo "設定範本缺少 ${prefix}_${role}"; exit 1; }
 done
done
for role in PM ARCHITECTURE BACKEND QA CODE_REVIEW INFRASTRUCTURE; do
 for prefix in SLACK_BOT_TOKEN SLACK_APP_TOKEN; do
  grep -q "^export ${prefix}_${role}=" deploy/env.sh.template || { echo "設定範本缺少 ${prefix}_${role}"; exit 1; }
 done
done
for role in pm architecture backend qa code-review infrastructure toolsmith; do test -s "deploy/agent-manifests/$role.yaml"; done
# 監控頁建置產物要對應目前原始碼（算法同 monitor-ui/scripts/stamp.mjs：各檔去 CR 後的 sha256 清單再取 sha256），VM 只跑 mvn package、不需要 node。
monitor_stamp=$(cd monitor-ui && find index.html package.json package-lock.json tsconfig.json vite.config.ts scripts src -type f | LC_ALL=C sort \
 | while IFS= read -r f; do printf '%s  %s\n' "$(tr -d '\r' < "$f" | sha256sum | cut -d' ' -f1)" "$f"; done | sha256sum | cut -d' ' -f1)
monitor_recorded=$(tr -d '\r\n' < orchestrator/src/main/resources/static/monitor/source.sha256 2>/dev/null || true)
[ "$monitor_stamp" = "$monitor_recorded" ] || { echo "監控頁建置產物過期（記錄 ${monitor_recorded:-無}，原始碼 $monitor_stamp）：在 monitor-ui 執行 npm run build 並提交產物"; exit 1; }
test -s orchestrator/src/main/resources/static/monitor/index.html || { echo "缺少監控頁 index.html"; exit 1; }
echo 'PASS：Bash 語法、管線與角色對話 prompt/schema、teams 合併規則、範例配置、五個 legacy 角色與 Infrastructure 的 Slack 設定／manifest 齊全，監控頁建置產物與原始碼一致。'
