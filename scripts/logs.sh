#!/usr/bin/env bash
# The app's own log, from the running process.
#
#   scripts/logs.sh          # tail
#   scripts/logs.sh 200      # last 200 lines
#   scripts/logs.sh module   # only one module: engine, agent, sense, library, tts
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/env.sh"
pid="$("${adb}" shell pidof "${pkg}" | tr -d '\r')"
[[ -n "${pid}" ]] || { echo "${pkg} is not running" >&2; exit 1; }
if [[ "${1:-}" =~ ^[0-9]+$ ]]; then
  "${adb}" logcat -d --pid="${pid}" | grep -E "SuiShen" | tail -n "$1"
elif [[ -n "${1:-}" ]]; then
  "${adb}" logcat -d --pid="${pid}" | grep -E "SuiShen/${1}" | tail -n 60
else
  "${adb}" logcat --pid="${pid}" | grep --line-buffered -E "SuiShen"
fi
