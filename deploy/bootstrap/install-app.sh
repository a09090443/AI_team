#!/usr/bin/env bash
# 來源根目錄 → 新安裝目錄。不覆蓋既有環境，不自動啟動。
# 第三個參數可給實例 overlay（專案自己的團隊配置，結構同 teams/）：複製到 team-overlay/ 並疊進 teams/。
set -euo pipefail
umask 077
source_root=$(cd "${1:?usage: install-app.sh source-root NEW-destination [team-overlay]}" && pwd)
destination=${2:?missing new destination}
destination=$(realpath -m "$destination")
overlay=${3:-}
[[ ! -e $destination && ! -L $destination ]] || { echo '目的地已存在，拒絕覆蓋；升級請使用獨立目錄'; exit 1; }
[[ -z $overlay || -d $overlay ]] || { echo "overlay 目錄不存在：$overlay"; exit 1; }
if (( $# > 3 )); then
  [[ $# == 5 && -d $4 && $5 =~ ^[a-zA-Z0-9_-]+\.json$ ]] || {
    echo '模型預覽請提供第四參數專案目錄與第五參數團隊 JSON 檔名'; exit 1;
  }
  team="$source_root/orchestrator/teams/$5"
  if [[ -n $overlay && -f $overlay/$5 ]]; then team="$overlay/$5"; fi
  echo '模型建議（預覽，不呼叫模型、不更改安裝配置）'
  python3 -B "$source_root/deploy/bootstrap/recommend_models.py" "$4" "$team"
fi
bash "$source_root/deploy/bootstrap/check-source.sh"
bash "$source_root/deploy/bootstrap/check-linux.sh" runtime
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/java}
export PATH="$JAVA_HOME/bin:$HOME/.local/maven/bin:$PATH"
python3 -B "$source_root/deploy/bootstrap/workdir.py" install -- bash -eu -o pipefail -s -- "$source_root" "$destination" "$overlay" <<'INSTALL'
source_root=$1
destination=$2
overlay=$3
build=$AI_TEAM_SCRATCH
cp -a "$source_root/orchestrator/src" "$source_root/orchestrator/pom.xml" "$source_root/orchestrator/prompts" "$source_root/orchestrator/schemas" "$source_root/orchestrator/teams" "$build/"
bash "$source_root/deploy/bootstrap/build-orchestrator.sh" "$build" || { echo "建置失敗，見 $build/full-build.log；未安裝"; exit 1; }
mkdir -p "$destination/orchestrator/target" "$destination/workspaces" "$destination/logs"
cp "$build/target/ai-team-orchestrator-0.1.0.jar" "$destination/orchestrator/target/"
cp -a "$build/prompts" "$build/schemas" "$destination/"
bash "$source_root/deploy/bootstrap/copy-runtime-teams.sh" "$build/teams" "$destination/teams"
if [[ -n $overlay ]]; then
  cp -a "$overlay" "$destination/team-overlay"
  cp -a "$overlay/." "$destination/teams/"
fi
cp "$source_root/deploy/env.sh.template" "$destination/env.sh"
cp "$source_root/deploy/bootstrap/"{start,service,preflight,audit,backup,restore,check-linux,linux-platform}.sh "$destination/"
cp "$source_root/deploy/bootstrap/"{database.py,database.sh,db_admin.py,db_admin.html,postgresql.sql} "$build/src/main/resources/schema.sql" "$destination/"
cp "$source_root/management-agent/agent.py" "$destination/management_agent.py"
cp "$source_root/deploy/bootstrap/register_slack_agent.py" "$destination/"
cp -a "$source_root/deploy/agent-manifests" "$destination/"
cp "$build/full-build.log" "$destination/build.log"
sha256sum "$destination/orchestrator/target/ai-team-orchestrator-0.1.0.jar" > "$destination/jar.sha256"
cmp "$build/target/ai-team-orchestrator-0.1.0.jar" "$destination/orchestrator/target/ai-team-orchestrator-0.1.0.jar"
cmp "$build/full-build.log" "$destination/build.log"
cp "$destination/jar.sha256" "$AI_TEAM_EVIDENCE/"
cp "$build/full-build.log" "$AI_TEAM_EVIDENCE/"
cd "$AI_TEAM_EVIDENCE"
sha256sum full-build.log jar.sha256 > SHA256SUMS
INSTALL
echo "已安裝但未啟動：$destination；請填 env.sh（AI_TEAM_HOME 須指向此目錄）。"
