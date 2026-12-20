#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")" && pwd)
export PATH="$HOME/.local/bin:$PATH"
# 獨立測試不占服務鎖。相對 JAR 參數不會被下方依絕對路徑辨認的服務 PID 掃描命中。
if [[ ${1:-} == test-five ]]; then
  [[ $# -ge 2 && $2 =~ ^[0-9]{1,18}$ ]] || { echo 'usage: service.sh test-five <task-id>' >&2; exit 2; }
  umask 077
  cd "$root"
  export JAVA_HOME=${JAVA_HOME:-$HOME/.local/java}
  export PATH="$JAVA_HOME/bin:$HOME/.local/node/bin:$HOME/.local/maven/bin:$HOME/.local/bin:$PATH"
  set -a
  source ./env.sh
  [[ ! -f ./team.env ]] || source ./team.env
  set +a
  replay_jar=./orchestrator/target/ai-team-orchestrator-0.1.0.jar
  jar tf "$replay_jar" | grep -Fx 'BOOT-INF/classes/com/zipe/aiteam/review/FiveQuestionReplay.class' >/dev/null ||
    { echo '目前 JAR 不支援獨立五問測試' >&2; exit 2; }
  exec java -jar "$replay_jar" "--test-five=$2" "${@:3}"
fi
exec 9>"$root/service.lock"
flock -n 9 || { echo '另一個管理操作正在執行'; exit 1; }
pids() {
 local p
 for p in /proc/[0-9]*/cmdline; do
  [[ -r $p ]] || continue
  if tr '\0' '\n' < "$p" 2>/dev/null | grep -Fxq "$root/orchestrator/target/ai-team-orchestrator-0.1.0.jar"; then
   basename "$(dirname "$p")"
  fi
 done
 return 0
}
case ${1:-status} in
 start)
  [[ -z $(pids) ]] || { echo '服務已執行'; exit 0; }
  setsid nohup bash "$root/start.sh" > "$root/orchestrator.log" 2>&1 </dev/null 9>&- &
  echo '啟動已送出，請確認 status 與本次啟動 log；此訊息不代表健康檢查成功。';;
 stop)
  if [[ -f $root/database.sh ]]; then
   bash "$root/database.sh" idle
  elif [[ -f $root/ai-team.db ]]; then
   active=$(sqlite3 -readonly "$root/ai-team.db" "select count(*) from task where state like '%RUNNING' or state in ('QUEUED','RESUME_QUEUED','TRIAGE_QUEUED');")
   [[ $active == 0 ]] || { echo '有執行中或排隊任務，拒絕停止'; exit 1; }
  fi
  for pid in $(pids); do kill -TERM "$pid"; done
  for attempt in {1..20}; do [[ -z $(pids) ]] && exit 0; sleep 1; done
  echo '服務未停止，請查核；未強制殺除'; exit 1;;
 status)
  current=$(pids)
  [[ -n $current ]] || { echo 'STOPPED'; exit 1; }
  echo "RUNNING PID=$current"
  # 只列本實例的連線；同一台 VM 有其他實例時，不過濾會把別人的 443 也算進來。
  ss -tnp state established | grep -E ':443' | grep -E "pid=($(echo $current | tr ' ' '|'))," || true
  echo '請確認 443 連線屬於上述 PID；啟動 log 必須有沙箱自檢通過。';;
 *) echo 'usage: service.sh start|stop|status|test-five <task-id>'; exit 2;;
esac
