#!/usr/bin/env bash
# 使用全新的隔離 Maven 來源目錄；不在已安裝服務的 target 內建置。
set -euo pipefail
umask 077
cd "${1:?請提供隔離的 orchestrator 來源目錄}"
[[ -f pom.xml && -d src/test && ! -e target && ! -L target && ! -e full-build.log && ! -L full-build.log ]] ||
  { echo '需要全新的隔離來源（含測試），不可覆蓋既有 target 或驗證紀錄'; exit 1; }
args=(-B)
case "${2:-}" in
  --offline) args+=(-o) ;;
  '') ;;
  *) echo '僅支援選用參數 --offline'; exit 2 ;;
esac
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
exit "$rc"
