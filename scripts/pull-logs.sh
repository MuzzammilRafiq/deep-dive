#!/usr/bin/env bash
# Copies the app's verbose logs (Settings > Logs) from the phone to logs/ and opens the newest one.
#   scripts/pull-logs.sh [--all] [adb serial]
set -euo pipefail

all=false
if [[ "${1:-}" == "--all" ]]; then all=true; shift; fi
serial="${1:-${ANDROID_SERIAL:-}}"
package="${VD_PACKAGE:-com.deep.dive}"
remote="/sdcard/Android/data/$package/files/logs"
local_dir="$(cd "$(dirname "$0")/.." && pwd)/logs"

adb_() { adb ${serial:+-s "$serial"} "$@"; }

sessions="$(adb_ shell ls "$remote" | tr -d '\r' | grep -E '^[0-9]{4}-' | sort)" || {
  echo "No logs in $remote. Is the log on (Settings > Logs)?" >&2
  exit 1
}
newest="$(tail -n 1 <<<"$sessions")"
$all || sessions="$newest"

mkdir -p "$local_dir"
while read -r session; do
  # A session that is still written to is copied again, whole.
  rm -rf "${local_dir:?}/$session"
  adb_ pull "$remote/$session" "$local_dir/" </dev/null
done <<<"$sessions"

echo "$local_dir/$newest/log.html"
if command -v open >/dev/null; then open "$local_dir/$newest/log.html"; fi
