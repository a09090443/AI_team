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
python3 -B - "$here" "$tmp" <<'PY'
from pathlib import Path
import sys, zipfile, hashlib
sys.path.insert(0,sys.argv[1])
from artifacts import Store
root = Path(sys.argv[2])
store = Store(root/'objects', create=True)
keys = []
for name in ['first.jar','another.zip']:
    source = root/name
    with zipfile.ZipFile(source,'w') as z:
        z.writestr('version',name)
        z.writestr('lib/payload',b'p'*300000)
    key = store.put(source)
    keys.append(key)
    count = len(list(store.root.iterdir()))
    assert store.put(source)==key and len(list(store.root.iterdir()))==count
    dest = root/(name+'.restored')
    store.restore(key,dest)
    assert dest.read_bytes()==source.read_bytes()
    try: store.restore(key,dest)
    except FileExistsError: pass
    else: raise AssertionError("overwrote file")
assert keys[0]!=keys[1]
payload = store.root/hashlib.sha256(b'p'*300000).hexdigest()
assert sum(p.stat().st_size for p in store.root.iterdir()) < 310000
payload.write_bytes(b'bad')
for key in keys:
    try: store.restore(key,root/'damaged')
    except ValueError: pass
    else: raise AssertionError("accepted corruption")
    assert not (root/'damaged').exists()
PY
(
  mvn() { mkdir target; echo mock > target/ai-team-orchestrator-0.1.0.jar; }
  export -f mvn
  for mode in ordinary unsafe; do
    mkdir -p "$tmp/$mode/src/test"
    touch "$tmp/$mode/pom.xml"
  done
  bash "$here/build-orchestrator.sh" "$tmp/ordinary"
  test -s "$tmp/ordinary/target/ai-team-orchestrator-0.1.0.jar"
  mkdir -m 755 "$tmp/public"
  if bash "$here/build-orchestrator.sh" "$tmp/unsafe" --archive-only "$tmp/public" 2>"$tmp/error"; then exit 1; fi
  grep -q 'private directory' "$tmp/error"
  test -s "$tmp/unsafe/target/ai-team-orchestrator-0.1.0.jar"
  mkdir -p "$tmp/candidate/src/test"
  touch "$tmp/candidate/pom.xml"
  bash "$here/build-orchestrator.sh" "$tmp/candidate" --offline --archive-only "$tmp/vault"
  cd "$tmp/candidate"
  read -r key file < artifact.sha256
  [[ ! -e $file ]]
  python3 -B "$here/artifacts.py" "$tmp/vault" restore "$key" "$file"
  sha256sum -c artifact.sha256
)
export HOME="$tmp/home"
mkdir "$HOME"
job() { python3 -B "$here/workdir.py" "$1" -- bash -ec "$2"; }
job good 'echo data > "$AI_TEAM_SCRATCH/out"; cd "$AI_TEAM_EVIDENCE"; cp "$AI_TEAM_SCRATCH/out" result; sha256sum result > SHA256SUMS'
jobs="$HOME/.ai-team-jobs"
good=("$jobs"/good-*)
[[ ! -e ${good[0]}/work ]]
grep -q RECLAIMED "${good[0]}/events.jsonl"
grep -qx data "${good[0]}/evidence/result"
rc=0
job failed 'exit 7' || rc=$?
[[ $rc == 7 ]]
if job missing 'true'; then exit 1; fi
if job changed 'cd "$AI_TEAM_EVIDENCE"; echo x > result; sha256sum result > SHA256SUMS; echo y > result'; then exit 1; fi
if job swapped 'mv "$AI_TEAM_SCRATCH" "$AI_TEAM_SCRATCH.old"; ln -s "$HOME" "$AI_TEAM_SCRATCH"'; then exit 1; fi
if job busy 'cd "$AI_TEAM_EVIDENCE"; echo x > result; sha256sum result > SHA256SUMS; sleep 2 &'; then exit 1; fi
for kind in failed missing changed swapped busy; do
  kept=("$jobs"/"$kind"-*/work)
  [[ -d ${kept[0]} ]]
done
echo 'PASS：隔離建置回退、舊版等待、新版啟動檢查與逾時'
