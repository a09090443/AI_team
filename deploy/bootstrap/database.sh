#!/usr/bin/env bash
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")" && pwd)
if [[ -f $root/env.sh ]]; then
 set -a
 source "$root/env.sh"
 [[ ! -f $root/team.env ]] || source "$root/team.env"
 set +a
 [[ ${AI_TEAM_HOME:?} == "$root" ]] || { echo '實例目錄不符' >&2; exit 1; }
fi
case ${AI_TEAM_DB_TYPE-sqlite} in sqlite|postgresql) ;; *) echo '無效資料庫' >&2; exit 1;; esac
if [[ ${1:-} == engine ]]; then echo "${AI_TEAM_DB_TYPE-sqlite}"; exit; fi
exec python3 -B "$root/database.py" "$@"
