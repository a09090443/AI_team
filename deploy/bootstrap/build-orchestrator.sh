#!/usr/bin/env bash
# 使用全新的隔離 Maven 來源目錄；不在已安裝服務的 target 內建置。
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
cd "${1:?請提供隔離的 orchestrator 來源目錄}"
[[ -f pom.xml && -d src/test && ! -e target && ! -L target && ! -e full-build.log && ! -L full-build.log ]] ||
  { echo '需要全新的隔離來源（含測試），不可覆蓋既有 target 或驗證紀錄'; exit 1; }
args=(-B)
shift
archive=
if [[ ${1:-} == --offline ]]; then args+=(-o); shift; fi
if [[ $# == 2 && $1 == --archive-only && $2 == /* ]]; then
  archive=$2
  resolved=$(realpath -m "$archive")
  if [[ -n ${AI_TEAM_SCRATCH:-} && $resolved/ == "$(realpath "$AI_TEAM_SCRATCH")/"* ]]; then
    echo '封存庫不可放在暫存區'; exit 2
  fi
  [[ ! -e artifact.sha256 && ! -L artifact.sha256 && $resolved/ != "$PWD/"* ]] ||
    { echo '封存庫須在建置目錄外且不可覆蓋收據'; exit 2; }
elif (( $# )); then
  echo '選用參數 [--offline] [--archive-only /私有封存庫]'; exit 2
fi
tmp=
cleanup() {
  if [[ $tmp == /dev/shm/ai-team-tests.???????? && -d $tmp && ! -L $tmp ]]; then
    rm -rf -- "$tmp"
  fi
}
trap cleanup EXIT
# 有些容器只有 64 MiB 的共享記憶體，或禁止執行 SQLite 的原生函式庫。
if [[ $(stat -f -c %T /dev/shm 2>/dev/null) == tmpfs ]] &&
   df -Pk /dev/shm | awk 'NR==2 && $4 >= 262144 {ok=1} END {exit !ok}' &&
   tmp=$(mktemp -d /dev/shm/ai-team-tests.XXXXXXXX) &&
   cp /bin/true "$tmp/probe" && "$tmp/probe" 2>/dev/null; then
  args+=("-DargLine=-Djava.io.tmpdir=$tmp")
  storage=tmpfs
else
  storage=default
fi
echo "BUILD test_tmp=$storage"
rc=0
mvn "${args[@]}" package >full-build.log 2>&1 || rc=$?
echo "BUILD test_tmp=$storage seconds=$SECONDS exit=$rc" | tee -a full-build.log
if [[ $rc == 0 && -n $archive ]]; then
  jar=target/ai-team-orchestrator-0.1.0.jar
  [[ -d target && ! -L target && -f $jar && ! -L $jar ]] || exit 1
  key=$(python3 -B "$here/artifacts.py" "$archive" put "$jar")
  (set -C; printf '%s  %s\n' "$key" "$jar" > artifact.sha256)
  sha256sum -c artifact.sha256
  sync -f artifact.sha256
  rm -- "$jar"
  echo "ARCHIVED $key"
fi
exit "$rc"
