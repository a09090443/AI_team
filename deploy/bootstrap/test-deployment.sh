#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
script="$here/../deploy-orchestrator.sh"
bash -n "$script"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
eval "$(sed -n '/^readiness_mode() {/,/^}/p; /^wait_for_signal() {/,/^}/p; /^wait_for_startup() {/,/^}/p' "$script")"
python3 - "$tmp" <<'PY'
from pathlib import Path
import sys, zipfile
for mode, contents in [('legacy', b''), ('verified', b'SLACK_INGRESS_READY')]:
    with zipfile.ZipFile(Path(sys.argv[1]) / mode, 'w') as jar:
        jar.writestr('BOOT-INF/classes/com/zipe/aiteam/slack/SlackListener.class', contents)
PY
for mode in legacy verified; do [[ $(readiness_mode "$tmp/$mode") == "$mode" ]]; done
log="$tmp/log"
delay=0
sleep() { delay=$((delay + $1)); }
printf '%s\n' 'Started AiTeamApplication' '沙箱工具鏈自檢通過' '啟動清理完成' > "$log"
wait_for_startup "$log" legacy
[[ $delay == 15 ]]
if wait_for_startup "$log" verified 2>/dev/null; then exit 1; fi
[[ $delay == 105 ]]
echo 'SLACK_INGRESS_READY sockets=1' >> "$log"
wait_for_startup "$log" verified
[[ $delay == 105 ]]
echo ' ERROR ' >> "$log"
if wait_for_startup "$log" verified; then exit 1; fi
sed -i '/ ERROR /d; /啟動清理完成/d' "$log"
if wait_for_startup "$log" verified 2>/dev/null; then exit 1; fi

# 模擬沒有 tmpfs 的環境，確認仍跑 package、保留非零退出碼且拒絕覆蓋。
mkdir -p "$tmp/src/test"
touch "$tmp/pom.xml"
stat() { echo ext4; }
mvn() { echo "$*"; return 7; }
export -f stat mvn
rc=0
bash "$here/build-orchestrator.sh" "$tmp" --offline || rc=$?
[[ $rc == 7 ]]
grep -qx -- '-B -o package' "$tmp/full-build.log"
grep -q 'test_tmp=default' "$tmp/full-build.log"
if bash "$here/build-orchestrator.sh" "$tmp"; then exit 1; fi
echo 'PASS：隔離建置回退、舊版等待、新版啟動檢查與逾時'
